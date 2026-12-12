package com.jetzhu.aac.converse

import com.jetzhu.aac.converse.TurnDetector.Verdict
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TurnDetectorTest {
    private var t = 0L

    /** 喂 [ms] 毫秒的帧,返回途中第一个不是 NONE 的判定和它的时刻 */
    private fun feed(d: TurnDetector, speech: Boolean, ms: Long, interim: String? = null, growing: Boolean = true): Pair<Verdict, Long> {
        var n = 0L
        while (n < ms) {
            t += TurnDetector.FRAME_MS; n += TurnDetector.FRAME_MS
            // 真的在说话时在途文字一直在长
            if (interim != null) d.onInterim(if (growing) interim.take(((interim.length * n + ms - 1) / ms).toInt()) else interim, t)
            val v = d.onVoice(speech, t)
            if (v != Verdict.NONE) return v to t
        }
        return Verdict.NONE to t
    }

    @Test
    fun a_pause_after_speech_ends_the_turn_at_the_set_length() {
        val d = TurnDetector(800)
        assertEquals(Verdict.NONE, feed(d, true, 1500, "明天几点开会").first)
        assertTrue(d.started)
        val speechEnd = t
        val (v, at) = feed(d, false, 3000)
        assertEquals(Verdict.ENDED, v)
        assertEquals(800L, at - speechEnd)
    }

    @Test
    fun an_unfinished_sentence_waits_twice_as_long() {
        val d = TurnDetector(800)
        feed(d, true, 1500, "我想问一下然后")
        val speechEnd = t
        val (v, at) = feed(d, false, 3000)
        assertEquals(Verdict.ENDED, v)
        assertEquals(1600L, at - speechEnd)
        assertEquals(2000L, TurnDetector(1200).pauseFor("because"))
        assertEquals(1200L, TurnDetector(1200).pauseFor("sofa"))
        assertEquals(2400L.coerceAtMost(2000L), TurnDetector(1200).pauseFor("and so"))
    }

    @Test
    fun no_turn_starts_without_recognised_text() {
        val d = TurnDetector(800)
        assertEquals(Verdict.NONE, feed(d, true, 2000).first)
        assertFalse(d.started)
        assertEquals(Verdict.NONE, feed(d, false, 3000).first)
    }

    @Test
    fun a_cough_is_too_short() {
        val d = TurnDetector(800)
        feed(d, true, 200, "咳")
        assertTrue(d.started)
        assertEquals(Verdict.TOO_SHORT, feed(d, false, 2000).first)
    }

    @Test
    fun steady_noise_with_text_that_stopped_changing_ends_the_turn() {
        val d = TurnDetector(800)
        feed(d, true, 500, "电视里在说话", growing = false)
        val from = t
        val (v, at) = feed(d, true, 5000, "电视里在说话", growing = false)
        assertEquals(Verdict.ENDED, v)
        assertTrue(at - from <= 1_300)
    }

    @Test
    fun a_turn_longer_than_a_minute_is_sent() {
        val d = TurnDetector(800)
        var i = 0
        var v = Verdict.NONE
        while (v == Verdict.NONE && i < 700) {
            t += 100; i++
            d.onInterim("一直在说 $i", t)
            v = d.onVoice(true, t)
        }
        assertEquals(Verdict.ENDED, v)
        assertTrue(i in 590..610)
    }

    @Test
    fun enough_text_needs_two_han_characters_or_one_word() {
        assertFalse(TurnDetector.enoughText("嗯"))
        assertTrue(TurnDetector.enoughText("几点"))
        assertTrue(TurnDetector.enoughText("hello"))
        assertFalse(TurnDetector.enoughText("a"))
    }
}
