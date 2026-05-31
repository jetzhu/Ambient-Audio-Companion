package com.jetzhu.aac.stt

import android.content.Context
import com.jetzhu.aac.audio.OpusDecoder
import com.jetzhu.aac.audio.SegmentBatcher
import com.jetzhu.aac.audio.VadSegmenter
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.EncryptedFileStore
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.RecordingEntity
import com.jetzhu.aac.data.TranscriptSegmentEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File

/**
 * 转写调度器(Step 3.5)。
 *
 * 运行模型:
 * - 应用全生命周期 — [start] 一次,[stop] 收尾
 * - 订阅 `recordings WHERE transcribedAt IS NULL` 的 Flow,新切片入库自动触发
 * - 单进程串行(Whisper ctx 不能并发);多条 pending 按 startTime ASC 依次处理
 * - 失败的 recording id 内存里记一份 [failedIds],跳过(避免无限重试)
 *
 * 不上 WorkManager:玩具版,Application 死了转写也停 — 这是 jet 期望行为
 * (他打开 App = 同意继续转写;关 App = 停)。
 *
 * @param defaultLanguage 已废弃 — 改从 [ApiKeyStore.getTranscriptionLanguage] 每片读最新值。
 *                        保留参数兼容旧调用,实际不再用。
 */
class TranscriptionScheduler(
    private val appContext: Context,
    private val scope: CoroutineScope,
    private val defaultLanguage: String = "zh",
    /** 自动转写的切片时长上限。默认 5 分钟 — 历史 15 分钟切片留着手动 trigger */
    private val maxAutoDurationMs: Long = 5 * 60 * 1000L,
) {

    private val store = EncryptedFileStore(appContext)
    private val db = AacDatabase.get(appContext)
    private val recordingDao = db.recordingDao()
    private val transcriptDao = db.transcriptDao()

    private var provider: SttProvider? = null
    private var providerModelKey: String? = null  // 当前 provider 对应的 SttModel.key,settings 切换时触发重建
    private val providerMutex = Mutex()
    /** Hallucination 过滤器 — 全 Scheduler 共享一个,跨 recording 跨 batch 滚动去重 */
    private val hallucinationFilter = HallucinationFilter()

    /** 失败过的 recording id(内存记忆) */
    private val failedIds = mutableSetOf<String>()
    /** 已处理(避免同一 emit 内的 list 被重复处理) */
    private val processedIds = mutableSetOf<String>()

    private var job: Job? = null

    fun start() {
        if (job?.isActive == true) {
            Logger.w(TAG, "已在运行")
            return
        }
        job = scope.launch {
            Logger.i(TAG, "TranscriptionScheduler 启动")
            recordingDao.observePending(maxAutoDurationMs).collect { pending ->
                val toRun = pending.filter {
                    it.id !in failedIds && it.id !in processedIds
                }
                if (toRun.isEmpty()) return@collect
                Logger.i(TAG, "新一批 pending: ${toRun.size} 条")
                for (rec in toRun) {
                    val ok = runSafely(rec)
                    if (ok) processedIds.add(rec.id) else failedIds.add(rec.id)
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
        scope.launch {
            providerMutex.withLock {
                provider?.release()
                provider = null
            }
        }
    }

    private suspend fun ensureProvider(): SttProvider? = providerMutex.withLock {
        val desired = ApiKeyStore.getPrimarySttModel(appContext)
        // Settings 改了 → release 旧,装新
        if (provider != null && providerModelKey != desired.key) {
            Logger.i(TAG, "主 STT 模型切换 $providerModelKey → ${desired.key},重建 provider")
            provider?.release()
            provider = null
            providerModelKey = null
        }
        provider?.let { return@withLock it }
        val p: SttProvider = when (desired) {
            ApiKeyStore.SttModel.WHISPER_BASE_Q5 -> {
                val modelFile = ModelManager.ensureModel(appContext)
                WhisperCppProvider(modelFile.absolutePath)
            }
            ApiKeyStore.SttModel.QWEN_06B_Q8 -> {
                val modelFile = ModelManager.findLargeModel(appContext, desired.modelFileName)
                if (modelFile == null) {
                    Logger.e(
                        TAG,
                        "Qwen 模型未就位 — 请 adb push 到 " +
                            "${appContext.getExternalFilesDir("models")?.absolutePath}/${desired.modelFileName}"
                    )
                    return@withLock null
                }
                QwenAsrProvider(modelFile.absolutePath)
            }
            ApiKeyStore.SttModel.GOOGLE_ONDEVICE -> GoogleOnDeviceProvider(appContext)
            ApiKeyStore.SttModel.SHERPA_ZH_EN -> {
                val dir = File(appContext.getExternalFilesDir("models"), desired.modelFileName)
                if (!dir.isDirectory) {
                    Logger.e(TAG, "sherpa 模型目录未就位 — 请 adb push 到 ${dir.absolutePath}/")
                    return@withLock null
                }
                SherpaOnnxProvider(dir.absolutePath)
            }
        }
        when (val r = p.initialize()) {
            is AacResult.Success -> {
                provider = p
                providerModelKey = desired.key
                Logger.i(TAG, "Provider 就绪: ${p.name}")
                p
            }
            is AacResult.Failure -> {
                Logger.e(TAG, "${desired.label} 初始化失败: ${r.error.message}")
                null
            }
        }
    }

    private suspend fun runSafely(rec: RecordingEntity): Boolean {
        return try {
            transcribeOne(rec)
        } catch (e: Throwable) {
            Logger.e(TAG, "处理 ${rec.id} 异常,跳过", e)
            false
        }
    }

    private suspend fun transcribeOne(rec: RecordingEntity): Boolean {
        Logger.i(TAG, "处理 Recording: ${rec.id} (${rec.durationMs}ms)")
        // ML 推理线程必须 pin 到大核(X1/A76),否则 Tensor G1 上调到 A55 RTF 慢 8x
        android.os.Process.setThreadPriority(
            android.os.Process.THREAD_PRIORITY_URGENT_AUDIO
        )

        // 1. 解密到临时明文 .opus
        val tmpOgg = File(appContext.cacheDir, "scheduler_${rec.id}.opus")
        tmpOgg.delete()
        val plainStream = when (val r = store.openInputStream(rec.filePath)) {
            is AacResult.Success -> r.value
            is AacResult.Failure -> {
                Logger.e(TAG, "${rec.id} 解密失败: ${r.error.message}")
                return false
            }
        }
        plainStream.use { input ->
            tmpOgg.outputStream().use { input.copyTo(it) }
        }

        try {
            // 2. Opus → PCM 16kHz
            val pcm = when (val r = OpusDecoder.decode(tmpOgg)) {
                is AacResult.Success -> r.value
                is AacResult.Failure -> {
                    Logger.e(TAG, "${rec.id} Opus 解码失败: ${r.error.message}")
                    return false
                }
            }

            // 3. 模型确保就绪
            val p = ensureProvider() ?: return false

            // 4. VAD 切句 + Batcher 累积 → 多 batch 串行 transcribe
            // 每片开头读最新 VAD 灵敏度
            val vadSilenceMs = ApiKeyStore.getVadSilenceMs(appContext)
            val segmenter = VadSegmenter(silenceDurationMs = vadSilenceMs)
            val batcher = SegmentBatcher()
            val allEntities = mutableListOf<TranscriptSegmentEntity>()
            try {
                // 整段一次喂进 segmenter(它内部按 480 sample 帧切)
                val speechSegs = segmenter.feed(pcm) + listOfNotNull(segmenter.flush())
                Logger.i(TAG, "${rec.id} VAD 切出 ${speechSegs.size} 段语音")
                if (speechSegs.isEmpty()) {
                    // 整片 silence 或无语音,跳过转写但 mark 已处理
                    Logger.i(TAG, "${rec.id} 全段 silence,跳过 transcribe")
                    recordingDao.markTranscribed(rec.id, System.currentTimeMillis())
                    return true
                }

                // 累积 batch
                val batches = mutableListOf<com.jetzhu.aac.audio.SegmentBatch>()
                for (seg in speechSegs) {
                    batcher.addAndMaybeEmit(seg)?.let { batches.add(it) }
                }
                batcher.flush()?.let { batches.add(it) }

                // 语言路由统一交给 LanguageRouter:英文主语言 + 非英文标记给 Qwen。
                val langConfig = ApiKeyStore.getTranscriptionLanguage(appContext)
                val router = LanguageRouter(
                    primaryLang = ApiKeyStore.getPrimaryLanguage(appContext), // 默认 en
                )

                for ((batchIdx, batch) in batches.withIndex()) {
                    // 第一层防 hallucination:batch 纯语音 RMS 太低(背景噪声)直接跳,
                    // 不浪费 STT CPU,也避免它在 silence 上编内容。
                    val batchRmsGate = batchSpeechRms(batch)
                    if (batchRmsGate < HallucinationFilter.AUDIO_RMS_GATE) {
                        Logger.i(
                            TAG,
                            "${rec.id} batch[$batchIdx] RMS=${"%.4f".format(batchRmsGate)} < gate ${HallucinationFilter.AUDIO_RMS_GATE} → 跳过 transcribe(防 silence hallucination)"
                        )
                        continue
                    }
                    val subs = router.transcribeBatch(p, batch, langConfig, "${rec.id} batch[$batchIdx]")
                        ?: return false
                    appendSubs(allEntities, rec.id, batch, subs)
                }
            } finally {
                segmenter.close()
            }

            // 5. 入库 + 标记
            if (allEntities.isNotEmpty()) {
                transcriptDao.insertAll(allEntities)
                // 调试:把转写文本拼起来 log,方便诊断 detect 是否对应实际内容
                val preview = allEntities.joinToString(" / ") { it.text }.take(200)
                Logger.i(TAG, "${rec.id} 文本预览(${allEntities.size}段): $preview")
            }
            recordingDao.markTranscribed(rec.id, System.currentTimeMillis())
            return true
        } finally {
            tmpOgg.delete()
        }
    }

    private fun appendSubs(
        out: MutableList<TranscriptSegmentEntity>,
        recordingId: String,
        batch: com.jetzhu.aac.audio.SegmentBatch,
        subs: List<com.jetzhu.aac.stt.SttSegment>,
    ) {
        val batchRms = batchSpeechRms(batch)
        var dropped = 0
        for (sub in subs) {
            // 非英文占位 marker:不过 hallucination filter(text 本来就空),
            // 存空 text + needsQwen=true + 探到的语言,等 Qwen 离线原生转。
            if (sub.needsReprocess) {
                out.add(
                    TranscriptSegmentEntity(
                        recordingId = recordingId,
                        text = "",
                        startMs = batch.startMs + sub.startMs,
                        endMs = batch.startMs + sub.endMs,
                        confidence = 0f,
                        language = sub.language,
                        audioRms = batchRms,
                        needsQwen = true,
                    )
                )
                continue
            }
            val trimmed = sub.text.trim()
            if (!hallucinationFilter.accept(trimmed)) {
                dropped++
                continue
            }
            val hanRatio = LangText.chineseCharRatio(trimmed)
            val resolvedLang = if (hanRatio >= LangText.HAN_RATIO_PRIMARY_KEEP) "zh" else "en"
            out.add(
                TranscriptSegmentEntity(
                    recordingId = recordingId,
                    text = trimmed,
                    startMs = batch.startMs + sub.startMs,
                    endMs = batch.startMs + sub.endMs,
                    confidence = sub.confidence,
                    language = resolvedLang,
                    speakerId = sub.speakerId,
                    audioRms = batchRms,
                )
            )
        }
        if (dropped > 0) {
            Logger.i(TAG, "$recordingId hallucination 过滤 $dropped/${subs.size} 段 (batch ${batch.startMs}-${batch.endMs}ms)")
        }
    }

    /** 算 batch.speechSegs 拼成的纯语音 PCM 的 RMS。 */
    private fun batchSpeechRms(batch: com.jetzhu.aac.audio.SegmentBatch): Float {
        var sumSq = 0.0
        var n = 0
        for (seg in batch.speechSegs) {
            for (v in seg.pcm) {
                sumSq += v * v
                n++
            }
        }
        return if (n > 0) kotlin.math.sqrt(sumSq / n).toFloat() else 0f
    }

    companion object {
        private const val TAG = "TranscriptionScheduler"
    }
}
