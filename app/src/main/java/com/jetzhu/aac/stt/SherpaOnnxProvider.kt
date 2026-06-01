package com.jetzhu.aac.stt

import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineParaformerModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * sherpa-onnx 端侧流式 ASR(Next-gen Kaldi,streaming zipformer transducer)。
 *
 * 默认主引擎候选(ADR-011):全平台离线、无 GMS 依赖(华为也能跑),RNN-T 流式架构
 * 不会在静音上产生幻觉 → 不需要 RMS gate。双语 zh-en 模型原生转中英,免去"非英文标记"绕道。
 *
 * 模型:sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20(int8 encoder/joiner)。
 * adb push 到 externalFilesDir/models/<dir>/。
 *
 * 本类目前按"切片批量"用:把整段 PCM 分块喂流,按 endpoint 切句,每句一个 [SttSegment]
 * (时间戳按样本位置近似)。后续 RecordingService 直连 live PCM 时复用同一 recognizer 即可真流式。
 *
 * @param modelDir 含 encoder/decoder/joiner/tokens 的目录绝对路径
 * @param nThreads 推理线程。Tensor G1 异构核推荐 2(大核 pin),见 [[whisper-thread-pin]]
 */
class SherpaOnnxProvider(
    private val modelDir: String,
    private val nThreads: Int = 2,
    private val kind: Kind = Kind.ZIPFORMER_TRANSDUCER,
) : SttProvider {

    /** 模型架构 — 不同架构文件名 + modelConfig 不同。 */
    enum class Kind { ZIPFORMER_TRANSDUCER, PARAFORMER }

    override val name: String = "sherpa-${if (kind == Kind.PARAFORMER) "pf" else "zip"}-zh-en"
    override val isOffline: Boolean = true
    override val supportedLanguages: List<String> = listOf("auto", "zh", "en")
    /** 双语模型原生处理中英,languageHint 忽略。 */
    override val handlesAutoLanguage: Boolean = true

    private var recognizer: OnlineRecognizer? = null
    private val mutex = Mutex()

    override suspend fun initialize(): AacResult<Unit> = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (recognizer != null) return@withLock AacResult.Success(Unit)
            val tokens = File(modelDir, "tokens.txt")
            val modelConfig = when (kind) {
                Kind.ZIPFORMER_TRANSDUCER -> {
                    val enc = File(modelDir, "encoder-epoch-99-avg-1.int8.onnx")
                    val dec = File(modelDir, "decoder-epoch-99-avg-1.onnx")
                    val joi = File(modelDir, "joiner-epoch-99-avg-1.int8.onnx")
                    for (f in listOf(enc, dec, joi, tokens)) if (!f.exists())
                        return@withLock AacResult.Failure(AacError.SttError("sherpa 模型缺文件: ${f.absolutePath}"))
                    OnlineModelConfig(
                        transducer = OnlineTransducerModelConfig(enc.absolutePath, dec.absolutePath, joi.absolutePath),
                        tokens = tokens.absolutePath, numThreads = nThreads, modelType = "zipformer", provider = "cpu",
                    )
                }
                Kind.PARAFORMER -> {
                    val enc = File(modelDir, "encoder.int8.onnx")
                    val dec = File(modelDir, "decoder.onnx")  // 该 release 无 int8 decoder
                    for (f in listOf(enc, dec, tokens)) if (!f.exists())
                        return@withLock AacResult.Failure(AacError.SttError("sherpa 模型缺文件: ${f.absolutePath}"))
                    OnlineModelConfig(
                        paraformer = OnlineParaformerModelConfig(enc.absolutePath, dec.absolutePath),
                        tokens = tokens.absolutePath, numThreads = nThreads, modelType = "paraformer", provider = "cpu",
                    )
                }
            }
            try {
                val config = OnlineRecognizerConfig(
                    featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
                    modelConfig = modelConfig,
                    endpointConfig = EndpointConfig(),
                    enableEndpoint = true,
                    decodingMethod = "greedy_search",
                )
                recognizer = OnlineRecognizer(assetManager = null, config = config)
                Logger.i(TAG, "sherpa-onnx 初始化完成 ($kind): $modelDir")
                AacResult.Success(Unit)
            } catch (e: Throwable) {
                Logger.e(TAG, "sherpa-onnx 初始化异常", e)
                AacResult.Failure(AacError.SttError("sherpa-onnx 初始化异常: ${e.message}", e))
            }
        }
    }

    override suspend fun transcribePcm(
        samples: FloatArray,
        languageHint: String,
    ): AacResult<List<SttSegment>> = withContext(Dispatchers.IO) {
        val rec = recognizer
            ?: return@withContext AacResult.Failure(AacError.SttError("sherpa-onnx 未初始化"))
        if (samples.isEmpty()) return@withContext AacResult.Success(emptyList())
        mutex.withLock {
            // ML 工作线程 pin 大核
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            val t0 = System.currentTimeMillis()
            val out = ArrayList<SttSegment>()
            try {
                val stream = rec.createStream()
                var off = 0
                var segStartMs = 0L
                fun curMs() = off.toLong() * 1000L / SAMPLE_RATE
                while (off < samples.size) {
                    val n = minOf(CHUNK, samples.size - off)
                    stream.acceptWaveform(samples.copyOfRange(off, off + n), SAMPLE_RATE)
                    off += n
                    while (rec.isReady(stream)) rec.decode(stream)
                    if (rec.isEndpoint(stream)) {
                        val text = rec.getResult(stream).text.trim()
                        if (text.isNotEmpty()) out.add(SttSegment(text, segStartMs, curMs()))
                        rec.reset(stream)
                        segStartMs = curMs()
                    }
                }
                stream.inputFinished()
                while (rec.isReady(stream)) rec.decode(stream)
                val finalText = rec.getResult(stream).text.trim()
                if (finalText.isNotEmpty()) out.add(SttSegment(finalText, segStartMs, curMs()))
                stream.release()

                val audioMs = samples.size * 1000L / SAMPLE_RATE
                val rtf = (System.currentTimeMillis() - t0).toFloat() / audioMs.coerceAtLeast(1)
                Logger.i(TAG, "转写完成: 音频 ${audioMs}ms, ${out.size} 段, RTF=${"%.2f".format(rtf)}")
                AacResult.Success(out)
            } catch (e: Throwable) {
                Logger.e(TAG, "sherpa-onnx 转写异常", e)
                AacResult.Failure(AacError.SttError("sherpa-onnx 转写异常: ${e.message}", e))
            }
        }
    }

    override suspend fun release() {
        mutex.withLock {
            recognizer?.release()
            recognizer = null
            Logger.i(TAG, "sherpa-onnx 资源已释放")
        }
    }

    /**
     * 开一个**实时流式会话**(给 RecordingService 直连 live PCM 用)。
     * 必须先 [initialize]。会话独占 recognizer(别和 [transcribePcm] 并用)。
     * 时间戳相对会话开始(第一次 feed 的样本位置)。
     */
    fun newStreamSession(): StreamSession? {
        val rec = recognizer ?: return null
        return StreamSession(rec)
    }

    /**
     * 流式会话:feed 增量 PCM,按 endpoint 切句即时返回完成段。
     * 非线程安全 — 由单个转写协程独占调用。
     */
    class StreamSession(private val rec: OnlineRecognizer) {
        private val stream = rec.createStream()
        private var fedSamples = 0L
        private var segStartSamples = 0L

        /** 一段完成的语音(时间相对会话开始,ms)。 */
        data class Seg(val text: String, val startMs: Long, val endMs: Long)

        /** 当前在途假设文本(endpoint 之前的滚动结果);供实时行显示。reset 后为空。 */
        fun currentText(): String = rec.getResult(stream).text.trim()

        /** 喂一块 PCM,返回这次 feed 触发 endpoint 完成的段(通常 0 或 1 个)。 */
        fun feed(samples: FloatArray): List<Seg> {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            fedSamples += samples.size
            while (rec.isReady(stream)) rec.decode(stream)
            if (rec.isEndpoint(stream)) {
                val text = rec.getResult(stream).text.trim()
                val seg = if (text.isNotEmpty())
                    Seg(text, segStartSamples * 1000L / SAMPLE_RATE, fedSamples * 1000L / SAMPLE_RATE)
                else null
                rec.reset(stream)
                segStartSamples = fedSamples
                return listOfNotNull(seg)
            }
            return emptyList()
        }

        /** 收尾,返回最后未 endpoint 的残段(若有)。 */
        fun finish(): Seg? {
            stream.inputFinished()
            while (rec.isReady(stream)) rec.decode(stream)
            val text = rec.getResult(stream).text.trim()
            val seg = if (text.isNotEmpty())
                Seg(text, segStartSamples * 1000L / SAMPLE_RATE, fedSamples * 1000L / SAMPLE_RATE)
            else null
            stream.release()
            return seg
        }
    }

    companion object {
        private const val TAG = "SherpaOnnxProvider"
        private const val SAMPLE_RATE = 16_000
        /** 喂流分块大小(样本数)。0.2s @ 16k,够 endpoint 检测又不太碎。 */
        private const val CHUNK = 3200
    }
}
