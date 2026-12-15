package com.jetzhu.aac.ui

import com.jetzhu.aac.data.AssistantTurnEntity
import com.jetzhu.aac.data.TranscriptWithTime
import com.jetzhu.aac.ui.screen.DayLabels
import com.jetzhu.aac.ui.screen.TimelineClock
import com.jetzhu.aac.ui.screen.TimelineRows
import com.jetzhu.aac.ui.screen.TranscriptRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

/** 时间线的显示行:日期条、时间条、"记录从这里开始",和日期条上的字(2026-12-14)。纯计算。 */
class TimelineRowsTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val min = 60_000L

    private fun at(d: Int, h: Int, m: Int = 0, s: Int = 0, zone: ZoneId = shanghai): Long =
        LocalDateTime.of(2026, 12, d, h, m, s).atZone(zone).toInstant().toEpochMilli()

    private fun seg(id: Long, ms: Long) = TranscriptWithTime(id, "x", ms, 1_000, null, "r")

    private fun turn(id: String, ms: Long) = AssistantTurnEntity(
        id = id, threadId = "t", seq = 0, startMs = ms, endMs = ms + 1_000, replyToStartMs = null, replyToEndMs = null,
        text = "y", language = null, spoken = true, interrupted = false, lookedUp = false, sources = "", generator = null,
        fallbackFrom = null, promptVersion = null, createdAt = ms, updatedAt = ms,
    )

    /** 行的 key 串起来,好比较 */
    private fun keys(rows: List<TranscriptRow>) = rows.map { it.key }

    @Test
    fun a_header_and_a_time_marker_at_each_midnight() {
        // 新的在前(和 DAO 一样)
        val newestFirst = listOf(seg(4, at(14, 0, 1)), seg(3, at(13, 23, 59)), seg(2, at(13, 23, 58)), seg(1, at(12, 8)))
        val rows = TimelineRows.build(newestFirst, emptyList(), shanghai, fromStart = true)
        assertEquals(
            listOf(
                "__start__", "d2026-12-12", "m${at(12, 8)}", "s1",
                "d2026-12-13", "m${at(13, 23, 58)}", "s2", "s3",
                "d2026-12-14", "m${at(14, 0, 1)}", "s4",
            ),
            keys(rows),
        )
    }

    @Test
    fun days_follow_the_given_time_zone() {
        // 上海 12 月 14 日 07:00 = 旧金山 12 月 13 日 15:00
        val la = ZoneId.of("America/Los_Angeles")
        val rows = TimelineRows.build(listOf(seg(2, at(14, 7)), seg(1, at(13, 20))), emptyList(), la, fromStart = true)
        val days = rows.filterIsInstance<TranscriptRow.DayHeader>().map { it.day }
        assertEquals(listOf(LocalDate.of(2026, 12, 13)), days)
        val inShanghai = TimelineRows.build(listOf(seg(2, at(14, 7)), seg(1, at(13, 20))), emptyList(), shanghai, fromStart = true)
        assertEquals(2, inShanghai.count { it is TranscriptRow.DayHeader })
    }

    @Test
    fun the_top_of_a_window_that_is_not_the_first_record_has_no_header_or_marker() {
        // 前面还有没装的:最上面直接是句子 —— 再往前装一页时,新行全插在它上面,看着的行不挪
        val rows = TimelineRows.build(listOf(seg(2, at(13, 10, 1)), seg(1, at(13, 10))), emptyList(), shanghai, fromStart = false)
        assertEquals(listOf("s1", "s2"), keys(rows))
        // 装了一页以后,原来最上面那句的位置之前插进去的行都在它前面,它后面的行一个都没变
        val more = TimelineRows.build(
            listOf(seg(2, at(13, 10, 1)), seg(1, at(13, 10)), seg(0, at(12, 22))), emptyList(), shanghai, fromStart = false,
        )
        assertEquals(listOf("s0", "d2026-12-13", "m${at(13, 10)}", "s1", "s2"), keys(more))
        assertEquals(keys(rows), keys(more).dropWhile { it != "s1" })
    }

    @Test
    fun a_gap_of_more_than_five_minutes_gets_a_time_marker() {
        val rows = TimelineRows.build(
            listOf(seg(3, at(13, 10, 11, 1)), seg(2, at(13, 10, 5)), seg(1, at(13, 10))), emptyList(), shanghai, fromStart = false,
        )
        assertEquals(listOf("s1", "s2", "m${at(13, 10, 11, 1)}", "s3"), keys(rows))
    }

    @Test
    fun aac_turns_are_placed_by_time_and_after_a_sentence_at_the_same_moment() {
        val rows = TimelineRows.build(
            listOf(seg(2, at(13, 10, 2)), seg(1, at(13, 10))),
            listOf(turn("b", at(13, 10, 1)), turn("a", at(13, 10))),
            shanghai, fromStart = false,
        )
        assertEquals(listOf("s1", "aa", "ab", "s2"), keys(rows))
    }

    @Test
    fun keys_are_unique_even_with_many_sentences_at_the_same_moment() {
        val t = at(13, 9)
        val segs = (10L downTo 1L).map { seg(it, t) } + listOf(seg(0, at(12, 9)))
        val rows = TimelineRows.build(segs, emptyList(), shanghai, fromStart = true)
        assertEquals(rows.size, rows.map { it.key }.toSet().size)
        assertTrue(rows.first() is TranscriptRow.Start)
    }

    @Test
    fun empty_window_has_no_rows() {
        assertTrue(TimelineRows.build(emptyList(), emptyList(), shanghai, fromStart = true).isEmpty())
    }

    // ---------- 日期条上的字 ----------

    private val zh = DayLabels("今天", "昨天", "M月d日 EEE", "yyyy年M月d日 EEE", Locale.forLanguageTag("zh-CN"))
    private val en = DayLabels("Today", "Yesterday", "EEE, MMM d", "EEE, MMM d, yyyy", Locale.forLanguageTag("en"))
    private val today = LocalDate.of(2026, 12, 14)

    @Test
    fun chinese_day_labels() {
        assertEquals("今天", zh.label(today, today))
        assertEquals("昨天", zh.label(LocalDate.of(2026, 12, 13), today))
        assertEquals("12月12日 周六", zh.label(LocalDate.of(2026, 12, 12), today))
        assertEquals("1月1日 周四", zh.label(LocalDate.of(2026, 1, 1), today))
        assertEquals("不是今年的带年份", "2025年12月31日 周三", zh.label(LocalDate.of(2025, 12, 31), today))
    }

    @Test
    fun english_day_labels() {
        assertEquals("Today", en.label(today, today))
        assertEquals("Yesterday", en.label(LocalDate.of(2026, 12, 13), today))
        assertEquals("Sat, Dec 12", en.label(LocalDate.of(2026, 12, 12), today))
        assertEquals("Wed, Dec 31, 2025", en.label(LocalDate.of(2025, 12, 31), today))
    }

    @Test
    fun yesterday_across_a_new_year() {
        val newYear = LocalDate.of(2027, 1, 1)
        assertEquals("昨天", zh.label(LocalDate.of(2026, 12, 31), newYear))
        assertEquals("2026年12月30日 周三", zh.label(LocalDate.of(2026, 12, 30), newYear))
    }

    @Test
    fun the_clock_reads_the_wall_date_in_the_current_zone() {
        val la = ZoneId.of("America/Los_Angeles")
        // 上海 12 月 15 日 08:00 = 洛杉矶 12 月 14 日 16:00:同一时刻换了时区,"今天"不一样,时钟就算变了(行要重建)
        val ms = at(15, 8)
        val sh = TimelineClock.at(ms, shanghai, is24 = true)
        val us = TimelineClock.at(ms, la, is24 = true)
        assertEquals(LocalDate.of(2026, 12, 15), sh.today)
        assertEquals(LocalDate.of(2026, 12, 14), us.today)
        assertNotEquals(sh, us)
        // 同一天里再读一次:相等,不重建
        assertEquals(sh, TimelineClock.at(at(15, 23, 59), shanghai, is24 = true))
        // 过了午夜(比如睡了一夜醒来按墙上时钟重读):换天
        assertEquals(LocalDate.of(2026, 12, 16), TimelineClock.at(at(16, 0, 0, 1), shanghai, is24 = true).today)
        // 改了 12/24 小时制:也算变了(时间条换格式)
        assertNotEquals(sh, TimelineClock.at(ms, shanghai, is24 = false))
    }
}
