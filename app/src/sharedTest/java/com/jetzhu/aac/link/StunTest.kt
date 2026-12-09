package com.jetzhu.aac.link

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * STUN 服务器怎么挑:先问公共的,一个都问不到才用自己的([StunChooser])。
 *
 * 报文的样本和电脑端的测试(`companion/tests/link_test.py` 里的 `STUN_*`)是同一组,取自 RFC 5769。
 * "真的去问"那几条用的是本机回环上的假 STUN 服务器,不出这台设备。
 */
class StunTest {

    /**
     * 本机回环上的假 STUN 服务器:答"你的地址"就是请求来的那个地址。
     * [silent] 不应答;头 [drop] 个请求不应答;[decoy] 先回一个事务号不对的包,再回对的。
     */
    private class FakeStun(@Volatile var silent: Boolean = false, private val drop: Int = 0, private val decoy: Boolean = false) {
        private val socket = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
        val received = AtomicInteger()
        val url = "stun:127.0.0.1:${socket.localPort}"

        init {
            thread(isDaemon = true, name = "fake-stun") {
                val buf = ByteArray(1500)
                try {
                    while (true) {
                        val packet = DatagramPacket(buf, buf.size)
                        socket.receive(packet)
                        if (packet.length < 20 || buf[0] != 0.toByte() || buf[1] != 1.toByte()) continue
                        val n = received.incrementAndGet()
                        if (silent || n <= drop) continue
                        val txid = buf.copyOfRange(8, 20)
                        if (decoy) send(success(ByteArray(12), packet), packet)
                        send(success(txid, packet), packet)
                    }
                } catch (e: SocketException) { // close() 了
                }
            }
        }

        private fun send(data: ByteArray, to: DatagramPacket) = socket.send(DatagramPacket(data, data.size, to.address, to.port))

        private fun success(txid: ByteArray, from: DatagramPacket): ByteArray {
            val cookie = ByteBuffer.allocate(4).putInt(StunMessage.MAGIC_COOKIE).array()
            val address = from.address.address.also { for (i in it.indices) it[i] = (it[i].toInt() xor cookie[i].toInt()).toByte() }
            return ByteBuffer.allocate(32)
                .putShort(0x0101).putShort(12).putInt(StunMessage.MAGIC_COOKIE).put(txid)
                .putShort(0x0020).putShort(8).put(0).put(1).putShort((from.port xor 0x2112).toShort()).put(address)
                .array()
        }

        fun close() = socket.close()
    }

    private val servers = ArrayList<FakeStun>()

    private fun fake(silent: Boolean = false, drop: Int = 0, decoy: Boolean = false) =
        FakeStun(silent, drop, decoy).also { servers += it }

    @After
    fun tearDown() = servers.forEach { it.close() }

    private fun hex(text: String) = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun parse(data: ByteArray, txid: ByteArray = TXID) = StunMessage.parseBindingResponse(data, data.size, txid)

    // ---- 报文 ----

    @Test
    fun the_request_is_twenty_bytes_and_matches_the_sample() {
        // 里面只有类型、长度、魔数和事务号:没有任何能认出这个 App 的东西
        assertArrayEquals(hex("000100002112a442b7e7a701bc34d686fa87dfae"), StunMessage.bindingRequest(TXID))
    }

    @Test
    fun the_address_in_an_answer_is_read_correctly() {
        val v4 = parse(V4)
        assertNotNull(v4)
        assertEquals("192.0.2.1", v4!!.address.hostAddress)
        assertEquals(32853, v4.port)
        val v6 = parse(hex("010100182112a442b7e7a701bc34d686fa87dfae002000140002a1470113a9faa5d3f179bc25f4b5bed2b9d9"))
        assertEquals(InetAddress.getByName("2001:db8:1234:5678:11:2233:4455:6677"), v6!!.address)
        assertEquals(32853, v6.port)
        // 只有老式的明文地址,前面还夹着一个长度不是 4 的倍数的属性
        val plain = parse(hex("010100182112a442b7e7a701bc34d686fa87dfae8022000561626364650000000001000800018055c0000201"))
        assertEquals("192.0.2.1", plain!!.address.hostAddress)
        assertEquals(32853, plain.port)
        // 两种都有:用异或过的那个
        val both = parse(hex("010100182112a442b7e7a701bc34d686fa87dfae00010008000100017f000001002000080001a147e112a643"))
        assertEquals("192.0.2.1", both!!.address.hostAddress)
    }

    @Test
    fun anything_that_is_not_the_answer_to_our_request_is_ignored() {
        assertNull("事务号不对", parse(V4, ByteArray(12)))
        assertNull("截掉一个字节", parse(V4.copyOf(V4.size - 1)))
        assertNull("不到一个头", parse(V4.copyOf(19)))
        assertNull("是出错的应答", parse(hex("0111") + V4.copyOfRange(2, V4.size)))
        assertNull("魔数不对", parse(V4.copyOf(4) + ByteArray(4) + V4.copyOfRange(8, V4.size)))
        assertNull("是请求,不是应答", parse(StunMessage.bindingRequest(TXID)))
        assertNull("只看给定的长度", StunMessage.parseBindingResponse(V4 + ByteArray(8), 19, TXID))
    }

    @Test
    fun server_addresses_are_parsed() {
        assertEquals("example.org" to 3478, StunMessage.parseUrl("stun:example.org:3478"))
        assertEquals("端口不写就是 3478", "example.org" to 3478, StunMessage.parseUrl("stun:example.org"))
        assertEquals("2001:db8::1" to 3479, StunMessage.parseUrl("STUN:[2001:db8::1]:3479"))
        for (bad in listOf("stuns:example.org:5349", "turn:example.org", "stun:", "stun:a:0", "stun:a:99999", "stun:a b:1", "stun:[::1", "http://a")) {
            assertNull(bad, StunMessage.parseUrl(bad))
        }
    }

    // ---- 真的去问(本机回环)----

    @Test
    fun the_first_server_to_answer_is_returned() {
        val good = fake()
        val dead = fake(silent = true)
        val t0 = System.nanoTime()
        assertEquals(good.url, StunProbe.firstAnswer(listOf(dead.url, good.url)))
        assertTrue("有一个答了就返回,不等另一个", (System.nanoTime() - t0) / 1_000_000 < 400)
    }

    @Test
    fun a_silent_server_is_asked_three_times_within_the_window() {
        val dead = fake(silent = true)
        val t0 = System.nanoTime()
        assertNull(StunProbe.firstAnswer(listOf(dead.url)))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("等满 0.8 秒(实际 $ms ms)", ms in 750..1400)
        assertEquals(3, dead.received.get())
    }

    @Test
    fun a_lost_request_is_sent_again() {
        val lossy = fake(drop = 2)
        assertEquals(lossy.url, StunProbe.firstAnswer(listOf(lossy.url)))
        assertEquals("第三次才问到", 3, lossy.received.get())
    }

    @Test
    fun a_packet_with_the_wrong_transaction_id_is_not_taken_for_an_answer() {
        val decoy = fake(decoy = true)
        assertEquals(decoy.url, StunProbe.firstAnswer(listOf(decoy.url)))
    }

    @Test
    fun nothing_usable_to_ask_returns_at_once() {
        val t0 = System.nanoTime()
        assertNull(StunProbe.firstAnswer(listOf("stuns:127.0.0.1:1", "turn:x")))
        assertNull(StunProbe.firstAnswer(emptyList()))
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 200)
    }

    // ---- 先公共的,问不到才用自己的 ----

    @Test
    fun public_servers_are_used_and_our_own_is_not_touched_while_one_of_them_answers() {
        val public = fake()
        val publicDead = fake(silent = true)
        val own = fake()
        val c = StunChooser(now = { 0L }).choose(listOf(publicDead.url, public.url), listOf(own.url), "wifi")
        assertEquals(StunChooser.Tier.PUBLIC, c.tier)
        assertEquals("交给 WebRTC 的是公共的那一整档", listOf(publicDead.url, public.url), c.servers)
        assertEquals("自己的那个一个包都没收到", 0, own.received.get())
    }

    @Test
    fun our_own_server_is_used_when_no_public_one_answers() {
        val public = fake(silent = true)
        val own = fake()
        val t0 = System.nanoTime()
        val c = StunChooser(now = { 0L }).choose(listOf(public.url), listOf(own.url), "wifi")
        assertEquals(StunChooser.Tier.OWN, c.tier)
        assertEquals(listOf(own.url), c.servers)
        assertFalse(c.skippedPublic)
        assertTrue("先等了公共的 0.8 秒", (System.nanoTime() - t0) / 1_000_000 in 750..1500)
        assertEquals(3, public.received.get())
    }

    /** 记下每次问的是哪一档;[alive] 里有的服务器才算答了 */
    private class Script(var alive: Set<String>) {
        val asked = ArrayList<List<String>>()
        val probe: (List<String>) -> String? = { urls ->
            asked += urls
            urls.firstOrNull { it in alive }
        }
    }

    private val public = listOf("stun:p1.example:3478", "stun:p2.example:3478")
    private val own = listOf("stun:own.example:3478")

    @Test
    fun unreachable_public_servers_are_remembered_for_two_minutes_on_the_same_network() {
        var clock = 1_000L
        val script = Script(alive = own.toSet())
        val chooser = StunChooser(script.probe, { clock })

        assertEquals(StunChooser.Tier.OWN, chooser.choose(public, own, "wifi").tier)
        assertEquals("先问公共的,再问自己的", listOf(public, own), script.asked)

        script.asked.clear()
        clock += 60_000
        val again = chooser.choose(public, own, "wifi")
        assertEquals(StunChooser.Tier.OWN, again.tier)
        assertTrue(again.skippedPublic)
        assertEquals("一分钟后:不再白等公共的,直接问自己的", listOf(own), script.asked)

        script.asked.clear()
        script.alive = (public + own).toSet()
        clock += 59_000
        assertEquals("两分钟之内,公共的就算恢复了也还是用自己的", StunChooser.Tier.OWN, chooser.choose(public, own, "wifi").tier)

        script.asked.clear()
        clock += 2_000
        val later = chooser.choose(public, own, "wifi")
        assertEquals("从发现的那一刻起过了两分钟:重新从公共的问起", StunChooser.Tier.PUBLIC, later.tier)
        assertEquals(listOf(public), script.asked)
        assertEquals(public, later.servers)
    }

    @Test
    fun a_change_of_network_forgets_what_was_remembered() {
        val script = Script(alive = own.toSet())
        val chooser = StunChooser(script.probe, { 0L })
        chooser.choose(public, own, "wifi")
        script.asked.clear()
        script.alive = (public + own).toSet()
        assertEquals("换到移动网络:从公共的问起", StunChooser.Tier.PUBLIC, chooser.choose(public, own, "mobile").tier)
        assertEquals(listOf(public), script.asked)
    }

    @Test
    fun a_different_public_list_is_not_covered_by_what_was_remembered() {
        val script = Script(alive = own.toSet())
        val chooser = StunChooser(script.probe, { 0L })
        chooser.choose(public, own, "wifi")
        script.asked.clear()
        val other = listOf("stun:p3.example:3478")
        chooser.choose(other, own, "wifi")
        assertEquals("另一个直连码里的公共服务器没问过:照样先问", listOf(other, own), script.asked)
    }

    @Test
    fun when_the_shortcut_fails_the_public_servers_are_asked_again_before_giving_up() {
        val script = Script(alive = own.toSet())
        val chooser = StunChooser(script.probe, { 0L })
        chooser.choose(public, own, "wifi")
        // 然后反过来:自己的坏了,公共的好了
        script.asked.clear()
        script.alive = public.toSet()
        val c = chooser.choose(public, own, "wifi")
        assertEquals(StunChooser.Tier.PUBLIC, c.tier)
        assertEquals(listOf(own, public), script.asked)
        // 都坏了:走近路 → 自己的不答 → 公共的再问一遍 → 才算都问不到
        script.alive = own.toSet()
        chooser.choose(public, own, "wifi")
        script.asked.clear()
        script.alive = emptySet()
        assertEquals(StunChooser.Tier.NONE, chooser.choose(public, own, "wifi").tier)
        assertEquals(listOf(own, public), script.asked)
    }

    @Test
    fun nothing_answers_means_no_stun_and_nothing_is_remembered() {
        val script = Script(alive = emptySet())
        val chooser = StunChooser(script.probe, { 0L })
        val c = chooser.choose(public, own, "wifi")
        assertEquals(StunChooser.Tier.NONE, c.tier)
        assertTrue(c.servers.isEmpty())
        script.asked.clear()
        chooser.choose(public, own, "wifi")
        assertEquals("下一次还是从公共的问起", listOf(public, own), script.asked)
    }

    @Test
    fun one_tier_alone_and_no_tier_at_all() {
        val script = Script(alive = own.toSet())
        val chooser = StunChooser(script.probe, { 0L })
        val onlyOwn = chooser.choose(emptyList(), own, null)
        assertEquals(StunChooser.Tier.OWN, onlyOwn.tier)
        assertFalse(onlyOwn.skippedPublic)
        assertEquals("早先的直连码:只有一档,问不到就是问不到", StunChooser.Tier.NONE, chooser.choose(public, emptyList(), null).tier)
        script.asked.clear()
        val off = chooser.choose(emptyList(), emptyList(), null)
        assertEquals(StunChooser.Tier.OFF, off.tier)
        assertTrue("一个都没配:不问", script.asked.isEmpty())
        // 写坏的、两档里重复的
        script.asked.clear()
        chooser.choose(listOf("turn:x", own[0]), own + "stuns:y:1", null)
        assertEquals("重复的只算公共的;不是 stun: 的不问", listOf(own), script.asked)
    }

    @Test
    fun the_log_line_names_no_server() {
        val script = Script(alive = own.toSet())
        val c = StunChooser(script.probe, { 0L }).choose(public, own, "wifi")
        assertFalse(c.describe().contains("example"))
        assertTrue(c.describe().startsWith("自己的"))
    }

    private companion object {
        /** RFC 5769 的事务号 */
        val TXID = ByteArray(12).also { ByteBuffer.wrap(it).putInt(0xb7e7a701.toInt()).putInt(0xbc34d686.toInt()).putInt(0xfa87dfae.toInt()) }

        /** 应答样本:异或过的 IPv4 地址 192.0.2.1:32853 */
        val V4 = ByteBuffer.allocate(32)
            .putShort(0x0101).putShort(12).putInt(0x2112A442).put(TXID)
            .putShort(0x0020).putShort(8).putInt(0x0001a147).putInt(0xe112a643.toInt())
            .array()
    }
}
