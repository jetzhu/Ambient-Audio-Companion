package com.jetzhu.aac.audio

import com.jetzhu.aac.audio.LiveSupervisor.Decision
import com.jetzhu.aac.audio.LiveSupervisor.Engine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 录音时看着实时转写:卡住了 / 死了另起一路,sherpa 下好了在切片边界换过去。
 * 另起有次数上限(一小时 [LiveSupervisor] 默认 6 次),超了先不动,等下一片再看。
 */
class LiveSupervisorTest {

    private var sherpaAsked = 0
    private fun ready(v: Boolean): () -> Boolean = { sherpaAsked++; v }

    @Test
    fun a_healthy_session_is_kept_and_sherpa_readiness_is_not_even_checked_mid_slice() {
        val s = LiveSupervisor()
        assertEquals(Decision.KEEP, s.decide(0, Engine.GOOGLE, null, 0, atSliceBoundary = false, sherpaReady = ready(true)))
        assertEquals(Decision.KEEP, s.decide(0, Engine.OTHER, null, 50, atSliceBoundary = true, sherpaReady = ready(true)))
        assertEquals("切片中间、会话好好的,不去查模型文件", 0, sherpaAsked)
    }

    @Test
    fun google_switches_to_sherpa_at_the_slice_boundary_once_sherpa_is_ready() {
        val s = LiveSupervisor()
        assertEquals(Decision.KEEP, s.decide(0, Engine.GOOGLE, null, 0, true, ready(false)))
        assertEquals(Decision.KEEP, s.decide(0, Engine.GOOGLE, null, 0, false, ready(true)))
        assertEquals(Decision.SWITCH_TO_SHERPA, s.decide(0, Engine.GOOGLE, null, 0, true, ready(true)))
    }

    @Test
    fun no_live_transcription_at_all_starts_sherpa_at_the_boundary_once_ready() {
        val s = LiveSupervisor()
        assertEquals(Decision.SWITCH_TO_SHERPA, s.decide(0, Engine.NONE, null, 0, true, ready(true)))
        assertEquals("还在选引擎 / 等上一路收尾时不动", Decision.KEEP, s.decide(0, Engine.PENDING, null, 0, true, ready(true)))
    }

    @Test
    fun a_dead_google_session_is_restarted_right_away_or_replaced_by_sherpa_if_ready() {
        val s = LiveSupervisor()
        assertEquals(Decision.RESTART_DEAD, s.decide(0, Engine.GOOGLE, "pipe-stalled", 0, false, ready(false)))
        assertEquals(Decision.SWITCH_TO_SHERPA, s.decide(1_000, Engine.GOOGLE, "ended", 0, false, ready(true)))
    }

    @Test
    fun a_feed_call_stuck_too_long_is_a_wedged_session_whatever_the_engine() {
        val s = LiveSupervisor(wedgedFeedMs = 20_000)
        assertEquals(Decision.KEEP, s.decide(0, Engine.OTHER, null, 19_999, false, ready(false)))
        assertEquals(Decision.RESTART_WEDGED, s.decide(0, Engine.OTHER, null, 20_000, false, ready(false)))
        assertEquals("卡住优先于换 sherpa:要先丢下它", Decision.RESTART_WEDGED, s.decide(0, Engine.GOOGLE, "pipe-stalled", 25_000, true, ready(true)))
    }

    @Test
    fun restarts_are_capped_per_window_then_held_off_until_the_next_slice() {
        val s = LiveSupervisor(maxRestarts = 3, windowMs = 60_000)
        repeat(3) { i -> assertEquals(Decision.RESTART_DEAD, s.decide(i * 1_000L, Engine.GOOGLE, "ended", 0, false, ready(false))) }
        assertEquals("超了:说一次先不动", Decision.HOLD_OFF, s.decide(4_000, Engine.GOOGLE, "ended", 0, false, ready(false)))
        assertEquals("之后不再每帧报", Decision.KEEP, s.decide(4_100, Engine.GOOGLE, "ended", 0, false, ready(false)))
        assertEquals("下一片边界再看,还在窗口里 → 还是不动", Decision.HOLD_OFF, s.decide(30_000, Engine.GOOGLE, "ended", 0, true, ready(false)))
        assertEquals("窗口过了,下一片边界能再起", Decision.RESTART_DEAD, s.decide(61_500, Engine.GOOGLE, "ended", 0, true, ready(false)))
    }

    @Test
    fun switching_to_sherpa_is_not_limited_by_the_restart_cap() {
        val s = LiveSupervisor(maxRestarts = 1, windowMs = 60_000)
        assertEquals(Decision.RESTART_DEAD, s.decide(0, Engine.GOOGLE, "ended", 0, false, ready(false)))
        assertEquals(Decision.HOLD_OFF, s.decide(100, Engine.GOOGLE, "ended", 0, false, ready(false)))
        assertEquals(Decision.SWITCH_TO_SHERPA, s.decide(200, Engine.GOOGLE, "ended", 0, true, ready(true)))
    }

    @Test
    fun a_new_recording_clears_the_hold_off_but_keeps_the_count() {
        val s = LiveSupervisor(maxRestarts = 1, windowMs = 60_000)
        s.decide(0, Engine.GOOGLE, "ended", 0, false, ready(false))
        assertEquals(Decision.HOLD_OFF, s.decide(100, Engine.GOOGLE, "ended", 0, false, ready(false)))
        s.onRecordingStarted()
        assertEquals(Decision.HOLD_OFF, s.decide(200, Engine.GOOGLE, "ended", 0, false, ready(false)))
        assertFalse(s.decide(300, Engine.GOOGLE, "ended", 0, false, ready(false)) == Decision.RESTART_DEAD)
    }
}
