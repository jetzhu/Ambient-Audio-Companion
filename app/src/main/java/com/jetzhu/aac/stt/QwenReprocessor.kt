package com.jetzhu.aac.stt

import android.content.Context
import com.jetzhu.aac.audio.OpusDecoder
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.EncryptedFileStore
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.TranscriptSegmentEntity
import com.jetzhu.aac.query.ApiKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 离线 Qwen 重转 pipeline(Task #56)。
 *
 * 设计:Whisper 已经把所有录音转过一遍出文了,但 base-q5_1 错字率 ~30%。
 * Qwen3-ASR-0.6B 质量碾压但 RTF 长会议 1.55 跟不上录音(thermal)。
 * 折中:Whisper 主(实时),Qwen 在设备空闲 + 充电时静默重转,UI 标 ✨ 已升级。
 *
 * 调用流程:
 * 1. [runOnce] 从 `transcript_segments WHERE qwenText IS NULL` 取待重转段,
 *    按文本长度倒序(信息量优先)
 * 2. 对每段 → 找父录音 → 解密 → 解码 → 切到段时间窗(前后加 500ms buffer)→ Qwen transcribe
 * 3. 把 Qwen 输出写回 `qwenText` + `qwenAt`
 *
 * 中断:调用方 cancel 协程,本类 mutex 持有时段处理完后退出。
 *
 * @param maxSegments 单次跑最多处理多少段(防 thermal,默认 20 段 = ~5 分钟 Qwen 工作时间)
 */
class QwenReprocessor(
    private val appContext: Context,
    private val maxSegments: Int = 20,
) {
    private val mutex = Mutex()
    private val db = AacDatabase.get(appContext)
    private val store = EncryptedFileStore(appContext)

    suspend fun runOnce(): RunResult = mutex.withLock {
        withContext(Dispatchers.IO) {
            // ML 工作线程 pin 大核,见 [[whisper-thread-pin]]
            android.os.Process.setThreadPriority(
                android.os.Process.THREAD_PRIORITY_URGENT_AUDIO
            )

            val modelFile = ModelManager.findLargeModel(
                appContext, ApiKeyStore.SttModel.QWEN_06B_Q8.modelFileName
            ) ?: return@withContext RunResult.NoModel

            val pending = db.transcriptDao().listPendingQwenReprocess(limit = maxSegments)
            if (pending.isEmpty()) {
                Logger.i(TAG, "无待重转段")
                return@withContext RunResult.Done(0)
            }
            Logger.i(TAG, "找到 ${pending.size} 段待 Qwen 重转(本轮上限 $maxSegments)")

            val provider = QwenAsrProvider(modelFile.absolutePath, nThreads = 2)
            when (val r = provider.initialize()) {
                is AacResult.Failure -> {
                    Logger.e(TAG, "Qwen 初始化失败: ${r.error.message}")
                    return@withContext RunResult.InitFailed
                }
                is AacResult.Success -> {}
            }

            var processed = 0
            try {
                // 同 recording 的段成组,避免重复 解密+解码
                val byRecording = pending.groupBy { it.recordingId }
                for ((recId, segs) in byRecording) {
                    val rec = db.recordingDao().getById(recId) ?: continue
                    val tmpOgg = File(appContext.cacheDir, "reprocess_$recId.opus").also { it.delete() }
                    val plain = when (val r = store.openInputStream(rec.filePath)) {
                        is AacResult.Success -> r.value
                        is AacResult.Failure -> {
                            Logger.e(TAG, "$recId 解密失败: ${r.error.message}")
                            continue
                        }
                    }
                    plain.use { input -> tmpOgg.outputStream().use { input.copyTo(it) } }
                    val pcm = when (val r = OpusDecoder.decode(tmpOgg)) {
                        is AacResult.Success -> r.value
                        is AacResult.Failure -> {
                            Logger.e(TAG, "$recId 解码失败: ${r.error.message}")
                            tmpOgg.delete()
                            continue
                        }
                    }
                    tmpOgg.delete()
                    val sr = 16_000
                    for (seg in segs) {
                        if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                            Logger.i(TAG, "协程被取消,本轮处理 $processed 段后退出")
                            return@withContext RunResult.Cancelled(processed)
                        }
                        // 段时间窗前后加 500ms buffer(防 Whisper 切句误差),从父录音 PCM 截
                        val bufMs = 500
                        val i0 = ((seg.startMs - bufMs).coerceAtLeast(0L) * sr / 1000).toInt()
                        val i1 = ((seg.endMs + bufMs) * sr / 1000).toInt().coerceAtMost(pcm.size)
                        if (i1 - i0 < sr / 2) {  // < 500ms 太短跳过
                            Logger.w(TAG, "段 ${seg.id} 切片过短 ${i1 - i0} samples,跳过")
                            continue
                        }
                        val slice = pcm.copyOfRange(i0, i1)
                        when (val r = provider.transcribePcm(slice, "auto")) {
                            is AacResult.Success -> {
                                val text = r.value.joinToString(" ") { it.text.trim() }
                                if (text.isNotBlank()) {
                                    db.transcriptDao().updateQwenText(
                                        seg.id, text, System.currentTimeMillis()
                                    )
                                    processed++
                                    Logger.i(
                                        TAG,
                                        "✨ 段 ${seg.id} 重转完成: " +
                                            "[Whisper] ${seg.text.take(60)} | " +
                                            "[Qwen] ${text.take(60)}"
                                    )
                                } else {
                                    Logger.w(TAG, "段 ${seg.id} Qwen 输出空,跳过写回")
                                }
                            }
                            is AacResult.Failure -> {
                                Logger.e(TAG, "段 ${seg.id} Qwen 转写失败: ${r.error.message}")
                            }
                        }
                    }
                }
            } finally {
                provider.release()
            }
            Logger.i(TAG, "本轮重转完成,处理 $processed 段")
            return@withContext RunResult.Done(processed)
        }
    }

    sealed class RunResult {
        object NoModel : RunResult()
        object InitFailed : RunResult()
        data class Done(val processed: Int) : RunResult()
        data class Cancelled(val processed: Int) : RunResult()
    }

    companion object {
        private const val TAG = "QwenReprocessor"
    }
}
