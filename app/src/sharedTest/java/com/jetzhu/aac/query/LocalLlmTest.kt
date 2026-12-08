package com.jetzhu.aac.query

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.query.LocalLlmEndpoint.Parsed
import com.jetzhu.aac.query.LocalLlmEndpoint.Problem
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 自建 / 本地 LLM:地址规则(转写内容不能明文走公网)和 OpenAI 兼容协议的收发。
 * 服务端用 MockWebServer 冒充,在本机回环上,所以 JVM 和设备上都能跑。
 */
@RunWith(AndroidJUnit4::class)
class LocalLlmTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun chatUrl(input: String) = (LocalLlmEndpoint.parse(input) as Parsed.Ok).chatUrl

    private fun problem(input: String) = (LocalLlmEndpoint.parse(input) as Parsed.Bad).problem

    private fun reply(content: String) = MockResponse()
        .setHeader("content-type", "application/json")
        .setBody("""{"id":"x","choices":[{"index":0,"message":{"role":"assistant","content":"$content"}}]}""")

    // ---------------------------------------------------------------- 地址

    @Test
    fun an_address_becomes_the_chat_completions_url() {
        assertEquals("http://192.168.1.20:11434/v1/chat/completions", chatUrl("http://192.168.1.20:11434"))
        assertEquals("http://192.168.1.20:11434/v1/chat/completions", chatUrl("http://192.168.1.20:11434/"))
        assertEquals("http://192.168.1.20:1234/v1/chat/completions", chatUrl("http://192.168.1.20:1234/v1"))
        assertEquals("http://192.168.1.20:1234/v1/chat/completions", chatUrl(" http://192.168.1.20:1234/v1/ "))
        assertEquals("https://llm.example.com/api/v3/chat/completions", chatUrl("https://llm.example.com/api/v3"))
        assertEquals(
            "https://llm.example.com/v1/chat/completions",
            chatUrl("https://llm.example.com/v1/chat/completions"),
        )
    }

    @Test
    fun an_address_without_a_scheme_is_taken_as_http() {
        assertEquals("http://100.101.102.103:11434/v1/chat/completions", chatUrl("100.101.102.103:11434"))
        assertEquals("http://mypc:8080/v1/chat/completions", chatUrl("mypc:8080"))
        assertEquals("公网地址没写协议也不能变成明文", Problem.PUBLIC_CLEARTEXT, problem("llm.example.com:8080"))
    }

    @Test
    fun credentials_query_and_fragment_in_the_address_are_dropped() {
        assertEquals(
            "http://10.0.0.5:8000/v1/chat/completions",
            chatUrl("http://user:secret@10.0.0.5:8000/v1?token=abc#frag"),
        )
    }

    @Test
    fun cleartext_is_only_allowed_to_private_addresses() {
        // 明文可以:本机、局域网、Tailscale
        for (ok in listOf(
            "http://127.0.0.1:11434", "http://localhost:11434", "http://10.0.2.2:8080",
            "http://172.16.0.9:1234", "http://172.31.255.1:1234", "http://192.168.0.7:1234",
            "http://100.64.0.1:11434", "http://100.127.255.254:11434", "http://169.254.10.10:80",
            "http://mypc:11434", "http://mypc.local:11434", "http://nas.lan:11434",
            "http://box.tail1234.ts.net:11434", "http://[::1]:11434", "http://[fd7a:115c:a1e0::1]:11434",
            "http://[fe80::1]:11434",
        )) {
            val p = LocalLlmEndpoint.parse(ok)
            assertTrue("$ok 应该允许: $p", p is Parsed.Ok && p.cleartext)
        }
        // 明文不行:公网地址,以及长得像私有地址的公网地址
        for (bad in listOf(
            "http://8.8.8.8:11434", "http://llm.example.com", "http://172.32.0.1:1234", "http://172.15.0.1:1234",
            "http://100.63.255.255:11434", "http://100.128.0.1:11434", "http://192.169.0.1", "http://11.0.0.1",
            "http://10.example.com", "http://192.168.1.20.example.com", "http://localhost.example.com",
            "http://[2001:db8::1]:11434", "http://evil-ts.net.example.org",
        )) {
            assertEquals("$bad 不该允许明文", Problem.PUBLIC_CLEARTEXT, problem(bad))
        }
        // https 去哪都行
        val pub = LocalLlmEndpoint.parse("https://llm.example.com")
        assertTrue(pub is Parsed.Ok && !pub.cleartext)
    }

    @Test
    fun junk_is_rejected() {
        assertEquals(Problem.EMPTY, problem(""))
        assertEquals(Problem.EMPTY, problem("   "))
        assertEquals(Problem.NOT_A_URL, problem("ftp://192.168.1.2/models"))
        assertEquals(Problem.NOT_A_URL, problem("http://"))
        assertEquals(Problem.NOT_A_URL, problem("not a url at all"))
    }

    @Test
    fun a_provider_is_only_built_from_a_usable_config() {
        assertNotNull(LocalLlmProvider.from(LocalLlmConfig("http://192.168.1.20:11434", "qwen2.5:14b")))
        assertNull("没填模型", LocalLlmProvider.from(LocalLlmConfig("http://192.168.1.20:11434", " ")))
        assertNull("公网明文", LocalLlmProvider.from(LocalLlmConfig("http://llm.example.com", "m")))
        assertNull("没填地址", LocalLlmProvider.from(LocalLlmConfig("", "m")))
    }

    // ---------------------------------------------------------------- 收发

    @Test
    fun it_speaks_the_openai_chat_protocol() = runBlocking {
        server.enqueue(reply("好"))
        val base = server.url("/").toString() // http://localhost:<port>/ 或 127.0.0.1
        val provider = LocalLlmProvider.from(LocalLlmConfig(base, "qwen2.5:14b"))!!

        val r = provider.ask("你是助手。", "预算是多少?")

        assertEquals(AacResult.Success("好"), r)
        val req = server.takeRequest()
        assertEquals("POST", req.method)
        assertEquals("/v1/chat/completions", req.path)
        assertNull("没填 key 就不带 Authorization", req.getHeader("Authorization"))
        val body = req.body.readUtf8()
        assertTrue(body, "\"model\":\"qwen2.5:14b\"" in body)
        assertTrue(body, "\"role\":\"system\"" in body && "你是助手。" in body)
        assertTrue(body, "\"role\":\"user\"" in body && "预算是多少?" in body)
        assertTrue(body, "\"max_tokens\":" in body)
    }

    @Test
    fun a_key_is_sent_as_a_bearer_token_and_an_empty_system_prompt_is_left_out() = runBlocking {
        server.enqueue(reply("ok"))
        val provider = LocalLlmProvider.from(LocalLlmConfig(server.url("/v1").toString(), "m", apiKey = "secret-token"))!!

        assertEquals(AacResult.Success("ok"), provider.ask("", "hi"))

        val req = server.takeRequest()
        assertEquals("/v1/chat/completions", req.path)
        assertEquals("Bearer secret-token", req.getHeader("Authorization"))
        assertFalse("\"role\":\"system\"" in req.body.readUtf8())
    }

    @Test
    fun server_errors_and_empty_answers_are_failures_not_answers() = runBlocking {
        val provider = LocalLlmProvider.from(LocalLlmConfig(server.url("/").toString(), "m"))!!

        server.enqueue(MockResponse().setResponseCode(404).setBody("""{"error":"model 'm' not found"}"""))
        val notFound = provider.ask("", "hi")
        assertTrue(notFound is AacResult.Failure)
        assertTrue((notFound as AacResult.Failure).error.message.contains("404"))

        server.enqueue(reply(""))
        assertTrue(provider.ask("", "hi") is AacResult.Failure)

        server.enqueue(MockResponse().setBody("this is not json"))
        assertTrue(provider.ask("", "hi") is AacResult.Failure)

        server.enqueue(MockResponse().setBody("""{"choices":[]}"""))
        assertTrue(provider.ask("", "hi") is AacResult.Failure)
    }

    @Test
    fun an_unreachable_server_is_a_failure() = runBlocking {
        val url = server.url("/").toString()
        server.shutdown()
        val r = LocalLlmProvider.from(LocalLlmConfig(url, "m"))!!.ask("", "hi")
        assertTrue(r is AacResult.Failure)
    }
}
