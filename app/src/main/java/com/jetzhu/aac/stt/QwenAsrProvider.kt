package com.jetzhu.aac.stt

import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Qwen3-ASR 端侧实现(qwen3-asr.cpp + GGUF Q8_0)。
 *
 * 与 [WhisperCppProvider] 共享 [SttProvider] 接口,可在 TranscriptionScheduler
 * 里按设置动态切换。Pixel 6a 实测 RTF 1.05,质量比 Whisper base-q5_1 显著高
 * (中文 WER ~30% → ~0%,丢段问题消除,中英 code-switch 完美)。
 *
 * @param modelPath GGUF 模型绝对路径,例如:
 *   /data/data/com.jetzhu.aac.debug/files/models/qwen3-asr-0.6b-q8_0.gguf
 * @param nThreads 推理线程数。Tensor G1 异构核推荐 2(大核 pin)。
 * @param maxTokens 0 = 默认 1024;长(>60s)混杂音频可调到 1500-2000 防截断。
 */
class QwenAsrProvider(
    private val modelPath: String,
    private val nThreads: Int = 2,
    private val maxTokens: Int = 1024,
) : SttProvider {

    override val name: String = "qwen3-asr-0.6b"
    override val isOffline: Boolean = true
    override val supportedLanguages: List<String> = listOf(
        "auto", "zh", "en", "yue", "ja", "ko", "de", "fr", "es",
        "it", "pt", "ru", "ar", "hi", "th", "vi", "id", "ms",
    )

    private var ctxPtr: Long = 0L
    private val mutex = Mutex()

    override suspend fun initialize(): AacResult<Unit> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (ctxPtr != 0L) return@withLock AacResult.Success(Unit)
            if (!File(modelPath).exists()) {
                return@withLock AacResult.Failure(
                    AacError.SttError("Qwen 模型文件不存在: $modelPath")
                )
            }
            try {
                val ptr = NativeQwen.nativeInitContext(modelPath)
                if (ptr == 0L) {
                    AacResult.Failure(AacError.SttError("Qwen 模型加载失败: $modelPath"))
                } else {
                    ctxPtr = ptr
                    Logger.i(TAG, "Qwen 初始化完成: $modelPath")
                    AacResult.Success(Unit)
                }
            } catch (e: Throwable) {
                Logger.e(TAG, "nativeInitContext 异常", e)
                AacResult.Failure(AacError.SttError("Qwen 初始化异常: ${e.message}", e))
            }
        }
    }

    /**
     * 接受 16kHz mono float32 PCM,返回单段输出(Qwen 不按句子分段,整段一条 SttSegment)。
     */
    override suspend fun transcribePcm(
        samples: FloatArray,
        languageHint: String,
    ): AacResult<List<SttSegment>> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (ctxPtr == 0L) {
                return@withLock AacResult.Failure(AacError.SttError("Qwen 未初始化"))
            }
            try {
                val t0 = System.currentTimeMillis()
                val segs = NativeQwen.nativeTranscribe(
                    ctxPtr, samples, languageHint, nThreads, maxTokens
                )
                val elapsedMs = System.currentTimeMillis() - t0
                if (segs == null) {
                    AacResult.Failure(AacError.SttError("Qwen 转写返回 null"))
                } else {
                    val audioMs = samples.size * 1000L / SAMPLE_RATE
                    val rtf = if (audioMs > 0) elapsedMs.toFloat() / audioMs else -1f
                    Logger.i(
                        TAG,
                        "转写完成: 音频 ${audioMs}ms, 推理 ${elapsedMs}ms, " +
                            "${segs.size} 段, RTF=${"%.2f".format(rtf)}"
                    )
                    AacResult.Success(segs.toList())
                }
            } catch (e: Throwable) {
                Logger.e(TAG, "转写异常", e)
                AacResult.Failure(AacError.SttError("转写异常: ${e.message}", e))
            }
        }
    }

    override suspend fun transcribeFile(
        audioFile: File,
        languageHint: String,
    ): AacResult<List<SttSegment>> {
        return AacResult.Failure(
            AacError.SttError("QwenAsrProvider 不实现 transcribeFile — 用 transcribePcm 直接传 PCM")
        )
    }

    override fun transcribeStream(
        audioStream: Flow<ByteArray>,
        languageHint: String,
    ): Flow<SttSegment> = flow {
        throw UnsupportedOperationException("QwenAsrProvider 不支持流式(v0.1)")
    }

    override suspend fun release() {
        mutex.withLock {
            if (ctxPtr != 0L) {
                NativeQwen.nativeFreeContext(ctxPtr)
                ctxPtr = 0L
                Logger.i(TAG, "Qwen 资源已释放")
            }
        }
    }

    companion object {
        private const val TAG = "QwenAsrProvider"
        private const val SAMPLE_RATE = 16_000
    }
}
