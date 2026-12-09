package com.jetzhu.aac.notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

/** 把一天的转写切成段(NOTE-2、NOTE-2a)。纯计算,不需要手机。 */
class SectionerTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val min = 60_000L

    /** 第 [atMin] 分钟开始、说了 [seconds] 秒的一句话 */
    private fun line(atMin: Double, seconds: Int = 10, text: String = "这是一句有内容的话,够长。", stamp: Long = 0, waiting: Boolean = false) =
        TranscriptLine((atMin * min).toLong(), (atMin * min).toLong() + seconds * 1_000, text, stamp, waiting, zone)

    private fun spans(sections: List<Section>) = sections.map { it.startMs / min to it.lines.size }

    @Test
    fun five_minutes_of_silence_ends_a_section() {
        val lines = listOf(line(0.0), line(1.0), line(4.0), line(9.2), line(10.0), line(30.0))
        // 第 4 分钟那句说到 4:10,下一句 9:12 开始,隔了 5 分 02 秒 → 断开;10:10 到 30:00 也断开
        val sections = Sectioner.cut(lines, now = 100 * min, dayOver = false)
        assertEquals(listOf(0L to 3, 9L to 2, 30L to 1), spans(sections))
        assertTrue(sections.all { it.closed })
    }

    @Test
    fun a_gap_just_under_five_minutes_does_not_end_it() {
        val lines = listOf(line(0.0, seconds = 60), line(5.9))          // 1:00 说完,5:54 接着说:隔了 4 分 54 秒
        assertEquals(listOf(0L to 2), spans(Sectioner.cut(lines, now = 100 * min, dayOver = false)))
    }

    @Test
    fun a_long_stretch_is_split_every_thirty_minutes() {
        val lines = (0 until 80).map { line(it.toDouble()) }           // 80 分钟不停地说,每分钟一句
        val sections = Sectioner.cut(lines, now = 200 * min, dayOver = false)
        // 第 30 句说到 30:10,超过 30 分钟 → 它开新的一段
        assertEquals(listOf(0L to 30, 30L to 30, 60L to 20), spans(sections))
        assertTrue(sections.all { it.endMs - it.startMs <= Sectioner.MAX_SPAN_MS })
    }

    @Test
    fun the_last_section_stays_open_until_it_has_been_quiet_for_five_minutes() {
        val lines = listOf(line(0.0), line(1.0), line(20.0), line(21.0))
        fun lastClosed(nowMin: Double, dayOver: Boolean = false) =
            Sectioner.cut(lines, now = (nowMin * min).toLong(), dayOver = dayOver).map { it.closed }
        assertEquals("刚说完 3 分钟,可能还没聊完", listOf(true, false), lastClosed(24.0))
        assertEquals(listOf(true, true), lastClosed(26.2))
        assertEquals("这一天已经过完了就不用等", listOf(true, true), lastClosed(21.5, dayOver = true))
    }

    @Test
    fun cutting_again_later_gives_the_same_finished_sections() {
        val morning = listOf(line(0.0), line(1.0), line(2.0), line(40.0), line(41.0))
        val first = Sectioner.cut(morning, now = 50 * min, dayOver = false)
        // 后来又说了更多的话,前面的话被重转过(文字变了,时间不变)
        val later = morning.map { it.copy(text = it.text + "(重转)", stamp = 99) } + listOf(line(90.0), line(91.0))
        val second = Sectioner.cut(later, now = 500 * min, dayOver = false)
        assertEquals(
            first.filter { it.closed }.map { it.startMs to it.endMs },
            second.take(first.count { it.closed }).map { it.startMs to it.endMs },
        )
        assertEquals(listOf(0L to 3, 40L to 2, 90L to 2), spans(second))
    }

    @Test
    fun placeholders_without_text_count_for_cutting_but_not_for_content() {
        val lines = listOf(line(0.0), line(3.0, text = ""), line(6.0, text = "  "), line(9.0))
        val section = Sectioner.cut(lines, now = 100 * min, dayOver = false).single()
        assertEquals("没字的占位段也把前后连成一段", 4, section.lines.size)
        assertEquals(2, section.spoken.size)
    }

    @Test
    fun stamp_and_waiting_flag_come_from_the_lines() {
        val section = Sectioner.cut(
            listOf(line(0.0, stamp = 5), line(1.0, stamp = 9, waiting = true), line(2.0)),
            now = 100 * min, dayOver = false,
        ).single()
        assertEquals(9, section.stamp)
        assertTrue(section.awaitingRepass)
        assertFalse(Sectioner.cut(listOf(line(0.0)), now = 100 * min, dayOver = false).single().awaitingRepass)
    }

    @Test
    fun too_little_speech_is_not_worth_a_note() {
        fun worth(vararg texts: String) =
            Sectioner.worthANote(Sectioner.cut(texts.mapIndexed { i, t -> line(i.toDouble(), text = t) }, 100 * min, false).single())
        assertFalse("只有一句", worth("这一句话虽然很长很长很长很长很长很长很长很长很长很长很长很长很长很长很长很长很长很长"))
        assertFalse("两句但太短", worth("喂", "你好"))
        assertFalse("没字的不算", worth("喂,在吗", "", "  "))
        assertTrue(worth("明天上午十点在三号会议室开第三季度的预算评审会", "记得把第三季度的表格带上,财务那边要逐项看明细"))
    }

    @Test
    fun a_section_span_is_never_empty() {
        val section = Sectioner.cut(listOf(line(0.0, seconds = 0)), now = 100 * min, dayOver = false).single()
        assertEquals(section.startMs + 1, section.endMs)
        assertEquals(emptyList<Section>(), Sectioner.cut(emptyList(), now = 0, dayOver = true))
    }

    @Test
    fun a_forgotten_span_separates_the_talk_before_it_from_the_talk_after_it() {
        // 每分钟一句,第 3 到第 5 分钟被忘掉了(那几句已经不在了):前后只隔 3 分钟,没有它本来是一段
        val lines = listOf(line(0.0), line(1.0), line(2.0), line(5.0), line(6.0))
        assertEquals(listOf(0L to 5), spans(Sectioner.cut(lines, now = 100 * min, dayOver = false)))

        val cut = Sectioner.cut(lines, now = 100 * min, dayOver = false, forgottenEnds = listOf(5 * min))
        assertEquals(listOf(0L to 3, 5L to 2), spans(cut))
        assertTrue("前一段的结束不晚于忘掉的开始,后一段的开始不早于忘掉的结束", cut[0].endMs <= 3 * min && cut[1].startMs >= 5 * min)

        // 不在这些话中间的忘掉的时间段(更早的、更晚的)不影响切法
        assertEquals(listOf(0L to 5), spans(Sectioner.cut(lines, now = 100 * min, dayOver = false, forgottenEnds = listOf(-10 * min, 50 * min))))
    }
}
