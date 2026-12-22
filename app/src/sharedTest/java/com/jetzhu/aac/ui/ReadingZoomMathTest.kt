package com.jetzhu.aac.ui

import com.jetzhu.aac.ui.text.PinchScale
import com.jetzhu.aac.ui.text.ReadingText
import com.jetzhu.aac.ui.text.ReadingZoomMath
import com.jetzhu.aac.ui.text.ZoomGestureStats
import com.jetzhu.aac.ui.text.scaledBy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.exp
import kotlin.math.sqrt

/** 双指缩放文字的纯计算(2026-12-22):量化、夹范围、100% 的卡口、手指张开多少、锚点、日志那一行。 */
class ReadingZoomMathTest {

    @Test
    fun quantize_snaps_to_five_percent_and_clamps() {
        assertEquals(1.2f, ReadingZoomMath.quantize(1.2f), 0f)
        assertEquals(1.15f, ReadingZoomMath.quantize(0.05f * 23), 0f)   // 浮点 1.1500001 也是 1.15
        assertEquals(1.2f, ReadingZoomMath.quantize(1.224f), 0f)
        assertEquals(1.25f, ReadingZoomMath.quantize(1.226f), 0f)
        assertEquals(ReadingText.MIN, ReadingZoomMath.quantize(0.1f), 0f)
        assertEquals(ReadingText.MAX, ReadingZoomMath.quantize(9f), 0f)
        assertEquals(ReadingText.DEFAULT, ReadingZoomMath.quantize(Float.NaN), 0f)
        assertEquals(120, ReadingZoomMath.percent(1.2f))
        assertEquals(75, ReadingZoomMath.percent(ReadingText.MIN))
        assertEquals(250, ReadingZoomMath.percent(ReadingText.MAX))
    }

    @Test
    fun every_slider_step_is_a_quantized_value() {
        // 设置页的滑块 36 档(34 个中间刻度):每一档量化后不变
        var s = ReadingText.MIN
        var n = 0
        while (s <= ReadingText.MAX + 1e-4f) {
            assertEquals(ReadingZoomMath.quantize(s), ReadingZoomMath.quantize(ReadingZoomMath.quantize(s)), 0f)
            s += ReadingText.STEP
            n++
        }
        assertEquals(36, n)
    }

    @Test
    fun spread_and_centroid_of_fingers() {
        val (cx, cy) = ReadingZoomMath.centroid(floatArrayOf(100f, 300f), floatArrayOf(500f, 700f))
        assertEquals(200f, cx, 1e-4f)
        assertEquals(600f, cy, 1e-4f)
        // 两根手指:到中心的平均距离 = 两指间距的一半
        val d = ReadingZoomMath.spread(floatArrayOf(100f, 300f), floatArrayOf(500f, 700f))
        assertEquals(sqrt(200f * 200f + 200f * 200f) / 2f, d, 1e-3f)
    }

    @Test
    fun spreading_fingers_enlarges_and_pinching_shrinks() {
        val p = PinchScale(1.2f)
        assertEquals(1.2f, p.value, 0f)
        assertEquals(1.5f, p.onSpread(1.25f), 0f)          // 张开 25% → 1.2 × 1.25 = 1.5
        assertEquals(1.2f, p.onSpread(0.8f), 0f)           // 合回来
    }

    @Test
    fun small_jitter_does_not_change_the_size() {
        val p = PinchScale(1.5f)
        repeat(20) { p.onSpread(1.003f); p.onSpread(1 / 1.003f) }
        assertEquals(1.5f, p.value, 0f)
    }

    @Test
    fun size_sticks_at_100_percent_when_passing_through() {
        val p = PinchScale(1.3f)
        // 一路合拢:经过 100% 时停住
        var v = 0f
        repeat(10) { v = p.onSpread(0.98f) }   // 1.3 × 0.98^10 ≈ 1.06
        assertTrue(v > 1f)
        repeat(4) { v = p.onSpread(0.98f) }    // 本来到 ≈ 0.98:停在 100%
        assertEquals(1f, v, 0f)
        // 再多合拢一截(超过卡口)才继续变小
        repeat(6) { v = p.onSpread(0.98f) }
        assertTrue("过了卡口应该小于 100%,实际 $v", v < 1f)
    }

    @Test
    fun detent_releases_immediately_when_reversing() {
        val p = PinchScale(1f)
        // 从 100% 开始往外推一点点(没出卡口)再往回:还是 100%,往回的量不会被攒着
        assertEquals(1f, p.onSpread(1.03f), 0f)
        assertEquals(1f, p.onSpread(1 / 1.03f), 0f)
        // 推出卡口:卡口 0.04 + 半档,大约张开 7% 才到 105%
        assertEquals(1f, p.onSpread(1.05f), 0f)
        assertEquals(1.05f, p.onSpread(1.04f), 0f)
    }

    @Test
    fun limits_clamp_without_hidden_overshoot() {
        val p = PinchScale(2.3f)
        assertEquals(ReadingText.MAX, p.onSpread(3f), 0f)
        assertEquals(ReadingText.MAX, p.onSpread(3f), 0f)
        // 在上限外面没攒量:一合拢马上变小
        assertEquals(2.25f, p.onSpread(0.9f), 0f)
        val q = PinchScale(0.8f)
        assertEquals(ReadingText.MIN, q.onSpread(0.2f), 0f)
        assertEquals(0.85f, q.onSpread(1.12f), 0f)
    }

    @Test
    fun bad_ratios_are_ignored() {
        val p = PinchScale(1.4f)
        assertEquals(1.4f, p.onSpread(0f), 0f)
        assertEquals(1.4f, p.onSpread(Float.NaN), 0f)
        assertEquals(1.4f, p.onSpread(Float.POSITIVE_INFINITY), 0f)
    }

    @Test
    fun set_goes_through_quantization() {
        val p = PinchScale(1f)
        p.set(1.73f)
        assertEquals(1.75f, p.value, 0f)
        p.set(1f)
        assertEquals(1f, p.onSpread(1.02f), 0f)   // 设回 100% 后又在卡口里
    }

    @Test
    fun one_long_spread_reaches_the_expected_size() {
        // 从 100% 一口气张开到 2 倍间距:卡口吃掉 0.04(对数),结果 ≈ 2 / e^0.04 ≈ 1.92 → 1.9
        val p = PinchScale(1f)
        var v = 0f
        repeat(100) { v = p.onSpread(exp(kotlin.math.ln(2f) / 100)) }
        assertEquals(1.9f, v, 0f)
    }

    @Test
    fun anchor_fraction_round_trips_through_a_bigger_line() {
        // 手指在一行(100..130)的 2/3 处;放大后这一行在 400..445:同一比例的点在 430
        val f = ReadingZoomMath.fractionIn(120f, 100f, 130f)
        assertEquals(2f / 3f, f, 1e-5f)
        assertEquals(430f, ReadingZoomMath.pointIn(400f, 445f, f), 1e-3f)
        assertEquals(0f, ReadingZoomMath.fractionIn(50f, 100f, 130f), 0f)
        assertEquals(1f, ReadingZoomMath.fractionIn(500f, 100f, 130f), 0f)
        assertEquals(0f, ReadingZoomMath.fractionIn(5f, 10f, 10f), 0f)
    }

    @Test
    fun correction_moves_anchor_back_and_ignores_subpixel() {
        // 锚点跑到手指下面 37 px:内容往上滚 37 px
        assertEquals(37f, ReadingZoomMath.correction(637f, 600f), 0f)
        assertEquals(-12f, ReadingZoomMath.correction(588f, 600f), 0f)
        assertEquals(0f, ReadingZoomMath.correction(600.3f, 600f), 0f)
    }

    @Test
    fun ticks_at_default_and_limits_only() {
        assertEquals(ReadingZoomMath.Tick.DEFAULT, ReadingZoomMath.tick(1.05f, 1f))
        assertEquals(ReadingZoomMath.Tick.DEFAULT, ReadingZoomMath.tick(0.95f, 1f))
        assertEquals(ReadingZoomMath.Tick.LIMIT, ReadingZoomMath.tick(2.45f, ReadingText.MAX))
        assertEquals(ReadingZoomMath.Tick.LIMIT, ReadingZoomMath.tick(0.8f, ReadingText.MIN))
        assertEquals(ReadingZoomMath.Tick.NONE, ReadingZoomMath.tick(1.1f, 1.15f))
        assertEquals(ReadingZoomMath.Tick.NONE, ReadingZoomMath.tick(ReadingText.MAX, ReadingText.MAX))
    }

    @Test
    fun spacing_grows_slower_than_text() {
        val base = androidx.compose.ui.unit.Dp(8f)
        assertEquals(8f, ReadingText.spacing(base, 1f).value, 1e-4f)
        val big = ReadingText.spacing(base, 2.25f).value
        assertEquals(12f, big, 1e-3f)   // 字 2.25 倍,空隙 1.5 倍
    }

    @Test
    fun stats_line_has_numbers_only() {
        val s = ZoomGestureStats(1f, 0L)
        s.anchorKind = "字"
        s.onStep(1.1f); s.onStep(1.1f); s.onStep(1.2f)
        s.onError(30f, 0.4f)
        s.onError(-45f, -1.5f)
        s.finalErrPx = 0.25f
        val line = s.line(1_234_000_000L)
        assertTrue(line, line.contains("100% → 120%"))
        assertTrue(line, line.contains("2 档"))
        assertTrue(line, line.contains("最大 -1.5 px"))
        assertTrue(line, line.contains("校正前最大 -45.0 px"))
        assertTrue(line, line.contains("结束时 0.3 px") || line.contains("结束时 0.2 px"))
        assertTrue(line, line.contains("1234 ms"))
        assertFalse(line.contains("null"))
    }

    @Test
    fun shortfall_in_both_directions() {
        // 到底了:要往后滚 120,只滚了 20 → 末尾垫 100
        assertEquals(100f, ReadingZoomMath.shortfall(120f, 20f), 1e-4f)
        // 到顶了:要往前滚 80,只滚了 30 → 开头垫 50(负数 = 开头)
        assertEquals(-50f, ReadingZoomMath.shortfall(-80f, -30f), 1e-4f)
        assertEquals(-80f, ReadingZoomMath.shortfall(-80f, 0f), 1e-4f)
        // 滚够了、差不到半个像素(浮点误差)、没要滚:都不垫
        assertEquals(0f, ReadingZoomMath.shortfall(120f, 120f), 0f)
        assertEquals(0f, ReadingZoomMath.shortfall(120f, 119.7f), 0f)
        assertEquals(0f, ReadingZoomMath.shortfall(-80f, -79.6f), 0f)
        assertEquals(0f, ReadingZoomMath.shortfall(0f, 0f), 0f)
    }

    @Test
    fun visible_part_of_slack() {
        // 开头垫了 300,滚过去 120:还有 180 在屏幕上
        assertEquals(180f, ReadingZoomMath.visiblePart(300f, 120f), 0f)
        // 滚过去的比空白还多 / 那一头不在屏幕上:一点都看不见
        assertEquals(0f, ReadingZoomMath.visiblePart(300f, 500f), 0f)
        assertEquals(0f, ReadingZoomMath.visiblePart(300f, Float.MAX_VALUE), 0f)
        // 正好在头上:全看得见;不会比空白本身多
        assertEquals(300f, ReadingZoomMath.visiblePart(300f, 0f), 0f)
        assertEquals(300f, ReadingZoomMath.visiblePart(300f, -40f), 0f)
        assertEquals(0f, ReadingZoomMath.visiblePart(0f, 0f), 0f)
    }

    @Test
    fun a_fast_pinch_still_stops_at_100_percent() {
        // 手指快:一个事件就从 130% 跨到 ≈ 75%。也要先停在 100%(震一下),再接着变小
        val p = PinchScale(1.3f)
        assertEquals(1f, p.onSpread(0.58f), 0f)
        // 往同一方向再挪一点点(没出卡口)还在 100%;再挪一截就离开
        assertEquals(1f, p.onSpread(0.99f), 0f)
        assertTrue(p.onSpread(0.9f) < 1f)
        // 反方向一样
        val q = PinchScale(0.8f)
        assertEquals(1f, q.onSpread(2.5f), 0f)
        assertTrue(q.onSpread(1.15f) > 1f)
    }

    @Test
    fun stats_line_mentions_slack_only_when_used() {
        val plain = ZoomGestureStats(1f, 0L).line(0L)
        assertFalse(plain, plain.contains("垫"))
        assertFalse(plain, plain.contains("松手时"))
        val s = ZoomGestureStats(1.6f, 0L)
        s.onSlack(40f); s.onSlack(180.4f); s.onSlack(90f)
        s.onStartSlack(75f)
        val line = s.line(0L)
        assertTrue(line, line.contains("末尾垫了最多 180 px"))
        assertTrue(line, line.contains("开头垫了最多 75 px"))
    }

    @Test
    fun stats_line_reports_rest_error_after_slack_springs_back() {
        // 在列表头上捏:手抬起来时误差 0.3,之后收回看得见的 400 px 空白,停稳以后锚点离手指 -400
        val s = ZoomGestureStats(2f, 0L)
        s.liftNs = 900_000_000L
        s.releaseErrPx = 0.3f
        s.springTopPx = 400f
        s.finalErrPx = -400f
        val line = s.line(1_300_000_000L)
        assertTrue(line, line.contains("结束时 -400.0 px"))
        assertTrue(line, line.contains("松手时 0.3 px"))
        assertTrue(line, line.contains("顶 400 px / 底 0 px"))
        assertTrue(line, line.contains("用时 900 ms"))
        assertTrue(line, line.contains("之后收空白 400 ms"))
    }

    @Test
    fun typography_scaling_keeps_em_and_scales_sp() {
        val t = androidx.compose.ui.text.TextStyle(
            fontSize = androidx.compose.ui.unit.TextUnit(16f, androidx.compose.ui.unit.TextUnitType.Sp),
            lineHeight = androidx.compose.ui.unit.TextUnit(24f, androidx.compose.ui.unit.TextUnitType.Sp),
            letterSpacing = androidx.compose.ui.unit.TextUnit(0.1f, androidx.compose.ui.unit.TextUnitType.Em),
        )
        val big = t.scaledBy(1.5f)
        assertEquals(24f, big.fontSize.value, 1e-4f)
        assertEquals(36f, big.lineHeight.value, 1e-4f)
        // em 的字距本来就跟着字号走,不再乘
        assertEquals(0.1f, big.letterSpacing.value, 1e-6f)
        assertTrue(big.letterSpacing.isEm)
        // 1 倍原样返回
        assertTrue(t === t.scaledBy(1f))
    }
}
