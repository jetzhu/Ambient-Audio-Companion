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

    /** 正有人声(连着两帧以上):识别器的字可能还没出来([started] 要等有字) */
    val voicing: Boolean get() = speechRun >= 2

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

        // 随口应一声的话(归一以后比:去掉空格和标点、小写),分三种:
        // 收尾的(谢了、懂了、不用了、再见):有它才算"只是应一声"
        private val CLOSERS = listOf(
            "知道了", "我知道了", "明白了", "明白", "了解了", "了解", "懂了", "这样啊", "原来如此", "没事了", "没事", "不用了", "没有了", "就这样",
            "谢谢你", "谢谢啊", "谢谢了", "谢谢", "多谢", "谢了", "辛苦了", "拜拜", "再见",
            "thank you very much", "thank you so much", "thank you", "thanks a lot", "thanks", "got it", "i see", "never mind",
            "that's all", "that is all", "goodbye", "bye bye", "bye",
        )
        // 答应的话:单说可能是在答应 AAC 提的事("需要的话我念给你听。"——"好的"),所以单说照常发;和收尾的一起说才算应一声
        private val AFFIRMS = listOf(
            "好的", "好吧", "好嘞", "好啊", "好呀", "好了", "好", "行吧", "行了", "行", "可以", "嗯", "是的", "是啊", "对的", "对",
            "okay", "ok", "all right", "alright", "right", "sure", "cool", "great", "nice", "good", "fine", "yes", "yeah", "yep", "yup",
            "no problem", "uh huh", "mm hmm", "mhm",
        )
        // 没有意思的声音:单说也算应一声
        private val NOISES = listOf(
            "哦", "噢", "喔", "啊", "呃", "哎", "唉",
            "hmmm", "hmm", "hm", "mmm", "mm", "umm", "um", "uh", "er", "oh", "ah",
        )
        // 虚字:可以夹在应一声的话里("那好的 谢谢""so thanks"),但只有它们的不算("那呢?""Then?"是在追问,照常发)
        private val FILLERS = listOf("这样", "那", "呢", "吧", "了", "的", "then", "so", "well")
        // 落在最后就成了问话、话头的虚字("知道了,那呢?""没事吧?""Got it. So?"):这样收尾的不算应一声
        private val OPEN_ENDS = listOf("那", "呢", "吧", "then", "so", "well").map { norm(it) }.toSet()
        // (归一后的词, 是哪一种);长的排前面,好从头一个一个吃掉
        private val ACKS: List<Pair<String, Int>> =
            (CLOSERS.map { norm(it) to 0 } + AFFIRMS.map { norm(it) to 1 } + NOISES.map { norm(it) to 2 } + FILLERS.map { norm(it) to 3 })
                .distinctBy { it.first }.sortedByDescending { it.first.length }

        private fun norm(s: String): String = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC).lowercase()
            .filter { it.isLetterOrDigit() }

        /**
         * 这句话是不是只是随口应一声("知道了""好的 谢谢""OK thanks""哦"):整句都由应一声的话拼成,而且不是单单一句答应
         * (CONV-19)。AAC 回答完以后用户这样应一声,不当成新的一轮发给模型(AAC 刚才是在反问的除外)。
         * 单说"好的""yes""嗯嗯"不算:那可能是在答应 AAC 提的事,照常发。只有虚字的("那呢?""So?")、
         * 拿问话的虚字收尾的("哦,那呢?""知道了,那呢?""没事吧?""Got it. So?")也不算:那是在追问。
         */
        fun justAck(text: String): Boolean {
            val t = norm(text)
            if (t.isEmpty()) return false
            var i = 0
            var closer = false
            var affirm = false
            var noise = false
            var last = ""
            while (i < t.length) {
                val (word, kind) = ACKS.firstOrNull { t.startsWith(it.first, i) } ?: return false
                when (kind) { 0 -> closer = true; 1 -> affirm = true; 2 -> noise = true }
                last = if (kind == 3) word else ""
                i += word.length
            }
            if (last in OPEN_ENDS) return false
            // 有收尾的话;或者没有答应的话、而且有一声没意思的声音("哦""hmm")
            return closer || (!affirm && noise)
        }

        /** 定稿后的文字够不够一轮:至少 2 个汉字,或 1 个英文词 */
        fun enoughText(text: String): Boolean {
            val han = text.count { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }
            if (han >= 2) return true
            return Regex("[A-Za-z]{2,}").containsMatchIn(text)
        }
    }
}
