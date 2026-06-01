package com.jetzhu.aac.audio

/**
 * 端侧时长口令解析:把语音识别出的中/英文本解析成毫秒。解析不出返回 null(UI 手动兜底)。
 *
 * 支持(累加,可"一小时三十分"/"one hour thirty minutes"):
 * - 中文:X分钟/X分、X小时/X个小时/钟头、半(个)小时、X刻钟(刻=15min)、X秒;
 *   中文数字 0-99(十/十五/二十/三十五…)与阿拉伯数字都认。
 * - 英文:X minute(s)/min、X hour(s)/hr、half an hour、a/an hour|minute、
 *   quarter (of an) hour、X second(s);英文数字词 zero-ninety-nine 与阿拉伯数字都认。
 *
 * 纯本地、无网络、无依赖。覆盖常见说法;生僻句式返回 null。
 */
object DurationParser {

    private const val SEC = 1_000L
    private const val MIN = 60_000L
    private const val HOUR = 3_600_000L
    private const val MAX = 24 * HOUR

    fun parseMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        var t = raw.lowercase().trim()

        // 固定短语 → 规范成"数字+单位"
        t = t
            .replace("半个小时", "30分").replace("半小时", "30分").replace("半钟头", "30分")
            .replace("一刻钟", "15分").replace("两刻钟", "30分").replace("三刻钟", "45分")
            .replace("half an hour", "30 minutes").replace("half a hour", "30 minutes")
            .replace("half hour", "30 minutes").replace("an hour and a half", "90 minutes")
            .replace("quarter of an hour", "15 minutes").replace("quarter hour", "15 minutes")
            .replace("a quarter", "15 minutes")
            .replace("an hour", "1 hour").replace("a hour", "1 hour")
            .replace("an minute", "1 minute").replace("a minute", "1 minute").replace("a min", "1 min")

        t = enWordsToDigits(t)
        t = zhWordsToDigits(t)

        var total = 0L
        var found = false
        fun add(ms: Long) { total += ms; found = true }

        Regex("""(\d+)\s*刻""").findAll(t).forEach { add(it.groupValues[1].toLong() * 15 * MIN) }
        Regex("""(\d+(?:\.\d+)?)\s*(?:小时|个小时|钟头|hours?|hrs?|h(?![a-z]))""").findAll(t)
            .forEach { add((it.groupValues[1].toDouble() * HOUR).toLong()) }
        Regex("""(\d+)\s*(?:分钟|分|minutes?|mins?|min|m(?![a-z]))""").findAll(t)
            .forEach { add(it.groupValues[1].toLong() * MIN) }
        Regex("""(\d+)\s*(?:秒钟|秒|seconds?|secs?)""").findAll(t)
            .forEach { add(it.groupValues[1].toLong() * SEC) }

        if (!found || total <= 0) return null
        return total.coerceIn(SEC, MAX)
    }

    // ---------- 英文数字词 → 阿拉伯 ----------
    private val EN_ONES = mapOf(
        "zero" to 0, "one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11,
        "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "fifteen" to 15, "sixteen" to 16,
        "seventeen" to 17, "eighteen" to 18, "nineteen" to 19,
    )
    private val EN_TENS = mapOf(
        "twenty" to 20, "thirty" to 30, "forty" to 40, "fifty" to 50,
        "sixty" to 60, "seventy" to 70, "eighty" to 80, "ninety" to 90,
    )

    private fun enWordsToDigits(s: String): String {
        val toks = s.replace("-", " ").split(Regex("\\s+"))
        val out = ArrayList<String>(toks.size)
        var i = 0
        while (i < toks.size) {
            val w = toks[i]
            when {
                w in EN_TENS -> {
                    var v = EN_TENS.getValue(w)
                    val next = toks.getOrNull(i + 1)
                    if (next != null && EN_ONES[next]?.let { it in 1..9 } == true) {
                        v += EN_ONES.getValue(next); i++
                    }
                    out.add(v.toString())
                }
                w in EN_ONES -> out.add(EN_ONES.getValue(w).toString())
                else -> out.add(w)
            }
            i++
        }
        return out.joinToString(" ")
    }

    // ---------- 中文数字词 → 阿拉伯(0-99) ----------
    private val ZH = mapOf(
        '零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
    )

    private fun zhWordsToDigits(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c in ZH || c == '十') {
                var j = i
                while (j < s.length && (s[j] in ZH || s[j] == '十')) j++
                val n = parseZhInt(s.substring(i, j))
                if (n != null) { sb.append(n); i = j; continue }
            }
            sb.append(c); i++
        }
        return sb.toString()
    }

    /** 解析中文数字串(0-99):十/十五/二十/三十五/三。无法解析返回 null。 */
    private fun parseZhInt(r: String): Int? {
        if (r.isEmpty()) return null
        val ten = r.indexOf('十')
        if (ten < 0) return ZH[r[0]]
        val tens = if (ten == 0) 1 else (ZH[r[ten - 1]] ?: return null)
        val ones = if (ten == r.length - 1) 0 else (ZH[r[ten + 1]] ?: 0)
        return tens * 10 + ones
    }
}
