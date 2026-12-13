package com.jetzhu.aac.converse

/**
 * 唤醒词的"发音键"(CONV-18,第 7.1 节):把一串字变成大致的读音,读音相近的写法得到相同或很接近的键。
 * 纯逻辑,不碰 Android(汉字转拼音由 [hanToLatin] 注入;App 里用系统自带的 ICU,测试里给一个小表)。
 *
 * 规则(英文读音为主,拼音也照这个走):
 * - 只看字母;小写。常见的拼写换成读音:sion/tion → xn,sh/ch → x,ph → f,ck/q → k,c 在 e/i/y 前 → s、其余 → k,x → ks,z → s,j → x,
 *   清浊不分(v/f、b/p、d/t、g/k 各当一个),th → t,gh 不读,h、w、y 不算。
 * - 元音全去掉;但一个词以元音开头时留一个 "a"(不然 "EA" 整个没了)。
 * - 一个词里连着相同的音只留一个。
 *
 * 例:EA VISION、E VISION、A VISION、HE A VISION 都是 "afxn";ANY VISION 是 "anfxn";VISION VISION 是 "fxnfxn"。
 *
 * 只给英文的唤醒词用(2026-12-12 起):中文 / 拼音的唤醒词按音节比([PinyinMatch]),
 * 因为这套键把 x、j 都并成差不多的音、元音全去掉,「一些细节」和 "xiaojia xiaojia" 只差一步。
 */
object SoundKey {
    /** 汉字 → 拉丁字母(拼音,不带声调,字之间有空格);null = 汉字原样当成一个音 */
    @Volatile var hanToLatin: ((String) -> String)? = null

    /** 原文里的一个词:读音键,和它在原文里的结束位置(不含)、开始位置 */
    data class Word(val key: String, val end: Int, val start: Int = end)

    /** 把原文切成词(连着的字母/数字是一个词,每个汉字是一个词),各算读音键;键是空的词(比如 "he" → "")也留着,位置有用 */
    fun words(text: String): List<Word> {
        val out = ArrayList<Word>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            when {
                isHan(c) -> {
                    val latin = hanToLatin?.invoke(c.toString())?.lowercase()?.filter { it in 'a'..'z' }
                    out.add(Word(if (latin.isNullOrEmpty()) c.toString() else key(latin), i + 1, i))
                    i++
                }
                c.isLetterOrDigit() -> {
                    val start = i
                    while (i < text.length && text[i].isLetterOrDigit() && !isHan(text[i])) i++
                    out.add(Word(key(text.substring(start, i)), i, start))
                }
                else -> i++
            }
        }
        return out
    }

    /** 一串字整体的读音键(各词的键连起来) */
    fun keyOf(text: String): String = words(text).joinToString("") { it.key }

    /** 一个词的读音键 */
    fun key(word: String): String {
        val w = word.lowercase().filter { it in 'a'..'z' || it.isDigit() }
        if (w.isEmpty()) return ""
        val sb = StringBuilder()
        // 以元音开头的词留一个 "a"
        if (w[0] in VOWELS) sb.append('a')
        var i = 0
        fun at(k: Int) = if (k < w.length) w[k] else ' '
        while (i < w.length) {
            val c = w[i]
            val rest = w.substring(i)
            when {
                rest.startsWith("ssion") || rest.startsWith("sion") || rest.startsWith("tion") -> {
                    sb.append("xn"); i += if (rest.startsWith("ssion")) 5 else 4; continue
                }
                rest.startsWith("sh") || rest.startsWith("ch") -> { sb.append('x'); i += 2; continue }
                rest.startsWith("ph") -> { sb.append('f'); i += 2; continue }
                rest.startsWith("th") -> { sb.append('t'); i += 2; continue }
                rest.startsWith("gh") -> { i += 2; continue }
                rest.startsWith("ck") -> { sb.append('k'); i += 2; continue }
            }
            when (c) {
                in VOWELS, 'h', 'w', 'y' -> {}
                'c' -> sb.append(if (at(i + 1) in "eiy") 's' else 'k')
                'q', 'g', 'k' -> sb.append('k')
                'x' -> sb.append("ks")
                'z', 's' -> sb.append('s')
                'j' -> sb.append('x')
                'v', 'f' -> sb.append('f')
                'b', 'p' -> sb.append('p')
                'd', 't' -> sb.append('t')
                else -> sb.append(c)   // l m n r 和数字
            }
            i++
        }
        // 连着相同的音只留一个
        val out = StringBuilder()
        for (ch in sb) if (out.isEmpty() || out.last() != ch) out.append(ch)
        return out.toString()
    }

    /** 两个键差几步(增、删、改各算一步) */
    fun distance(a: String, b: String): Int {
        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }

    /** 允许差几步:键每 5 个音允许 1 步(4 个音以下必须一样,不然太容易误触发) */
    fun allowedEdits(keyLength: Int): Int = keyLength / 5

    private const val VOWELS = "aeiou"
    private fun isHan(c: Char): Boolean = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN
}
