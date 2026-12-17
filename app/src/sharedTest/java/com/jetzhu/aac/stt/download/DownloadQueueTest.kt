package com.jetzhu.aac.stt.download

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** 几个模型排一个队(设计 10.1):同时只下一个,优先级高的先,正在下的低优先级的被要求让出。 */
class DownloadQueueTest {
    @Test
    fun one_at_a_time_and_by_priority() = runBlocking {
        val q = DownloadQueue()
        val order = Collections.synchronizedList(mutableListOf<String>())
        val release = CompletableDeferred<Unit>()
        val first = async(Dispatchers.Default) { q.withTurn(1, {}) { order += "punct"; release.await() } }
        while (order.isEmpty()) delay(5)
        val queued = Collections.synchronizedList(mutableListOf<String>())
        val qwen = async(Dispatchers.Default) { q.withTurn(2, { queued += "qwen" }) { order += "qwen" } }
        delay(30)
        val sherpa = async(Dispatchers.Default) { q.withTurn(0, { queued += "sherpa" }) { order += "sherpa" } }
        delay(30)
        assertEquals(listOf("punct"), order.toList())
        assertEquals(setOf("qwen", "sherpa"), queued.toSet())
        release.complete(Unit)
        withTimeout(2_000) { first.await(); qwen.await(); sherpa.await() }
        assertEquals(listOf("punct", "sherpa", "qwen"), order.toList())
    }

    @Test
    fun a_higher_priority_waiter_asks_the_holder_to_yield() = runBlocking {
        val q = DownloadQueue()
        val started = CompletableDeferred<DownloadQueue.Ticket>()
        val holder = async(Dispatchers.Default) {
            q.withTurn(2, {}) { t ->
                started.complete(t)
                while (!t.yieldRequested) delay(5)
                "yielded"
            }
        }
        val t = started.await()
        assertFalse(t.yieldRequested)
        val sherpa = async(Dispatchers.Default) { q.withTurn(0, {}) { "sherpa" } }
        assertEquals("yielded", withTimeout(2_000) { holder.await() })
        assertEquals("sherpa", withTimeout(2_000) { sherpa.await() })
        assertTrue(t.yieldRequested)
    }

    @Test
    fun same_priority_does_not_ask_to_yield() = runBlocking {
        val q = DownloadQueue()
        val started = CompletableDeferred<DownloadQueue.Ticket>()
        val release = CompletableDeferred<Unit>()
        val holder = async(Dispatchers.Default) { q.withTurn(1, {}) { t -> started.complete(t); release.await() } }
        val t = started.await()
        val other = async(Dispatchers.Default) { q.withTurn(1, {}) { } }
        delay(30)
        assertFalse(t.yieldRequested)
        release.complete(Unit)
        withTimeout(2_000) { holder.await(); other.await() }
    }
}
