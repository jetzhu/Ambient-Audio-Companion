package com.jetzhu.aac.converse

/**
 * 唤醒词(CONV-18,第一版:在实时转写里找;设计第 7.1 节)。纯逻辑,不碰 Android。
 *
 * - 两边都先归一:不分大小写,去掉空格和标点。表里每一行是一种"识别器会写成的样子",任何一种出现就算叫了。
 * - 同一句话只触发一次:触发之后,直到这句话定稿、在途文字清空(下一句话开始)之前都不再看;另外有一小段冷却。
 * - 叫完接着说的:[stripLeading] 把这一轮开头到唤醒词为止的字去掉,后面的就是第一轮。
 * - [soundAlike] 开着时(默认),写法不一样但读音相近也算([SoundKey]):先找一模一样的写法,没有再按读音找。
 *   读音键 4 个音以下必须一样,每 5 个音允许差 1 步;一段话里连着的几个词拼起来和唤醒词比。
 */
class HotWord(spellings: List<String>, private val cooldownMs: Long = COOLDOWN_MS, private val soundAlike: Boolean = true) {
    private val forms: List<String> = spellings.map { normalize(it).text }.filter { it.length >= 2 }.distinct()
    /** 每种写法的读音键和词数(读音键太短的不参加:比不出什么来,只会误触发) */
    private val soundForms: List<Pair<String, Int>> = if (!soundAlike) emptyList() else spellings
        .filter { normalize(it).text.length >= 2 }
        .map { sp -> SoundKey.words(sp).let { ws -> ws.joinToString("") { it.key } to ws.size } }
        .filter { it.first.length >= 3 }.distinct()

    /** 上一次 [onText] 触发时找到的(看是不是按读音算上的) */
    var lastMatch: Match? = null
        private set

    /** 找到的唤醒词:原文里的结束位置(不含),是不是按读音才算上的 */
    data class Match(val end: Int, val bySound: Boolean)
    private var firedThisUtterance = false
    private var lastFireAt = Long.MIN_VALUE / 2

    val isEmpty: Boolean get() = forms.isEmpty()

    /**
     * 新的一段文字。[final] = 这一句定稿了。返回 true = 这一刻叫了唤醒词(调用方去开始对话)。
     */
    fun onText(text: String, final: Boolean, atMs: Long): Boolean {
        if (forms.isEmpty()) return false
        if (text.isBlank()) { if (!final) firedThisUtterance = false; return false }
        val m = if (!firedThisUtterance && atMs - lastFireAt >= cooldownMs) match(text) else null
        val hit = m != null
        if (hit) { firedThisUtterance = true; lastFireAt = atMs; lastMatch = m }
        if (final) firedThisUtterance = false
        return hit
    }

    /** 唤醒词在 [text] 里的位置:原文里 [结束位置](不含);没有返回 null。先找一模一样的写法,再按读音 */
    fun find(text: String): Int? = match(text)?.end

    fun match(text: String): Match? {
        exact(text)?.let { return Match(it, bySound = false) }
        return bySound(text)?.let { Match(it, bySound = true) }
    }

    /** 按读音找:连着的 1 到(唤醒词词数 + 1)个词拼起来,和某种写法的读音键差得够少就算;取结束得最早的 */
    private fun bySound(text: String): Int? {
        if (soundForms.isEmpty()) return null
        val words = SoundKey.words(text)
        var best: Int? = null
        for ((key, n) in soundForms) {
            val allowed = SoundKey.allowedEdits(key.length)
            for (i in words.indices) {
                if (words[i].key.isEmpty()) continue   // 不从不出声的词("he")开始
                val sb = StringBuilder()
                for (j in i until minOf(words.size, i + n + 1)) {
                    sb.append(words[j].key)
                    if (sb.length < key.length - allowed) continue
                    if (sb.length > key.length + allowed) break
                    if (SoundKey.distance(sb.toString(), key) <= allowed) {
                        val end = words[j].end
                        if (best == null || end < best) best = end
                        break
                    }
                }
            }
        }
        return best
    }

    private fun exact(text: String): Int? {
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
