package com.jetzhu.aac.records

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import kotlin.math.ln

/**
 * 全文检索的分词 + 查询构造 + 打分。**纯 Kotlin,不依赖 Android**,可直接单测。
 *
 * 为什么自己分词:SQLite FTS 自带的分词器按空格/标点切,一整句中文会被当成一个 token,
 * 搜不到句中的词。做法:入库前把文本变成 token 串 —
 * - 中日韩文字:**逐字**一个 token("讨论" → "讨 论");查词时用短语查询要求相邻。
 * - 其余字母/数字:连续一段为一个词,转小写("Alice" → "alice")。
 * - 其他字符(标点、空白、符号)都是分隔符。
 * 逐字而不是二元组:索引更小(手机存储有预算),单字也能直接查。
 *
 * 和 FTS 表的 porter 分词器的配合(见 SearchFtsEntity):porter 负责英文词干化,但它有个副作用 ——
 * "含数字且超过 6 字节"的 token 会被截成前 3 + 后 3 字节(13812345678 和 13899995678 变成同一个词)。
 * 所以这类词在这里先拆开(见 [emitWord]),保证电话 / 订单号 / 金额能精确匹配。
 * 剩下的已知近似:超过 20 字节的超长词会被 porter 截成前 10 + 后 10,只会多命中,不会漏。
 */
object SearchText {

    /** 查询模式。 */
    enum class Mode {
        /** 每个词都要出现。输入按空白切成词,多字词要求连续出现。适合关键词。 */
        ALL,

        /** 任意一个词出现即可,按匹配程度打分。适合一组同义/中英关键词。 */
        ANY,

        /**
         * 自然语言整句:不要求任何一个词必中。中文拆成相邻二字组、英文按词,任意命中即可,
         * 靠打分把相关的排前面。没有 LLM 帮忙提关键词时的兜底。
         */
        LOOSE,
    }

    /** 文本 → token 列表。 */
    fun tokens(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        // NFKC:全角字母数字 → 半角,兼容字符归一
        val norm = Normalizer.normalize(text, Normalizer.Form.NFKC)
        val out = ArrayList<String>()
        val word = StringBuilder()
        fun flush() {
            if (word.isNotEmpty()) {
                emitWord(word.toString(), out)
                word.setLength(0)
            }
        }
        var i = 0
        while (i < norm.length) {
            val cp = norm.codePointAt(i)
            i += Character.charCount(cp)
            when {
                isCjk(cp) -> {
                    flush()
                    out += String(Character.toChars(cp))
                }
                Character.isLetterOrDigit(cp) -> word.appendCodePoint(Character.toLowerCase(cp))
                else -> flush()
            }
        }
        flush()
        return out
    }

    /**
     * 输出一个词。含 ASCII 数字且超过 [MAX_DIGIT_TOKEN_BYTES] 字节的词按"字母 ↔ 数字"边界拆开,
     * 数字串再按 6 位一组切("iphone15pro" → iphone 15 pro;"13812345678" → 138123 45678)。
     * 入库和查询走同一个函数,查询侧多个 token 会组成短语,所以整串仍然要求连续且完整匹配。
     */
    private fun emitWord(word: String, out: MutableList<String>) {
        val hasDigit = word.any { it in '0'..'9' }
        if (!hasDigit || word.toByteArray(Charsets.UTF_8).size <= MAX_DIGIT_TOKEN_BYTES) {
            out += word
            return
        }
        var start = 0
        while (start < word.length) {
            val digit = word[start] in '0'..'9'
            var end = start + 1
            while (end < word.length && (word[end] in '0'..'9') == digit) end++
            val piece = word.substring(start, end)
            if (digit) out += piece.chunked(MAX_DIGIT_TOKEN_BYTES) else out += piece
            start = end
        }
    }

    /** porter 分词器对含数字 token 的截断阈值(字节)。 */
    private const val MAX_DIGIT_TOKEN_BYTES = 6

    /** 入库用:文本 → 空格分隔的 token 串。 */
    fun toIndexText(text: String): String = tokens(text).joinToString(" ")

    /**
     * 用户/模型给的查询 → FTS4 MATCH 表达式。没有可用的词时返回 null。
     *
     * 表达式只由本函数拼出:输入里的引号、星号、冒号等 FTS 语法字符都在分词时被当成分隔符丢掉,
     * 词一律小写(FTS 的 AND/OR/NOT/NEAR 运算符只认大写),所以不会被注入成别的查询。
     */
    fun toMatchQuery(query: String, mode: Mode = Mode.ALL): String? {
        val terms = when (mode) {
            Mode.ALL, Mode.ANY -> query.trim().split(WHITESPACE).mapNotNull { phrase(tokens(it)) }
            Mode.LOOSE -> looseTerms(query)
        }.distinct()
        if (terms.isEmpty()) return null
        // 只生成纯 AND(空格)或纯 OR:两种 FTS 查询语法对混用时的优先级不一致
        return terms.joinToString(if (mode == Mode.ALL) " " else " OR ")
    }

    /** token 序列 → 一个查询项:单 token 原样,多 token 用引号包成短语(要求相邻)。 */
    private fun phrase(tokens: List<String>): String? = when (tokens.size) {
        0 -> null
        1 -> tokens[0]
        else -> "\"" + tokens.joinToString(" ") + "\""
    }

    /**
     * 整句 → 一组宽松查询项:连续的中日韩文字拆成相邻二字组(单独一个字就用它自己),
     * 其余每个词一项。
     */
    private fun looseTerms(query: String): List<String> {
        val out = ArrayList<String>()
        val run = ArrayList<String>()
        fun flushRun() {
            when (run.size) {
                0 -> {}
                1 -> out += run[0]
                else -> for (j in 0 until run.size - 1) out += "\"${run[j]} ${run[j + 1]}\""
            }
            run.clear()
        }
        for (t in tokens(query)) {
            if (t.codePointCount(0, t.length) == 1 && isCjk(t.codePointAt(0))) {
                run += t
            } else {
                flushRun()
                // 太短的英文词(a / of / to)几乎每段都有,只添噪声
                if (t.length >= 2) out += t
            }
        }
        flushRun()
        return out
    }

    private fun isCjk(cp: Int): Boolean = when (Character.UnicodeScript.of(cp)) {
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.HANGUL -> true
        else -> false
    }

    private val WHITESPACE = Regex("\\s+")

    /**
     * 由 `matchinfo(tbl, 'pcnx')` 算相关度(越大越相关)。
     *
     * BLOB 布局(32 位整数,本机字节序):p(查询项数)、c(列数)、n(表内文档总数),
     * 然后每个查询项 × 每列 3 个数:本行命中次数、全表命中次数、命中的文档数。
     * 打分 = Σ 每个命中的查询项:idf × tf/(tf+1) —— 稀有词权重大,同一词重复出现收益递减。
     * (不做文档长度归一:转写段都很短,笔记/页面较长但数量少,先不值得。)
     */
    fun score(matchinfo: ByteArray): Double {
        if (matchinfo.size < 12) return 0.0
        val buf = ByteBuffer.wrap(matchinfo).order(ByteOrder.nativeOrder())
        val p = buf.getInt(0)
        val c = buf.getInt(4)
        val n = buf.getInt(8).toDouble()
        if (p <= 0 || c <= 0 || matchinfo.size < 12 + p * c * 12) return 0.0
        var total = 0.0
        for (i in 0 until p) {
            var tf = 0
            var df = 0
            for (j in 0 until c) {
                val base = 12 + (i * c + j) * 12
                tf += buf.getInt(base)
                df += buf.getInt(base + 8)
            }
            if (tf <= 0) continue
            val idf = ln(1.0 + (n - df + 0.5) / (df + 0.5))
            total += idf * tf / (tf + 1.0)
        }
        return total
    }
}
