package com.jetzhu.aac.audio

import com.jetzhu.aac.stt.LiveTranscriber
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 一路实时转写会话的喂帧和收尾(2026-12-17:识别器卡在 feed 里,"停止"一直停不下来)。
 * 用的是录音服务里同一个喂帧循环([LiveSession.run])。
 * 卡住了(一次 feed / 收尾卡太久)才丢下它;慢但在走的(sherpa 追积压、云端等最后一批)照等,最后几句话不丢。
 */
class LiveSessionTest {

    /** 可配的假识别器:每次 feed 先等 [feedGate](卡住)、再睡 [feedMs](慢);收尾挂起 / 阻塞多久可配 */
    private class FakeTranscriber(
        private val feedGate: CountDownLatch? = null,
        private val feedMs: Long = 0,
        private val finishSuspendMs: Long = 0,
        private val finishBlockMs: Long = 0,
        override val finishTimeoutMs: Long = LiveTranscriber.DEFAULT_FINISH_TIMEOUT_MS,
    ) : LiveTranscriber {
        val fed = AtomicInteger()
        val finished = AtomicInteger()
        val discarded = AtomicInteger()
        val released = AtomicInteger()
        override fun feed(pcm: FloatArray) {
            fed.incrementAndGet()
            feedGate?.await()
            if (feedMs > 0) Thread.sleep(feedMs)
        }
        override suspend fun finish() {
            if (finishSuspendMs > 0) delay(finishSuspendMs)
            if (finishBlockMs > 0) Thread.sleep(finishBlockMs)   // 像卡在原生调用里,取消不了
            finished.incrementAndGet()
        }
        override fun discard() { discarded.incrementAndGet() }
        override fun release() { released.incrementAndGet() }
    }

    private class LogHooks : LiveSession.Hooks {
        val warns: MutableList<String> = Collections.synchronizedList(mutableListOf())
        override fun warn(msg: String, e: Throwable?) { warns += msg }
    }

    /** 和录音服务一样起一路:LAZY launch、填 job、start,协程里先挂识别器再跑 [LiveSession.run] */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    private fun start(session: LiveSession, t: LiveTranscriber, hooks: LiveSession.Hooks = LogHooks()) {
        val job = GlobalScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            if (!session.attach(t)) { t.release(); return@launch }
            session.run(t, hooks)
        }
        session.job = job
        job.start()
    }

    private fun frames(s: LiveSession, n: Int) = repeat(n) { s.channel.trySend(CapturedFrame(FloatArray(1600), it * 100L)) }

    private val fast = LiveSession.StopLimits(stuckFeedMs = 300, finishGraceMs = 100, startMs = 1_000, maxTotalMs = 10_000, pollMs = 20)

    @Test
    fun a_stuck_feed_is_given_up_on_released_once_and_its_queued_frames_are_discarded_when_it_wakes() = runBlocking {
        val gate = CountDownLatch(1)
        val t = FakeTranscriber(feedGate = gate)
        val s = LiveSession(recognitionChannel())
        start(s, t)
        frames(s, 5)
        while (t.fed.get() == 0) Thread.sleep(5)
        val t0 = System.currentTimeMillis()
        assertFalse("卡住了,不等", s.stop(fast))
        val took = System.currentTimeMillis() - t0
        assertTrue("一次 feed 卡过了时限就丢下,实际 ${took}ms", took in 250..2_000)
        assertEquals("feed", s.gaveUpBecause)
        assertTrue(s.isAbandoned)
        assertEquals("丢下时释放了识别器", 1, t.released.get())
        gate.countDown()   // 放开卡住的线程
        s.job!!.join()
        assertEquals("醒来后排着的帧不再喂", 1, t.fed.get())
        assertEquals("被丢下的不收尾", 0, t.finished.get())
        assertEquals("醒来后丢掉缓冲里的", 1, t.discarded.get())
        assertEquals("不会再释放一次", 1, t.released.get())
    }

    @Test
    fun a_healthy_session_drains_finishes_and_releases_once_on_stop() = runBlocking {
        val t = FakeTranscriber()
        val s = LiveSession(recognitionChannel())
        start(s, t)
        frames(s, 10)
        assertTrue(s.stop(fast))
        assertNull(s.gaveUpBecause)
        assertEquals(10, t.fed.get())
        assertEquals(1, t.finished.get())
        assertEquals(0, t.discarded.get())
        assertEquals(1, t.released.get())
        assertFalse(s.isAbandoned)
        assertEquals(0L, s.feedBusyMs(System.currentTimeMillis()))
    }

    @Test
    fun a_slow_but_progressing_backlog_is_drained_not_cut_off() = runBlocking {
        // sherpa 追积压:每帧 40 ms,30 帧要 1.2 秒,比"一次 feed 卡住"的时限(300 ms)长得多,但每一帧都在走
        val t = FakeTranscriber(feedMs = 40)
        val s = LiveSession(recognitionChannel())
        start(s, t)
        frames(s, 30)
        assertTrue("在走的就等", s.stop(fast))
        assertEquals(30, t.fed.get())
        assertEquals("最后一句收尾了", 1, t.finished.get())
    }

    @Test
    fun a_finish_that_takes_long_but_within_its_own_budget_is_waited_for() = runBlocking {
        // 云端等最后一批:收尾要 600 ms,识别器说它最多要 1 秒
        val t = FakeTranscriber(finishSuspendMs = 600, finishTimeoutMs = 1_000)
        val s = LiveSession(recognitionChannel())
        start(s, t)
        frames(s, 3)
        assertTrue(s.stop(fast))
        assertEquals(1, t.finished.get())
        assertEquals(1, t.released.get())
    }

    @Test
    fun a_finish_past_its_budget_is_cut_inside_the_loop_and_the_session_still_ends() = runBlocking {
        val hooks = LogHooks()
        val t = FakeTranscriber(finishSuspendMs = 5_000, finishTimeoutMs = 200)
        val s = LiveSession(recognitionChannel())
        start(s, t, hooks)
        frames(s, 3)
        val t0 = System.currentTimeMillis()
        assertTrue("循环自己按识别器的时限截断收尾,正常结束", s.stop(fast))
        assertTrue(System.currentTimeMillis() - t0 < 2_000)
        assertEquals(0, t.finished.get())
        assertEquals(1, t.released.get())
        assertTrue(hooks.warns.any { "收尾" in it })
    }

    @Test
    fun a_finish_stuck_in_blocking_code_is_given_up_on() = runBlocking {
        // 收尾卡在不响应取消的调用里:过了识别器的时限再加余量就丢下它
        val t = FakeTranscriber(finishBlockMs = 3_000, finishTimeoutMs = 200)
        val s = LiveSession(recognitionChannel())
        start(s, t)
        frames(s, 2)
        val t0 = System.currentTimeMillis()
        assertFalse(s.stop(fast))
        assertTrue(System.currentTimeMillis() - t0 < 2_000)
        assertEquals("finish", s.gaveUpBecause)
        assertEquals(1, t.released.get())
    }

    @Test
    fun a_discarded_session_does_not_feed_or_finish_what_is_queued() = runBlocking {
        val t = FakeTranscriber()
        val s = LiveSession(recognitionChannel())
        s.discard.set(true)
        start(s, t)
        frames(s, 5)
        assertTrue(s.stop(fast))
        assertEquals(0, t.fed.get())
        assertEquals(0, t.finished.get())
        assertEquals(1, t.discarded.get())
        assertEquals(1, t.released.get())
    }

    @Test
    fun the_next_session_waits_for_a_slow_previous_one_then_takes_over() = runBlocking {
        // 换引擎 / 另起时:新的一路先等上一路收完(同一个识别器不同时跑两路),等的这会儿新帧排着不丢
        val old = FakeTranscriber(finishSuspendMs = 400, finishTimeoutMs = 1_000)
        val prev = LiveSession(recognitionChannel())
        start(prev, old)
        frames(prev, 3)
        prev.channel.close()
        val next = FakeTranscriber()
        val cur = LiveSession(recognitionChannel())
        val order = Collections.synchronizedList(mutableListOf<String>())
        @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
        val job = GlobalScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            assertTrue(prev.stop(fast))
            order += "prev-done"
            if (!cur.attach(next)) return@launch
            order += "next-start"
            cur.run(next, LogHooks())
        }
        cur.job = job
        job.start()
        frames(cur, 4)
        assertTrue(cur.stop(fast))
        assertEquals(listOf("prev-done", "next-start"), order.toList())
        assertEquals(1, old.finished.get())
        assertEquals("等的时候排着的帧一帧不少", 4, next.fed.get())
        assertEquals(1, next.finished.get())
    }

    @Test
    fun a_recogniser_attached_after_the_session_was_abandoned_is_refused() {
        val s = LiveSession(recognitionChannel())
        s.abandon()
        val t = FakeTranscriber()
        assertFalse("丢下以后才选好的识别器不能再挂上(没人会释放它)", s.attach(t))
    }
}
