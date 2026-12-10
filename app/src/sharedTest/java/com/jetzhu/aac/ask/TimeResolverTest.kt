package com.jetzhu.aac.ask

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** 问题里的时间说法怎么变成日期。"今天"是 2026-12-09 周三,上海时间下午 3 点。 */
class TimeResolverTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val now = LocalDateTime.of(2026, 12, 9, 15, 0).atZone(zone).toInstant().toEpochMilli()

    private fun one(q: String, at: Long = now): Pair<String, String> {
        val spans = TimeResolver.resolve(q, at, zone)
        assertEquals("「$q」认出的说法: $spans", 1, spans.size)
        return spans[0].from.toString() to spans[0].to.toString()
    }

    private fun d(s: String) = s to s

    @Test fun days_in_chinese() {
        assertEquals(d("2026-12-09"), one("今天开会说了什么"))
        assertEquals(d("2026-12-08"), one("昨天王经理说了什么"))
        assertEquals(d("2026-12-07"), one("前天的会"))
        assertEquals(d("2026-12-06"), one("大前天"))
        assertEquals(d("2026-12-06"), one("三天前说的事"))
        assertEquals(d("2026-11-29"), one("10天前"))
    }

    @Test fun weeks_in_chinese() {
        assertEquals("2026-12-07" to "2026-12-09", one("这周的待办"))
        assertEquals("2026-11-30" to "2026-12-06", one("上周我答应了什么"))
        assertEquals("2026-11-30" to "2026-12-06", one("上个星期"))
        assertEquals("2026-11-23" to "2026-11-29", one("上上周"))
        assertEquals(d("2026-12-01"), one("上周二开的会"))
        assertEquals(d("2026-12-08"), one("周二说的"))           // 最近的周二 = 昨天
        assertEquals(d("2026-12-09"), one("星期三"))             // 今天就是周三
        assertEquals(d("2026-12-06"), one("礼拜天"))
        assertEquals(d("2026-12-07"), one("这周一"))
        assertEquals("2026-12-03" to "2026-12-09", one("最近7天"))
        assertEquals("2026-11-26" to "2026-12-09", one("最近两周"))
    }

    @Test fun months_and_dates_in_chinese() {
        assertEquals("2026-12-01" to "2026-12-09", one("这个月"))
        assertEquals("2026-11-01" to "2026-11-30", one("上个月的预算"))
        assertEquals("2026-03-01" to "2026-03-31", one("三月份"))
        assertEquals("2026-03-01" to "2026-03-31", one("3月"))
        assertEquals("2025-12-01" to "2025-12-31", one("2025年12月"))
        assertEquals(d("2026-03-05"), one("3月5日"))
        assertEquals(d("2026-03-05"), one("三月五号"))
        assertEquals(d("2025-12-25"), one("12月25日"))          // 今年的还没到 → 去年
        assertEquals(d("2026-12-05"), one("5号那天"))
        assertEquals(d("2026-11-20"), one("20号"))              // 这个月的 20 号还没到 → 上个月
        assertEquals("2026-03-01" to "2026-12-09", one("三月以来"))
        assertEquals("2026-01-01" to "2026-12-09", one("今年"))
        assertEquals("2025-01-01" to "2025-12-31", one("去年"))
    }

    @Test fun english() {
        assertEquals(d("2026-12-09"), one("what did we decide today"))
        assertEquals(d("2026-12-08"), one("Yesterday's meeting"))
        assertEquals(d("2026-12-07"), one("the day before yesterday"))
        assertEquals("2026-11-30" to "2026-12-06", one("what did I promise last week"))
        assertEquals("2026-12-07" to "2026-12-09", one("this week"))
        assertEquals(d("2026-12-08"), one("on Tuesday"))
        assertEquals(d("2026-12-02"), one("last Wednesday"))    // 不含今天
        assertEquals(d("2026-12-06"), one("3 days ago"))
        assertEquals("2026-12-03" to "2026-12-09", one("in the last 7 days"))
        assertEquals("2026-11-01" to "2026-11-30", one("last month"))
        assertEquals("2026-03-01" to "2026-03-31", one("in March"))
        assertEquals("2026-03-01" to "2026-12-09", one("since March"))
        assertEquals(d("2026-03-05"), one("March 5th"))
        assertEquals(d("2026-03-05"), one("5 March"))
        assertEquals(d("2026-11-02"), one("on 2026-11-02"))
    }

    @Test fun mixed_and_several() {
        val spans = TimeResolver.resolve("上周二和昨天 the budget", now, zone)
        assertEquals(listOf("上周二", "昨天"), spans.map { it.phrase })
        assertEquals(LocalDate.parse("2026-12-01") to LocalDate.parse("2026-12-08"), TimeResolver.union(spans))
    }

    @Test fun words_that_are_not_times() {
        for (q in listOf("王经理说了什么", "the sun was out", "may I ask", "I sat with Wed", "一日三餐", "预算是多少")) {
            assertEquals(q, emptyList<TimeResolver.Span>(), TimeResolver.resolve(q, now, zone))
        }
    }

    @Test fun the_future_is_ignored_and_ranges_end_today() {
        assertTrue(TimeResolver.resolve("明天的会", now, zone).isEmpty())
        // 今年还没到的 12 月 25 日按去年算,不会落到将来
        assertTrue(TimeResolver.resolve("12月25日", now, zone).all { !it.to.isAfter(LocalDate.parse("2026-12-09")) })
    }

    @Test fun before_4am_today_is_still_yesterday() {
        val late = LocalDateTime.of(2026, 12, 10, 2, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(d("2026-12-09"), one("今天", late))
    }

    @Test fun chinese_numbers() {
        assertEquals(3, TimeResolver.cnNumber("三"))
        assertEquals(10, TimeResolver.cnNumber("十"))
        assertEquals(12, TimeResolver.cnNumber("十二"))
        assertEquals(25, TimeResolver.cnNumber("二十五"))
        assertEquals(20, TimeResolver.cnNumber("二十"))
        assertEquals(2, TimeResolver.cnNumber("两"))
        assertEquals(31, TimeResolver.cnNumber("31"))
    }
}
