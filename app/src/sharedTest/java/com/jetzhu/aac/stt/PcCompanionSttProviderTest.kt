package com.jetzhu.aac.stt

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.companion.CompanionConfig
import com.jetzhu.aac.companion.CompanionTls
import com.jetzhu.aac.core.AacResult
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 手机问电脑转写(S4,`docs/speech-service-design.md` 9.7):
 * 电脑回的引擎是 `stub`、没说引擎、名字不像样的应答一律当失败(手机不写,云端链落到云端);
 * 真的应答带出引擎名,写成 `pc/<引擎名>`;不是 2xx 的应答带着状态码和原因。
 * 和电脑端一样走自签 HTTPS + 按证书指纹 pin(同 HybridTlsTest)。
 */
@RunWith(AndroidJUnit4::class)
class PcCompanionSttProviderTest {

    private val server = MockWebServer()
    private val held = HeldCertificate.Builder().commonName("aac-companion").rsa2048().build()
    private lateinit var pc: PcCompanionSttProvider

    /** 一段很短的"WAV":provider 不看内容,原样交给电脑 */
    private val wav = ByteArray(64) { it.toByte() }

    @Before
    fun setUp() {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(held).build().sslSocketFactory(), false)
        server.start()
        pc = PcCompanionSttProvider(
            CompanionConfig(
                name = "测试电脑", host = server.hostName, port = server.port, token = "t", id = "",
                certFp = CompanionTls.sha256Hex(held.certificate.encoded),
            )
        )
    }

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun answer(code: Int, body: String) {
        server.enqueue(MockResponse().setResponseCode(code).setHeader("content-type", "application/json").setBody(body))
    }

    private fun <T> AacResult<T>.ok(): T {
        assertTrue("应该成功: $this", this is AacResult.Success)
        return (this as AacResult.Success).value
    }

    private fun AacResult<*>.failure(): AacResult.Failure {
        assertTrue("应该失败: $this", this is AacResult.Failure)
        return this as AacResult.Failure
    }

    // ---------------------------------------------------------------- 真的转写

    @Test
    fun a_real_answer_carries_the_engine_and_is_written_as_pc_engine() = runBlocking {
        val body = """{"text":"hello","lang":"en","duration_ms":1000,"engine":"sensevoice-small","engineKey":"sensevoice-small@c71f0ce00bec+int8+1a2b"}"""
        answer(200, body)
        val t = pc.transcribeDetailed(wav, "auto").ok()
        assertEquals("hello", t.text)
        assertEquals("en", t.lang)
        assertEquals("sensevoice-small", t.engine)
        assertEquals("pc/sensevoice-small", t.qwenEngine)
        assertEquals("sensevoice-small@c71f0ce00bec+int8+1a2b", t.engineKey)

        answer(200, body)
        assertEquals("hello", pc.transcribe(wav, "auto").ok())
    }

    @Test
    fun the_request_carries_the_token_the_language_and_the_wav_unchanged() = runBlocking {
        answer(200, """{"text":"","lang":"auto","duration_ms":0,"engine":"sensevoice-small"}""")
        pc.transcribeDetailed(wav, "auto").ok()
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v1/transcribe?lang=auto", req.path)
        assertEquals("Bearer t", req.getHeader("Authorization"))
        assertArrayEquals(wav, req.body.readByteArray())
    }

    @Test
    fun an_empty_text_from_a_real_engine_is_still_a_success() = runBlocking {
        // 静音、噪声:没听出字,但是真的转过了(调用方记成"转过了,结果为空")
        answer(200, """{"text":"","lang":"auto","duration_ms":2000,"engine":"sensevoice-small"}""")
        val t = pc.transcribeDetailed(wav, "auto").ok()
        assertEquals("", t.text)
        assertNull(t.engineKey)
    }

    @Test
    fun an_old_pc_with_a_real_engine_still_works() = runBlocking {
        // 老版本电脑:没有 engineKey,引擎是 faster-whisper
        answer(200, """{"text":"你好","lang":"zh","duration_ms":1500,"engine":"faster-whisper"}""")
        val t = pc.transcribeDetailed(wav, "auto").ok()
        assertEquals("pc/faster-whisper", t.qwenEngine)
        assertNull(t.engineKey)
    }

    @Test
    fun unknown_extra_fields_are_ignored() = runBlocking {
        answer(200, """{"text":"hi","lang":"en","duration_ms":10,"engine":"sensevoice-small","engineKey":"k","newThing":{"a":[1,2]},"more":true}""")
        assertEquals("pc/sensevoice-small", pc.transcribeDetailed(wav, "auto").ok().qwenEngine)
    }

    // ---------------------------------------------------------------- 占位引擎 / 没说引擎:不当转写

    @Test
    fun a_stub_answer_is_a_failure_on_every_path() = runBlocking {
        val stub = """{"text":"[stub transcription 2.0s]","lang":"auto","duration_ms":2000,"engine":"stub"}"""
        answer(200, stub)
        val f = pc.transcribeDetailed(wav, "auto").failure()
        assertTrue("占位引擎的应答算电脑答了(不重新找电脑)", f.error.cause is PcNotRealTranscript)
        assertTrue("说明里没有应答里的字", !f.error.message.contains("[stub transcription"))
        answer(200, stub)
        assertTrue(pc.transcribe(wav, "auto").failure().error.cause is PcNotRealTranscript)
        answer(200, """{"original":"[stub transcription 2.0s]","translated":null,"lang":"auto","engine":"stub"}""")
        assertTrue(pc.transcribeAndTranslate(wav, "auto", "zh").failure().error.cause is PcNotRealTranscript)
    }

    @Test
    fun an_answer_without_an_engine_is_a_failure() = runBlocking {
        answer(200, """{"text":"[stub transcription 2.0s]","lang":"auto","duration_ms":2000}""")
        val f = pc.transcribeDetailed(wav, "auto").failure()
        assertTrue("没说引擎:电脑答了 200 但不是真的转写", f.error.cause is PcNotRealTranscript)
        answer(200, """{"original":"x","translated":null,"lang":"auto"}""")
        pc.transcribeAndTranslate(wav, "auto", null).failure()
        Unit
    }

    @Test
    fun a_malformed_engine_name_is_a_failure() = runBlocking {
        answer(200, """{"text":"x","lang":"auto","duration_ms":1,"engine":"../x y"}""")
        pc.transcribeDetailed(wav, "auto").failure()
        Unit
    }

    @Test
    fun an_unreadable_answer_is_a_failure_whose_message_holds_no_body() = runBlocking {
        answer(200, """{"text": 私密的字""")
        val f = pc.transcribeDetailed(wav, "auto").failure()
        assertTrue(f.error.message, !f.error.message.contains("私密"))
    }

    // ---------------------------------------------------------------- 电脑答了,但不是 2xx

    @Test
    fun a_503_carries_the_status_and_the_reason() = runBlocking {
        answer(503, """{"error":"engine_unavailable","reason":"node_unreachable","detail":"语音服务没在跑"}""")
        val f = pc.transcribeDetailed(wav, "auto").failure()
        val s = f.error.cause as CompanionHttpStatus
        assertEquals(503, s.code)
        assertEquals("node_unreachable", s.reason)
        assertTrue(CloudSttRouter.pcAnswered(f))
    }

    @Test
    fun a_429_carries_busy() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(429).setHeader("Retry-After", "5")
                .setBody("""{"error":"busy","detail":"the computer is busy"}""")
        )
        val f = pc.transcribe(wav, "auto").failure()
        val s = f.error.cause as CompanionHttpStatus
        assertEquals(429, s.code)
        assertEquals("busy", s.reason)
    }

    @Test
    fun an_odd_reason_or_a_non_json_error_body_gives_no_reason() = runBlocking {
        answer(500, """{"error":"Some Thing With Spaces"}""")
        assertNull((pc.transcribeDetailed(wav, "auto").failure().error.cause as CompanionHttpStatus).reason)
        answer(502, "<html>bad gateway</html>")
        val f = pc.transcribeDetailed(wav, "auto").failure()
        assertEquals(502, (f.error.cause as CompanionHttpStatus).code)
        assertNull((f.error.cause as CompanionHttpStatus).reason)
        assertTrue("错误信息里不放 body", !f.error.message.contains("html"))
    }

    // ---------------------------------------------------------------- 转写 + 翻译

    @Test
    fun transcribe_and_translate_with_a_real_engine() = runBlocking {
        answer(200, """{"original":"今天开会","translated":null,"lang":"zh","engine":"sensevoice-small","engineKey":"k"}""")
        val r = pc.transcribeAndTranslate(wav, "auto", "en").ok()
        assertEquals(CloudSttResult("今天开会", null), r)
        assertEquals("/v1/transcribe-translate?lang=auto&target=en", server.takeRequest().path)
    }

    // ---------------------------------------------------------------- 引擎名的闸

    @Test
    fun usable_engine_names() {
        assertNull(PcTranscript.usableEngine(null))
        assertNull(PcTranscript.usableEngine(""))
        assertNull(PcTranscript.usableEngine("   "))
        assertNull(PcTranscript.usableEngine(" stub "))
        assertNull(PcTranscript.usableEngine("STUB"))
        assertNull(PcTranscript.usableEngine("a/b"))
        assertNull(PcTranscript.usableEngine("a".repeat(65)))
        assertEquals("a".repeat(64), PcTranscript.usableEngine("a".repeat(64)))
        assertEquals("sensevoice-small", PcTranscript.usableEngine("sensevoice-small"))
        assertEquals("whisper-large-v3", PcTranscript.usableEngine(" whisper-large-v3 "))
        assertEquals("qwen3-asr-1.7b", PcTranscript.usableEngine("qwen3-asr-1.7b"))
    }
}
