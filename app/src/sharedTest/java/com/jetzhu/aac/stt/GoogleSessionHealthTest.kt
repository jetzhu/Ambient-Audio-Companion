package com.jetzhu.aac.stt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Google 端侧识别会话死没死:死了录音服务另起一路(或换 sherpa)。 */
class GoogleSessionHealthTest {

    private fun judge(
        now: Long = 60_000,
        started: Long = 0,
        lastCallback: Long = 59_000,
        stalled: Long = 0,
        ended: Boolean = false,
        fatal: Int? = null,
        broken: Boolean = false,
        startFailed: Boolean = false,
        readyAt: Long = started,
    ) = GoogleSessionHealth.deadReason(now, started, lastCallback, stalled, ended, fatal, broken, startFailed, readyAt)

    @Test
    fun a_session_that_reads_and_calls_back_is_alive() {
        assertNull(judge())
        assertNull("刚启动、还没回调也算活着", judge(now = 5_000, lastCallback = 0))
    }

    @Test
    fun a_pipe_nobody_reads_for_long_enough_means_dead() {
        assertNull(judge(stalled = GoogleSessionHealth.PIPE_STALL_MS - 1))
        assertEquals("pipe-stalled", judge(stalled = GoogleSessionHealth.PIPE_STALL_MS))
    }

    @Test
    fun the_end_of_the_segmented_session_means_dead() {
        assertEquals("ended", judge(ended = true))
    }

    @Test
    fun only_fatal_errors_mean_dead() {
        assertNull("静音段报的 NO_MATCH 不算", judge(fatal = null))
        assertFalse(GoogleSessionHealth.isFatalError(6))   // ERROR_SPEECH_TIMEOUT
        assertFalse(GoogleSessionHealth.isFatalError(7))   // ERROR_NO_MATCH
        assertTrue(GoogleSessionHealth.isFatalError(5))    // ERROR_CLIENT
        assertTrue(GoogleSessionHealth.isFatalError(11))   // ERROR_SERVER_DISCONNECTED
        assertTrue(GoogleSessionHealth.isFatalError(13))   // ERROR_LANGUAGE_UNAVAILABLE
        assertEquals("error-11", judge(fatal = 11))
    }

    @Test
    fun a_broken_pipe_or_a_failed_start_means_dead() {
        assertEquals("pipe-broken", judge(broken = true))
        assertEquals("start-failed", judge(startFailed = true))
    }

    @Test
    fun no_callback_at_all_for_a_very_long_time_means_dead() {
        val silent = GoogleSessionHealth.SILENT_MS
        assertNull(judge(now = silent + 999, started = 1_000, lastCallback = 0))
        assertEquals("silent", judge(now = silent + 1_000, started = 1_000, lastCallback = 0))
        assertNull("最近有过回调就不算", judge(now = silent + 10_000, started = 1_000, lastCallback = silent))
    }

    @Test
    fun busy_or_client_errors_right_after_start_are_retried_in_place_not_counted_as_dead() {
        // 另起一路时上一路的 destroy 还没在识别服务里收拾完:新的一路刚起就可能报 8 / 5
        assertTrue(GoogleSessionHealth.isRetryableAtStart(8, sinceStartMs = 300, readySeen = false))   // ERROR_RECOGNIZER_BUSY
        assertTrue(GoogleSessionHealth.isRetryableAtStart(5, sinceStartMs = 300, readySeen = false))   // ERROR_CLIENT
        assertFalse("已经正常回调过了:不是撞上上一路", GoogleSessionHealth.isRetryableAtStart(8, 300, readySeen = true))
        assertFalse("起来很久了", GoogleSessionHealth.isRetryableAtStart(8, GoogleSessionHealth.EARLY_RETRY_WINDOW_MS, readySeen = false))
        assertFalse("别的错误照旧", GoogleSessionHealth.isRetryableAtStart(11, 300, readySeen = false))
    }

    @Test
    fun the_pipe_stall_clock_starts_only_once_the_recogniser_is_up() {
        val stall = GoogleSessionHealth.PIPE_STALL_MS
        val grace = GoogleSessionHealth.START_GRACE_MS
        // 识别器还没起来(冷启动、加载语言包),新会话一开头积下的音频一下子灌进去写不进:还不算死
        assertNull(judge(now = stall + 1_000, started = 0, lastCallback = 0, stalled = stall + 1_000, readyAt = 0))
        // 一直起不来:过了宽限期再算
        assertEquals("pipe-stalled", judge(now = grace + stall, started = 0, lastCallback = 0, stalled = grace + stall, readyAt = 0))
        // 起来以后从那一刻算
        assertNull(judge(now = 20_000, started = 0, lastCallback = 19_000, stalled = 20_000, readyAt = 6_000))
        assertEquals("pipe-stalled", judge(now = 21_000, started = 0, lastCallback = 19_000, stalled = 21_000, readyAt = 6_000))
    }
}
