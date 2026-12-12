package com.jetzhu.aac.link

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

/**
 * 建通道的顺序和记性([LinkPool]):先打洞,不通再走中继;记住"这里打洞不通";两条路都不通时歇一会儿。
 * 这里不碰网络:打洞和中继都是假的,只看先后、次数,和每一步之后该不该往下走。
 */
@RunWith(AndroidJUnit4::class)
class LinkPoolTest {

    private val steps = mutableListOf<String>()
    private var clock = 1_000_000L

    private inner class FakeChannel(override val via: LinkChannel.Via) : LinkChannel {
        override var isUsable = true
        var dropNext = false
        var closed = false

        override fun request(method: String, path: String, headers: Map<String, String>, body: ByteArray, timeoutMs: Long, onBody: ((ByteArray) -> Unit)?): DcHttp.Response {
            if (dropNext) {
                dropNext = false
                isUsable = false
                throw LinkDropped("断了")
            }
            steps += "请求走 $via"
            return DcHttp.Response(200, emptyMap(), "ok".toByteArray())
        }

        override fun close() {
            closed = true
            isUsable = false
        }
    }

    private val channels = mutableListOf<FakeChannel>()

    /**
     * @param udp 打洞的结果:null = 连上;否则抛这个异常
     * @param relay 中继的结果,同上
     */
    private fun pool(udp: () -> IOException? = { null }, relay: () -> IOException? = { null }, idleCloseMs: Long = 60_000) = LinkPool(
        connectUdp = { steps += "打洞"; udp()?.let { throw it }; FakeChannel(LinkChannel.Via.UDP).also { channels += it } },
        connectRelay = { steps += "中继"; relay()?.let { throw it }; FakeChannel(LinkChannel.Via.RELAY).also { channels += it } },
        idleCloseMs = idleCloseMs,
        retryQuietMs = 10_000,
        udpBlockedMemoryMs = 300_000,
        now = { clock },
    )

    private val withInvite = LinkCode("https://example.org/aac-mailbox", RelayCipherTest.SECRET, emptyList(), "aacinv1.TTTTTTTTTTTTTTTTTTTTTTTT")
    private val noInvite = LinkCode("https://example.org/aac-mailbox", RelayCipherTest.SECRET, emptyList())

    private fun LinkPool.call(code: LinkCode = withInvite) = runBlocking { post(code, "/v1/chat/completions", emptyMap(), ByteArray(0), 1_000) }

    @Test
    fun hole_punching_comes_first_and_the_relay_is_not_touched_when_it_works() {
        val reply = pool().call()
        assertEquals(LinkChannel.Via.UDP, reply.via)
        assertEquals(listOf("打洞", "请求走 UDP"), steps)
    }

    @Test
    fun when_hole_punching_fails_the_relay_is_used() {
        val reply = pool(udp = { NoUdpPath("两边互相连不上") }).call()
        assertEquals(LinkChannel.Via.RELAY, reply.via)
        assertEquals(listOf("打洞", "中继", "请求走 RELAY"), steps)
    }

    @Test
    fun the_open_channel_is_reused_whichever_way_it_came() {
        val p = pool(udp = { NoUdpPath("不通") })
        p.call()
        p.call()
        assertEquals(listOf("打洞", "中继", "请求走 RELAY", "请求走 RELAY"), steps)
        assertTrue(runBlocking { p.isOpen(withInvite) })
    }

    @Test
    fun a_network_that_blocked_hole_punching_is_remembered_for_a_while() {
        val p = pool(udp = { NoUdpPath("STUN 没有应答") })
        p.call()
        channels.single().isUsable = false                // 那条中继后来断了(或者闲置被关了)
        steps.clear()
        clock += 60_000
        p.call()
        assertEquals("一分钟后:不再白等打洞,直接走中继", listOf("中继", "请求走 RELAY"), steps)

        channels.last().isUsable = false
        steps.clear()
        clock += 300_000
        p.call()
        assertEquals("过了记性的时限:重新从打洞试起", listOf("打洞", "中继", "请求走 RELAY"), steps)
    }

    @Test
    fun changing_network_closes_the_kept_channel_and_forgets_that_hole_punching_failed() {
        var udpBlocked = true                              // 在移动数据上打洞不通,走了中继
        val p = pool(udp = { if (udpBlocked) NoUdpPath("STUN 没有应答") else null })
        assertEquals(LinkChannel.Via.RELAY, p.call().via)
        val onMobile = channels.single()

        udpBlocked = false                                 // 连上了家里的 Wi-Fi
        runBlocking { p.networkChanged() }
        assertTrue("旧网络上的那条关掉了", onMobile.closed)
        steps.clear()
        clock += 5_000                                     // 还在"打洞不通"的记性时限里
        assertEquals("换了网络:从打洞试起,不直接走中继", LinkChannel.Via.UDP, p.call().via)
        assertEquals(listOf("打洞", "请求走 UDP"), steps)
    }

    @Test
    fun changing_network_lifts_the_pause_after_both_ways_failed() {
        var down = true
        val p = pool(udp = { if (down) NoUdpPath("没网") else null }, relay = { if (down) IOException("没网") else null })
        assertThrows(LinkUnavailable::class.java) { p.call() }
        down = false
        runBlocking { p.networkChanged() }
        steps.clear()
        assertEquals("刚连上网就能连,不用等歇着的那 10 秒", LinkChannel.Via.UDP, p.call().via)
    }

    @Test
    fun a_computer_that_did_not_answer_is_not_remembered_as_a_blocked_network() {
        var udpFails = true
        val p = pool(udp = { if (udpFails) IOException("电脑端没有回应") else null })
        p.call()                                          // 打洞没连上(不是网络的原因),中继连上了
        channels.single().isUsable = false
        udpFails = false
        steps.clear()
        clock += 60_000
        assertEquals(LinkChannel.Via.UDP, p.call().via)
        assertEquals(listOf("打洞", "请求走 UDP"), steps)
    }

    @Test
    fun without_an_invitation_code_there_is_no_relay() {
        val p = pool(udp = { NoUdpPath("不通") })
        val e = assertThrows(LinkUnavailable::class.java) { p.call(noInvite) }
        assertTrue(e.message, "不通" in e.message!!)
        assertEquals(listOf("打洞"), steps)
        steps.clear()
        clock += 60_000
        assertThrows(LinkUnavailable::class.java) { p.call(noInvite) }
        assertEquals("没有中继可走时,下次还是试打洞(不会因为'记住了'而什么都不试)", listOf("打洞"), steps)
    }

    @Test
    fun when_both_fail_the_caller_hears_both_reasons_and_retries_are_held_off() {
        val p = pool(udp = { IOException("电脑端没有回应") }, relay = { IOException("电脑端没有在中继上等着") })
        val e = assertThrows(LinkUnavailable::class.java) { p.call() }
        assertTrue(e.message, "电脑端没有回应" in e.message!! && "电脑端没有在中继上等着" in e.message!!)
        steps.clear()
        clock += 5_000
        val again = assertThrows(LinkUnavailable::class.java) { p.call() }
        assertTrue(again.message, "刚试过" in again.message!!)
        assertTrue("10 秒内不再试", steps.isEmpty())
        clock += 6_000
        assertThrows(LinkUnavailable::class.java) { p.call() }
        assertEquals(listOf("打洞", "中继"), steps)
    }

    @Test
    fun a_kept_channel_that_turns_out_dead_is_replaced_once() {
        val p = pool()
        p.call()
        channels.single().dropNext = true                 // 看着还能用,一发请求才发现断了
        steps.clear()
        assertEquals(LinkChannel.Via.UDP, p.call().via)
        assertEquals(listOf("打洞", "请求走 UDP"), steps)
        assertTrue("断掉的那条被关掉", channels.first().closed)
    }

    @Test
    fun a_new_channel_that_drops_at_once_is_not_retried() {
        val p = LinkPool(
            connectUdp = { steps += "打洞"; FakeChannel(LinkChannel.Via.UDP).also { it.dropNext = true; channels += it } },
            connectRelay = { steps += "中继"; FakeChannel(LinkChannel.Via.RELAY) },
            now = { clock },
        )
        assertThrows(LinkDropped::class.java) { p.call() }
        assertEquals(listOf("打洞"), steps)
    }

    @Test
    fun the_debug_switch_skips_hole_punching() {
        val p = pool().also { it.skipUdp = true }
        assertEquals(LinkChannel.Via.RELAY, p.call().via)
        assertEquals(listOf("中继", "请求走 RELAY"), steps)
    }

    @Test
    fun an_idle_channel_is_closed_and_the_next_call_builds_a_new_one() {
        val p = pool(idleCloseMs = 150)
        p.call()
        clock += 1_000
        runBlocking { delay(600) }                        // 关闭是后台定时做的(真的等;时钟是假的,所以两个都要走)
        assertTrue("闲置的通道被关掉", channels.single().closed)
        assertFalse(runBlocking { p.isOpen(withInvite) })
        steps.clear()
        p.call()
        assertEquals(listOf("打洞", "请求走 UDP"), steps)
    }

    @Test
    fun closeAll_closes_what_is_kept() {
        val p = pool()
        p.call()
        runBlocking { p.closeAll() }
        assertTrue(channels.single().closed)
        assertFalse(runBlocking { p.isOpen(withInvite) })
    }
}
