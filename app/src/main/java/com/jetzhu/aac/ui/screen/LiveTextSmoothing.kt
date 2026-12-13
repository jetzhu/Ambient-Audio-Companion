package com.jetzhu.aac.ui.screen

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

/**
 * 时间线上「灰色实时行 → 定稿段」过渡用到的纯计算(不碰界面,可单测)。
 *
 * 实时行定稿时为什么会跳(2026-12-12 jet 反馈):
 * 1. 录音服务先把实时行换成剩下的半句,定稿段要等写库、Room 再查一遍才出来 —— 中间几十到几百毫秒
 *    那截话从屏幕上消失,列表在底部被拉下来一截,段出来后又被顶回去。→ [LiveText.finalizedPrefix] 认出
 *    "定稿出去了一截",界面先接着显示这一截(影子),等定稿段真的到了([LiveText.coveredBy])同一帧换过去。
 * 2. 定稿段加了标点(中文的全角，。各占一个字宽),比实时行宽一些 → 折行位置变、高度变。
 *    → [LiveDensity] 按每次定稿实测的宽度差,估"实时行每个字该多留多少字距",让两者占的宽度差不多。
 */
internal object LiveText {

    /** 只留字母、数字(小写):比较时不管标点、空格和大小写(标点模型会加标点、改空格)。 */
    fun norm(s: String): String = buildString(s.length) {
        for (c in s) if (c.isLetterOrDigit()) append(c.lowercaseChar())
    }

    /** 中文为主(汉字占字母类字符的两成以上,和定稿时标点归一化的判断一样)。 */
    fun isCjk(s: String): Boolean {
        var cjk = 0
        var letters = 0
        for (c in s) {
            if (c.isLetter()) letters++
            if (c.code in 0x4E00..0x9FFF) cjk++
        }
        return letters > 0 && cjk * 5 >= letters
    }

    /**
     * 实时行从 [old] 变成 [new] 时,是不是前面有一截定稿出去了。
     * 是 → 返回 [old] 里定稿出去的那一截(原样,带着它后面的空格);不是 → null。
     *
     * 定稿的两种样子:
     * - [new] 是空的:整行定稿(没有标点模型时按停顿出段;停止录音时收尾);
     * - [new] 接着 [old] 的后半截:标点模式下前面的整句定稿,最后一句留在实时行。
     * 普通的生长([new] 以 [old] 开头)、改尾巴的修正、变长,都不算。
     */
    fun finalizedPrefix(old: String, new: String): String? {
        val no = norm(old)
        if (no.isEmpty()) return null
        val nn = norm(new)
        if (nn.isEmpty()) return old
        if (nn.length >= no.length) return null
        // 找 old 最长的一截尾巴,new 以它开头(new 可能已经又长出几个字)。
        // 切点至少在第 MIN_CUT 个字之后:一截定稿至少是几个字,防把"改了开头一个字"的修正当成定稿
        for (i in maxOf(MIN_CUT, no.length - nn.length) until no.length) {
            val tail = no.length - i
            if (tail < minOf(MIN_OVERLAP, nn.length)) break
            if (no.regionMatches(i, nn, 0, tail)) return old.substring(0, rawIndexOf(old, i))
        }
        return null
    }

    /** [s] 里第 [normIndex] 个字母数字字符的原始下标(下标前面的标点、空格都归前一截)。 */
    private fun rawIndexOf(s: String, normIndex: Int): Int {
        var n = 0
        for ((k, c) in s.withIndex()) {
            if (c.isLetterOrDigit()) {
                if (n == normIndex) return k
                n++
            }
        }
        return s.length
    }

    /**
     * 新到的定稿段([finals])是不是已经接住了影子 [ghost]:字母数字的数目够影子的七成就算
     * (定稿时可能被回声过滤剪掉几个字,不要求一模一样)。
     */
    fun coveredBy(ghost: String, finals: List<String>): Boolean {
        val need = norm(ghost).length
        if (need == 0) return true
        val got = finals.sumOf { norm(it).length }
        return got * 10 >= need * 7
    }

    /**
     * 定稿段和影子是不是同一段话(字母数字一模一样,不管标点、空格、大小写)。
     * 只有一样时宽度差才全是标点带来的,能拿来估字距;云端换了说法、回声过滤剪了几个字、
     * 段里还带着别的话时都不一样 —— 那次不量,免得离群样本把字距拽松。
     */
    fun sameWords(ghost: String, finals: List<String>): Boolean {
        val g = norm(ghost)
        return g.isNotEmpty() && g == finals.joinToString("") { norm(it) }
    }

    /**
     * 把两截实时文字接起来:接缝两边都是拉丁字母这类(不是汉字、不是空白)时中间补一个空格。
     * 整行定稿的影子末尾没有空格,接下一句英文时不补就粘成 "worldhow"。
     */
    fun join(a: String, b: String): String {
        if (a.isEmpty()) return b
        if (b.isEmpty()) return a
        val x = a.last()
        val y = b.first()
        val space = !x.isWhitespace() && !y.isWhitespace() && !isCjkChar(x) && !isCjkChar(y)
        return if (space) "$a $b" else a + b
    }

    private fun isCjkChar(c: Char) = c.code in 0x4E00..0x9FFF

    private const val MIN_CUT = 2
    private const val MIN_OVERLAP = 2
}

/**
 * 实时行该加多少字距(em),让它和定稿后的文字一样"松":按语言分两类(中文 / 拉丁字母)各记一个滑动平均。
 *
 * 每次定稿量一次:同一段话,实时行(不加字距)排成一行有多宽 vs 定稿段(加了标点)排成一行有多宽,
 * 差值摊到实时行的每个字上 = 这一次的样本(em)。只记宽度和字数,不记文字。只在内存里,进程重启回到初值。
 *
 * 初值来自 2026-12-12 模拟器上用真标点模型量的(ui_feed 调试动作):中文每次 0.093 em 上下(大约每十个字一个全角标点);
 * 英文只多几个逗号句号,0.003~0.006 em。
 */
internal class LiveDensity(
    seedCjkEm: Float = SEED_CJK_EM,
    seedLatinEm: Float = SEED_LATIN_EM,
    private val alpha: Float = 0.3f,
) {
    private var cjkEm = seedCjkEm
    private var latinEm = seedLatinEm

    /** 现在实时行该用的字距(em),已夹在合理范围里。 */
    fun spacingEm(cjk: Boolean): Float =
        if (cjk) cjkEm.coerceIn(0f, MAX_CJK_EM) else latinEm.coerceIn(0f, MAX_LATIN_EM)

    /**
     * 记一次定稿的实测。
     * @param interimWidthPx 定稿出去的那截实时文字,不加字距排成一行的宽度
     * @param finalWidthPx 接住它的定稿段各自排成一行的宽度之和
     * @param chars 那截实时文字的字符数(字距按字符加,空格也算)
     * @param fontPx 字号(px),把像素换成 em
     * @return 这一次的样本(em);数据不可用(太短、量不出宽度)时 null,不改平均
     */
    fun record(cjk: Boolean, interimWidthPx: Float, finalWidthPx: Float, chars: Int, fontPx: Float): Float? {
        if (chars < MIN_CHARS || fontPx <= 0f || interimWidthPx <= 0f || finalWidthPx <= 0f) return null
        // 单次样本夹一下:回声过滤剪掉半句、云端换了说法这类离群的,不让它一下把平均拽歪
        val sample = ((finalWidthPx - interimWidthPx) / (chars * fontPx)).coerceIn(MIN_SAMPLE_EM, MAX_SAMPLE_EM)
        if (cjk) cjkEm += alpha * (sample - cjkEm) else latinEm += alpha * (sample - latinEm)
        return sample
    }

    companion object {
        const val SEED_CJK_EM = 0.09f
        const val SEED_LATIN_EM = 0.006f
        /** 字距上限:中文 0.25 em 以上就散得不像一句话了;英文字母加字距更显眼,封得更低 */
        const val MAX_CJK_EM = 0.25f
        const val MAX_LATIN_EM = 0.08f
        private const val MIN_SAMPLE_EM = -0.1f
        private const val MAX_SAMPLE_EM = 0.4f
        private const val MIN_CHARS = 4
    }
}

/** 全进程一份:定稿平滑的开关(调试动作 ui_smooth 可关,对比前后)和字距估计。 */
internal object TimelineSmoothing {
    /** false = 老样子(斜体、不留影子、不加字距、不缓动),给前后对比用。是 Compose 状态:一改时间线就重画 */
    var enabled: Boolean by androidx.compose.runtime.mutableStateOf(true)
    val density = LiveDensity()
}
