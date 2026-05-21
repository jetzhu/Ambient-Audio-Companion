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

                // 语言判定策略:
                // - explicit zh/en:所有 batch 共用,跳过 detect
                // - AUTO:每 batch 独立 detect,4 分支决策(见 resolveBatchLang)
                val langConfig = ApiKeyStore.getTranscriptionLanguage(appContext)
                val isAuto = langConfig == ApiKeyStore.TranscriptionLanguage.AUTO

                val primaryLang = ApiKeyStore.getPrimaryLanguage(appContext)   // 默认 zh
                val secondaryLang = ApiKeyStore.getSecondaryLanguage(appContext) // 默认 en
                val low = ApiKeyStore.getDetectLowThreshold(appContext)
                val high = ApiKeyStore.getDetectHighThreshold(appContext)

                for ((batchIdx, batch) in batches.withIndex()) {
                    // 第一层防 hallucination:batch 纯语音 RMS 太低(背景噪声)直接跳,
                    // 不浪费 Whisper CPU,也避免它在 silence 上编内容。
                    val batchRmsGate = batchSpeechRms(batch)
                    if (batchRmsGate < HallucinationFilter.AUDIO_RMS_GATE) {
                        Logger.i(
                            TAG,
                            "${rec.id} batch[$batchIdx] RMS=${"%.4f".format(batchRmsGate)} < gate ${HallucinationFilter.AUDIO_RMS_GATE} → 跳过 transcribe(防 silence hallucination)"
                        )
                        continue
                    }
                    if (!isAuto) {
                        // explicit:直接转
                        val explicit = langConfig.whisperHint ?: primaryLang
                        val subs = transcribeOrFail(p, batch, explicit, "${rec.id} batch[$batchIdx]")
                            ?: return false
                        appendSubs(allEntities, rec.id, batch, subs)
                        continue
                    }

                    // Qwen 自带 detect → AUTO 直接传 "auto",跳过 4 分支
                    if (p !is WhisperCppProvider) {
                        val subs = transcribeOrFail(p, batch, "auto", "${rec.id} batch[$batchIdx] (Qwen auto)")
                            ?: return false
                        appendSubs(allEntities, rec.id, batch, subs)
                        continue
                    }

                    // Whisper AUTO:batch 内纯语音 concat,最多 20s,跑 detectLanguage
                    val batchSample = concatSpeechOnly(batch.speechSegs, maxSeconds = 20)
                    val det = if (batchSample.size >= 16_000) p.detectLanguage(batchSample) else null

                    // 4 分支决策
                    val decision: BatchLangDecision = when {
                        det == null -> BatchLangDecision.Single(primaryLang, "detect 失败 → primary")
                        det.first == primaryLang -> BatchLangDecision.Single(
                            primaryLang,
                            "detect=$primaryLang prob=${"%.2f".format(det.second)} → primary"
                        )
                        det.first == secondaryLang && det.second > high -> BatchLangDecision.Single(
                            secondaryLang,
                            "detect=$secondaryLang prob=${"%.2f".format(det.second)} > $high → secondary"
                        )
                        det.first == secondaryLang && det.second > low -> BatchLangDecision.Double(
                            "detect=$secondaryLang prob=${"%.2f".format(det.second)} ∈ ($low,$high] → 双跑"
                        )
                        det.first == secondaryLang -> BatchLangDecision.Single(
                            primaryLang,
                            "detect=$secondaryLang prob=${"%.2f".format(det.second)} ≤ $low → primary"
                        )
                        // 其他小语种(nn/cy/de 误检)
                        else -> BatchLangDecision.Single(
                            primaryLang,
                            "detect=${det.first} 非主辅 → primary"
                        )
                    }
                    Logger.i(TAG, "${rec.id} batch[$batchIdx] ${decision.reason}")

                    val subs: List<com.jetzhu.aac.stt.SttSegment> = when (decision) {
                        is BatchLangDecision.Single -> {
                            transcribeOrFail(p, batch, decision.lang, "${rec.id} batch[$batchIdx]")
                                ?: return false
                        }
                        is BatchLangDecision.Double -> {
                            val primaryRes = transcribeOrFail(p, batch, primaryLang, "${rec.id} batch[$batchIdx] primary")
                                ?: return false
                            val secondaryRes = transcribeOrFail(p, batch, secondaryLang, "${rec.id} batch[$batchIdx] secondary")
                                ?: return false
                            val primaryText = primaryRes.joinToString(" ") { it.text }
                            val secondaryText = secondaryRes.joinToString(" ") { it.text }
                            val primaryRatio = chineseCharRatio(primaryText)
                            val secondaryRatio = chineseCharRatio(secondaryText)
                            // 决策规则:
                            // - primary 输出有 ≥5% 汉字 → 选 primary(中文段或中英混合段,zh prior 把 zh 内容
                            //   解码出来,英文嵌入 token 也保留)
                            // - 否则 → 选 secondary(纯英文段,primary 输出 ~0 汉字,这时应该让
                            //   secondary 的英文 prior 输出)
                            // 不再用 primary >= secondary 简单比较,避免 0 >= 0 时错误偏向 primary。
                            val choosePrimary = primaryRatio >= HAN_RATIO_PRIMARY_KEEP
                            Logger.i(
                                TAG,
                                "${rec.id} batch[$batchIdx] 双跑 hanRatio: $primaryLang=${"%.2f".format(primaryRatio)} " +
                                    "$secondaryLang=${"%.2f".format(secondaryRatio)} → ${if (choosePrimary) primaryLang else secondaryLang}"
                            )
                            if (choosePrimary) primaryRes else secondaryRes
                        }
                    }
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

    private sealed class BatchLangDecision(val reason: String) {
        class Single(val lang: String, reason: String) : BatchLangDecision(reason)
        class Double(reason: String) : BatchLangDecision(reason)
    }

    private suspend fun transcribeOrFail(
        provider: SttProvider,
        batch: com.jetzhu.aac.audio.SegmentBatch,
        lang: String,
        tag: String,
    ): List<com.jetzhu.aac.stt.SttSegment>? =
        when (val r = provider.transcribePcm(batch.pcm, lang)) {
            is AacResult.Success -> r.value
            is AacResult.Failure -> {
                Logger.e(TAG, "$tag transcribe 失败: ${r.error.message}")
                null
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
            val trimmed = sub.text.trim()
            if (!hallucinationFilter.accept(trimmed)) {
                dropped++
                continue
            }
            val hanRatio = chineseCharRatio(trimmed)
            val resolvedLang = if (hanRatio >= HAN_RATIO_PRIMARY_KEEP) "zh" else "en"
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

    /**
     * 文本中"汉字字符占比",用于双跑结果比较。
     * 排除空白、标点、数字、拉丁字母。
     */
    private fun chineseCharRatio(text: String): Float {
        if (text.isEmpty()) return 0f
        var hanCount = 0
        var latinCount = 0
        for (c in text) {
            when {
                c in '一'..'鿿' || c in '㐀'..'䶿' -> hanCount++
                c in 'a'..'z' || c in 'A'..'Z' -> latinCount++
            }
        }
        val total = hanCount + latinCount
        return if (total > 0) hanCount.toFloat() / total else 0f
    }

    /**
     * 把 VAD 段紧挨着拼起来(无 silence padding),给 detect_language 当输入。
     * 取前 [maxSeconds] 秒纯语音,Whisper context window 上限 30s。
     */
    private fun concatSpeechOnly(
        segs: List<com.jetzhu.aac.audio.SpeechSegment>,
        maxSeconds: Int,
    ): FloatArray {
        val target = 16_000 * maxSeconds
        val out = FloatArray(target)
        var off = 0
        for (seg in segs) {
            val n = minOf(seg.pcm.size, target - off)
            if (n <= 0) break
            System.arraycopy(seg.pcm, 0, out, off, n)
            off += n
            if (off >= target) break
        }
        return if (off < target) out.copyOf(off) else out
    }

    companion object {
        private const val TAG = "TranscriptionScheduler"
        /** detect_language 置信度阈值,低于则 fallback zh(用于 recording-level detect) */
        private const val MIN_DETECT_PROB = 0.5f

        /** 双跑后判定阈值:primary 输出汉字占比 ≥ 此值 → 选 primary;否则选 secondary */
        private const val HAN_RATIO_PRIMARY_KEEP = 0.05f
    }
}
