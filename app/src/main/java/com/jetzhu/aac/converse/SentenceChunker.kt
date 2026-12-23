package com.jetzhu.aac.converse

/**
 * 把边出边来的回答切成一句一句交给语音合成(第 6.7 节):第一句凑够就开始念,不等整段。
 *
 * - 在 。!?;(全角、半角都算;以及 । ؟ ۔ 等别的文字的句号)和换行处切;英文的句号后面是空格才算(3.5 不切开)。
 * - 不到 6 个汉字(假名、谚文、泰文同样按字算)或 3 个词(任何文字)的并进下一句。
 * - 念之前去掉出处编号([S12]、[I1 / S6])和 Markdown 记号;屏幕上的文字不动。
 *
 * 用法:[feed] 喂到目前为止的整段文字(每次都是从头开始的全文,只看新多出来的),返回切好的句子;[finish] 把剩下的吐出来。
 * 后来的全文和之前喂过的开头对不上时(回答被换了),只念对不上之后的部分。
 * 太长的回答只念开头([forSpeech]),后面的在屏幕上。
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

    companion object {
        /** 念的最多这么长(汉字数 + 2 × 别的文字的词数;大约一分半到两分钟),再长的只在屏幕上(CONV-19) */
        const val SPEAK_UNITS = 500

        // 句末:中文的 。!?;(全角,写成 \uXXXX 免得被存成半角)、半角的 ! ? ;、换行、
        // 印地文的 । ॥、阿拉伯文的 ؟、乌尔都文的 ۔
        private const val ENDS = "\u3002\uFF01\uFF1F\uFF1B!?;\n\u0964\u0965\u061F\u06D4"

        /** [s] 的第 [i] 个字是不是句末。英文的句号后面是空格才算(3.5 不切开);后面还没来就先不算 */
        internal fun isEnd(s: String, i: Int): Boolean {
            val c = s[i]
            if (c in ENDS) return true
            if (c == '.') {
                if (i + 1 >= s.length) return false  // 后面还没来:等下一次(可能是 3.5)
                return s[i + 1].isWhitespace()
            }
            return false
        }

        /**
         * 念的那一份(CONV-19):不超过 [SPEAK_UNITS] 的原样;超过的截到那之前最后一个句末,后面接一句"后面的请看屏幕"。
         * 文字一点点变长时,截出来的那一份前面不会变(边出边念用得上);屏幕上的文字不动。
         */
        fun forSpeech(text: String, zh: Boolean): String {
            var units = 0
            var inWord = false
            var lastEnd = -1
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                val n = Character.charCount(cp)
                when {
                    Character.isLetter(cp) && Character.UnicodeScript.of(cp) in DENSE -> { units++; inWord = false }
                    Character.isLetterOrDigit(cp) -> { if (!inWord) units += 2; inWord = true }
                    cp == '\''.code -> {}
                    else -> inWord = false
                }
                if (units > SPEAK_UNITS) {
                    val head = text.substring(0, if (lastEnd >= 0) lastEnd + 1 else i).trimEnd()
                    return head + (if (zh) "\n后面的请看屏幕。" else "\nThe rest is on the screen.")
                }
                if (n == 1 && isEnd(text, i)) lastEnd = i
                i += n
            }
            return text
        }

        private val CITE = Regex("\\[(?:[SINDA]\\d+)(?:\\s*[/,\uFF0C\u3001]\\s*[SINDA]\\d+)*]")
        private val MARK = Regex("[*_`#>]+|^\\s*[-•]\\s+|^\\s*\\d+[.)、]\\s+", RegexOption.MULTILINE)

        /** 念之前要去掉的东西 */
        fun clean(s: String): String =
            s.replace(CITE, "").replace(MARK, "").replace(Regex("\\s+"), " ").replace(Regex(" ([,\uFF0C\u3002.!?;\uFF01\uFF1F\uFF1B])"), "$1").trim()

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
