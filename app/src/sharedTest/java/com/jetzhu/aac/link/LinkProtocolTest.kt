package com.jetzhu.aac.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64

/**
 * 直连里不碰网络的那几块:直连码、封信、数据通道上的小协议。
 *
 * 封信那部分用的是**电脑端(Python)生成的样本**:手机这边算出来的信箱名必须一样,
 * 电脑封的信手机必须打得开 —— 两边只要有一处对不上,连接就建不起来。
 * 样本用的是固定的测试密钥(字节 0..31),不是任何真实配对的密钥。
 */
class LinkProtocolTest {

    // ---- 直连码 ----

    private fun code(json: String): String = LinkCode.PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray())

    @Test
    fun linkCode_roundTrip() {
        val c = LinkCode("https://example.org/aac-mailbox", SECRET, listOf("stun:example.org:3478"))
        val back = LinkCode.parse("  " + c.encode() + "\n")
        assertNotNull(back)
        assertEquals("https://example.org/aac-mailbox", back!!.mailbox)
        assertEquals(SECRET, back.secret)
        assertEquals(listOf("stun:example.org:3478"), back.stun)
        assertEquals("example.org", back.mailboxHost)
    }

    /**
     * 设备码(aaclink2.,每台设备一把钥匙):电脑端 linkcode.make_device_code 生成的样本;
     * 设备 id 和 token 的推导和电脑端 household.py 用同一组样本(companion/tests/household_test.py)。
     */
    @Test
    fun deviceCode_fromTheComputer_andWhatItsKeyDerives() {
        val c = LinkCode.parse(DEVICE_CODE)!!
        assertEquals(2, c.version)
        assertEquals("https://example.org/aac-mailbox", c.mailbox)
        assertEquals(SECRET, c.secret)
        assertEquals("aacinv1.TTTTTTTTTTTTTTTTTTTTTTTT", c.invite)
        assertEquals("0123456789abcdef0123456789abcdef", c.computerId)
        assertEquals("测试电脑", c.computerName)
        assertEquals("d553386e1af0100fd3200b5617100552", c.deviceId())
        assertEquals("v36Ma36TYt8ilWiyx_gcKf-mnCjAkwry8m4LV_TP_3M", c.httpToken())
        // 编回去还是设备码;旧的直连码照旧是 1,也不会多出电脑的 id
        assertEquals(2, LinkCode.parse(c.encode())!!.version)
        val old = LinkCode.parse(LinkCode("https://example.org/x", SECRET, emptyList()).encode())!!
        assertEquals(1, old.version)
        assertNull(old.computerId)
        // 设备码里电脑 id 不像样就不认那一项(码本身照样能用)
        val odd = LinkCode.PREFIX_V2 + Base64.getUrlEncoder().withoutPadding().encodeToString(
            """{"m":"https://example.org/x","s":"$SECRET","t":[],"c":"not an id"}""".toByteArray())
        assertNull(LinkCode.parse(odd)!!.computerId)
    }

    @Test
    fun linkCode_carriesTheInvitationCode() {
        val c = LinkCode("https://example.org/aac-mailbox", SECRET, emptyList(), "aacinv1.TTTTTTTTTTTTTTTTTTTTTTTT")
        assertEquals("aacinv1.TTTTTTTTTTTTTTTTTTTTTTTT", LinkCode.parse(c.encode())!!.invite)
        // 电脑端(linkcode.py)生成的样本:同一个测试密钥,带邀请码
        val fromComputer = LinkCode.parse(code("""{"m":"https://example.org/aac-mailbox","s":"$SECRET","t":[],"i":"aacinv1.TTTTTTTTTTTTTTTTTTTTTTTT"}"""))
        assertEquals("aacinv1.TTTTTTTTTTTTTTTTTTTTTTTT", fromComputer!!.invite)
        assertNull("没有邀请码的直连码照样认", LinkCode.parse(LinkCode("https://example.org/x", SECRET, emptyList()).encode())!!.invite)
        assertFalse("没有邀请码时不写这一项", "\"i\"" in String(java.util.Base64.getUrlDecoder().decode(
            LinkCode("https://example.org/x", SECRET, emptyList()).encode().removePrefix(LinkCode.PREFIX))))
    }

    @Test
    fun linkCode_dropsAnInvitationCodeThatCouldNotGoIntoAHeader() {
        for (bad in listOf("short", "has space in it", "line\\nbreak-xxxxxxxx", "x".repeat(200), "引号\"xxxxxxxx")) {
            val json = kotlinx.serialization.json.buildJsonObject {
                put("m", kotlinx.serialization.json.JsonPrimitive("https://example.org/x"))
                put("s", kotlinx.serialization.json.JsonPrimitive(SECRET))
                put("i", kotlinx.serialization.json.JsonPrimitive(bad))
            }.toString()
            val c = LinkCode.parse(code(json))
            assertNotNull("直连码本身还是认的", c)
            assertNull(bad, c!!.invite)
        }
    }

    @Test
    fun linkCode_trailingSlashAndUnknownFieldsAreFine() {
        val c = LinkCode.parse(code("""{"m":"https://example.org/aac-mailbox/","s":"$SECRET","t":[],"future":1}"""))
        assertEquals("https://example.org/aac-mailbox", c!!.mailbox)
        assertTrue(c.stun.isEmpty())
    }

    @Test
    fun linkCode_rejectsWhatIsNotACode() {
        assertNull(LinkCode.parse(null))
        assertNull(LinkCode.parse(""))
        assertNull(LinkCode.parse("https://example.org"))
        assertNull(LinkCode.parse(LinkCode.PREFIX + "不是 base64"))
        assertNull(LinkCode.parse(LinkCode.PREFIX + Base64.getUrlEncoder().encodeToString("not json".toByteArray())))
    }

    @Test
    fun linkCode_rejectsShortSecret() {
        val short = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16))
        assertNull(LinkCode.parse(code("""{"m":"https://example.org/x","s":"$short","t":[]}""")))
        assertNull(LinkCode.parse(code("""{"m":"https://example.org/x","t":[]}""")))
    }

    @Test
    fun linkCode_cleartextMailboxOnlyOnPrivateHosts() {
        assertNull(LinkCode.parse(code("""{"m":"http://example.org/x","s":"$SECRET"}""")))
        assertNotNull(LinkCode.parse(code("""{"m":"http://10.0.2.2:8787","s":"$SECRET"}""")))
        assertNotNull(LinkCode.parse(code("""{"m":"http://192.168.1.20:8787","s":"$SECRET"}""")))
        assertNull(LinkCode.parse(code("""{"m":"ftp://example.org/x","s":"$SECRET"}""")))
    }

    @Test
    fun linkCode_keepsOnlyStunUrls() {
        val c = LinkCode.parse(
            code("""{"m":"https://example.org/x","s":"$SECRET","t":["stun:a.example:3478","turn:b.example?x=1","http://c","stun:a.example:3478"," stuns:d.example:5349 "]}"""),
        )
        assertEquals(listOf("stun:a.example:3478", "stuns:d.example:5349"), c!!.stun)
    }

    @Test
    fun linkCode_carriesTwoTiersOfStunServers() {
        // 电脑端(linkcode.make)生成的同一串:companion/tests/link_test.py 里的 LINK_CODE_TWO_TIERS
        val fromComputer =
            "aaclink1.eyJtIjoiaHR0cHM6Ly9leGFtcGxlLm9yZy9hYWMtbWFpbGJveCIsInMiOiJBQUVDQXdRRkJnY0lDUW9MREEwT0R4QVJ" +
            "FaE1VRlJZWEdCa2FHeHdkSGg4IiwidCI6WyJzdHVuOmEuZXhhbXBsZTozNDc4Il0sImkiOiJhYWNpbnYxLlRUVFRUVFRUVFRUVFR" +
            "UVFRUVFRUVFRUVCIsImYiOlsic3R1bjpleGFtcGxlLm9yZzozNDc4Il19"
        val c = LinkCode.parse(fromComputer)
        assertNotNull(c)
        assertEquals("公共的,先用", listOf("stun:a.example:3478"), c!!.stun)
        assertEquals("自己的,公共的问不到时才用", listOf("stun:example.org:3478"), c.stunOwn)
        assertEquals("aacinv1." + "T".repeat(24), c.invite)
        assertEquals("手机端编出来的也是这一串", fromComputer, c.encode())
    }

    @Test
    fun linkCode_withoutOwnServers_hasNoSecondTier() {
        // 早先的直连码没有 "f":t 里是什么就先用什么
        val c = LinkCode.parse(code("""{"m":"https://example.org/x","s":"$SECRET","t":["stun:example.org:3478"]}"""))
        assertEquals(listOf("stun:example.org:3478"), c!!.stun)
        assertTrue(c.stunOwn.isEmpty())
        assertFalse("没有自己的那一档时,编出来的直连码里不带 f", String(Base64.getUrlDecoder().decode(c.encode().removePrefix(LinkCode.PREFIX))).contains("\"f\""))
    }

    @Test
    fun linkCode_ownServers_areFilteredAndLimited() {
        val c = LinkCode.parse(
            code(
                """{"m":"https://example.org/x","s":"$SECRET","t":["stun:a.example:3478"],""" +
                    """"f":["stun:a.example:3478","turn:b.example","stun:c.example:3478"," stun:d.example:3478 ","stun:e.example:3478"]}""",
            ),
        )
        // 已经在公共那一档里的不重复算;不是 STUN 地址的去掉;最多两个
        assertEquals(listOf("stun:c.example:3478", "stun:d.example:3478"), c!!.stunOwn)
    }

    // ---- 封信:和电脑端对样本 ----

    @Test
    fun sealing_topicsMatchThePcSide() {
        val s = Sealing(SECRET)
        assertEquals(OFFER_TOPIC, s.offerTopic)
        assertEquals(ANSWER_TOPIC, s.answerTopic(SID))
    }

    @Test
    fun sealing_opensWhatThePcSealed() {
        val s = Sealing(SECRET) { TS + 500 }
        val answer = s.open(Sealing.KIND_ANSWER, ANSWER_TOPIC, Sealing.unhex(ANSWER_BLOB), expectSid = SID)
        assertEquals(SID, answer.sid)
        assertEquals("v=0\r\na=candidate:1 1 udp 2130706431 192.0.2.7 3480 typ host\r\n", answer.sdp)
        assertEquals(500L, answer.skewMs)

        val offer = s.open(Sealing.KIND_OFFER, OFFER_TOPIC, Sealing.unhex(OFFER_BLOB))
        assertEquals("v=0\r\n", offer.sdp)
    }

    @Test
    fun sealing_roundTrip() {
        val a = Sealing(SECRET)
        val b = Sealing(SECRET)
        val sid = a.newSid()
        assertEquals(32, sid.length)
        val blob = a.seal(Sealing.KIND_OFFER, a.offerTopic, sid, "v=0\r\n中文也行\r\n")
        val opened = b.open(Sealing.KIND_OFFER, b.offerTopic, blob)
        assertEquals(sid, opened.sid)
        assertEquals("v=0\r\n中文也行\r\n", opened.sdp)
    }

    @Test
    fun sealing_rejectsReplay() {
        val s = Sealing(SECRET) { TS }
        s.open(Sealing.KIND_ANSWER, ANSWER_TOPIC, Sealing.unhex(ANSWER_BLOB), SID)
        assertThrows(SecurityException::class.java) { s.open(Sealing.KIND_ANSWER, ANSWER_TOPIC, Sealing.unhex(ANSWER_BLOB), SID) }
    }

    @Test
    fun sealing_rejectsOldOrFutureLetters() {
        val blob = Sealing.unhex(ANSWER_BLOB)
        assertThrows(SecurityException::class.java) { Sealing(SECRET) { TS + Sealing.WINDOW_MS + 1 }.open(Sealing.KIND_ANSWER, ANSWER_TOPIC, blob, SID) }
        assertThrows(SecurityException::class.java) { Sealing(SECRET) { TS - Sealing.WINDOW_MS - 1 }.open(Sealing.KIND_ANSWER, ANSWER_TOPIC, blob, SID) }
        // 刚好在范围内的收
        Sealing(SECRET) { TS + Sealing.WINDOW_MS }.open(Sealing.KIND_ANSWER, ANSWER_TOPIC, blob, SID)
    }

    @Test
    fun sealing_rejectsAnswerMeantForAnotherConnection() {
        val s = Sealing(SECRET) { TS }
        assertThrows(SecurityException::class.java) {
            s.open(Sealing.KIND_ANSWER, ANSWER_TOPIC, Sealing.unhex(ANSWER_BLOB), expectSid = "ffeeddccbbaa99887766554433221100")
        }
        // 被拒的这封没有记进"收过的",用对的 sid 还能打开
        s.open(Sealing.KIND_ANSWER, ANSWER_TOPIC, Sealing.unhex(ANSWER_BLOB), SID)
    }

    @Test
    fun sealing_rejectsTamperingWrongTopicWrongKindWrongKey() {
        val blob = Sealing.unhex(ANSWER_BLOB)
        fun fresh() = Sealing(SECRET) { TS }
        val flipped = blob.clone().also { it[it.size - 20] = (it[it.size - 20].toInt() xor 1).toByte() }
        assertThrows(SecurityException::class.java) { fresh().open(Sealing.KIND_ANSWER, ANSWER_TOPIC, flipped, SID) }
        // 同一封信放到别的信箱里
        assertThrows(SecurityException::class.java) { fresh().open(Sealing.KIND_ANSWER, OFFER_TOPIC, blob, SID) }
        // 把 answer 当 offer 塞回来
        assertThrows(SecurityException::class.java) { fresh().open(Sealing.KIND_OFFER, ANSWER_TOPIC, blob, SID) }
        // 别人的密钥
        val other = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })
        assertThrows(SecurityException::class.java) { Sealing(other) { TS }.open(Sealing.KIND_ANSWER, ANSWER_TOPIC, blob, SID) }
        // 太短 / 版本不对
        assertThrows(SecurityException::class.java) { fresh().open(Sealing.KIND_ANSWER, ANSWER_TOPIC, ByteArray(10), SID) }
        assertThrows(SecurityException::class.java) { fresh().open(Sealing.KIND_ANSWER, ANSWER_TOPIC, blob.clone().also { it[0] = 2 }, SID) }
    }

    @Test
    fun sealing_twoSealsOfTheSameThingDiffer() {
        val s = Sealing(SECRET)
        val one = s.seal(Sealing.KIND_OFFER, s.offerTopic, SID, "v=0\r\n")
        val two = s.seal(Sealing.KIND_OFFER, s.offerTopic, SID, "v=0\r\n")
        assertFalse(one.contentEquals(two))
    }

    // ---- 数据通道上的小协议 ----

    @Test
    fun dcHttp_frameLayout() {
        val f = DcHttp.frame(DcHttp.REQ_BODY, 0x01020304, byteArrayOf(9, 8, 7))
        assertArrayEquals(byteArrayOf(0x02, 1, 2, 3, 4, 9, 8, 7), f)
        val back = DcHttp.parse(ByteBuffer.wrap(f))!!
        assertEquals(DcHttp.REQ_BODY, back.type)
        assertEquals(0x01020304, back.rid)
        assertArrayEquals(byteArrayOf(9, 8, 7), back.payload)
        assertNull(DcHttp.parse(ByteBuffer.wrap(byteArrayOf(1, 2, 3))))
    }

    @Test
    fun dcHttp_requestIsHeadBodyChunksEnd() {
        val body = ByteArray(DcHttp.MAX_PAYLOAD * 2 + 10) { (it % 251).toByte() }
        val frames = DcHttp.requestFrames(7, "POST", "/v1/chat/completions", mapOf("content-type" to "application/json"), body)
            .map { DcHttp.parse(ByteBuffer.wrap(it))!! }
        assertEquals(listOf(DcHttp.REQ_HEAD, DcHttp.REQ_BODY, DcHttp.REQ_BODY, DcHttp.REQ_BODY, DcHttp.REQ_END), frames.map { it.type })
        assertTrue(frames.all { it.rid == 7 })
        assertEquals(
            """{"method":"POST","path":"/v1/chat/completions","headers":{"content-type":"application/json"}}""",
            String(frames[0].payload),
        )
        assertTrue(frames.all { it.payload.size <= DcHttp.MAX_PAYLOAD })
        assertArrayEquals(body, frames.filter { it.type == DcHttp.REQ_BODY }.fold(ByteArray(0)) { acc, f -> acc + f.payload })
    }

    @Test
    fun dcHttp_requestWithoutBody() {
        val frames = DcHttp.requestFrames(1, "GET", "/v1/models", emptyMap(), ByteArray(0)).map { DcHttp.parse(ByteBuffer.wrap(it))!! }
        assertEquals(listOf(DcHttp.REQ_HEAD, DcHttp.REQ_END), frames.map { it.type })
    }

    @Test
    fun dcHttp_collectsAResponse() {
        val c = DcHttp.Collector()
        assertNull(c.accept(DcHttp.Frame(DcHttp.RES_HEAD, 1, """{"status":200,"headers":{"content-type":"application/json"},"x":1}""".toByteArray())))
        assertNull(c.accept(DcHttp.Frame(DcHttp.RES_BODY, 1, "{\"a\":".toByteArray())))
        assertNull(c.accept(DcHttp.Frame(DcHttp.RES_BODY, 1, "1}".toByteArray())))
        val r = c.accept(DcHttp.Frame(DcHttp.RES_END, 1, ByteArray(0)))!!
        assertEquals(200, r.status)
        assertEquals("application/json", r.headers["content-type"])
        assertEquals("{\"a\":1}", String(r.body))
    }

    @Test
    fun dcHttp_errorFromThePcSide() {
        val c = DcHttp.Collector()
        val e = assertThrows(IOException::class.java) { c.accept(DcHttp.Frame(DcHttp.RES_ERROR, 1, "upstream refused".toByteArray())) }
        assertTrue(e.message!!.contains("upstream refused"))
    }

    @Test
    fun dcHttp_refusesAnEndlessResponse() {
        val c = DcHttp.Collector()
        c.accept(DcHttp.Frame(DcHttp.RES_HEAD, 1, """{"status":200,"headers":{}}""".toByteArray()))
        val chunk = ByteArray(DcHttp.MAX_PAYLOAD)
        assertThrows(IOException::class.java) {
            repeat(DcHttp.MAX_RESPONSE / DcHttp.MAX_PAYLOAD + 2) { c.accept(DcHttp.Frame(DcHttp.RES_BODY, 1, chunk)) }
        }
    }

    private companion object {
        /** 测试密钥:字节 0..31 */
        const val DEVICE_CODE = "aaclink2.eyJtIjoiaHR0cHM6Ly9leGFtcGxlLm9yZy9hYWMtbWFpbGJveCIsInMiOiJBQUVDQXdRRkJnY0lDUW9MREEwT0R4QVJFaE1VRlJZWEdCa2FHeHdkSGg4IiwidCI6WyJzdHVuOnN0dW4uZXhhbXBsZS5vcmc6MzQ3OCJdLCJjIjoiMDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWYiLCJuIjoi5rWL6K-V55S16ISRIiwiaSI6ImFhY2ludjEuVFRUVFRUVFRUVFRUVFRUVFRUVFRUVFRUIn0"
        const val SECRET = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        const val OFFER_TOPIC = "86fa1aa7f1d909956680a1b492650d8cf8428ba5"
        const val SID = "00112233445566778899aabbccddeeff"
        const val ANSWER_TOPIC = "869aeed6abb72fe7d00b7751087badab08b6c77b"
        const val TS = 1796700000000L
        const val ANSWER_BLOB =
            "01013c6ba228e8ba9793daaeb9e9c49e12db32e313fa76c04621144f7c45bf5dd2e236ba77a1c83784bcc5a375678f8916b4f4" +
                "1207827775a9bde5022c323691b4a9ae782ae39838bc009205ab7922df8a072503e421b2d63e26896ee5924251561d80dd8f" +
                "a82a9b99ed85b87bc9f720399490b1054079d2190111fd770c54902a260b70d71e8111a1ceb44aa3a7fe97ad81490515904f" +
                "9ace97dc8a30186b2d4f71dcbd5b3b85818dba920816791006974046a8"
        const val OFFER_BLOB =
            "01b82d2fa8ec47f09147f9690b408ef42d789ba9ed661af8095b1e575c7b6edbd2a25c073103fa37c3dc789253ce6d2b345caa" +
                "65ce6e7e9ab77f581c9eaedaf7ba25059965e1ff3a2381213cf43f384c8c348860ecb437551c779f85e15ebc6c79150c28af" +
                "526cf5764b9ee2babe0c3fbb240a8ca67c9460cc"
    }
}
