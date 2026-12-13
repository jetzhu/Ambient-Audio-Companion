package com.jetzhu.aac.converse

import org.junit.Assert.assertEquals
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
}
