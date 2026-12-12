package com.jetzhu.aac.converse

/**
 * 文字过滤(第 8.4 节,垫底的):AAC 出声那段时间识别出来的一段话,和 AAC 那段时间念的话比。
 *
 * - 两边先归一:不分大小写、去标点;中文按字,英文按词。
 * - 这一段按顺序有八成以上能在 AAC 的话里找到:整段丢掉([Verdict.Drop])。
 * - 只是开头或结尾连着四个以上对得上:把那一截去掉,剩下的留着([Verdict.Trim])。
 * - 别的:留着([Verdict.Keep])。
 *
 * 两头都会错(回声的残余被认成别的字时认不出;有人恰好复述 AAC 的话会被丢掉),所以只垫底。
 */
object EchoTextFilter {
    sealed interface Verdict {
        data object Keep : Verdict
        data object Drop : Verdict
        data class Trim(val text: String) : Verdict
    }

    const val DROP_RATIO = 0.8
    const val EDGE_TOKENS = 4

    fun judge(heard: String, aacSaid: List<String>): Verdict {
        if (aacSaid.isEmpty() || heard.isBlank()) return Verdict.Keep
        val h = tokens(heard)
        if (h.isEmpty()) return Verdict.Keep
        val a = aacSaid.flatMap { tokens(it) }
        if (a.isEmpty()) return Verdict.Keep
        if (lcs(h.map { it.norm }, a.map { it.norm }) >= DROP_RATIO * h.size) return Verdict.Drop
        val aSet = a.map { it.norm }
        // 开头连着对得上多少
        var head = 0
        while (head < h.size && containsRun(aSet, h.subList(0, head + 1).map { it.norm })) head++
        var tail = 0
        while (tail < h.size - head && containsRun(aSet, h.subList(h.size - tail - 1, h.size).map { it.norm })) tail++
        if (head < EDGE_TOKENS) head = 0
        if (tail < EDGE_TOKENS) tail = 0
        if (head == 0 && tail == 0) return Verdict.Keep
        if (head + tail >= h.size) return Verdict.Drop
        val from = h[head].start
        val to = h[h.size - tail - 1].end
        return Verdict.Trim(heard.substring(from, to).trim())
    }

    /** 一个字(中文)或一个词(英文、数字),带它在原文里的位置 */
    class Token(val norm: String, val start: Int, val end: Int)

    fun tokens(s: String): List<Token> {
        val out = ArrayList<Token>()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            when {
                isCjk(c) -> { out += Token(c.toString(), i, i + 1); i++ }
                c.isLetterOrDigit() -> {
                    var j = i
                    while (j < s.length && (s[j].isLetterOrDigit() || s[j] == '\'') && !isCjk(s[j])) j++
                    out += Token(s.substring(i, j).lowercase().replace("'", ""), i, j)
                    i = j
                }
                else -> i++
            }
        }
        return out
    }

    private fun isCjk(c: Char) = Character.UnicodeScript.of(c.code) == Character.UnicodeScript.HAN

    private fun containsRun(hay: List<String>, run: List<String>): Boolean {
        if (run.isEmpty() || run.size > hay.size) return run.isEmpty()
        outer@ for (i in 0..hay.size - run.size) {
            for (j in run.indices) if (hay[i + j] != run[j]) continue@outer
            return true
        }
        return false
    }

    /** 最长公共子序列的长度(按顺序能找到多少) */
    private fun lcs(a: List<String>, b: List<String>): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        var prev = IntArray(b.size + 1)
        var cur = IntArray(b.size + 1)
        for (x in a) {
            for (j in b.indices) cur[j + 1] = if (x == b[j]) prev[j] + 1 else maxOf(prev[j + 1], cur[j])
            val t = prev; prev = cur; cur = t
        }
        return prev[b.size]
    }
}
