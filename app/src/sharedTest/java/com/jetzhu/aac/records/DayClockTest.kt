package com.jetzhu.aac.records

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** "这句话算哪一天":凌晨 4 点换日,按录的时候的时区算(REC-11)。纯计算,不需要手机。 */
class DayClockTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val sanFrancisco = ZoneId.of("America/Los_Angeles")

    private fun at(zone: ZoneId, y: Int, mo: Int, d: Int, h: Int, mi: Int = 0): Long =
        LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()

    @Test
    fun the_day_changes_at_four_in_the_morning_local_time() {
        assertEquals("2026-12-08", DayClock.dayKey(at(shanghai, 2026, 12, 8, 4, 0), shanghai))
        assertEquals("2026-12-08", DayClock.dayKey(at(shanghai, 2026, 12, 8, 23, 59), shanghai))
        assertEquals("半夜还在聊的算前一天", "2026-12-08", DayClock.dayKey(at(shanghai, 2026, 12, 9, 3, 59), shanghai))
        assertEquals("2026-12-09", DayClock.dayKey(at(shanghai, 2026, 12, 9, 4, 0), shanghai))
    }

    @Test
    fun the_same_instant_can_belong_to_different_days_in_different_zones() {
        val t = at(shanghai, 2026, 12, 8, 10)          // 上海周二上午 10 点 = 旧金山周一下午 6 点
        assertEquals("2026-12-08", DayClock.dayKey(t, shanghai))
        assertEquals("2026-12-07", DayClock.dayKey(t, sanFrancisco))
    }

    @Test
    fun range_is_four_to_four_and_round_trips_with_dayKey() {
        val (start, end) = DayClock.range("2026-12-08", shanghai)
        assertEquals(at(shanghai, 2026, 12, 8, 4), start)
        assertEquals(at(shanghai, 2026, 12, 9, 4), end)
        assertEquals("2026-12-08", DayClock.dayKey(start, shanghai))
        assertEquals("2026-12-08", DayClock.dayKey(end - 1, shanghai))
        assertEquals("2026-12-09", DayClock.dayKey(end, shanghai))
    }

    @Test
    fun a_day_with_a_clock_change_still_runs_from_four_to_four_on_the_wall_clock() {
        // 2026-03-08 美国西部拨快一小时:这一天只有 23 个小时
        val (start, end) = DayClock.range("2026-03-07", sanFrancisco)
        assertEquals(23 * 3_600_000L, end - start)
        assertEquals("2026-03-07", DayClock.dayKey(end - 1, sanFrancisco))
        assertEquals("2026-03-08", DayClock.dayKey(end, sanFrancisco))
        // 2026-11-01 拨慢一小时:25 个小时
        val (s2, e2) = DayClock.range("2026-10-31", sanFrancisco)
        assertEquals(25 * 3_600_000L, e2 - s2)
        assertEquals("2026-10-31", DayClock.dayKey(e2 - 1, sanFrancisco))
    }

    @Test
    fun the_widest_range_covers_the_day_in_every_zone() {
        val (w0, w1) = DayClock.widest("2026-12-08")
        for (id in listOf("Pacific/Kiritimati", "Asia/Shanghai", "UTC", "America/Los_Angeles", "Etc/GMT+12")) {
            val (start, end) = DayClock.range("2026-12-08", ZoneId.of(id))
            assertTrue("$id 的这一天应该落在最宽范围里", w0 <= start && end <= w1)
        }
        assertEquals(50 * 3_600_000L, w1 - w0)
    }

    @Test
    fun unknown_zone_names_fall_back() {
        assertEquals(shanghai, DayClock.zone("Asia/Shanghai", sanFrancisco))
        assertEquals(sanFrancisco, DayClock.zone(null, sanFrancisco))
        assertEquals(sanFrancisco, DayClock.zone("", sanFrancisco))
        assertEquals(sanFrancisco, DayClock.zone("Mars/Olympus", sanFrancisco))
    }

    @Test
    fun shifting_and_validating_day_keys() {
        assertEquals("2026-12-31", DayClock.shift("2027-01-01", -1))
        assertEquals("2028-02-29", DayClock.shift("2028-02-28", 1))
        assertTrue(DayClock.isValid("2026-12-08"))
        assertFalse(DayClock.isValid("2026-13-08"))
        assertFalse(DayClock.isValid("yesterday"))
    }
}
