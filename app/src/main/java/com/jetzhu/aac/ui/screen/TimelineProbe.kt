package com.jetzhu.aac.ui.screen

import androidx.compose.foundation.lazy.LazyListLayoutInfo
import com.jetzhu.aac.core.Logger
import kotlin.math.abs

/**
 * 量每次「实时行 → 定稿段」过渡有多跳,写一行日志(只有字数和像素,没有文字),
 * 不看屏幕内容也能在手机上比较前后。由时间线的跟随循环每帧喂 [onFrame]。
 *
 * 日志里的几个数:
 * - 实时 a 字 → 定稿 b 字(n 段):定稿出去那截实时文字的字符数,接住它的定稿段的字符数;
 * - 实时行 h1 px → 新行 h2 px:定稿前实时行的高,定稿后(新段 + 剩下的实时行)一共的高;差就是要往上滚的量;
 * - 等段 w ms 期间少显示 m px:录音服务换走实时行到定稿段出来之间,底部那块比定稿前矮了多少(老样子里那截话消失了一下);
 * - 布局跳 j px:不是我们自己滚的、屏幕最上面那一行在一帧里被挪动的最大距离(老样子里实时行先缩、列表被拉下来那一下);
 * - 之后滚动 c px / 每帧最多 m px:段出来以后跟随一共滚了多少,单帧最大一步(越小越顺)。
 */
internal class TimelineProbe {

    private class Window(
        val startNs: Long,
        val smooth: Boolean,
        val ghostChars: Int,
        val interimPx: Int,
    ) {
        var releaseNs = 0L
        var finalChars = 0
        var segs = 0
        var newKeys: Set<Any> = emptySet()
        var newRowsPx = -1
        var maxJump = 0f
        var missingPx = 0
        var scrolled = 0f
        var maxStep = 0f
        var spacingEm = 0f
        var sampleEm: Float? = null
        var waitMs = 0L
    }

    private var win: Window? = null
    private var refKey: Any? = null
    private var refOffset = 0
    private var lastInterimPx = 0

    /** 认出定稿出去了一截(录音服务刚把实时行换短);[ghostChars] = 那一截的字符数。 */
    fun onFinalizeStart(ghostChars: Int, smooth: Boolean) {
        val w = win
        if (w != null && w.releaseNs == 0L) return   // 上一截还没等到段:算在同一个窗口里
        if (w != null) finish(w)
        win = Window(System.nanoTime(), smooth, ghostChars, lastInterimPx)
    }

    /** 定稿段到了、换过去了。 */
    fun onRelease(finalChars: Int, segs: Int, newKeys: Set<Any>) {
        val w = win ?: return
        if (w.releaseNs != 0L) return
        w.releaseNs = System.nanoTime()
        w.waitMs = (w.releaseNs - w.startNs) / 1_000_000
        w.finalChars = finalChars
        w.segs = segs
        w.newKeys = newKeys
    }

    /** 这一次定稿时实时行用的字距,和这一次实测出的样本(见 [LiveDensity.record])。 */
    fun onSample(spacingEm: Float, sampleEm: Float?) {
        val w = win ?: return
        w.spacingEm = spacingEm
        w.sampleEm = sampleEm
    }

    /** 等了太久段也没来(回声过滤丢了、忘掉一段、云端还没回):这一窗作废。 */
    fun onGiveUp() {
        val w = win ?: return
        if (w.releaseNs == 0L) {
            Logger.i(TAG, "定稿过渡[${mode(w)}]: 实时 ${w.ghostChars} 字等了 ${(System.nanoTime() - w.startNs) / 1_000_000} ms 没等到定稿段, 期间少显示 ${w.missingPx} px")
            win = null
        }
    }

    /**
     * 每帧调一次。[lastStepPx] = 上一帧跟随自己滚的距离(列表内容因此上移这么多,不算"跳");
     * [following] = false 时用户在手动看,不量。
     */
    fun onFrame(info: LazyListLayoutInfo, lastStepPx: Float, following: Boolean) {
        val items = info.visibleItemsInfo
        val interimPx = items.firstOrNull { it.key == INTERIM_KEY }?.size ?: 0
        val first = items.firstOrNull()
        val w = win
        // 还在等段:底部那块(实时行)比定稿前矮了多少 = 屏幕上暂时少了的那截话
        if (w != null && w.releaseNs == 0L) w.missingPx = maxOf(w.missingPx, w.interimPx - interimPx)
        if (interimPx > 0) lastInterimPx = interimPx
        if (w != null && following && first != null && first.key == refKey) {
            // 自己往上滚 s → 这一行的 offset 少 s;剩下的挪动就是布局自己变出来的
            val jump = (first.offset - refOffset) + lastStepPx
            if (abs(jump) > abs(w.maxJump)) w.maxJump = jump
        }
        refKey = first?.key
        refOffset = first?.offset ?: 0
        if (w == null) return
        if (following && w.releaseNs != 0L) {
            w.scrolled += lastStepPx
            if (lastStepPx > w.maxStep) w.maxStep = lastStepPx
        }
        if (w.releaseNs != 0L && w.newRowsPx < 0) {
            val newOnes = items.filter { it.key in w.newKeys }
            if (newOnes.isNotEmpty()) {
                val top = newOnes.minOf { it.offset }
                val bottom = items.filter { it.key in w.newKeys || it.key == INTERIM_KEY }.maxOf { it.offset + it.size }
                w.newRowsPx = bottom - top
            }
        }
        val now = System.nanoTime()
        if (w.releaseNs != 0L && now - w.releaseNs > WINDOW_AFTER_NS) finish(w)
        else if (w.releaseNs == 0L && now - w.startNs > WINDOW_MAX_NS) onGiveUp()
    }

    private fun finish(w: Window) {
        win = null
        val sample = w.sampleEm?.let { " (这次实测 ${"%.3f".format(it)})" } ?: ""
        Logger.i(
            TAG,
            "定稿过渡[${mode(w)}]: 实时 ${w.ghostChars} 字 → 定稿 ${w.finalChars} 字(${w.segs} 段); " +
                "实时行 ${w.interimPx} px → 新行 ${w.newRowsPx} px; 等段 ${w.waitMs} ms 期间少显示 ${w.missingPx} px; " +
                "布局跳 ${w.maxJump.toInt()} px; 之后滚动 ${w.scrolled.toInt()} px / 每帧最多 ${"%.1f".format(w.maxStep)} px; " +
                "字距 ${"%.3f".format(w.spacingEm)} em$sample",
        )
    }

    private fun mode(w: Window) = if (w.smooth) "新" else "旧"

    companion object {
        private const val TAG = "Timeline"
        const val INTERIM_KEY = "__interim__"
        /** 段到了之后再看这么久(跟随把多出来的高度滚完) */
        private const val WINDOW_AFTER_NS = 1_200_000_000L
        private const val WINDOW_MAX_NS = 4_000_000_000L
    }
}
