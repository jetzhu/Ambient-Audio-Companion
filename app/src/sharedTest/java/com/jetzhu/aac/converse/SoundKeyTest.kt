package com.jetzhu.aac.converse

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 唤醒词按读音比(第 7.1 节):识别器在 Pixel 上实际写出来的样子要算上,日常的话不能算上 */
class SoundKeyTest {
    @After fun reset() { SoundKey.hanToLatin = null }

    @Test
    fun keys_of_what_the_recogniser_wrote_on_the_pixel() {
        // "EA Vision" 的几种写法(2026-12-12 实测)
        val ea = SoundKey.keyOf("EA Vision")
        assertEquals("afxn", ea)
        assertEquals(ea, SoundKey.keyOf("A VISION"))
        assertEquals(ea, SoundKey.keyOf("E VISION"))
        assertEquals(ea, SoundKey.keyOf("HE A VISION"))
        assertEquals("anfxn", SoundKey.keyOf("ANY VISION"))
        assertEquals("fxnfxn", SoundKey.keyOf("Vision, vision"))
        assertEquals("fxnfxns", SoundKey.keyOf("VISION VISIONS"))
    }

    @Test
    fun spelling_rules() {
        assertEquals("fx", SoundKey.key("fish"))
        assertEquals("fn", SoundKey.key("phone"))
        assertEquals("s", SoundKey.key("cease"))   // c 在 e 前读 s,连着的相同音只留一个
        assertEquals("ktkt", SoundKey.key("kitkat"))
        assertEquals("aks", SoundKey.key("ax"))
        assertEquals("", SoundKey.key("he"))
        assertEquals("nxn", SoundKey.key("nation"))
        assertEquals(1, SoundKey.distance("fxnfxn", "fxnfxns"))
        assertEquals(0, SoundKey.distance("abc", "abc"))
        assertEquals(3, SoundKey.distance("", "abc"))
        assertEquals(0, SoundKey.allowedEdits(4))
        assertEquals(1, SoundKey.allowedEdits(6))
    }

    @Test
    fun vision_vision_by_sound() {
        val hw = HotWord(listOf("Vision Vision"))
        // 写法不一样、读音差一点
        // 差两个音(两个都多了 s)不算:6 个音的键只许差 1 步
        assertNull(hw.match("VISIONS VISIONS WHAT TIME IS IT"))
        assertMatchBySound(hw, "VISION FISSION")
        // "VISION VISIONS" 归一后本来就含 "visionvision":写法就对上了
        assertEquals(false, hw.match("VISION VISIONS")?.bySound)
        assertMatchBySound(hw, "VISIONS VISION")
        assertMatchBySound(hw, "FISSION VISION")
        // 一模一样的写法不是按读音
        assertEquals(false, hw.match("Vision, vision")?.bySound)
        // 后面的话照样能剥出来
        assertEquals("WHAT TIME IS IT", hw.stripLeading("VISIONS VISION WHAT TIME IS IT"))
    }

    @Test
    fun ea_vision_by_sound_with_the_old_list() {
        val hw = HotWord(listOf("EA Vision"))
        assertMatchBySound(hw, "A VISION WHAT TIME IS IT")
        // "HE A VISION" 归一后含 "eavision",写法就对上了
        assertNotNull(hw.match("HE A VISION"))
        assertEquals("WHAT TIME", hw.stripLeading("E VISION WHAT TIME"))
        // 单独一个 VISION 不算(读音键太短,必须一样)
        assertNull(hw.match("VISION WHAT IS THE CAPITAL"))
        // "ANY VISION" 差一个音,4 个音的键不许差,不算(要算就加进表)
        assertNull(hw.match("ANY VISION"))
    }

    @Test
    fun everyday_sentences_do_not_count() {
        val hw = HotWord(listOf("Vision Vision"))
        for (s in listOf(
            "We need a clear vision for the division",
            "Television is on the vision board",
            "THE VISION AND THE MISSION",
            "decision division revision",
            "his vision was very good",
            "VISION WHAT IS THE CAPITAL OF FRANCE",
            "provisions for the mission",
            "我们的愿景 vision 很重要",
            "what time is it in tokyo now",
        )) assertNull(s, hw.match(s))
    }

    @Test
    fun turning_sound_alike_off_keeps_only_spellings() {
        val hw = HotWord(listOf("Vision Vision"), soundAlike = false)
        assertNull(hw.match("VISIONS VISIONS"))
        assertNotNull(hw.match("visionvision"))
    }

    @Test
    fun chinese_goes_through_pinyin() {
        // 测试里给一个小表代替系统的 ICU
        val table = mapOf('威' to "wei", '神' to "shen", '维' to "wei", '申' to "shen", '今' to "jin", '天' to "tian")
        SoundKey.hanToLatin = { s -> s.map { table[it] ?: "" }.joinToString(" ") }
        val hw = HotWord(listOf("威神威神"))
        // 同音不同字:按读音算上
        assertMatchBySound(hw, "维申维申,今天几点")
        assertNull(hw.match("今天天气"))
        // 没有转拼音时,汉字按原字比:只认一模一样的
        SoundKey.hanToLatin = null
        assertNull(HotWord(listOf("威神威神")).match("维申维申"))
        assertFalse(HotWord(listOf("威神威神")).match("威神威神")!!.bySound)
    }

    private fun assertMatchBySound(hw: HotWord, text: String) {
        val m = hw.match(text)
        assertNotNull(text, m)
        assertTrue(text, m!!.bySound)
    }
}
