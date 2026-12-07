package com.jetzhu.aac.records

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 分词 / 查询构造 / 打分。纯 JVM,不需要 Android。 */
class SearchTextTest {

    @Test
    fun `cjk is split per character and other words are lowercased`() {
        assertEquals(
            listOf("今", "天", "和", "alice", "讨", "论", "了", "q3", "预", "算"),
            SearchText.tokens("今天和Alice讨论了Q3预算"),
        )
    }

    @Test
    fun `punctuation and whitespace only separate`() {
        assertEquals(listOf("hello", "世", "界", "ok"), SearchText.tokens("  Hello,世界!…(ok)  "))
        assertEquals("hello 世 界", SearchText.toIndexText("Hello, 世界"))
        assertEquals(emptyList<String>(), SearchText.tokens("?!\"*-:()"))
        assertEquals(emptyList<String>(), SearchText.tokens(""))
    }

    @Test
    fun `full width letters and digits are normalized`() {
        assertEquals(listOf("abc123"), SearchText.tokens("ＡＢＣ１２３"))
    }

    @Test
    fun `japanese kana and korean hangul are split per character`() {
        assertEquals(listOf("こ", "ん", "に", "ち", "は"), SearchText.tokens("こんにちは"))
        assertEquals(listOf("회", "의"), SearchText.tokens("회의"))
    }

    @Test
    fun `long tokens with digits are split so the fts tokenizer cannot truncate them`() {
        // 不拆的话 porter 会把 13812345678 截成 138678,和 13899995678 撞车
        assertEquals(listOf("138123", "45678"), SearchText.tokens("13812345678"))
        assertEquals(listOf("iphone", "15", "pro"), SearchText.tokens("iPhone15Pro"))
        // 短的不动
        assertEquals(listOf("q3", "gpt4", "2026", "123456"), SearchText.tokens("Q3 gpt4 2026 123456"))
        // 不含数字的长词不动
        assertEquals(listOf("internationalization"), SearchText.tokens("internationalization"))
    }

    @Test
    fun `ALL mode requires every word and keeps multi token words as phrases`() {
        assertEquals("\"预 算\" alice", SearchText.toMatchQuery("预算 Alice"))
        assertEquals("alice", SearchText.toMatchQuery("  Alice  "))
        assertEquals("\"138123 45678\"", SearchText.toMatchQuery("13812345678"))
    }

    @Test
    fun `ANY mode joins with OR`() {
        assertEquals("\"预 算\" OR budget", SearchText.toMatchQuery("预算 budget", SearchText.Mode.ANY))
    }

    @Test
    fun `duplicate terms are dropped`() {
        assertEquals("alice", SearchText.toMatchQuery("Alice alice ALICE"))
    }

    @Test
    fun `LOOSE mode turns a sentence into bigrams and words`() {
        assertEquals(
            "\"上 周\" OR \"周 和\" OR alice OR \"讨 论\" OR \"论 的\" OR \"的 预\" OR \"预 算\"",
            SearchText.toMatchQuery("上周和Alice讨论的预算", SearchText.Mode.LOOSE),
        )
        // 单个汉字用它自己;一个字母的英文词丢掉
        assertEquals("钱 OR budget", SearchText.toMatchQuery("钱 a budget", SearchText.Mode.LOOSE))
    }

    @Test
    fun `empty or symbol only queries give null`() {
        assertNull(SearchText.toMatchQuery(""))
        assertNull(SearchText.toMatchQuery("   "))
        assertNull(SearchText.toMatchQuery("?!\"*"))
        assertNull(SearchText.toMatchQuery("a", SearchText.Mode.LOOSE))
    }

    @Test
    fun `fts syntax in user input cannot become operators`() {
        // 引号 / 星号 / 减号 / 冒号 / 括号都是分隔符;OR、NEAR 变成小写的普通词
        assertEquals(
            "foo or bar \"near 2\" baz \"body x\"",
            SearchText.toMatchQuery("foo\" OR bar* NEAR/2 -baz body:x"),
        )
        val q = SearchText.toMatchQuery("(a OR b) AND NOT c", SearchText.Mode.ALL)!!
        assertEquals("a or b and not c", q)
    }

    // ---- 打分 ----

    /** 造一个 matchinfo('pcnx') BLOB:p, c, n, 然后每个查询项 (本行命中, 全表命中, 命中文档数)。 */
    private fun matchinfo(n: Int, vararg phrases: Triple<Int, Int, Int>): ByteArray {
        val buf = ByteBuffer.allocate(12 + phrases.size * 12).order(ByteOrder.nativeOrder())
        buf.putInt(phrases.size).putInt(1).putInt(n)
        for ((tf, total, df) in phrases) buf.putInt(tf).putInt(total).putInt(df)
        return buf.array()
    }

    @Test
    fun `rare terms score higher than common terms`() {
        val rare = SearchText.score(matchinfo(1000, Triple(1, 2, 2)))
        val common = SearchText.score(matchinfo(1000, Triple(1, 800, 800)))
        assertTrue("rare=$rare common=$common", rare > common)
        assertTrue(common > 0.0)
    }

    @Test
    fun `matching more terms scores higher and repeats have diminishing returns`() {
        val both = SearchText.score(matchinfo(1000, Triple(1, 50, 50), Triple(1, 50, 50)))
        val one = SearchText.score(matchinfo(1000, Triple(1, 50, 50), Triple(0, 50, 50)))
        val oneRepeated = SearchText.score(matchinfo(1000, Triple(5, 50, 50), Triple(0, 50, 50)))
        assertTrue(both > oneRepeated)
        assertTrue(oneRepeated > one)
        assertTrue(oneRepeated < 2 * one)
    }

    @Test
    fun `malformed matchinfo scores zero instead of throwing`() {
        assertEquals(0.0, SearchText.score(ByteArray(0)), 0.0)
        assertEquals(0.0, SearchText.score(ByteArray(7)), 0.0)
        // 声称有 3 个查询项但数据不够
        val short = ByteBuffer.allocate(12).order(ByteOrder.nativeOrder()).putInt(3).putInt(1).putInt(10).array()
        assertEquals(0.0, SearchText.score(short), 0.0)
    }
}
