package com.jetzhu.aac.converse

/**
 * 唤醒词(CONV-18,第一版:在实时转写里找;设计第 7.1 节)。纯逻辑,不碰 Android。
 *
 * - 两边都先归一:不分大小写,去掉空格和标点。表里每一行是一种"识别器会写成的样子",任何一种出现就算叫了。
 * - 同一句话只触发一次:触发之后,直到这句话定稿、在途文字清空(下一句话开始)之前都不再看;另外有一小段冷却。
 * - 叫完接着说的:[stripLeading] 把这一轮开头到唤醒词为止的字去掉,后面的就是第一轮。
 */
class HotWord(spellings: List<String>, private val cooldownMs: Long = COOLDOWN_MS) {
    private val forms: List<String> = spellings.map { normalize(it).text }.filter { it.length >= 2 }.distinct()
    private var firedThisUtterance = false
    private var lastFireAt = Long.MIN_VALUE / 2

    val isEmpty: Boolean get() = forms.isEmpty()

    /**
     * 新的一段文字。[final] = 这一句定稿了。返回 true = 这一刻叫了唤醒词(调用方去开始对话)。
     */
    fun onText(text: String, final: Boolean, atMs: Long): Boolean {
        if (forms.isEmpty()) return false
        if (text.isBlank()) { if (!final) firedThisUtterance = false; return false }
        val hit = !firedThisUtterance && atMs - lastFireAt >= cooldownMs && find(text) != null
        if (hit) { firedThisUtterance = true; lastFireAt = atMs }
        if (final) firedThisUtterance = false
        return hit
    }

    /** 唤醒词在 [text] 里的位置:原文里 [结束位置](不含);没有返回 null */
    fun find(text: String): Int? {
        val n = normalize(text)
        var best: Int? = null
        for (f in forms) {
            val i = n.text.indexOf(f)
            if (i >= 0) {
                val end = n.origin[i + f.length - 1] + 1
                if (best == null || end < best) best = end
            }
        }
        return best
    }

    /** 去掉开头到唤醒词为止的字(唤醒词后面的话是第一轮);没有唤醒词原样返回 */
    fun stripLeading(text: String): String {
        val end = find(text) ?: return text
        return text.substring(end).trimStart(' ', ',', ',', '.', '。', '、', '!', '!', '?', '?', ':', ':', ';', ';', '-', '—')
    }

    /** 归一后的文字,和每个字在原文里的位置 */
    class Normalized(val text: String, val origin: IntArray)

    companion object {
        const val COOLDOWN_MS = 3_000L

        /**
         * 默认的表:"Vision Vision"(jet 2026-12-12 定的,原来是 "EA Vision")。
         * 换的原因:Pixel 上实测,喇叭放的和 jet 自己说的 "EA Vision",识别器多半认不出 "EA"(写成 "ANY VISION"、"A VISION"
         * 或者干脆没有),要叫好几次才中;"Vision" 本身认得出来。两个词连说在日常话里很少见,单独一个 "VISION" 不算。
         * 写法都先归一(不分大小写、去掉空格和标点),"VISION, VISION"、"VISIONVISION" 都算。设置里可以改这张表(比如加回 "EA Vision")。
         */
        val DEFAULT: List<String> = listOf("Vision Vision")

        fun normalize(s: String): Normalized {
            val sb = StringBuilder(s.length)
            val origin = IntArray(s.length)
            for ((i, c) in s.withIndex()) {
                if (c.isLetterOrDigit()) {
                    origin[sb.length] = i
                    sb.append(c.lowercaseChar())
                }
            }
            return Normalized(sb.toString(), origin.copyOf(sb.length))
        }

        /** 设置里存的表:一行一种写法 */
        fun parse(lines: String): List<String> = lines.lines().map { it.trim() }.filter { it.isNotEmpty() }
    }
}
