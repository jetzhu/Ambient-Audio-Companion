package com.jetzhu.aac.converse

/**
 * 唤醒词(CONV-18,第一版:在实时转写里找;设计第 7.1 节)。纯逻辑,不碰 Android。
 *
 * - 两边都先归一:不分大小写,去掉空格和标点。表里每一行是一种"识别器会写成的样子",任何一种出现就算叫了。
 * - 同一句话只触发一次:触发之后,直到这句话定稿、在途文字清空(下一句话开始)之前都不再看;另外有一小段冷却。
 * - 叫完接着说的:[stripLeading] 把这一轮开头到唤醒词为止的字去掉,后面的就是第一轮。
 * - [soundAlike] 开着时(默认),写法不一样但读音相近也算:先找一模一样的写法,没有再按读音找。
 *   - 中文的唤醒词(全是汉字,或者能整个切成拼音音节,如 "xiaojia xiaojia"、带声调的 "xiǎojiā xiǎojiā")按音节比([PinyinMatch]):
 *     每个音节只放过常见的近音。
 *   - 别的(没有汉字的)按英文读音键比([SoundKey]):读音键 4 个音以下必须一样,每 5 个音允许差 1 步;一段话里连着的几个词拼起来和唤醒词比。
 *     听到的字里的汉字不参加(汉字转成英文读音键太容易凑上,「附近分店」≈ "Vision Vision"),跨过汉字也不算。
 *   - 汉字和英文词夹着写的唤醒词(如 "小佳 Vision")只认一模一样的写法。
 * - 80% 规则(jet 2026-12-12 定的):至少要听到唤醒词 ⌈80%⌉ 的音节 / 词,按顺序连着,缺的只能在两头。
 *   4 个音节(或 4 个词以下)一个都不能少;6 个音节的少头或尾的 1 个也算("xiaojia xiaojia xiao" 算叫了 "xiaojia xiaojia xiaojia")。
 *   读音相近关着时也照这条:少的那一段每个音节 / 词都要写法一样。对上的每个音节 / 词写法都一样时,不算"读音相近"。
 * - 几种对法重叠时(「大家小佳小佳小佳」里「家小佳小佳」和「小佳小佳小佳」都对得上),取对上音节 / 词多的,
 *   免得剥掉唤醒词时留下半截;一样多取开始得早的。
 * - [legacy] = 2026-12-12 之前的按读音比(中文也走英文读音键,1 个词起就比):只给 debug 动作 stt_file 前后对比用。
 */
class HotWord(
    spellings: List<String>,
    private val cooldownMs: Long = COOLDOWN_MS,
    private val soundAlike: Boolean = true,
    private val legacy: Boolean = false,
) {
    private val forms: List<String> = spellings.map { normalize(it).text }.filter { it.length >= 2 }.distinct()
    private val longSpellings: List<String> = spellings.filter { normalize(it).text.length >= 2 }
    private val soundSpellings: List<String> = if (!soundAlike) emptyList() else longSpellings

    /** 老的:每种写法的读音键和词数(读音键太短的不参加:比不出什么来,只会误触发) */
    private val legacyForms: List<Pair<String, Int>> = if (!legacy) emptyList() else soundSpellings
        .map { sp -> SoundKey.words(sp).let { ws -> ws.joinToString("") { it.key } to ws.size } }
        .filter { it.first.length >= 3 }.distinct()

    /** 唤醒词的一个音节 / 词:[sound] = 拼音或英文读音键,[w] = 写出来的样子(比"写法一样") */
    private data class Part(val sound: String, val w: String)

    /** 中文的写法:各音节。只有一个音节的不按读音比(太容易误触发) */
    private val pinyinForms: List<List<Part>> = if (legacy) emptyList() else longSpellings
        .mapNotNull { PinyinMatch.hotWord(it) }.filter { it.size >= 2 }
        .map { ss -> ss.map { Part(it.s!!, it.w) } }.distinct()

    /** 英文的写法(没有汉字的):每个词的读音键和写法 */
    private val englishForms: List<List<Part>> = if (legacy) emptyList() else longSpellings
        .filter { sp -> PinyinMatch.hotWord(sp) == null && sp.none { PinyinMatch.isHan(it) } }
        .map { sp -> SoundKey.words(sp).map { Part(it.key, wordOf(sp, it)) } }.distinct()

    /** 上一次 [onText] 触发时找到的(看是不是按读音算上的) */
    var lastMatch: Match? = null
        private set

    /** 找到的唤醒词:原文里的 [start]..[end](不含),是不是按读音才算上的 */
    data class Match(val end: Int, val bySound: Boolean, val start: Int) {
        /** 原文里对上的那几个字(只给界面显示,不写日志) */
        fun heard(text: String): String = text.substring(start.coerceIn(0, text.length), end.coerceIn(0, text.length))
    }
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
        exact(text)?.let { return it }
        if (legacy) return legacyBySound(text)
        return pick(byPinyin(text) + byEnglish(text))
    }

    /** 一个对上的候选:[k] = 对上了唤醒词的几个音节 / 词 */
    private class Cand(val m: Match, val k: Int)

    /**
     * 从候选里挑一个:从开始得最早的起,和它重叠的(开始在它结束之前)里取对上音节 / 词多的(一样多留先开始的),
     * 免得「大家小佳小佳小佳」只认了「家小佳小佳」、剥掉唤醒词时留下「小佳」
     */
    private fun pick(cands: List<Cand>): Match? {
        if (cands.isEmpty()) return null
        val sorted = cands.sortedWith(compareBy<Cand>({ it.m.start }, { -it.k }, { -it.m.end }))
        var best = sorted[0]
        for (c in sorted) {
            if (c.m.start >= best.m.end) break
            if (c.k > best.k) best = c
        }
        return best.m
    }

    /**
     * 中文:从每个音节起,先试唤醒词的全部音节,再少一个……少到 ⌈80%⌉ 为止(少的只能在两头)。
     * 读音相近开着时每个音节都要读音相近([PinyinMatch.near]),关着时每个音节写法都要一样;
     * 写法都一样的不算"读音相近"(「小佳小佳小」对 "小佳小佳小佳")。不是音节的(英文词、数字)隔开,对不上。
     */
    private fun byPinyin(text: String): List<Cand> {
        if (pinyinForms.isEmpty()) return emptyList()
        val syl = PinyinMatch.syllables(text)
        val out = ArrayList<Cand>()
        for (hot in pinyinForms) {
            val n = hot.size
            val need = PinyinMatch.need(n)
            starts@ for (i in syl.indices) {
                if (syl[i].s == null) continue
                for (k in minOf(n, syl.size - i) downTo need) {
                    for (o in 0..n - k) {
                        val same = (0 until k).all { t -> syl[i + t].s != null && syl[i + t].w == hot[o + t].w }
                        if (same || soundAlike && (0 until k).all { t -> syl[i + t].s?.let { PinyinMatch.near(it, hot[o + t].sound) } == true }) {
                            out.add(Cand(Match(syl[i + k - 1].end, bySound = !same, start = syl[i].start), k))
                            continue@starts
                        }
                    }
                }
            }
        }
        return out
    }

    /**
     * 英文:连着的几个词拼起来,和唤醒词(或者它两头少几个词的一段,至少 ⌈80%⌉ 个词)的读音键差得够少就算;
     * 拼起来的词数至少 ⌈80%⌉,最多比那一段多 1 个(识别器有时把一个词拆开写)。不从不出声的词("he")开始。
     * 听到的汉字不参加:不从汉字开始,跨过汉字也不算(汉字转成英文读音键太容易凑上)。
     * 那一段每个词写法都一样的(读音相近关着时只认这种)不算"读音相近"。
     */
    private fun byEnglish(text: String): List<Cand> {
        if (englishForms.isEmpty()) return emptyList()
        val words = SoundKey.words(text)
        val han = BooleanArray(words.size) { PinyinMatch.isHan(text[words[it].start]) }
        val ws = words.map { wordOf(text, it) }
        val out = ArrayList<Cand>()
        for (hot in englishForms) {
            val n = hot.size
            val need = PinyinMatch.need(n)
            for (m in n downTo need) for (o in 0..n - m) {
                val key = hot.subList(o, o + m).joinToString("") { it.sound }
                val allowed = SoundKey.allowedEdits(key.length)
                for (i in words.indices) {
                    if (han[i]) continue
                    if (i + m <= words.size && (0 until m).all { t -> !han[i + t] && ws[i + t] == hot[o + t].w }) {
                        out.add(Cand(Match(words[i + m - 1].end, bySound = false, start = words[i].start), m))
                        continue
                    }
                    // 读音键太短的不按读音比:比不出什么来,只会误触发
                    if (!soundAlike || key.length < 3 || words[i].key.isEmpty()) continue
                    val sb = StringBuilder()
                    for (j in i until minOf(words.size, i + m + 1)) {
                        if (han[j]) break
                        sb.append(words[j].key)
                        if (j - i + 1 < need) continue
                        if (sb.length < key.length - allowed) continue
                        if (sb.length > key.length + allowed) break
                        if (SoundKey.distance(sb.toString(), key) <= allowed) {
                            out.add(Cand(Match(words[j].end, bySound = true, start = words[i].start), m))
                            break
                        }
                    }
                }
            }
        }
        return out
    }

    /** 2026-12-12 之前的按读音找:连着的 1 到(唤醒词词数 + 1)个词拼起来,和某种写法的读音键差得够少就算;取结束得最早的 */
    private fun legacyBySound(text: String): Match? {
        if (legacyForms.isEmpty()) return null
        val words = SoundKey.words(text)
        var best: Match? = null
        for ((key, n) in legacyForms) {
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
                        if (best == null || end < best.end) best = Match(end, bySound = true, start = words[i].start)
                        break
                    }
                }
            }
        }
        return best
    }

    private fun exact(text: String): Match? {
        val n = normalize(text)
        var best: Match? = null
        for (f in forms) {
            val i = n.text.indexOf(f)
            if (i >= 0) {
                val end = n.origin[i + f.length - 1] + 1
                if (best == null || end < best.end) best = Match(end, bySound = false, start = n.origin[i])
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
         * 默认的表:"xiaojia xiaojia"(jet 2026-12-17 定的)。
         * 是拼音写的中文唤醒词,按音节比([PinyinMatch]):识别器写成「小佳小佳」「晓家晓家」、带声调的 "xiǎojiā xiǎojiā" 都算
         * (汉字的写法靠"读音相近也算",那个开关默认开;关掉就只认 "xiaojia xiaojia" 这种写法,要认汉字得把汉字写法加进表)。
         * 4 个音节一个都不能少,单独一个「小佳」不算。
         * 只是没改过唤醒词表的人的默认:设置里改过(或在「试一试」里加过写法)的,存下的表照旧用。
         * 历史:原来是 "EA Vision";2026-12-12 jet 改成 "Vision Vision"(Pixel 上实测,喇叭放的和 jet 自己说的 "EA Vision",
         * 识别器多半认不出 "EA",写成 "ANY VISION"、"A VISION" 或者干脆没有,要叫好几次才中);2026-12-17 改成现在的。
         * 写法都先归一(不分大小写、去掉空格和标点)。设置里可以改这张表(比如加回 "Vision Vision")。
         */
        val DEFAULT: List<String> = listOf("xiaojia xiaojia")

        /** 一个词的写法(归一后的) */
        private fun wordOf(text: String, w: SoundKey.Word): String = normalize(text.substring(w.start, w.end)).text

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
