package com.jetzhu.aac.converse

/**
 * 判"这一轮说完了"(CONV-4)。纯逻辑:吃"有没有人声"(每 100 毫秒一次)、在途文字和时间,吐判定;不碰 Android。
 *
 * 规则(数字都是起点,要拿真人说话来调):
 * - 开口:连续两帧有人声,并且识别出了字。
 * - 说完:停顿 [pauseMs](设置,默认 0.8 秒);在途文字以"然后、还有、and、but……"结尾时停顿加倍(最多 2 秒)。
 * - 吵的地方:VAD 一直说有人声时,在途文字 1.2 秒没变(而且不是空的)也算说完。
 * - 太短:人声累计不到 0.3 秒,不算一轮(咳嗽、"嗯")—— 判停时返回 [Verdict.TOO_SHORT]。
 * - 最长:连着说满 60 秒先发这一段。
 */
class TurnDetector(private val pauseMs: Long = DEFAULT_PAUSE_MS) {

    enum class Verdict { NONE, ENDED, TOO_SHORT }

    /** 这一轮开口了没有 */
    var started = false
        private set
    private var speechRun = 0
    private var voicedMs = 0L
    private var startedAt = 0L
    private var lastSpeechAt = 0L

    /** 这一轮开口和最后有人声的时刻(采集时间);没开口为 null */
    val turnSpan: Pair<Long, Long>? get() = if (started) startedAt to maxOf(startedAt, lastSpeechAt) else null
    private var interim = ""
    private var interimChangedAt = 0L

    fun reset() {
        started = false; speechRun = 0; voicedMs = 0; startedAt = 0; lastSpeechAt = 0; interim = ""; interimChangedAt = 0
    }

    /** 在途文字变了 */
    fun onInterim(text: String, atMs: Long) {
        val t = text.trim()
        if (t != interim) { interim = t; interimChangedAt = atMs }
    }

    /** 每 100 毫秒一帧;返回这一帧之后是不是说完了 */
    fun onVoice(speech: Boolean, atMs: Long): Verdict {
        if (speech) {
            speechRun++
            voicedMs += FRAME_MS
            lastSpeechAt = atMs
            if (!started && speechRun >= 2 && interim.isNotEmpty()) { started = true; startedAt = atMs }
        } else {
            speechRun = 0
        }
        if (!started) {
            // 还没开口:识别出字晚于人声时,也补上"开口"
            if (voicedMs >= 2 * FRAME_MS && interim.isNotEmpty() && atMs - lastSpeechAt <= pauseMs) { started = true; startedAt = lastSpeechAt }
            return Verdict.NONE
        }
        val verdict = when {
            atMs - startedAt >= MAX_TURN_MS -> Verdict.ENDED
            !speech && atMs - lastSpeechAt >= pauseFor(interim) -> Verdict.ENDED
            speech && interim.isNotEmpty() && atMs - interimChangedAt >= STUCK_TEXT_MS && atMs - startedAt >= STUCK_TEXT_MS -> Verdict.ENDED
            else -> Verdict.NONE
        }
        if (verdict == Verdict.ENDED && voicedMs < MIN_VOICED_MS) return Verdict.TOO_SHORT
        return verdict
    }

    /** 话没说完的样子时停顿加倍 */
    internal fun pauseFor(text: String): Long {
        val t = text.trim().trimEnd(',', ',', '、', '…', '.', ' ').lowercase()
        val unfinished = UNFINISHED.any { t.endsWith(it) && (it.first().code > 0x7f || t.length == it.length || !t[t.length - it.length - 1].isLetter()) }
        return if (unfinished) minOf(pauseMs * 2, MAX_PAUSE_MS) else pauseMs
    }

    companion object {
        const val FRAME_MS = 100L
        const val DEFAULT_PAUSE_MS = 800L
        const val MAX_PAUSE_MS = 2_000L
        const val STUCK_TEXT_MS = 1_200L
        const val MIN_VOICED_MS = 300L
        const val MAX_TURN_MS = 60_000L
        private val UNFINISHED = listOf(
            "然后", "还有", "就是", "因为", "所以", "但是", "而且", "那个", "如果", "或者", "比如",
            "and", "but", "so", "because", "or", "then", "if", "like", "the", "a", "to",
        )

        /** 定稿后的文字够不够一轮:至少 2 个汉字,或 1 个英文词 */
        fun enoughText(text: String): Boolean {
            val han = text.count { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
            if (han >= 2) return true
            return Regex("[A-Za-z]{2,}").containsMatchIn(text)
        }
    }
}
