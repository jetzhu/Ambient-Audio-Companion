package com.jetzhu.aac.ui

import com.jetzhu.aac.data.AssistantTurnEntity
import com.jetzhu.aac.data.TranscriptWithTime
import com.jetzhu.aac.ui.screen.DayLabels
import com.jetzhu.aac.ui.screen.TimelineRows
import com.jetzhu.aac.ui.screen.TimelineTopTime
import com.jetzhu.aac.ui.screen.TopTime
import com.jetzhu.aac.ui.screen.TopTimeMemo
import com.jetzhu.aac.ui.screen.TranscriptRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 时间线顶上的"现在看的是什么时候"(2026-12-15):最上面那一行取哪一行的时间、标签上的字。纯计算。 */
class TimelineTopTimeTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")

    private fun at(d: Int, h: Int, m: Int = 0, s: Int = 0, y: Int = 2026, zone: ZoneId = shanghai): Long =
        LocalDateTime.of(y, 12, d, h, m, s).atZone(zone).toInstant().toEpochMilli()

    private fun seg(id: Long, ms: Long) = TranscriptWithTime(id, "x", ms, 1_000, null, "r")

    private fun turn(id: String, ms: Long) = AssistantTurnEntity(
        id = id, threadId = "t", seq = 0, startMs = ms, endMs = ms + 1_000, replyToStartMs = null, replyToEndMs = null,
        text = "y", language = null, spoken = true, interrupted = false, lookedUp = false, sources = "", generator = null,
        fallbackFrom = null, promptVersion = null, createdAt = ms, updatedAt = ms,
    )

    private fun minute(ms: Long) = TimelineTopTime.floorMinute(ms)

    // 和 TimelineRowsTest 同一组:12 日 08:00 一句,13 日 23:58、23:59 两句,14 日 00:01 一句,AAC 13 日 23:58:30 说了一句
    private val rows = TimelineRows.build(
        listOf(seg(4, at(14, 0, 1)), seg(3, at(13, 23, 59)), seg(2, at(13, 23, 58)), seg(1, at(12, 8, 0, 45))),
        listOf(turn("a", at(13, 23, 58, 30))),
        shanghai, fromStart = true,
    )

    private fun indexOf(key: String) = rows.indexOfFirst { it.key == key }

    @Test
    fun the_rows_look_as_expected() {
        assertEquals(
            listOf(
                "__start__", "d2026-12-12", "m${at(12, 8, 0, 45)}", "s1",
                "d2026-12-13", "m${at(13, 23, 58)}", "s2", "aa", "s3",
                "d2026-12-14", "m${at(14, 0, 1)}", "s4",
            ),
            rows.map { it.key },
        )
    }

    @Test
    fun a_sentence_or_aac_turn_at_the_top_uses_its_own_time() {
        assertEquals(indexOf("s3"), TimelineTopTime.sourceIndex(rows, indexOf("s3"), hasInterim = false))
        assertEquals(TopTime(at(13, 23, 59), false), TimelineTopTime.of(rows, indexOf("s3"), false, 0, shanghai))
        assertEquals(TopTime(at(13, 23, 58), false), TimelineTopTime.of(rows, indexOf("aa"), false, 0, shanghai))
    }

    @Test
    fun headers_markers_and_the_start_row_use_the_next_sentence() {
        // "记录从这里开始"、日期条、时间条都取下面第一句的时间(截到整分钟)
        for (k in listOf("__start__", "d2026-12-12", "m${at(12, 8, 0, 45)}")) {
            assertEquals(k, indexOf("s1"), TimelineTopTime.sourceIndex(rows, indexOf(k), false))
            assertEquals(k, TopTime(at(12, 8), false), TimelineTopTime.of(rows, indexOf(k), false, 0, shanghai))
        }
        assertEquals(TopTime(at(14, 0, 1), false), TimelineTopTime.of(rows, indexOf("d2026-12-14"), false, 0, shanghai))
    }

    @Test
    fun the_live_line_uses_now() {
        val now = at(14, 9, 30, 12)
        assertEquals(rows.size, TimelineTopTime.sourceIndex(rows, rows.size, hasInterim = true))
        assertEquals(TopTime(at(14, 9, 30), false), TimelineTopTime.of(rows, rows.size, true, now, shanghai))
        // 没有实时行时 rows.size 那一项不存在
        assertNull(TimelineTopTime.of(rows, rows.size, false, now, shanghai))
        // 只有实时行
        assertEquals(TopTime(at(14, 9, 30), false), TimelineTopTime.of(emptyList(), 0, true, now, shanghai))
    }

    @Test
    fun an_empty_list_has_no_time() {
        assertEquals(TimelineTopTime.NONE, TimelineTopTime.sourceIndex(emptyList(), 0, false))
        assertNull(TimelineTopTime.of(emptyList(), 0, false, 0, shanghai))
        assertNull(TimelineTopTime.of(rows, -1, false, 0, shanghai))
    }

    @Test
    fun a_header_with_nothing_after_it_falls_back() {
        // 正常排不出来,手搭的:日期条 + 时间条后面没有句子 → 用时间条的时刻;只有日期条 → 只显示日期
        val day = LocalDate.of(2026, 12, 13)
        val withMarker = listOf(TranscriptRow.DayHeader(day), TranscriptRow.Marker(at(13, 10, 5)))
        assertEquals(TopTime(at(13, 10, 5), false), TimelineTopTime.of(withMarker, 0, false, 0, shanghai))
        val onlyHeader = listOf(TranscriptRow.DayHeader(day))
        assertEquals(TopTime(at(13, 0), true), TimelineTopTime.of(onlyHeader, 0, false, 0, shanghai))
        // 下面接着实时行:用现在
        assertEquals(TopTime(at(14, 9), false), TimelineTopTime.of(onlyHeader, 0, true, at(14, 9, 0, 59), shanghai))
    }

    @Test
    fun the_memo_returns_the_same_object_within_a_minute() {
        val memo = TopTimeMemo()
        val a = memo.update(rows, indexOf("s2"), false, 0, shanghai)
        // 同一分钟里的另一行(AAC 23:58:30):还是那个对象 —— 标签不重算
        assertSame(a, memo.update(rows, indexOf("aa"), false, 0, shanghai))
        assertSame(a, memo.keep())
        val b = memo.update(rows, indexOf("s3"), false, 0, shanghai)
        assertNotSame(a, b)
        assertEquals(TopTime(at(13, 23, 59), false), b)
        assertNull(memo.update(emptyList(), 0, false, 0, shanghai))
        assertNull(memo.keep())
    }

    @Test
    fun the_readable_top_skips_rows_hidden_under_the_label() {
        // 可见的三行,下边沿分别在 5、60、120 像素;标签盖住列表最上面 40 像素
        val bottoms = intArrayOf(5, 60, 120)
        // 第一行只剩 5 像素露在标签底下:不算,取第二行
        assertEquals(1, TimelineTopTime.readableTop(bottoms.size, 40) { bottoms[it] })
        // 标签还没量出来(0):第一行就算
        assertEquals(0, TimelineTopTime.readableTop(bottoms.size, 0) { bottoms[it] })
        // 下边沿正好压在标签底边上也不算
        assertEquals(2, TimelineTopTime.readableTop(bottoms.size, 60) { bottoms[it] })
        // 都在标签底下(不该出现):取最后一个;没有可见的行:-1
        assertEquals(2, TimelineTopTime.readableTop(bottoms.size, 500) { bottoms[it] })
        assertEquals(-1, TimelineTopTime.readableTop(0, 40) { 0 })
    }

    @Test
    fun a_sliver_of_yesterday_under_the_label_does_not_name_yesterday() {
        // 昨天 23:59 那一句只剩几个像素压在标签底下,下面是"14 日"日期条和 00:01 那句:标签说的是 14 日
        val visible = listOf(indexOf("s3"), indexOf("d2026-12-14"), indexOf("m${at(14, 0, 1)}"), indexOf("s4"))
        val bottoms = intArrayOf(10, 70, 110, 160)
        val k = TimelineTopTime.readableTop(visible.size, 40) { bottoms[it] }
        assertEquals(TopTime(at(14, 0, 1), false), TimelineTopTime.of(rows, visible[k], false, 0, shanghai))
    }

    // ---------- 标签上的字 ----------

    @Test
    fun the_label_splits_into_a_day_part_and_a_time_part() {
        // 界面上分两截:字放不下时截日期的尾巴,时间整个留着
        val top = TopTime(at(31, 23, 59, y = 2025), false)
        assertEquals("2025年12月31日 周三", TimelineTopTime.dayPart(top, shanghai, today, zh))
        assertEquals("23:59", TimelineTopTime.timePart(top, zh24))
        assertNull(TimelineTopTime.timePart(TopTime(at(12, 0), true), zh24))
    }

    @Test
    fun the_pill_text_only_breaks_between_day_and_time() {
        // 放不下时只在日期和时间之间折行:两截里面的空格都是不断行的
        val nb = ' '
        assertEquals("Sun,${nb}Dec${nb}13 11:59${nb}PM", TimelineTopTime.pillText("Sun, Dec 13", "11:59 PM"))
        assertEquals("12月13日${nb}周日 23:53", TimelineTopTime.pillText("12月13日 周日", "23:53"))
        assertEquals("只有日期", "12月13日${nb}周日", TimelineTopTime.pillText("12月13日 周日", null))
    }

    private val zh = DayLabels("今天", "昨天", "M月d日 EEE", "yyyy年M月d日 EEE", Locale.forLanguageTag("zh-CN"))
    private val en = DayLabels("Today", "Yesterday", "EEE, MMM d", "EEE, MMM d, yyyy", Locale.forLanguageTag("en"))
    private val today = LocalDate.of(2026, 12, 14)

    /** 和界面一样:按给定时区、给定 12/24 小时制写几点几分 */
    private fun clock(pattern: String, locale: Locale, zone: ZoneId = shanghai): (Long) -> String {
        val f = DateTimeFormatter.ofPattern(pattern, locale).withZone(zone)
        return { ms -> f.format(Instant.ofEpochMilli(ms)) }
    }
    private val zh24 = clock("HH:mm", Locale.forLanguageTag("zh-CN"))
    private val en12 = clock("h:mm a", Locale.US)

    @Test
    fun chinese_labels() {
        assertEquals("今天 14:32", TimelineTopTime.label(TopTime(at(14, 14, 32), false), shanghai, today, zh, zh24))
        assertEquals("昨天 09:05", TimelineTopTime.label(TopTime(at(13, 9, 5), false), shanghai, today, zh, zh24))
        assertEquals("12月12日 周六 20:41", TimelineTopTime.label(TopTime(at(12, 20, 41), false), shanghai, today, zh, zh24))
        assertEquals(
            "不是今年的带年份", "2025年12月31日 周三 23:59",
            TimelineTopTime.label(TopTime(at(31, 23, 59, y = 2025), false), shanghai, today, zh, zh24),
        )
        assertEquals("只有日期", "12月12日 周六", TimelineTopTime.label(TopTime(at(12, 0), true), shanghai, today, zh, zh24))
    }

    @Test
    fun english_labels() {
        assertEquals("Today 2:32 PM", TimelineTopTime.label(TopTime(at(14, 14, 32), false), shanghai, today, en, en12))
        assertEquals("Yesterday 9:05 AM", TimelineTopTime.label(TopTime(at(13, 9, 5), false), shanghai, today, en, en12))
        assertEquals("Sat, Dec 12 8:41 PM", TimelineTopTime.label(TopTime(at(12, 20, 41), false), shanghai, today, en, en12))
        assertEquals(
            "Wed, Dec 31, 2025 11:59 PM",
            TimelineTopTime.label(TopTime(at(31, 23, 59, y = 2025), false), shanghai, today, en, en12),
        )
    }

    @Test
    fun the_day_and_time_follow_the_phone_time_zone() {
        // 上海 12 月 14 日 07:00 = 洛杉矶 12 月 13 日 15:00:手机在洛杉矶时,那里的"今天"是 13 日
        val la = ZoneId.of("America/Los_Angeles")
        val laToday = LocalDate.of(2026, 12, 13)
        val top = TimelineTopTime.of(
            TimelineRows.build(listOf(seg(1, at(14, 7))), emptyList(), la, fromStart = false), 0, false, 0, la,
        )!!
        assertEquals("今天 15:00", TimelineTopTime.label(top, la, laToday, zh, clock("HH:mm", Locale.forLanguageTag("zh-CN"), la)))
        assertEquals("同一时刻在上海是 14 日早上", "今天 07:00", TimelineTopTime.label(top, shanghai, today, zh, zh24))
    }
}
