package com.jetzhu.aac.stt

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

/**
 * 多模型对比 benchmark(受控 TTS 测试集)。
 *
 * 用 on-device TTS 合成 en / zh 干净语音(ground truth = 输入文本),mixed = en+zh 拼接。
 * 跑 Whisper / Qwen / Google SODA / sherpa 四个模型,报 RTF + 字错率 CER(中文/混合)
 * 与词错率 WER(英文)。同一份音频喂所有模型,相对可比。
 *
 * ⚠️ TTS 音频比真实语音干净,错率偏乐观;用于**模型间相对比较**,非绝对 WER。
 *
 * 触发:adb ... --es aac_action benchmark_compare --activity-single-top
 */
object SttBenchmark {
    private const val TAG = "SttBenchmark"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private const val SR = 16_000

    // ~1 分钟/段(英文 ~150 词、中文 ~250 字、混合 ~1 分钟)。长段让 RTF 不被固定开销虚高。
    private const val EN_REF =
        "Good morning everyone, and thank you for joining today's project review meeting. " +
        "Over the past quarter, our team has made significant progress on several key initiatives. " +
        "The new recording feature is now stable, and early feedback from test users has been largely positive. " +
        "We still have a few performance issues to address before the next release, " +
        "particularly around battery usage during long sessions. " +
        "I would like each team lead to share a brief update on their current tasks, " +
        "and then we can discuss the roadmap for the coming months. " +
        "Please keep your updates concise so we have enough time for questions at the end. " +
        "Finally, remember that the friend testing build is due next Friday, " +
        "so let us make sure all critical bugs are resolved by Wednesday at the latest. " +
        "Thank you all for your hard work and dedication."
    private const val ZH_REF =
        "大家早上好,感谢各位参加今天的项目评审会议。在过去的一个季度里,我们团队在几个关键方向上都取得了明显的进展。" +
        "新的录音功能现在已经比较稳定,早期测试用户的反馈也大多是正面的。不过在下一个版本发布之前," +
        "我们还有一些性能问题需要解决,特别是长时间录音时的电池消耗。我希望每位负责人都能简单汇报一下目前的任务进度," +
        "然后我们再一起讨论接下来几个月的产品规划。请大家尽量把汇报内容控制得简洁一些,这样最后能留出足够的时间来回答问题。" +
        "最后请记住,朋友测试版本下周五就要交付,所以请务必在周三之前修复所有关键的缺陷。谢谢大家的努力。"
    // 真·句内中英混合,用中文语音朗读(嵌入英文词)。
    private const val MIXED_REF =
        "大家好,今天我们来 review 一下这个 project 的最新进展。首先,recording 这个 feature 现在已经很 stable 了," +
        "用户的 feedback 也都挺 positive 的。不过在 release 之前,我们还需要解决一些 performance 的问题,特别是 battery 的消耗。" +
        "请每个 team lead 简单 update 一下自己的 task,然后我们讨论一下下个月的 roadmap。" +
        "另外,friend testing 的 build 下周五就要 deliver,所以请大家务必在 Wednesday 之前把所有 critical 的 bug 都 fix 掉。谢谢大家。"

    private data class Clip(val name: String, val pcm: FloatArray, val ref: String, val whisperHint: String, val googleLang: String)

    fun run(context: Context) {
        scope.launch {
            Logger.i(TAG, "===== 多模型对比 benchmark 开始 =====")
            // 1. TTS 合成
            val tts = initTts(context) ?: run { Logger.e(TAG, "TTS 初始化失败"); return@launch }
            try {
                val enPcm = synth(context, tts, EN_REF, Locale.US, "en")
                val zhPcm = synth(context, tts, ZH_REF, Locale.CHINA, "zh")
                val mixedPcm = synth(context, tts, MIXED_REF, Locale.CHINA, "mixed") // 中文语音读混合
                if (enPcm == null || zhPcm == null || mixedPcm == null) {
                    Logger.e(TAG, "TTS 合成失败 (en=${enPcm != null} zh=${zhPcm != null} mixed=${mixedPcm != null}) — 设备缺语音包?")
                    return@launch
                }
                val clips = listOf(
                    Clip("EN   ", enPcm, EN_REF, "en", "en-US"),
                    Clip("ZH   ", zhPcm, ZH_REF, "zh", "zh-CN"),
                    Clip("MIXED", mixedPcm, MIXED_REF, "zh", "zh-CN"),  // Google/Whisper 按 zh 处理
                )
                for (c in clips) Logger.i(TAG, "clip ${c.name.trim()}: ${c.pcm.size * 1000L / SR}ms 音频, ref ${c.ref.length} 字")

                // 2. 逐模型(串行 init/release,避免同时占内存)。两个 sherpa 先跑 — 这是本轮重点对比。
                runModel(context, "sherpa-zip", clips) {
                    val dir = File(context.getExternalFilesDir("models"), "sherpa-stream-zh-en")
                    if (!dir.isDirectory) null else SherpaOnnxProvider(dir.absolutePath, kind = SherpaOnnxProvider.Kind.ZIPFORMER_TRANSDUCER)
                }
                runModel(context, "sherpa-pf ", clips) {
                    val dir = File(context.getExternalFilesDir("models"), "sherpa-paraformer-zh-en")
                    if (!dir.isDirectory) null else SherpaOnnxProvider(dir.absolutePath, kind = SherpaOnnxProvider.Kind.PARAFORMER)
                }
                runModel(context, "whisper   ", clips) {
                    WhisperCppProvider(ModelManager.ensureModel(context).absolutePath, nThreads = 2)
                }
                runModel(context, "qwen      ", clips) {
                    val f = ModelManager.findLargeModel(context, ApiKeyStore.SttModel.QWEN_06B_Q8.modelFileName)
                    if (f == null) null else QwenAsrProvider(f.absolutePath, nThreads = 2, maxTokens = 2048) // 1min 防截断
                }
                runModel(context, "google    ", clips) { GoogleOnDeviceProvider(context) }
                Logger.i(TAG, "===== benchmark 结束 =====")
            } finally {
                tts.shutdown()
            }
        }
    }

    private suspend fun runModel(
        context: Context,
        name: String,
        clips: List<Clip>,
        factory: suspend () -> SttProvider?,
    ) {
        val provider = factory() ?: run { Logger.w(TAG, "[$name] 模型不可用,跳过"); return }
        when (val r = provider.initialize()) {
            is AacResult.Failure -> { Logger.w(TAG, "[$name] init 失败: ${r.error.message}"); return }
            is AacResult.Success -> {}
        }
        try {
            for (c in clips) {
                val hint = when (provider) {
                    is WhisperCppProvider -> c.whisperHint
                    is GoogleOnDeviceProvider -> c.googleLang
                    else -> "auto"   // qwen / sherpa 双语自动
                }
                val audioMs = c.pcm.size * 1000L / SR
                val t0 = System.currentTimeMillis()
                val raw = when (val r = provider.transcribePcm(c.pcm, hint)) {
                    is AacResult.Success -> r.value.joinToString(" ") { it.text.trim() }.trim()
                    is AacResult.Failure -> { Logger.w(TAG, "[$name] ${c.name} 失败: ${r.error.message}"); "" }
                }
                val text = stripLangPrefix(raw)  // 去 Qwen 泄漏的 "language Chinese" 前缀,公平计分
                val rtf = (System.currentTimeMillis() - t0).toFloat() / audioMs.coerceAtLeast(1)
                val cer = cer(c.ref, text)
                val werStr = if (c.name.trim() == "EN") "  WER=${pct(wer(c.ref, text))}" else ""
                Logger.i(TAG, "[$name] ${c.name}  RTF=${"%.2f".format(rtf)}  CER=${pct(cer)}$werStr  | ${text.take(70)}")
            }
        } finally {
            provider.release()
        }
    }

    // ---------------- TTS ----------------

    private suspend fun initTts(context: Context): TextToSpeech? {
        val ready = CompletableDeferred<TextToSpeech?>()
        lateinit var tts: TextToSpeech
        tts = TextToSpeech(context) { status ->
            ready.complete(if (status == TextToSpeech.SUCCESS) tts else null)
        }
        return ready.await()
    }

    /** 合成一句到 WAV → 读取 → 重采样到 16k float。失败返回 null。 */
    private suspend fun synth(context: Context, tts: TextToSpeech, text: String, locale: Locale, tag: String): FloatArray? {
        val langRes = tts.setLanguage(locale)
        if (langRes == TextToSpeech.LANG_MISSING_DATA || langRes == TextToSpeech.LANG_NOT_SUPPORTED) {
            Logger.e(TAG, "TTS 不支持 $locale (res=$langRes) — 需在系统装语音包")
            return null
        }
        val out = File(context.cacheDir, "tts_$tag.wav").also { it.delete() }
        val done = CompletableDeferred<Boolean>()
        val uid = "bench_$tag"
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onDone(utteranceId: String?) { if (utteranceId == uid) done.complete(true) }
            @Deprecated("deprecated") override fun onError(utteranceId: String?) { if (utteranceId == uid) done.complete(false) }
            override fun onError(utteranceId: String?, errorCode: Int) { if (utteranceId == uid) done.complete(false) }
        })
        val r = tts.synthesizeToFile(text, Bundle(), out, uid)
        if (r != TextToSpeech.SUCCESS) { Logger.e(TAG, "synthesizeToFile 提交失败 $tag"); return null }
        if (!done.await()) { Logger.e(TAG, "TTS 合成回调失败 $tag"); return null }
        val (pcm, srcSr) = parseWav(out) ?: return null
        Logger.i(TAG, "TTS $tag: ${pcm.size} samples @ ${srcSr}Hz → 16k")
        return resampleTo16k(pcm, srcSr)
    }

    /** 解析 RIFF WAV(16-bit PCM,单/双声道),返回 (float[-1,1], sampleRate)。 */
    internal fun parseWav(file: File): Pair<FloatArray, Int>? = parseWav(file.readBytes())

    /** 同上,直接给字节 */
    internal fun parseWav(b: ByteArray): Pair<FloatArray, Int>? {
        if (b.size < 44 || String(b, 0, 4, Charsets.US_ASCII) != "RIFF") return null
        var pos = 12
        var sr = 16000; var bits = 16; var ch = 1
        var dataOff = -1; var dataLen = 0
        while (pos + 8 <= b.size) {
            val id = String(b, pos, 4, Charsets.US_ASCII)
            val sz = le32(b, pos + 4)
            val body = pos + 8
            when (id) {
                "fmt " -> { ch = le16(b, body + 2); sr = le32(b, body + 4); bits = le16(b, body + 14) }
                "data" -> { dataOff = body; dataLen = minOf(sz, b.size - body) }
            }
            pos = body + sz + (sz and 1)
        }
        if (dataOff < 0 || bits != 16) { Logger.e(TAG, "WAV 解析失败 bits=$bits dataOff=$dataOff"); return null }
        val frames = dataLen / 2 / ch
        val out = FloatArray(frames)
        var p = dataOff
        for (i in 0 until frames) {
            val s = ((b[p].toInt() and 0xFF) or (b[p + 1].toInt() shl 8)).toShort()  // ch0
            out[i] = s / 32768f
            p += 2 * ch  // 跳过其余声道
        }
        return out to sr
    }

    /** 读 WAV 成单声道 16 位 PCM 的字节(给 AudioTrack 播,语音合成的文件用);读不了返回 null */
    internal fun parseWavPcm16(file: File): Pair<ByteArray, Int>? {
        val (pcm, sr) = parseWav(file) ?: return null
        val out = ByteArray(pcm.size * 2)
        for (i in pcm.indices) {
            val v = (pcm[i] * 32768f).toInt().coerceIn(-32768, 32767)
            out[2 * i] = (v and 0xFF).toByte(); out[2 * i + 1] = (v shr 8).toByte()
        }
        return out to sr
    }

    /**
     * 重采样到 16k。下采样(24k→16k)用**逐输出样本的源窗口均值**(box 低通)做抗混叠 —
     * 纯线性插值会把 8kHz 以上混叠折回,严重伤辅音(英文识别尤其),前一版 sherpa 英文乱码即此因。
     */
    internal fun resampleTo16k(src: FloatArray, srcSr: Int): FloatArray {
        if (srcSr == SR || src.isEmpty()) return src
        val ratio = SR.toDouble() / srcSr
        val outLen = (src.size * ratio).toInt()
        val out = FloatArray(outLen)
        val step = srcSr.toDouble() / SR  // 每个输出样本覆盖的源样本数(下采样时 >1)
        for (i in out.indices) {
            val start = i * step
            val end = (i + 1) * step
            val s0 = start.toInt()
            val s1 = minOf(Math.ceil(end).toInt(), src.size)
            if (s1 > s0) {
                var sum = 0f
                for (j in s0 until s1) sum += src[j]
                out[i] = sum / (s1 - s0)
            } else {
                out[i] = src[s0.coerceAtMost(src.size - 1)]
            }
        }
        return out
    }

    private fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
    private fun le32(b: ByteArray, o: Int) =
        (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
            ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)

    // ---------------- 错率 ----------------

    private fun pct(x: Double) = "%.1f%%".format(x * 100)

    /** 去掉 Qwen "auto" 偶尔泄漏的开头语言标签(如 "language Chinese"),对其他模型无害。 */
    private fun stripLangPrefix(s: String): String =
        s.replaceFirst(Regex("^\\s*language\\s+\\w+[\\s:：]*", RegexOption.IGNORE_CASE), "").trim()

    /** 字错率:归一化(去空白标点、小写)后字符级编辑距离 / 参考字数。 */
    private fun cer(ref: String, hyp: String): Double {
        val r = normChars(ref); val h = normChars(hyp)
        if (r.isEmpty()) return if (h.isEmpty()) 0.0 else 1.0
        return levenshtein(r, h).toDouble() / r.size
    }

    /** 词错率(英文用):去标点小写,空白切词。 */
    private fun wer(ref: String, hyp: String): Double {
        val r = ref.lowercase().replace(Regex("[^a-z0-9\\s]"), " ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        val h = hyp.lowercase().replace(Regex("[^a-z0-9\\s]"), " ").trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (r.isEmpty()) return if (h.isEmpty()) 0.0 else 1.0
        return levenshtein(r, h).toDouble() / r.size
    }

    /** 去空白 + 标点(中英),小写,返回字符 list(CJK 按单字)。 */
    private fun normChars(s: String): List<Char> =
        s.lowercase().filter { it.isLetterOrDigit() || it in '一'..'鿿' }.toList()

    private fun <T> levenshtein(a: List<T>, b: List<T>): Int {
        val m = a.size; val n = b.size
        if (m == 0) return n; if (n == 0) return m
        var prev = IntArray(n + 1) { it }
        var cur = IntArray(n + 1)
        for (i in 1..m) {
            cur[0] = i
            for (j in 1..n) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[n]
    }
}
