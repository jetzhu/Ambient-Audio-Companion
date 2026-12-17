package com.jetzhu.aac.stt.download

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** "太慢就换"(设计 7.3):五个条件都满足才换。 */
class SlowSwitchRuleTest {
    // 基准:在当前来源上 30 秒、实测 100 KB/s、下一名测出 8 MB/s、还剩 100 MB、还没因为太慢换过
    private val elapsed = 30_000L
    private val cur = 100_000L
    private val next = 8_000_000L
    private val left = 100_000_000L

    @Test
    fun all_conditions_met_switches() {
        assertTrue(SlowSwitchRule.shouldSwitch(elapsed, cur, next, left, allowed = true))
    }

    @Test
    fun less_than_20_seconds_on_the_source_does_not_switch() {
        assertFalse(SlowSwitchRule.shouldSwitch(19_000, cur, next, left, allowed = true))
    }

    @Test
    fun not_four_times_slower_does_not_switch() {
        assertFalse(SlowSwitchRule.shouldSwitch(elapsed, 2_100_000, next, left, allowed = true))
    }

    @Test
    fun saving_under_a_minute_does_not_switch() {
        // 还剩 6 MB:当前 6 MB / 100 KB/s = 60 秒,换过去 0.75 + 5 秒,省 54 秒 < 60
        assertFalse(SlowSwitchRule.shouldSwitch(elapsed, cur, next, 6_000_000, allowed = true))
    }

    @Test
    fun five_mb_or_less_left_does_not_switch() {
        assertFalse(SlowSwitchRule.shouldSwitch(elapsed, 10_000, next, 5_000_000, allowed = true))
    }

    @Test
    fun not_allowed_by_history_does_not_switch() {
        assertFalse(SlowSwitchRule.shouldSwitch(elapsed, cur, next, left, allowed = false))
    }

    @Test
    fun unknown_next_speed_does_not_switch() {
        assertFalse(SlowSwitchRule.shouldSwitch(elapsed, cur, null, left, allowed = true))
    }

    @Test
    fun a_stalled_source_switches() {
        assertTrue(SlowSwitchRule.shouldSwitch(elapsed, 0, next, left, allowed = true))
    }
}
