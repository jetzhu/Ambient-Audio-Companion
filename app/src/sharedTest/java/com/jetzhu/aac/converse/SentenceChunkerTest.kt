package com.jetzhu.aac.converse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SentenceChunkerTest {

    @Test
    fun sentences_come_out_as_soon_as_they_are_complete() {
        val c = SentenceChunker()
        assertEquals(emptyList<String>(), c.feed("预算先按八十"))
        assertEquals(listOf("预算先按八十万报,下周再看。"), c.feed("预算先按八十万报,下周再看。然后"))
        assertEquals(listOf("然后李工会把表格发给财务。"), c.feed("预算先按八十万报,下周再看。然后李工会把表格发给财务。"))
        assertEquals(emptyList<String>(), c.finish())
    }

    @Test
    fun citations_and_markdown_are_not_read() {
        val c = SentenceChunker()
        assertEquals(listOf("报价改成十二万了。"), c.feed("**报价**改成十二万了 [S12]。"))
        assertEquals(listOf("Bob owes the draft by Wednesday."), c.finish("**报价**改成十二万了 [S12]。- Bob owes the draft by Wednesday [I1 / S6]."))
    }

    @Test
    fun a_decimal_point_does_not_split_and_short_pieces_join_the_next() {
        val c = SentenceChunker()
        assertEquals(emptyList<String>(), c.feed("It costs 3."))
        assertEquals(listOf("It costs 3.5 million."), c.feed("It costs 3.5 million. Yes."))
        assertEquals(listOf("Yes. OK fine."), c.finish("It costs 3.5 million. Yes. OK fine."))
        // 太短的并进下一句
        val d = SentenceChunker()
        assertEquals(listOf("好的。我明天上午十点去。"), d.feed("好的。我明天上午十点去。"))
    }

    @Test
    fun other_languages_come_out_sentence_by_sentence_too() {
        // 韩文、俄文、阿拉伯文……边出边念,不用等整段
        val c = SentenceChunker()
        assertEquals(listOf("오늘 날씨가 좋네요."), c.feed("오늘 날씨가 좋네요. 내일"))
        val d = SentenceChunker()
        assertEquals(listOf("Встреча начнётся в три часа."), d.feed("Встреча начнётся в три часа. Потом"))
        val e = SentenceChunker()
        assertEquals(listOf("मैं कल सुबह दफ़्तर जाऊँगा।"), e.feed("मैं कल सुबह दफ़्तर जाऊँगा। फिर"))
        // 太短的照样并进下一句
        val f = SentenceChunker()
        assertEquals(emptyList<String>(), f.feed("Да. Потом"))
    }

    @Test
    fun a_replaced_answer_is_read_from_where_it_differs() {
        val c = SentenceChunker()
        assertEquals(listOf("这是第一句很长的话。"), c.feed("这是第一句很长的话。"))
        // 不流式又问了一次,整段换了:已经念过的长度当作念过
        assertEquals(listOf("第二句也够长了吧。"), c.finish("这是第一句很长的话。第二句也够长了吧。"))
    }

    @Test
    fun full_width_marks_end_a_sentence_too() {
        // 全角的叹号、问号(模型写中文时常用);写成 \uXXXX 免得被存成半角
        val c = SentenceChunker()
        assertEquals(listOf("你说的是那本英汉词典吧\uFF1F"), c.feed("你说的是那本英汉词典吧\uFF1F放在书房"))
        val d = SentenceChunker()
        assertEquals(listOf("不客气,有需要随时叫我\uFF01"), d.feed("不客气,有需要随时叫我\uFF01还有"))
        // 标点前面多出来的空格(去掉出处编号留下的)照样去掉
        assertEquals("在书房\uFF0C第二层。", SentenceChunker.clean("在书房 [S1]\uFF0C第二层 [S2]。"))
    }

    @Test
    fun a_short_answer_is_read_whole_and_a_very_long_one_only_up_to_the_limit() {
        val short = "词典在书房书架第二层。下午你又问过是不是在客厅。"
        assertEquals(short, SentenceChunker.forSpeech(short, zh = true))
        val sentence = "这是一句有十二个汉字的话。"          // 12 个汉字
        val long = sentence.repeat(60)                       // 720 个
        val aloud = SentenceChunker.forSpeech(long, zh = true)
        assertEquals("念到上限之前最后一个整句,再接一句", sentence.repeat(41) + "\n后面的请看屏幕。", aloud)
        assertTrue(SentenceChunker.forSpeech("One two three four five six. ".repeat(60), zh = false).endsWith("\nThe rest is on the screen."))
        // 没有句末的一长串:硬截
        assertEquals(SentenceChunker.SPEAK_UNITS, SentenceChunker.forSpeech("字".repeat(900), zh = true).count { it == '字' })
    }

    @Test
    fun the_part_read_aloud_never_changes_as_the_text_grows() {
        // 边出边念:文字一点点变长,念的那一份只会在后面加,不会改前面的
        val sentence = "这是一句有十二个汉字的话。"
        val long = sentence.repeat(60)
        val c = SentenceChunker()
        val said = ArrayList<String>()
        for (n in 1..long.length) said += c.feed(SentenceChunker.forSpeech(long.take(n), zh = true))
        said += c.finish(SentenceChunker.forSpeech(long, zh = true))
        assertEquals(List(41) { sentence } + "后面的请看屏幕。", said)
    }
}
