package com.jetzhu.aac.audio

import com.jetzhu.aac.converse.EchoStage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * C0:麦克风一路分给时间线和识别(以后还有对话)。识别那一头卡住时,时间线那一头一帧不少。
 */
class CaptureSplitTest {

    @Test
    fun a_stuck_recognition_side_never_holds_up_the_recording_side() = runBlocking {
        CaptureStats.reset()
        val ch = recognitionChannel(capacity = 8)
        val gate = CompletableDeferred<Unit>()
        // 识别那一头:取了第一帧就卡住
        val consumer = launch(Dispatchers.Default) {
            for (f in ch) { gate.await(); CaptureStats.recognitionFed.incrementAndGet() }
        }
        var encoded = 0
        repeat(600) { i ->   // 一分钟的帧
            val f = CapturedFrame(FloatArray(1600), i * 100L)
            encoded++   // 时间线那一头:先编码
            assertTrue("往识别那一份放永远不等", ch.trySend(f).isSuccess)
        }
        assertEquals("时间线一帧不少", 600, encoded)
        assertTrue("识别那一份丢了旧的", CaptureStats.recognitionDropped.get() >= 600 - 8 - 1)
        gate.complete(Unit); ch.close(); consumer.join()
        assertEquals("剩下的都喂了", 600L, CaptureStats.recognitionDropped.get() + CaptureStats.recognitionFed.get())
    }

    @Test
    fun without_a_conversation_the_recognition_copy_is_the_microphone_frame_itself() {
        val mic = FloatArray(1600) { it / 1600f }
        assertSame(mic, ConversationFeed.echoStage.process(mic, 0))
        assertSame(mic, EchoStage.PASS_THROUGH.process(mic, 0))
    }

    @Test
    fun injected_test_audio_replaces_frames_in_order_then_stops() {
        while (InjectedAudio.take(1600) != null) { /* 清空 */ }
        InjectedAudio.queue(FloatArray(2000) { 0.5f })
        val a = InjectedAudio.take(1600)!!
        val b = InjectedAudio.take(1600)!!
        assertEquals(0.5f, a[1599])
        assertEquals("不够一帧的补静音", 0f, b[400])
        assertEquals(0.5f, b[399])
        assertEquals(null, InjectedAudio.take(1600))
    }

    @Test
    fun a_detached_sink_also_resets_the_echo_stage_but_only_its_own() {
        val s1 = object : ConversationSink {}
        val s2 = object : ConversationSink {}
        ConversationFeed.attach(s1)
        ConversationFeed.setEchoStage { m, _ -> FloatArray(m.size) }
        ConversationFeed.detach(s2)
        assertSame(s1, ConversationFeed.sink)
        ConversationFeed.detach(s1)
        assertEquals(null, ConversationFeed.sink)
        val mic = FloatArray(4) { 1f }
        assertSame(mic, ConversationFeed.echoStage.process(mic, 0))
    }
}
