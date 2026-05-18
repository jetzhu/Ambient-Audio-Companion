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

    private var provider: WhisperCppProvider? = null
    private val providerMutex = Mutex()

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

    private suspend fun ensureProvider(): WhisperCppProvider? = providerMutex.withLock {
        provider?.let { return@withLock it }
        val modelFile = ModelManager.ensureModel(appContext)
        // nThreads 默认 2(Provider 默认值);异构 SoC 上比 4 快 11x
        val p = WhisperCppProvider(modelFile.absolutePath)
        when (val r = p.initialize()) {
            is AacResult.Success -> {
                provider = p
                p
            }
            is AacResult.Failure -> {
                Logger.e(TAG, "Whisper 初始化失败: ${r.error.message}")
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
            val segmenter = VadSegmenter()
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
                // - AUTO:每 batch 独立 detect(语言切换跟随 batch 边界,减少跨语言丢失);
                //   prob < 0.5 时 fallback 到 recording-level dominant(再 fallback "zh")
                val langConfig = ApiKeyStore.getTranscriptionLanguage(appContext)
                val isAuto = langConfig == ApiKeyStore.TranscriptionLanguage.AUTO

                // recording-level dominant 作 batch 兜底
                val recordingDominantLang: String = if (isAuto) {
                    val detectSample = concatSpeechOnly(speechSegs, maxSeconds = 30)
                    val det = p.detectLanguage(detectSample)
                    when {
                        det == null -> "zh".also { Logger.w(TAG, "${rec.id} recording-detect 失败,fallback zh") }
                        det.second < MIN_DETECT_PROB -> "zh".also {
                            Logger.w(TAG, "${rec.id} recording-detect 低置信(${det.first} ${"%.2f".format(det.second)}),fallback zh")
                        }
                        else -> det.first.also {
                            Logger.i(TAG, "${rec.id} recording-dominant = ${det.first} (prob=${"%.2f".format(det.second)})")
                        }
                    }
                } else {
                    langConfig.whisperHint ?: "zh"
                }

                for ((batchIdx, batch) in batches.withIndex()) {
                    // 每 batch 决定 lang
                    val batchLang: String = if (!isAuto) {
                        recordingDominantLang
                    } else {
                        // batch 内 VAD 段拼起来(纯语音),最多 20s 喂 detect
                        val batchSample = concatSpeechOnly(batch.speechSegs, maxSeconds = 20)
                        if (batchSample.size < 16_000) {
                            // 太短(<1s),直接用 recording dominant
                            Logger.d(TAG, "${rec.id} batch[$batchIdx] detect 输入 ${batchSample.size / 16}ms 太短,用 dominant=$recordingDominantLang")
                            recordingDominantLang
                        } else {
                            val det = p.detectLanguage(batchSample)
                            when {
                                det == null -> {
                                    Logger.w(TAG, "${rec.id} batch[$batchIdx] detect 失败,用 dominant=$recordingDominantLang")
                                    recordingDominantLang
                                }
                                det.second < MIN_DETECT_PROB -> {
                                    Logger.d(TAG, "${rec.id} batch[$batchIdx] detect 低置信(${det.first} ${"%.2f".format(det.second)}),用 dominant=$recordingDominantLang")
                                    recordingDominantLang
                                }
                                else -> {
                                    Logger.i(TAG, "${rec.id} batch[$batchIdx] detect = ${det.first} (prob=${"%.2f".format(det.second)})")
                                    det.first
                                }
                            }
                        }
                    }

                    val subs = when (val r = p.transcribePcm(batch.pcm, batchLang)) {
                        is AacResult.Success -> r.value
                        is AacResult.Failure -> {
                            Logger.e(TAG, "${rec.id} batch[$batchIdx] transcribe 失败: ${r.error.message}")
                            return false
                        }
                    }
                    for (sub in subs) {
                        allEntities.add(
                            TranscriptSegmentEntity(
                                recordingId = rec.id,
                                text = sub.text.trim(),
                                startMs = batch.startMs + sub.startMs,
                                endMs = batch.startMs + sub.endMs,
                                confidence = sub.confidence,
                                language = sub.language,
                                speakerId = sub.speakerId,
                            )
                        )
                    }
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
        /** detect_language 置信度阈值,低于则 fallback zh */
        private const val MIN_DETECT_PROB = 0.5f
    }
}
