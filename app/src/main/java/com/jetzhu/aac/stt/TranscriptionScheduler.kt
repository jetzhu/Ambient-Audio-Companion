package com.jetzhu.aac.stt

import android.content.Context
import com.jetzhu.aac.audio.OpusDecoder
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
 * @param defaultLanguage jet 主要讲中文,默认 "zh"。"auto" 在大段 silence 上 detect_language 容易失败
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
            Logger.i(TAG, "TranscriptionScheduler 启动,默认 lang=$defaultLanguage")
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

            // 4. 转写
            val segs = when (val r = p.transcribePcm(pcm, defaultLanguage)) {
                is AacResult.Success -> r.value
                is AacResult.Failure -> {
                    Logger.e(TAG, "${rec.id} 转写失败: ${r.error.message}")
                    return false
                }
            }

            // 5. 入库 + 标记(transactional 语义靠 dao 顺序保证;两步之间崩溃会导致下次重处理产生重复)
            if (segs.isNotEmpty()) {
                val entities = segs.map {
                    TranscriptSegmentEntity(
                        recordingId = rec.id,
                        text = it.text.trim(),
                        startMs = it.startMs,
                        endMs = it.endMs,
                        confidence = it.confidence,
                        language = it.language,
                        speakerId = it.speakerId,
                    )
                }
                transcriptDao.insertAll(entities)
            }
            recordingDao.markTranscribed(rec.id, System.currentTimeMillis())
            Logger.i(TAG, "${rec.id} 完成: ${segs.size} 段写入")
            return true
        } finally {
            tmpOgg.delete()
        }
    }

    companion object {
        private const val TAG = "TranscriptionScheduler"
    }
}
