package com.jetzhu.aac.stt

import com.jetzhu.aac.audio.SegmentBatch
import com.jetzhu.aac.audio.SpeechSegment
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore

/**
 * 语言路由 — 决定一个 batch 怎么转,并完成转写。
 *
 * 策略(2026-05-30 改版,见 ADR-010):**英文主语言 + 非英文标记给 Qwen**。
 * jet 的主工作语言是英文,Whisper base 转英文够用;非英文(中文等)Whisper base 转得烂,
 * 而 Qwen 原生多语言质量碾压但只能离线跑。所以:
 *
 * 1. **explicit zh/en**:直接按 hint 转(老的固定语言模式,留给明确知道语言的用户)。
 * 2. **AUTO + provider 自带检测**(Qwen):直接传 "auto",provider 原生搞定所有语言。
 * 3. **AUTO + 不自带检测**(Whisper):
 *    - 跑便宜的 [SttProvider.detectLanguage] 探主导语言。
 *    - 探到**英文 / 低置信度** → 用 "en" prior 实时转(可靠,绝不 fallback 到别的语言出乱码)。
 *    - 探到**高置信度非英文** → **不浪费 Whisper CPU 硬转**,只出一个占位 marker
 *      (text 空 + [SttSegment.needsReprocess]=true + language=探到的语言),
 *      等 Qwen 离线用原生语言重转。
 *
 * @param primaryLang 主工作语言(默认 en)。探到此语言或拿不准都用它实时转。
 * @param foreignConfidence 判定"确实是非英文"的最低 detect 置信度。
 *        低于此值的非英文探测当噪声 / 拿不准,仍按主语言转(英文优先,宁可漏标不可错标)。
 */
class LanguageRouter(
    private val primaryLang: String,
    private val foreignConfidence: Float = DEFAULT_FOREIGN_CONFIDENCE,
) {

    /**
     * 转写一个 batch。失败返回 null(调用方决定是否中止整片)。
     * 非英文段返回单个 needsReprocess marker。
     * @param tag 日志前缀(如 "<recId> batch[3]")
     */
    suspend fun transcribeBatch(
        provider: SttProvider,
        batch: SegmentBatch,
        langConfig: ApiKeyStore.TranscriptionLanguage,
        tag: String,
    ): List<SttSegment>? {
        // 路径 1:explicit zh/en — 固定语言,不探测、不标记
        if (langConfig != ApiKeyStore.TranscriptionLanguage.AUTO) {
            val explicit = langConfig.whisperHint ?: primaryLang
            return transcribeOrNull(provider, batch, explicit, tag)
        }

        // 路径 2:provider 自带语言检测(Qwen)— 原生转所有语言,无需标记
        if (provider.handlesAutoLanguage) {
            return transcribeOrNull(provider, batch, "auto", "$tag (auto)")
        }

        // 路径 3:Whisper — 英文主语言 + 非英文标记给 Qwen
        val batchSample = concatSpeechOnly(batch.speechSegs, maxSeconds = 20)
        val det = if (batchSample.size >= 16_000) provider.detectLanguage(batchSample) else null

        val isForeign = det != null && det.first != primaryLang && det.second >= foreignConfidence
        if (isForeign) {
            Logger.i(
                TAG,
                "$tag detect=${det!!.first} prob=${"%.2f".format(det.second)} ≥ $foreignConfidence " +
                    "→ 非英文,跳过 Whisper,标 needsQwen 等离线重转"
            )
            // 占位 marker:覆盖整个 batch 时间窗,text 空,needsReprocess=true
            return listOf(
                SttSegment(
                    text = "",
                    startMs = 0L,
                    endMs = batch.endMs - batch.startMs,
                    language = det.first,
                ).apply { needsReprocess = true }
            )
        }

        // 英文 / 低置信度 / 探测失败 → 一律用主语言(en)实时转
        val reason = when {
            det == null -> "detect 失败/音频过短"
            det.first == primaryLang -> "detect=$primaryLang prob=${"%.2f".format(det.second)}"
            else -> "detect=${det.first} prob=${"%.2f".format(det.second)} < $foreignConfidence(拿不准)"
        }
        Logger.i(TAG, "$tag $reason → 用 $primaryLang 实时转")
        return transcribeOrNull(provider, batch, primaryLang, tag)
    }

    private suspend fun transcribeOrNull(
        provider: SttProvider,
        batch: SegmentBatch,
        lang: String,
        tag: String,
    ): List<SttSegment>? = when (val r = provider.transcribePcm(batch.pcm, lang)) {
        is AacResult.Success -> r.value
        is AacResult.Failure -> {
            Logger.e(TAG, "$tag transcribe 失败: ${r.error.message}")
            null
        }
    }

    /**
     * 把 VAD 段紧挨着拼起来(无 silence padding),给 detect_language 当输入。
     * 取前 [maxSeconds] 秒纯语音,Whisper context window 上限 30s。
     */
    private fun concatSpeechOnly(segs: List<SpeechSegment>, maxSeconds: Int): FloatArray {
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
        private const val TAG = "LanguageRouter"

        /**
         * 默认非英文判定阈值。Whisper detect 在干净英文上 prob ~0.9+,
         * 所以非英文 ≥ 0.75 基本是真非英文。低于此值宁可当英文(主语言优先,避免误标)。
         */
        const val DEFAULT_FOREIGN_CONFIDENCE = 0.75f
    }
}
