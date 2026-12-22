package com.jetzhu.aac.ui.text

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * 双指缩放文字用到的纯计算(不碰界面,可单测):量化、夹范围、100% 的"卡一下"、手指张开多少、锚点位置。
 */
object ReadingZoomMath {

    /** 量化到 5% 一档,再夹到 [ReadingText.MIN]..[ReadingText.MAX]。浮点误差也去掉(1.2000001 → 1.2) */
    fun quantize(s: Float): Float {
        if (s.isNaN()) return ReadingText.DEFAULT
        val steps = (s / ReadingText.STEP).roundToInt()
        val q = steps * ReadingText.STEP
        // 再按百分比取整一次:0.05 × 23 在浮点里是 1.1500001
        return (q * 100f).roundToInt().coerceIn(pct(ReadingText.MIN), pct(ReadingText.MAX)) / 100f
    }

    fun percent(s: Float): Int = (s * 100f).roundToInt()

    private fun pct(s: Float) = (s * 100f).roundToInt()

    /** 几根手指的中心(只算按着的) */
    fun centroid(xs: FloatArray, ys: FloatArray): Pair<Float, Float> {
        var x = 0f
        var y = 0f
        for (i in xs.indices) { x += xs[i]; y += ys[i] }
        return x / xs.size to y / ys.size
    }

    /** 手指张开多少:各手指到中心的平均距离(两根手指时 = 两指间距的一半)。两次的比值就是这一下放大了多少 */
    fun spread(xs: FloatArray, ys: FloatArray): Float {
        val (cx, cy) = centroid(xs, ys)
        var d = 0f
        for (i in xs.indices) {
            val dx = xs[i] - cx
            val dy = ys[i] - cy
            d += sqrt(dx * dx + dy * dy)
        }
        return d / xs.size
    }

    /**
     * 锚点那一行里手指落在哪儿(0 = 行顶,1 = 行底)。字变大以后,同一个字所在的行按这个比例对回手指下面 ——
     * 手指按在一行的下半截,放大后还是这一行的下半截在手指下面。
     */
    fun fractionIn(y: Float, top: Float, bottom: Float): Float =
        if (bottom - top <= 0f) 0f else ((y - top) / (bottom - top)).coerceIn(0f, 1f)

    /** [fractionIn] 的反过来:按比例在行里找回那个点 */
    fun pointIn(top: Float, bottom: Float, frac: Float): Float = top + (bottom - top) * frac

    /**
     * 要滚多少才能把锚点挪回目标(都是窗口坐标,像素)。正数 = 内容往上走(列表往后滚)。
     * 差不到半个像素就不动,免得来回抖。
     */
    fun correction(anchorY: Float, targetY: Float): Float {
        val d = anchorY - targetY
        return if (abs(d) < 0.5f) 0f else d
    }

    /**
     * 要滚 [wanted] 像素、实际只滚了 [used](列表到头了):还差多少(带正负)。
     * 正数 = 往后滚不够(到底了,要在末尾垫空白);负数 = 往前滚不够(到顶了,要在开头垫空白)。
     * 差不到半个像素不算(浮点误差)。
     */
    fun shortfall(wanted: Float, used: Float): Float {
        val short = wanted - used
        return when {
            wanted > 0f && short > 0.5f -> short
            wanted < 0f && short < -0.5f -> short
            else -> 0f
        }
    }

    /**
     * 列表开头 / 末尾临时垫的空白里,有多少现在在屏幕上(像素,0..[slack])。
     * [hiddenPx] = 那一头在屏幕外面的量:开头是滚过去的量,末尾是还能往后滚的量(都可能比空白本身大)。
     * 看不见的那一截随时能去掉,画面不动;看得见的去掉,内容就会挪。
     */
    fun visiblePart(slack: Float, hiddenPx: Float): Float = (slack - hiddenPx).coerceIn(0f, slack.coerceAtLeast(0f))

    /** 两次之间这一下要不要震一下:到 100%(从别的大小过来)轻轻一下;碰到上下限一下 */
    enum class Tick { NONE, DEFAULT, LIMIT }

    fun tick(before: Float, after: Float): Tick = when {
        after == before -> Tick.NONE
        after == ReadingText.DEFAULT -> Tick.DEFAULT
        after == ReadingText.MIN || after == ReadingText.MAX -> Tick.LIMIT
        else -> Tick.NONE
    }
}

/**
 * 一次捏合里的倍数:手指张开 / 合拢多少就乘多少(对数空间里累加),量化成 5% 一档。
 *
 * 100% 有个"卡口"([detentLn]):倍数从别的大小经过 100% 时停在 100%(不管一下越过多少),手指要再多挪一截才离开 ——
 * 想回到正常大小时很好停;从 100% 开始捏也要先挪出这一截。往回挪立刻松开(卡口里攒的量往回减)。
 * 到了上下限就停在那里,往回挪马上变小(不在上限外面偷偷攒量)。
 */
class PinchScale(start: Float, private val detentLn: Float = DETENT_LN) {
    private val lnMin = ln(ReadingText.MIN)
    private val lnMax = ln(ReadingText.MAX)

    /** 现在的倍数(对数,没量化) */
    private var v = ln(ReadingZoomMath.quantize(start))
    /** 停在 100% 的卡口里时,手指已经往外推了多少(对数,带正负) */
    private var push = 0f
    private var held = abs(v) < 1e-4f

    init { if (held) v = 0f }

    /** 现在的量化倍数 */
    val value: Float get() = ReadingZoomMath.quantize(exp(v))

    /**
     * 手指张开比上一次多了 [ratio] 倍(> 1 张开,< 1 合拢)。返回新的量化倍数。
     */
    fun onSpread(ratio: Float): Float {
        if (ratio <= 0f || ratio.isNaN() || ratio.isInfinite()) return value
        val delta = ln(ratio)
        if (held) {
            push += delta
            leaveDetentIfPushed()
        } else {
            val nv = v + delta
            if ((v > 0f && nv <= 0f) || (v < 0f && nv >= 0f)) {
                // 经过 100%:停在这里,越过去的那一截不算,要再挪满一个卡口宽才离开。
                // 一下越过很多(手指快、两次事件隔得久)也一样先停、震一下 —— 以前把越过的量记进卡口,
                // 一次越过超过卡口宽就直接跳过 100%,既不停也不震
                held = true
                push = 0f
                v = 0f
            } else {
                v = nv
            }
        }
        v = v.coerceIn(lnMin, lnMax)
        return value
    }

    private fun leaveDetentIfPushed() {
        if (push > detentLn) { v = push - detentLn; held = false; push = 0f }
        else if (push < -detentLn) { v = push + detentLn; held = false; push = 0f }
    }

    /** 直接设成某个倍数(调试动作走同一条路时用) */
    fun set(s: Float) {
        v = ln(ReadingZoomMath.quantize(s))
        held = abs(v) < 1e-4f
        if (held) v = 0f
        push = 0f
    }

    companion object {
        /** 卡口的宽度:对数 0.04 ≈ 手指间距再多变 4%(加上量化的半档,大约 6.5% 才离开 100%) */
        const val DETENT_LN = 0.04f
    }
}

/**
 * 一次手势的统计,手势完全结束时写一行日志(S8):开始/结束倍数、换了几档、锚点误差(像素)、用时。没有文字。
 *
 * "结束时"是停稳以后的误差:在列表头尾捏时临时垫过空白,手抬起来后看得见的那截空白要收回去(像拉过头弹回来),
 * 文字会跟着挪 —— 这时"结束时"量的是收回以后,另外写出"松手时"的误差和收回了多少。
 */
class ZoomGestureStats(val startScale: Float, val startNs: Long) {
    var endScale = startScale
    var steps = 0
    /** 画出来的那一帧里,锚点那一行离手指中心最远多少(校正之后) */
    var maxErrPx = 0f
    /** 校正之前(新字号刚排好、还没滚)最远多少:看出不校正会跳多少 */
    var maxRawErrPx = 0f
    /** 停稳以后(收完空白)的误差;锚点那一项不在屏幕上了是 null */
    var finalErrPx: Float? = null
    /** 手刚抬起来(最后一次校正后)的误差 */
    var releaseErrPx: Float? = null
    var frames = 0
    /** 真正画的时候(draw 阶段读的布局 = 画出来的样子)量到的最远误差和量了几次 */
    var maxDrawnErrPx = 0f
    var drawSamples = 0
    /** 锚点那一项中途没了、就地换了几次锚点 */
    var reanchors = 0
    /** 锚点那一项被挤出屏幕、按序号估计着滚回来了几次 */
    var broughtBack = 0
    var anchorKind = "无"
    /** 开始时末尾先垫了一屏空白 */
    var slackPreset = false
    /** 预先垫的不够、中途又在末尾加过空白:加完以后总共多高(像素) */
    var maxSlackPx = 0f
    /** 到顶了、中途在开头垫过空白:最多多高(像素) */
    var maxStartSlackPx = 0f
    /** 手抬起来以后收回的、看得见的空白(开头、末尾,像素) */
    var springTopPx = 0f
    var springEndPx = 0f
    /** 收空白的时候又开始了下一次捏(没收完) */
    var springCut = false
    /** 手抬起来的时刻(没记就是写日志的时刻) */
    var liftNs = 0L

    fun onSlack(px: Float) {
        if (px > maxSlackPx) maxSlackPx = px
    }

    fun onStartSlack(px: Float) {
        if (px > maxStartSlackPx) maxStartSlackPx = px
    }

    fun onError(rawPx: Float, drawnPx: Float) {
        frames++
        if (abs(rawPx) > abs(maxRawErrPx)) maxRawErrPx = rawPx
        if (abs(drawnPx) > abs(maxErrPx)) maxErrPx = drawnPx
    }

    fun onDrawn(px: Float) {
        drawSamples++
        if (abs(px) > abs(maxDrawnErrPx)) maxDrawnErrPx = px
    }

    fun onStep(newScale: Float) {
        if (newScale != endScale) { steps++; endScale = newScale }
    }

    fun line(endNs: Long): String {
        val lift = if (liftNs != 0L) liftNs else endNs
        val ms = (lift - startNs) / 1_000_000
        val fin = finalErrPx?.let { "%.1f".format(it) } ?: "-"
        val sprang = springTopPx > 0.5f || springEndPx > 0.5f
        return "双指缩放: ${ReadingZoomMath.percent(startScale)}% → ${ReadingZoomMath.percent(endScale)}%, $steps 档; " +
            "锚点($anchorKind)误差 最大 ${"%.1f".format(maxErrPx)} px(校正前最大 ${"%.1f".format(maxRawErrPx)} px), " +
            "画出来的帧里最大 ${"%.1f".format(maxDrawnErrPx)} px($drawSamples 帧), 结束时 $fin px" +
            (if (sprang) "(松手时 ${releaseErrPx?.let { "%.1f".format(it) } ?: "-"} px, 之后收回看得见的空白 " +
                "顶 ${"%.0f".format(springTopPx)} px / 底 ${"%.0f".format(springEndPx)} px${if (springCut) ", 没收完又捏了" else ""})" else "") +
            "; 量了 $frames 次; " +
            (if (broughtBack > 0) "锚点出屏后滚回 $broughtBack 次; " else "") +
            (if (reanchors > 0) "中途换了 $reanchors 次锚点; " else "") +
            (if (slackPreset) "末尾先垫了一屏; " else "") +
            (if (maxSlackPx > 0f) "到底后末尾垫了最多 ${"%.0f".format(maxSlackPx)} px; " else "") +
            (if (maxStartSlackPx > 0f) "到顶后开头垫了最多 ${"%.0f".format(maxStartSlackPx)} px; " else "") +
            "用时 $ms ms" + (if (sprang && endNs > lift) "(之后收空白 ${(endNs - lift) / 1_000_000} ms)" else "")
    }
}
