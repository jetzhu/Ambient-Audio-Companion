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

    @Test
    fun a_bare_acknowledgement_is_told_apart_from_a_follow_up() {
        // AAC 答完以后随口应一声:不是新的问题(CONV-19)
        for (t in listOf(
            "好的 谢谢", "知道了", "哦 这样啊", "嗯 知道了", "谢谢你啊", "没事了", "不用了 谢谢", "拜拜", "哦",
            "okay thanks", "Thank you so much!", "oh I see", "Got it.", "ok bye", "never mind", "hmm",
        )) assertTrue(t, TurnDetector.justAck(t))
        // 单单一句答应:可能是在答应 AAC 提的事("需要的话我念给你听。"),照常发
        for (t in listOf("好的", "好", "行 那好吧", "嗯嗯", "可以", "对", "OK", "yes", "Yeah sure", "mm hmm"))
            assertFalse(t, TurnDetector.justAck(t))
        // 追问、新的问题、应声里带着别的话:照常发
        for (t in listOf("明天呢", "为什么", "然后呢", "好的 那明天呢", "可以吗", "是吗", "那个在哪", "谢谢 再帮我查一下",
            "what about tomorrow", "ok and the other one", "thanks, where is it", "why"))
            assertFalse(t, TurnDetector.justAck(t))
        // 只有虚字的也是追问("那呢?""Then?"),不是应一声
        for (t in listOf("那呢", "这样呢", "那这样吧", "Then?", "So?", "Well?", "So then?")) assertFalse(t, TurnDetector.justAck(t))
        // 应一声的话后面拿问话的虚字收尾,也是追问
        for (t in listOf("哦 那呢", "呃 那呢", "啊,这样呢?", "知道了 那呢", "这样啊,那呢", "没事吧", "这样没事吧", "没有了吧",
            "Oh, so?", "Um, then?", "Hmm, well?", "Got it. So?", "Thanks. Then?"))
            assertFalse(t, TurnDetector.justAck(t))
        // 虚字夹在应一声的话里不碍事
        for (t in listOf("那好的 谢谢", "so thanks", "well, got it", "哦 那这样啊", "那就这样 谢谢了", "知道了的")) assertTrue(t, TurnDetector.justAck(t))
        assertFalse(TurnDetector.justAck(""))
    }

    @Test
    fun voice_counts_as_someone_talking_before_any_text_has_arrived() {
        // 识别器的字比人声晚:只看得出有人声的时候,[TurnDetector.started] 还是 false,[TurnDetector.voicing] 已经是 true
        val d = TurnDetector()
        d.onVoice(true, 0)
        assertFalse("一帧人声不算", d.voicing)
        d.onVoice(true, 100)
        assertTrue(d.voicing)
        assertFalse(d.started)
        d.onVoice(false, 200)
        assertFalse("停了就不算", d.voicing)
        d.onVoice(true, 300); d.onVoice(true, 400)
        d.reset()
        assertFalse(d.voicing)
    }
}
