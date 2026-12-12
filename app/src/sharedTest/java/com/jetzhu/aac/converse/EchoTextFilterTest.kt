package com.jetzhu.aac.converse

import org.junit.Assert.assertEquals
import org.junit.Test

/** 文字过滤(第 8.4 节):AAC 自己的话被认成"有人说的"时丢掉或去掉那一截;别的留着 */
class EchoTextFilterTest {
    private val said = listOf("日本最高的山是富士山,海拔大约三千七百七十六米。", "The tallest mountain in Japan is Mount Fuji.")

    @Test
    fun drops_what_is_mostly_aacs_own_words() {
        assertEquals(EchoTextFilter.Verdict.Drop, EchoTextFilter.judge("日本最高的山是富士三", said))
        assertEquals(EchoTextFilter.Verdict.Drop, EchoTextFilter.judge("the tallest mountain in japan is mount fuji", said))
    }

    @Test
    fun trims_aacs_words_at_the_edges_and_keeps_the_rest() {
        val v = EchoTextFilter.judge("mount fuji is the tallest. wait, what about Korea", listOf("The tallest mountain in Japan is Mount Fuji."))
        // 开头 "mount fuji" 只有两个词,不够四个:不去掉
        assertEquals(EchoTextFilter.Verdict.Keep, v)
        val w = EchoTextFilter.judge("tallest mountain in japan is, wait what about Korea", said)
        assertEquals(EchoTextFilter.Verdict.Trim("wait what about Korea"), w)
    }

    @Test
    fun keeps_other_peoples_words_and_works_without_aac() {
        assertEquals(EchoTextFilter.Verdict.Keep, EchoTextFilter.judge("明天下午三点开会", said))
        assertEquals(EchoTextFilter.Verdict.Keep, EchoTextFilter.judge("anything at all", emptyList()))
    }
}
