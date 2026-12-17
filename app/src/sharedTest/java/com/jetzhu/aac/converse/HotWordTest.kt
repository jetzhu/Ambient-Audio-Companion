package com.jetzhu.aac.converse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 唤醒词(CONV-18,第 7.1 节):各种写法都认、同一句只触发一次、叫完接着说的话是第一轮 */
class HotWordTest {
    /** 原来的 "EA Vision" 表:拿它测比对的规则(大小写、空格、标点、粘连) */
    private val hw = HotWord(listOf("EA Vision", "E A Vision", "E.A. Vision", "Any Vision"))
    /** 2026-12-12 到 2026-12-17 的默认 "Vision Vision":改过表、留着它的人照样用,规则照测 */
    private val def = HotWord(listOf("Vision Vision"))

    @Test
    fun default_is_xiaojia_xiaojia() {
        // jet 2026-12-17 定的;汉字写法(「小佳小佳」)按音节比,在 PinyinMatchTest 里测(那里有拼音表)
        assertEquals(listOf("xiaojia xiaojia"), HotWord.DEFAULT)
        val d = HotWord(HotWord.DEFAULT)
        assertTrue(d.find("xiaojia xiaojia 明天几点开会") != null)
        assertTrue(d.find("XIAO JIA, XIAO JIA. what time is it") != null)
        assertEquals("what time is it", d.stripLeading("Xiaojia, xiaojia, what time is it"))
        // 单独一个、"Vision Vision" 都不算
        assertNull(d.find("xiaojia what time is it"))
        assertNull(d.find("VISION VISION WHAT TIME IS IT"))
    }

    @Test
    fun vision_vision_still_works_when_kept() {
        assertTrue(def.find("Vision, vision. 明天几点开会") != null)
        assertTrue(def.find("VISION VISION WHAT TIME IS IT") != null)
        assertTrue(def.find("嗯 VISIONVISION") != null)
        assertEquals("WHAT TIME IS IT", def.stripLeading("VISION, VISION, WHAT TIME IS IT"))
        // 单独一个 vision、"EA Vision" 都不算
        assertNull(def.find("我们的愿景 vision 很重要"))
        assertNull(def.find("EA VISION WHAT TIME IS IT"))
        assertNull(def.find("VISION WHAT IS THE CAPITAL"))
        assertNull(def.find("the vision of a vision"))
    }

    @Test
    fun matches_ignoring_case_spaces_and_punctuation() {
        assertTrue(hw.find("ea vision") != null)
        assertTrue(hw.find("E.A. VISION, 明天几点开会") != null)
        assertTrue(hw.find("嗯 EA-Vision") != null)
        assertNull(hw.find("我们的愿景 vision 很重要"))
        assertNull(hw.find("eave is on"))
        // Pixel 上实测的写法(2026-12-12):"ANY VISIONWHAT TIME IS",后面的话和它粘在一起
        assertTrue(hw.find("ANY VISIONWHAT TIME IS") != null)
        assertEquals("WHAT TIME IS", hw.stripLeading("ANY VISION WHAT TIME IS"))
        assertNull(hw.find("VISION WHAT IS THE CAPITAL"))
    }

    @Test
    fun fires_once_per_utterance_and_again_on_the_next_one() {
        var t = 0L
        assertFalse(hw.onText("EA", final = false, atMs = t))
        assertTrue(hw.onText("EA Vision", final = false, atMs = t + 100))
        assertFalse(hw.onText("EA Vision 明天", final = false, atMs = t + 200))
        assertFalse(hw.onText("EA Vision 明天几点", final = true, atMs = t + 300))
        // 冷却之内,下一句也不触发
        assertFalse(hw.onText("EA Vision", final = false, atMs = t + 1_000))
        hw.onText("", final = false, atMs = t + 1_100)
        t += 10_000
        assertTrue(hw.onText("EA Vision", final = false, atMs = t))
    }

    @Test
    fun strips_everything_up_to_the_hot_word() {
        assertEquals("明天几点开会", hw.stripLeading("嗯,EA Vision,明天几点开会"))
        assertEquals("what's the weather", hw.stripLeading("EA vision what's the weather"))
        assertEquals("没有唤醒词", hw.stripLeading("没有唤醒词"))
        assertEquals("", hw.stripLeading("EA Vision。"))
    }

    @Test
    fun empty_or_one_letter_lists_never_fire() {
        val none = HotWord(listOf("", "a", "  "))
        assertTrue(none.isEmpty)
        assertFalse(none.onText("a a a", final = true, atMs = 0))
        assertEquals(listOf("EA Vision", "vision vision"), HotWord.parse(" EA Vision \n\n vision vision \n"))
    }
}
