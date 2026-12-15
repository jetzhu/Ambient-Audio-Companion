package com.jetzhu.aac.link

import androidx.test.ext.junit.runners.AndroidJUnit4
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 手机经中继连到电脑([RelayLink])。这里的"碰头点 + 电脑"是一个假的 WebSocket 服务(MockWebServer):
 * 它按电脑端的做法握手([RelayCipher] 的电脑一侧)、解出请求、封好应答发回去。
 * 两边算出来的东西和真电脑端(Python)是否一致,由 [RelayCipherTest] 的样本管;真碰头点和真电脑端的联调在设备测试之外做。
 */
@RunWith(AndroidJUnit4::class)
class RelayLinkTest {

    private lateinit var server: MockWebServer
    private val psk = Sealing(RelayCipherTest.SECRET).relayPsk
    private val links = mutableListOf<RelayLink>()

    @Before
    fun setUp() {
        server = MockWebServer().also { it.start() }
    }

    @After
    fun tearDown() {
        links.forEach { it.close() }
        runCatching { server.shutdown() }
    }

    private fun code(invite: String? = INVITE) =
        LinkCode(server.url("/aac-mailbox").toString().trimEnd('/'), RelayCipherTest.SECRET, emptyList(), invite)

    private fun link(invite: String? = INVITE) = RelayLink(code(invite)).also { links += it }

    private enum class Mode { NORMAL, SILENT, CLOSE_ON_REQUEST, GARBAGE_ON_REQUEST, HOLD }

    /** 假的电脑端。[answer] 拿到请求头(JSON)和请求体,给出应答体 */
    private inner class FakePc(
        private val psk: ByteArray = this@RelayLinkTest.psk,
        private val mode: Mode = Mode.NORMAL,
        private val answer: (head: String, body: ByteArray) -> ByteArray = { _, body -> body },
    ) : WebSocketListener() {
        /** 线上经过的每一条消息(两个方向),原样 */
        val wire = CopyOnWriteArrayList<ByteArray>()
        val heads = CopyOnWriteArrayList<String>()
        /** 手机说"不等了"(REQ_CANCEL)的请求号 */
        val cancels = CopyOnWriteArrayList<Int>()
        val secured = CountDownLatch(1)
        @Volatile var socket: WebSocket? = null
        @Volatile var problem: Throwable? = null

        private var cipher: RelayCipher? = null
        private var stage = 0
        private val head = HashMap<Int, String>()
        private val body = HashMap<Int, ByteArrayOutputStream>()

        override fun onOpen(webSocket: WebSocket, response: Response) {
            socket = webSocket
        }

        private fun out(ws: WebSocket, data: ByteArray) {
            wire += data
            ws.send(data.toByteString())
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            val data = bytes.toByteArray()
            wire += data
            try {
                when (stage) {
                    0 -> {
                        if (mode == Mode.SILENT) return
                        val c = RelayCipher.create(psk, isClient = false).also { cipher = it }
                        c.complete(data)
                        out(webSocket, c.hello)
                        out(webSocket, c.seal(RelayCipher.OK))
                        stage = 1
                    }
                    1 -> {
                        check(cipher!!.open(data).contentEquals(RelayCipher.OK)) { "手机的确认不对" }
                        stage = 2
                        secured.countDown()
                    }
                    else -> {
                        val f = DcHttp.parse(ByteBuffer.wrap(cipher!!.open(data)))!!
                        when (f.type) {
                            DcHttp.REQ_HEAD -> {
                                if (mode == Mode.CLOSE_ON_REQUEST) return run { webSocket.close(1000, "bye") }
                                if (mode == Mode.GARBAGE_ON_REQUEST) return out(webSocket, ByteArray(40) { 7 })
                                head[f.rid] = String(f.payload)
                                body[f.rid] = ByteArrayOutputStream()
                            }
                            DcHttp.REQ_BODY -> body[f.rid]?.write(f.payload)
                            DcHttp.REQ_END -> {
                                val h = head.remove(f.rid) ?: return
                                heads += h
                                if (mode == Mode.HOLD) return     // 像排着队的模型服务:一直不应答
                                respond(webSocket, f.rid, answer(h, body.remove(f.rid)!!.toByteArray()))
                            }
                            DcHttp.REQ_CANCEL -> cancels += f.rid
                        }
                    }
                }
            } catch (t: Throwable) {
                problem = t
                webSocket.close(1011, "fake pc failed")
            }
        }

        private fun respond(ws: WebSocket, rid: Int, payload: ByteArray) {
            val c = cipher!!
            out(ws, c.seal(DcHttp.frame(DcHttp.RES_HEAD, rid, """{"status":200,"headers":{"content-type":"application/json"}}""".toByteArray())))
            var at = 0
            while (at < payload.size) {
                val n = minOf(DcHttp.MAX_PAYLOAD, payload.size - at)
                out(ws, c.seal(DcHttp.frame(DcHttp.RES_BODY, rid, payload, at, n)))
                at += n
            }
            out(ws, c.seal(DcHttp.frame(DcHttp.RES_END, rid)))
        }
    }

    private fun serve(pc: FakePc) = pc.also { server.enqueue(MockResponse().withWebSocketUpgrade(it)) }

    private fun ByteArray.contains(needle: ByteArray): Boolean =
        (0..size - needle.size).any { i -> needle.indices.all { this[i + it] == needle[it] } }

    private fun waitUntil(what: String, limitMs: Long = 3_000, done: () -> Boolean) {
        val end = System.nanoTime() + limitMs * 1_000_000
        while (!done()) {
            if (System.nanoTime() > end) throw AssertionError("等了 $limitMs ms:$what")
            Thread.sleep(10)
        }
    }

    @Test
    fun the_phone_dials_the_pairs_own_relay_name_with_the_invitation_code() {
        val pc = serve(FakePc())
        val l = link()
        l.connect(5_000)
        assertTrue(l.isUsable)
        assertEquals(LinkChannel.Via.RELAY, l.via)
        val upgrade = server.takeRequest(2, TimeUnit.SECONDS)!!
        assertEquals("/aac-mailbox/r/${RelayCipherTest.RELAY_TOPIC}?role=dial", upgrade.path)
        assertEquals("Bearer $INVITE", upgrade.getHeader("Authorization"))
        assertTrue("电脑端也确认了密钥", pc.secured.await(2, TimeUnit.SECONDS))
        assertEquals(null, pc.problem)
    }

    @Test
    fun a_call_goes_through_and_nothing_readable_crosses_the_relay() {
        val secretWords = "只有手机和电脑看得见的一句话"
        val pc = serve(FakePc { _, body -> "应答:${String(body)}".toByteArray() })
        val l = link()
        l.connect(5_000)
        val r = l.request("POST", "/v1/chat/completions", mapOf("authorization" to "Bearer sk-own-model"), secretWords.toByteArray(), 5_000)
        assertEquals(200, r.status)
        assertEquals("application/json", r.headers["content-type"])
        assertEquals("应答:$secretWords", String(r.body))
        assertTrue(pc.heads.single(), "/v1/chat/completions" in pc.heads.single() && "sk-own-model" in pc.heads.single())
        // 碰头点能看到的只有线上的这些字节:里面找不到内容、路径、模型的密钥
        assertTrue(pc.wire.size >= 9)
        for (plain in listOf(secretWords, "/v1/chat/completions", "sk-own-model", "应答", "content-type")) {
            assertFalse(plain, pc.wire.any { it.contains(plain.toByteArray()) })
        }
    }

    @Test
    fun large_bodies_are_split_and_put_back_together_both_ways() {
        val big = ByteArray(DcHttp.MAX_PAYLOAD * 3 + 123) { (it % 251).toByte() }
        val pc = serve(FakePc { _, body -> body.reversedArray() })
        val l = link()
        l.connect(5_000)
        val r = l.request("POST", "/v1/chat/completions", emptyMap(), big, 5_000)
        assertArrayEquals(big.reversedArray(), r.body)
        assertTrue("每条消息都不超过碰头点的上限(64 KiB)", pc.wire.all { it.size <= 64 * 1024 })
        assertTrue("一帧一条消息:16 KiB 加 16 字节校验", pc.wire.maxOf { it.size } == DcHttp.CHUNK + 16)
    }

    @Test
    fun several_calls_share_one_relay_connection() {
        serve(FakePc { head, body -> body })
        val l = link()
        l.connect(5_000)
        val results = arrayOfNulls<String>(6)
        (0 until 6).map { i ->
            thread { results[i] = String(l.request("POST", "/x", emptyMap(), ("第 $i 个" + "字".repeat(i * 3000)).toByteArray(), 5_000).body) }
        }.forEach { it.join(10_000) }
        for (i in 0 until 6) assertEquals("第 $i 个" + "字".repeat(i * 3000), results[i])
        assertEquals("只连了一次", 1, server.requestCount)
    }

    @Test
    fun no_computer_waiting_is_tried_twice_then_explained() {
        repeat(2) { server.enqueue(MockResponse().setResponseCode(404)) }
        val l = link()
        val e = assertThrows(IOException::class.java) { l.connect(5_000) }
        assertTrue(e.message, "电脑端没有在中继上等着" in e.message!!)
        assertEquals(2, server.requestCount)
        assertFalse(l.isUsable)
    }

    @Test
    fun a_computer_that_shows_up_on_the_second_try_is_reached() {
        server.enqueue(MockResponse().setResponseCode(404))
        serve(FakePc())
        val l = link()
        l.connect(5_000)
        assertEquals("ok", String(l.request("POST", "/x", emptyMap(), "ok".toByteArray(), 5_000).body))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun refusals_from_the_meeting_point_are_explained_and_not_retried() {
        for ((status, words) in listOf(401 to "邀请码", 429 to "额度", 503 to "额度", 500 to "500")) {
            val before = server.requestCount
            server.enqueue(MockResponse().setResponseCode(status))
            val e = assertThrows(IOException::class.java) { link().connect(5_000) }
            assertTrue("$status: ${e.message}", words in e.message!!)
            assertEquals("$status 不重试", before + 1, server.requestCount)
        }
    }

    @Test
    fun without_an_invitation_code_the_relay_is_not_even_contacted() {
        val e = assertThrows(IOException::class.java) { link(invite = null).connect(5_000) }
        assertTrue(e.message, "邀请码" in e.message!!)
        assertEquals(0, server.requestCount)
    }

    @Test
    fun a_far_end_that_does_not_hold_the_pairing_secret_is_refused() {
        // 别人的电脑(或者碰头点自己)冒充:它没有配对密钥,算不出同样的密钥,确认那一条打不开
        serve(FakePc(psk = ByteArray(32) { 9 }))
        val l = link()
        val e = assertThrows(IOException::class.java) { l.connect(5_000) }
        assertTrue(e.message, "握手验证不过" in e.message!!)
        assertFalse(l.isUsable)
        assertThrows(LinkDropped::class.java) { l.request("POST", "/x", emptyMap(), ByteArray(0), 1_000) }
    }

    @Test
    fun giving_up_on_a_call_tells_the_computer_to_stop_it() {
        // 超时:手机不等了,告诉电脑停下(电脑断开到模型服务的连接,模型服务不再接着生成)
        val pc = serve(FakePc(mode = Mode.HOLD))
        val l = link()
        l.connect(5_000)
        assertThrows(IOException::class.java) { l.request("POST", "/x", emptyMap(), "hi".toByteArray(), 300) }
        waitUntil("电脑收到了不等了") { pc.cancels.size == 1 }

        // 调用方取消(协程取消会打断等应答的线程):也告诉电脑
        var caught: Throwable? = null
        val t = thread { caught = runCatching { l.request("POST", "/x", emptyMap(), "hi".toByteArray(), 20_000) }.exceptionOrNull() }
        waitUntil("电脑收到了第二个请求") { pc.heads.size == 2 }
        t.interrupt()
        t.join(3_000)
        assertTrue(caught.toString(), caught is InterruptedException)
        waitUntil("电脑收到了第二个不等了") { pc.cancels.size == 2 }
        assertEquals(2, pc.cancels.toSet().size)
        assertTrue("连接照常能用", l.isUsable)
    }

    @Test
    fun a_call_that_was_answered_sends_no_cancel() {
        val pc = serve(FakePc())
        val l = link()
        l.connect(5_000)
        assertEquals("ok", String(l.request("POST", "/x", emptyMap(), "ok".toByteArray(), 5_000).body))
        Thread.sleep(200)
        assertTrue(pc.cancels.isEmpty())
    }

    @Test
    fun a_far_end_that_never_answers_the_handshake_times_out() {
        serve(FakePc(mode = Mode.SILENT))
        val l = link()
        val t0 = System.nanoTime()
        val e = assertThrows(IOException::class.java) { l.connect(700) }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(e.message, "没有回应握手" in e.message!!)
        assertTrue("等了 $ms ms", ms in 500..3_000)
        assertFalse(l.isUsable)
    }

    @Test
    fun a_meeting_point_that_cannot_be_reached_is_reported() {
        val l = link()
        server.shutdown()
        val e = assertThrows(IOException::class.java) { l.connect(3_000) }
        assertTrue(e.message, "连不上碰头点" in e.message!!)
    }

    @Test
    fun the_far_end_hanging_up_is_noticed() {
        val pc = serve(FakePc())
        val l = link()
        l.connect(5_000)
        assertTrue(pc.secured.await(2, TimeUnit.SECONDS))
        pc.socket!!.close(1000, "bye")
        waitUntil("手机发现中继断了") { !l.isUsable }
        assertThrows(LinkDropped::class.java) { l.request("POST", "/x", emptyMap(), ByteArray(0), 1_000) }
    }

    @Test
    fun a_hang_up_in_the_middle_of_a_call_is_a_dropped_link_not_a_long_wait() {
        serve(FakePc(mode = Mode.CLOSE_ON_REQUEST))
        val l = link()
        l.connect(5_000)
        val t0 = System.nanoTime()
        assertThrows(LinkDropped::class.java) { l.request("POST", "/x", emptyMap(), "hi".toByteArray(), 20_000) }
        assertTrue("没有等满 20 秒", (System.nanoTime() - t0) / 1_000_000 < 5_000)
    }

    @Test
    fun a_message_that_fails_verification_closes_the_link() {
        // 碰头点(或者路上的谁)改了、塞了一条消息:手机不接受,整条通道作废
        serve(FakePc(mode = Mode.GARBAGE_ON_REQUEST))
        val l = link()
        l.connect(5_000)
        assertThrows(IOException::class.java) { l.request("POST", "/x", emptyMap(), "hi".toByteArray(), 5_000) }
        waitUntil("通道作废") { !l.isUsable }
    }

    @Test
    fun close_ends_a_waiting_call() {
        serve(FakePc(answer = { _, _ -> Thread.sleep(3_000); ByteArray(0) }))
        val l = link()
        l.connect(5_000)
        var failure: Throwable? = null
        val caller = thread { failure = runCatching { l.request("POST", "/x", emptyMap(), ByteArray(0), 20_000) }.exceptionOrNull() }
        Thread.sleep(300)
        l.close()
        caller.join(3_000)
        assertFalse("关掉以后,等着的调用马上结束", caller.isAlive)
        assertTrue(failure.toString(), failure is IOException)
        assertFalse(l.isUsable)
    }

    companion object {
        const val INVITE = "aacinv1.TTTTTTTTTTTTTTTTTTTTTTTT"
    }
}
