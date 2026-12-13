package com.jetzhu.aac.stt

import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflinePunctuation
import com.k2fsa.sherpa.onnx.OfflinePunctuationConfig
import com.k2fsa.sherpa.onnx.OfflinePunctuationModelConfig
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
    /** 可选:CT-Transformer 标点模型 model.onnx 路径。给了就按句子重断句(见 StreamSession)。 */
    private val punctModelPath: String? = null,
    /** 解码方式:默认 greedy_search;要用 [hotwordsFile] 得是 modified_beam_search */
    private val decodingMethod: String = "greedy_search",
    /** 热词文件(一行一个,写成模型的片段,如 "▁E A ▁VI S ION");空 = 不用 */
    private val hotwordsFile: String = "",
    private val hotwordsScore: Float = 1.5f,
    /** 热词写成普通文字时要:模型发布里的 bpe.vocab 路径(这个双语模型的 modelingUnit 是 cjkchar+bpe);空 = 热词得写成片段 */
    private val bpeVocab: String = "",
) : SttProvider {

    /** 模型架构 — 不同架构文件名 + modelConfig 不同。 */
    enum class Kind { ZIPFORMER_TRANSDUCER, PARAFORMER }

    override val name: String = "sherpa-${if (kind == Kind.PARAFORMER) "pf" else "zip"}-zh-en"
    override val isOffline: Boolean = true
    override val supportedLanguages: List<String> = listOf("auto", "zh", "en")
    /** 双语模型原生处理中英,languageHint 忽略。 */
    override val handlesAutoLanguage: Boolean = true

    private var recognizer: OnlineRecognizer? = null
    private var punctuation: OfflinePunctuation? = null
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
                        modelingUnit = if (bpeVocab.isNotEmpty()) "cjkchar+bpe" else "", bpeVocab = bpeVocab,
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
                    decodingMethod = decodingMethod,
                    hotwordsFile = hotwordsFile,
                    hotwordsScore = hotwordsScore,
                )
                recognizer = OnlineRecognizer(assetManager = null, config = config)
                Logger.i(TAG, "sherpa-onnx 初始化完成 ($kind): $modelDir")
                // 可选标点模型(best-effort:失败只是退回 endpoint 断句,不影响 ASR)
                if (punctModelPath != null && File(punctModelPath).exists()) {
                    try {
                        punctuation = OfflinePunctuation(
                            assetManager = null,
                            config = OfflinePunctuationConfig(
                                model = OfflinePunctuationModelConfig(
                                    ctTransformer = punctModelPath,
                                    numThreads = nThreads,
                                    provider = "cpu",
                                ),
                            ),
                        )
                        Logger.i(TAG, "标点模型已加载: $punctModelPath")
                    } catch (e: Throwable) {
                        Logger.e(TAG, "标点模型加载失败(退回 endpoint 断句)", e)
                        punctuation = null
                    }
                }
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
                // 和实时流一样先垫一小段静音,不然开头的话会丢(见 StreamSession.PRIME_MS)
                stream.acceptWaveform(FloatArray(SAMPLE_RATE * StreamSession.PRIME_MS / 1000), SAMPLE_RATE)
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
            try { punctuation?.release() } catch (_: Throwable) {}
            punctuation = null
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
        return StreamSession(rec, punctuation)
    }

    /**
     * 流式会话:feed 增量 PCM。
     * - 无标点模型([punct] = null):按 sherpa endpoint 切句(老行为,可能切在句中)。
     * - 有标点模型:**跨 endpoint 累积文本**,CT-Transformer 加标点后**只在句末标点处切**,
     *   彻底解决"按长度/停顿切在句子中间"(如 "the more | Context..." 被拆两段)。
     *
     * 非线程安全 — 由单个转写协程独占调用。
     */
    class StreamSession(
        private val rec: OnlineRecognizer,
        private val punct: OfflinePunctuation? = null,
    ) {
        private val stream = rec.createStream().also {
            // 新流先喂一小段静音再接真的声音:不垫的话,流一开头的话会整段丢掉(2026-12-12 在 Pixel 上量的:
            // 话从第 0 个样本开始时,头约 1.2 秒认不出来;垫 200 毫秒就全认出来了)。垫的不算进时间。
            it.acceptWaveform(FloatArray(SAMPLE_RATE * PRIME_MS / 1000), SAMPLE_RATE)
        }
        private var fedSamples = 0L
        private var segStartSamples = 0L
        /** 标点模式:跨 endpoint 累积的「当前未完句」原始文本。 */
        private val pending = StringBuilder()

        companion object {
            /** 新流开头垫的静音(毫秒) */
            const val PRIME_MS = 300
        }

        /** 一段完成的语音(时间相对会话开始,ms)。 */
        data class Seg(val text: String, val startMs: Long, val endMs: Long)

        /** 测试用:当前假设的模型片段(token),看识别器把一个词拆成什么 */
        fun debugTokens(): List<String> = rec.getResult(stream).tokens.toList()

        /** 当前在途假设文本(实时行);标点模式 = 已累积未完句 + 当前流假设。 */
        fun currentText(): String {
            val live = rec.getResult(stream).text.trim()
            if (punct == null) return live
            return listOf(pending.toString().trim(), live).filter { it.isNotEmpty() }.joinToString(" ")
        }

        /** 喂一块 PCM,返回这次 feed 完成的段(0 或多个)。 */
        fun feed(samples: FloatArray): List<Seg> {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            fedSamples += samples.size
            while (rec.isReady(stream)) rec.decode(stream)
            if (!rec.isEndpoint(stream)) return emptyList()

            val chunk = rec.getResult(stream).text.trim()
            rec.reset(stream)
            val chunkEnd = fedSamples
            if (chunk.isEmpty()) {
                if (pending.isEmpty()) segStartSamples = chunkEnd
                return emptyList()
            }

            // 无标点模型:endpoint 即一段
            if (punct == null) {
                val seg = Seg(chunk, segStartSamples * 1000L / SAMPLE_RATE, chunkEnd * 1000L / SAMPLE_RATE)
                segStartSamples = chunkEnd
                return listOf(seg)
            }

            // 标点模式:累积 → 加标点 → 切句。但**最后一句始终留在动态区**(灰色实时行),
            // 等下一句出现了才定稿 —— 标点模型能带后文上下文修正这句边界,
            // 减少"过早打句号 → 切在句中"(见用户反馈)。代价:末句晚一句定稿。
            if (pending.isNotEmpty()) pending.append(' ')
            pending.append(chunk)
            val punctuated = try { punct.addPunctuation(pending.toString()) } catch (_: Throwable) { pending.toString() }
            val parts = splitSentences(punctuated)
            if (parts.size <= 1) return emptyList()  // 不足两句:整段留动态区,等后文

            val emit = parts.dropLast(1)  // 除最后一句外定稿;最后一句留作动态(可被后文修正)
            val out = ArrayList<Seg>(emit.size)
            val t0 = segStartSamples
            val span = (chunkEnd - t0).coerceAtLeast(0L)
            val totalChars = parts.sumOf { it.length }.coerceAtLeast(1)
            var accChars = 0
            for (s in emit) {
                val segStart = t0 + span * accChars / totalChars
                accChars += s.length
                val segEnd = t0 + span * accChars / totalChars
                val txt = normalizePunct(s.trim())
                if (txt.isNotEmpty()) out.add(Seg(txt, segStart * 1000L / SAMPLE_RATE, segEnd * 1000L / SAMPLE_RATE))
            }
            pending.setLength(0)
            pending.append(stripPunct(parts.last()).trim())  // 末句去标点留作动态,续累积
            segStartSamples = t0 + span * accChars / totalChars
            return out
        }

        /**
         * 现在就定稿(CONV-8,对话判定"这一轮说完了"时):解码完喂进去的、连同攒着的未完句加标点作为一段吐出来,
         * 流不结束,接着用。末尾补 0.3 秒静音帮解码器吐出最后几个字(只喂给识别器,不算进时间)。
         */
        fun flush(): List<Seg> {
            stream.acceptWaveform(FloatArray(SAMPLE_RATE * 3 / 10), SAMPLE_RATE)
            while (rec.isReady(stream)) rec.decode(stream)
            val tail = rec.getResult(stream).text.trim()
            rec.reset(stream)
            if (tail.isNotEmpty()) { if (pending.isNotEmpty()) pending.append(' '); pending.append(tail) }
            val start = segStartSamples
            segStartSamples = fedSamples
            if (pending.isBlank()) { pending.setLength(0); return emptyList() }
            val text = if (punct == null) pending.toString().trim() else normalizePunct(
                (try { punct.addPunctuation(pending.toString()) } catch (_: Throwable) { pending.toString() }).trim()
            )
            pending.setLength(0)
            return if (text.isEmpty()) emptyList() else listOf(Seg(text, start * 1000L / SAMPLE_RATE, fedSamples * 1000L / SAMPLE_RATE))
        }

        /** 不要结果了:只释放流,不解码残留的音频,攒着的未完句也扔掉。和 [finish] 二选一。 */
        fun discard() {
            pending.setLength(0)
            stream.release()
        }

        /** 收尾:把残留累积文本(加标点)作为最后的段返回(0 或 1 个)。 */
        fun finish(): List<Seg> {
            stream.inputFinished()
            while (rec.isReady(stream)) rec.decode(stream)
            val tail = rec.getResult(stream).text.trim()
            stream.release()
            if (punct == null) {
                return if (tail.isEmpty()) emptyList()
                else listOf(Seg(tail, segStartSamples * 1000L / SAMPLE_RATE, fedSamples * 1000L / SAMPLE_RATE))
            }
            if (tail.isNotEmpty()) { if (pending.isNotEmpty()) pending.append(' '); pending.append(tail) }
            if (pending.isBlank()) return emptyList()
            val finalText = normalizePunct(
                (try { punct.addPunctuation(pending.toString()) } catch (_: Throwable) { pending.toString() }).trim()
            )
            pending.setLength(0)
            return if (finalText.isEmpty()) emptyList()
            else listOf(Seg(finalText, segStartSamples * 1000L / SAMPLE_RATE, fedSamples * 1000L / SAMPLE_RATE))
        }
    }

    companion object {
        private const val TAG = "SherpaOnnxProvider"
        private const val SAMPLE_RATE = 16_000
        /** 喂流分块大小(样本数)。0.2s @ 16k,够 endpoint 检测又不太碎。 */
        private const val CHUNK = 3200
    }
}

/** 句末标点(中英):句号/问号/叹号,中英文码点都含。不含逗号(句内)。 */
private const val TERMINALS = ".。!！?？"

/** 按句末标点切句,保留标点;末尾无标点的残句作为最后一个元素。(internal:调试动作 ui_feed 照录音的样子切句也用) */
internal fun splitSentences(s: String): List<String> {
    val res = ArrayList<String>()
    val sb = StringBuilder()
    for (c in s) {
        sb.append(c)
        if (c in TERMINALS) { res.add(sb.toString()); sb.setLength(0) }
    }
    if (sb.isNotBlank()) res.add(sb.toString())
    return res
}

/** 去掉标点,保留字母/数字/CJK/空格,供残句继续累积(下轮重新加标点)。 */
internal fun stripPunct(s: String): String =
    s.filter { it.isLetterOrDigit() || it.isWhitespace() }

/**
 * 标点归一化:CT-Transformer 对英文也输出全角标点(,。!?)。
 * CJK 占比低(英文句)→ 转半角 + 标点后补空格,更易读;中文/混中句保留全角。
 */
internal fun normalizePunct(s: String): String {
    val cjk = s.count { it.code in 0x4E00..0x9FFF }
    val letters = s.count { it.isLetter() }
    val isChinese = letters > 0 && cjk.toDouble() / letters >= 0.2
    if (isChinese) return s
    var t = s
        .replace('，', ',').replace('。', '.').replace('！', '!').replace('？', '?')
        .replace('、', ',').replace('；', ';').replace('：', ':')
        .replace('（', '(').replace('）', ')')
    // 标点后紧跟字母/数字 → 补空格(英文可读)
    t = Regex("([,.;:!?])(?=[A-Za-z0-9])").replace(t) { m -> m.groupValues[1] + " " }
    return t
}
