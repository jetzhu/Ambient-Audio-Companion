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
 * Whisper.cpp 端侧实现。
 *
 * 一个 Provider 实例对应一个加载好的模型,生命周期由调用方管理:
 *   provider.initialize() → 多次 transcribePcm() → provider.release()
 *
 * 线程模型:[NativeWhisper.nativeTranscribe] 同一 ctx 不能并发,
 * 内部用 Mutex 串行化所有 native 调用。
 *
 * @param modelPath 模型文件绝对路径(已从 assets 复制到 filesDir)
 * @param nThreads 推理线程数。Pixel 6a Tensor G1 物理大核 4(2×X1 + 2×A76),推荐 4。
 */
class WhisperCppProvider(
    private val modelPath: String,
    /**
     * Whisper 推理线程数。**Pixel 6a Tensor G1 等异构 SoC 上 2 比 4 快 11 倍**
     * (实测 RTF 0.24 vs 2.76,因为 worker 之间同步等待被 A76/A55 拖累)。
     * 详见 SttTester.runModelBenchmark 的 logcat。
     */
    private val nThreads: Int = 2,
    /** 0 = 用模型最大(1500 frames / 30s)。短句可降到 750/500 加速。 */
    private val audioCtxTokens: Int = 0,
) : SttProvider {

    override val name: String = "whisper.cpp"
    override val isOffline: Boolean = true
    override val supportedLanguages: List<String> = listOf(
        "auto", "en", "zh", "ja", "es", "fr", "de", "ru", "ko"
    )

    private var ctxPtr: Long = 0L
    private val mutex = Mutex()

    override suspend fun initialize(): AacResult<Unit> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (ctxPtr != 0L) return@withLock AacResult.Success(Unit)
            try {
                val ptr = NativeWhisper.nativeInitContext(modelPath)
                if (ptr == 0L) {
                    AacResult.Failure(
                        AacError.SttError("Whisper 模型加载失败: $modelPath")
                    )
                } else {
                    ctxPtr = ptr
                    Logger.i(TAG, "Whisper 初始化完成: $modelPath")
                    AacResult.Success(Unit)
                }
            } catch (e: Throwable) {
                Logger.e(TAG, "nativeInitContext 异常", e)
                AacResult.Failure(AacError.SttError("Whisper 初始化异常: ${e.message}", e))
            }
        }
    }

    /**
     * 接受 16kHz mono float32 PCM,返回转写片段。
     * 是实际业务入口 — Opus 解码由调用方(Step 3.4 的 OpusDecoder)做。
     */
    suspend fun transcribePcm(
        samples: FloatArray,
        languageHint: String = "auto",
    ): AacResult<List<SttSegment>> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (ctxPtr == 0L) {
                return@withLock AacResult.Failure(AacError.SttError("Whisper 未初始化"))
            }
            try {
                val t0 = System.currentTimeMillis()
                val segs = NativeWhisper.nativeTranscribe(
                    ctxPtr, samples, languageHint, nThreads, audioCtxTokens
                )
                val elapsedMs = System.currentTimeMillis() - t0
                if (segs == null) {
                    AacResult.Failure(AacError.SttError("whisper_full 返回 null"))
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
            AacError.SttError(
                "WhisperCppProvider 不实现 transcribeFile — 用 transcribePcm 直接传 PCM"
            )
        )
    }

    override fun transcribeStream(
        audioStream: Flow<ByteArray>,
        languageHint: String,
    ): Flow<SttSegment> = flow {
        throw UnsupportedOperationException("WhisperCppProvider 不支持流式(v0.1)")
    }

    /**
     * 主导语言检测。返回 (lang_code, prob) 或 null(失败)。
     * 比转写便宜得多 — 只跑 encoder 一次。
     * 低 prob(<0.5)通常是 silence 主导音频,调用方应该 fallback。
     */
    suspend fun detectLanguage(samples: FloatArray): Pair<String, Float>? = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (ctxPtr == 0L) {
                Logger.w(TAG, "detectLanguage: Whisper 未初始化")
                return@withContext null
            }
            try {
                val raw = NativeWhisper.nativeDetectLanguage(ctxPtr, samples, nThreads)
                    ?: return@withContext null
                val parts = raw.split(":", limit = 2)
                val code = parts.getOrNull(0)?.takeIf { it.isNotBlank() } ?: return@withContext null
                val prob = parts.getOrNull(1)?.toFloatOrNull() ?: 0f
                code to prob
            } catch (e: Throwable) {
                Logger.e(TAG, "detectLanguage 异常", e)
                null
            }
        }
    }

    override suspend fun release() {
        mutex.withLock {
            if (ctxPtr != 0L) {
                NativeWhisper.nativeFreeContext(ctxPtr)
                ctxPtr = 0L
                Logger.i(TAG, "Whisper 资源已释放")
            }
        }
    }

    companion object {
        private const val TAG = "WhisperCppProvider"
        private const val SAMPLE_RATE = 16_000
    }
}
