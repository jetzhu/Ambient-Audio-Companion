package com.jetzhu.aac.converse

/**
 * 把边出边来的回答切成一句一句交给语音合成(第 6.7 节):第一句凑够就开始念,不等整段。
 *
 * - 在 。!?;(以及 । ؟ ۔ 等别的文字的句号)和换行处切;英文的 . ! ? 后面是空格或结尾才算(3.5 不切开)。
 * - 不到 6 个汉字(假名、谚文、泰文同样按字算)或 3 个词(任何文字)的并进下一句。
 * - 念之前去掉出处编号([S12]、[I1 / S6])和 Markdown 记号;屏幕上的文字不动。
 *
 * 用法:[feed] 喂到目前为止的整段文字(每次都是从头开始的全文,只看新多出来的),返回切好的句子;[finish] 把剩下的吐出来。
 * 后来的全文和之前喂过的开头对不上时(回答被换了),只念对不上之后的部分。
 */
class SentenceChunker {
    private var consumed = 0       // 全文里已经切出去的长度
    private var seen = ""          // 上一次喂的全文

    fun feed(full: String): List<String> {
        if (!full.startsWith(seen.take(consumed))) {
            // 全文被换了(比如不流式又问了一次):已经念过的那么长当作已切,其余照常
            consumed = consumed.coerceAtMost(full.length)
        }
        seen = full
        val out = ArrayList<String>()
        var start = consumed
        var i = consumed
        while (i < full.length) {
            if (isEnd(full, i)) {
                val piece = full.substring(start, i + 1)
                if (longEnough(clean(piece))) {
                    clean(piece).takeIf { it.isNotBlank() }?.let { out += it }
                    start = i + 1
                    consumed = start
                }
            }
            i++
        }
        return out
    }

    /** 回答完了:剩下的不管多短都吐出来 */
    fun finish(full: String = seen): List<String> {
        val out = feed(full).toMutableList()
        val rest = clean(full.substring(consumed.coerceAtMost(full.length)))
        consumed = full.length
        if (rest.isNotBlank()) out += rest
        return out
    }

    private fun isEnd(s: String, i: Int): Boolean {
        val c = s[i]
        // 中文标点、印地文的 । ॥、阿拉伯文的 ؟、乌尔都文的 ۔ 都是句末
        if (c in "。!?;!?;\n।॥؟۔") return true
        if (c == '.' || c == '!' || c == '?') {
            if (i + 1 >= s.length) return false  // 后面还没来:等下一次(可能是 3.5)
            return s[i + 1].isWhitespace()
        }
        return false
    }

    companion object {
        private val CITE = Regex("\\[(?:[SINDA]\\d+)(?:\\s*[/,,、]\\s*[SINDA]\\d+)*]")
        private val MARK = Regex("[*_`#>]+|^\\s*[-•]\\s+|^\\s*\\d+[.)、]\\s+", RegexOption.MULTILINE)

        /** 念之前要去掉的东西 */
        fun clean(s: String): String =
            s.replace(CITE, "").replace(MARK, "").replace(Regex("\\s+"), " ").replace(Regex(" ([,。,.!?!?;;])"), "$1").trim()

        /** 一个字差不多一个词的文字:按字数算 */
        private val DENSE = setOf(
            Character.UnicodeScript.HAN, Character.UnicodeScript.HIRAGANA, Character.UnicodeScript.KATAKANA,
            Character.UnicodeScript.HANGUL, Character.UnicodeScript.THAI, Character.UnicodeScript.LAO,
            Character.UnicodeScript.KHMER, Character.UnicodeScript.MYANMAR,
        )

        /** 够不够一句:6 个汉字(假名、谚文、泰文……一样按字算),或者 3 个词(任何文字的字母、数字连成的一串) */
        internal fun longEnough(s: String): Boolean {
            var han = 0
            var words = 0
            var inWord = false
            var i = 0
            while (i < s.length) {
                val cp = s.codePointAt(i)
                i += Character.charCount(cp)
                val type = Character.getType(cp)
                val mark = type == Character.NON_SPACING_MARK.toInt() || type == Character.COMBINING_SPACING_MARK.toInt() ||
                    type == Character.ENCLOSING_MARK.toInt()
                when {
                    Character.isLetter(cp) && Character.UnicodeScript.of(cp) in DENSE -> { han++; inWord = false }
                    Character.isLetterOrDigit(cp) -> { if (!inWord) words++; inWord = true }
                    // 天城文等的元音符号、英文的 don't:还在这个词里
                    mark || cp == '\''.code -> {}
                    else -> inWord = false
                }
            }
            if (han >= 6) return true
            return words >= 3 || (han > 0 && han + words >= 6)
        }
    }
}
