package com.jetzhu.aac.query

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.query.LocalLlmEndpoint.Parsed
import com.jetzhu.aac.query.LocalLlmEndpoint.Problem
import com.jetzhu.aac.tailscale.TailscaleWake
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

    private companion object {
        /** 模型服务报错和思考里带着它:失败原因里不能出现 */
        const val SECRET = "机密暗号"
    }

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        NotesCall.forgetRejected()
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

    // ---------------------------------------------------------------- 几个地址

    @Test
    fun the_address_list_keeps_the_users_order_without_blanks_or_repeats() {
        val cfg = LocalLlmConfig(
            " http://192.168.1.20:11434 ", "m",
            moreUrls = listOf("", "http://100.101.102.103:11434", "http://192.168.1.20:11434", "https://pc.example.com", "https://x.example.com"),
        )
        assertEquals(
            listOf("http://192.168.1.20:11434", "http://100.101.102.103:11434", "https://pc.example.com"),
            cfg.addresses,
        )
        assertEquals("最多 ${LocalLlmConfig.MAX_ADDRESSES} 个", LocalLlmConfig.MAX_ADDRESSES, cfg.addresses.size)
        assertEquals("只填一个时和以前一样", listOf("http://a.local:1"), LocalLlmConfig("http://a.local:1", "m").addresses)
    }

    @Test
    fun an_address_that_breaks_the_rules_is_left_out_and_the_others_still_work() {
        val cfg = LocalLlmConfig(
            "http://192.168.1.20:11434", "m",
            moreUrls = listOf("http://llm.example.com", "https://llm.example.com"), // 第二个:公网明文,不允许
        )
        assertEquals(
            listOf("192.168.1.20:11434", "llm.example.com:443"),
            LocalLlmProvider.perAddress(cfg).map { it.hostPort },
        )
        assertEquals(
            "第一个地址不能用时,后面可用的顶上",
            "llm.example.com:443",
            LocalLlmProvider.from(LocalLlmConfig("http://llm.example.com", "m", moreUrls = listOf("https://llm.example.com")))?.hostPort,
        )
        assertTrue("没填模型", LocalLlmProvider.perAddress(cfg.copy(model = " ")).isEmpty())
    }

    @Test
    fun with_several_addresses_the_call_goes_to_the_one_that_is_up() = runBlocking {
        // 真的连接:第一个地址端口上没人听,第二个是 MockWebServer。走和 App 里一样的探测(TailscaleWake.tcpProbe)。
        val dead = MockWebServer().apply { start() }
        val deadUrl = "http://127.0.0.1:${dead.port}"
        dead.shutdown()
        server.enqueue(reply("第二个地址在"))
        val cfg = LocalLlmConfig(deadUrl, "m", moreUrls = listOf("http://127.0.0.1:${server.port}"))
        val routes = LocalLlmProvider.perAddress(cfg)
        val targets = listOf(dead.port, server.port).map { TailscaleWake.Recovery.Target("127.0.0.1", it) }
        val recovery = TailscaleWake.Recovery(
            probe = { h, p, t -> TailscaleWake.tcpProbe(h, p, t) },
            tailnetUp = { false }, sendBroadcast = { false }, startActivity = { false }, askUser = {},
        )
        val guarded = ReachabilityGuardedProvider(routes, targets.joinToString("、")) { recovery.recover(targets) }

        assertEquals(AacResult.Success("第二个地址在"), guarded.ask("", "hi"))
        assertEquals("127.0.0.1:${server.port}", guarded.usedAddress)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun a_probe_gives_up_at_its_time_limit() = runBlocking {
        // 192.0.2.0/24 是留给文档用的地址段,不会有机器应答:要么马上报"到不了",要么一直没回音
        val t0 = System.nanoTime()
        assertFalse(TailscaleWake.tcpProbe("192.0.2.1", 9, timeoutMs = 300))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("300 ms 的时限(用了 $ms ms)", ms < 1_500)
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

    // ---------------------------------------------------------------- 写笔记(会思考的模型,NotesCall)

    /** 像 vLLM 上会思考的模型:思考在 reasoning;[content] 为空、[finish] 为 length = 思考把 token 用完了 */
    private fun completion(content: String, finish: String = "stop", code: Int = 200, thought: Boolean = true) = MockResponse()
        .setResponseCode(code)
        .setHeader("content-type", "application/json")
        .setBody(
            """{"choices":[{"index":0,"finish_reason":"$finish","message":{"role":"assistant","content":"$content"""" +
                (if (thought) ""","reasoning":"想了很久$SECRET"""" else "") +
                """}}],"usage":{"prompt_tokens":1200,"completion_tokens":8192}}"""
        )

    private fun notesProvider() = LocalLlmProvider.from(LocalLlmConfig(server.url("/").toString(), "m"))!!

    @Test
    fun notes_ask_for_more_tokens_with_a_thinking_budget_and_questions_do_not() = runBlocking {
        server.enqueue(completion("笔记"))
        server.enqueue(reply("答"))
        val p = notesProvider()

        assertEquals(AacResult.Success("笔记"), p.askForNotes("s", "u"))
        val notes = server.takeRequest().body.readUtf8()
        assertTrue(notes, "\"max_tokens\":8192" in notes && "\"thinking_token_budget\":3000" in notes)
        assertFalse(notes, "chat_template_kwargs" in notes)

        assertEquals(AacResult.Success("答"), p.ask("s", "u"))
        val question = server.takeRequest().body.readUtf8()
        assertTrue(question, "\"max_tokens\":4096" in question)
        assertFalse("问答不带思考上限", "thinking_token_budget" in question)
    }

    @Test
    fun when_thinking_uses_up_the_tokens_the_note_is_asked_again_once_with_thinking_off() = runBlocking {
        server.enqueue(completion("", "length"))
        server.enqueue(completion("笔记", thought = false))

        assertEquals(AacResult.Success("笔记"), notesProvider().askForNotes("s", "u"))
        server.takeRequest()
        val again = server.takeRequest().body.readUtf8()
        assertTrue(again, "\"chat_template_kwargs\":{\"enable_thinking\":false}" in again)
        assertFalse("关了思考就不带思考上限", "thinking_token_budget" in again)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun a_cut_off_answer_is_also_asked_again_and_running_out_twice_is_its_own_failure() = runBlocking {
        server.enqueue(completion("{\\\"title\\\": \\\"半", "length"))
        server.enqueue(completion("", "length"))

        val r = notesProvider().askForNotes("s", "u")
        val why = (r as AacResult.Failure).error.message
        assertEquals(NotesCall.RAN_OUT, why)
        assertFalse(why.contains(SECRET))
        assertEquals("只重问一次", 2, server.requestCount)
    }

    @Test
    fun a_server_that_ignores_both_fields_is_noticed_and_later_notes_cost_one_old_sized_request() = runBlocking {
        repeat(3) { server.enqueue(completion("", "length")) }   // 收下不理:一直思考到用完
        val p = notesProvider()

        assertEquals(NotesCall.RAN_OUT, (p.askForNotes("s", "u") as AacResult.Failure).error.message)
        val first = server.takeRequest().body.readUtf8()
        val again = server.takeRequest().body.readUtf8()
        assertTrue(first, "\"max_tokens\":8192" in first && "thinking_token_budget" in first)
        assertTrue(again, "chat_template_kwargs" in again)

        assertEquals(NotesCall.RAN_OUT_NO_SWITCH, (p.askForNotes("s", "u") as AacResult.Failure).error.message)
        val later = server.takeRequest().body.readUtf8()
        assertTrue(later, "\"max_tokens\":4096" in later && "thinking_token_budget" !in later && "chat_template_kwargs" !in later)
        assertEquals("看出来之后每段只问一次", 3, server.requestCount)
    }

    @Test
    fun a_server_that_ignores_only_the_budget_still_gets_the_thinking_off_retry() = runBlocking {
        server.enqueue(completion("", "length"))
        server.enqueue(completion("笔记一", thought = false))
        server.enqueue(completion("", "length"))
        server.enqueue(completion("笔记二", thought = false))
        val p = notesProvider()

        assertEquals(AacResult.Success("笔记一"), p.askForNotes("s", "u"))
        assertEquals(AacResult.Success("笔记二"), p.askForNotes("s", "u"))
        val bodies = List(4) { server.takeRequest().body.readUtf8() }
        assertTrue(bodies[2], "\"max_tokens\":4096" in bodies[2] && "thinking_token_budget" !in bodies[2])
        assertTrue(bodies[3], "\"enable_thinking\":false" in bodies[3])
    }

    @Test
    fun every_request_of_a_notes_call_is_reported_for_the_cost_log() = runBlocking {
        server.enqueue(completion("", "length"))
        server.enqueue(completion("笔记", thought = false))
        val sent = ArrayList<Pair<Boolean, Int>>()
        assertEquals(AacResult.Success("笔记"), notesProvider().askForNotes("s", "u") { ok, chars, _, ms -> assertTrue(ms >= 0); sent += ok to chars })
        assertEquals(listOf(false to 0, true to 2), sent)
    }

    @Test
    fun a_server_that_rejects_the_budget_is_asked_again_without_it_and_remembered() = runBlocking {
        server.enqueue(completion("", code = 400))
        server.enqueue(completion("笔记一"))
        server.enqueue(completion("笔记二"))
        val p = notesProvider()

        assertEquals(AacResult.Success("笔记一"), p.askForNotes("s", "u"))
        assertTrue("thinking_token_budget" in server.takeRequest().body.readUtf8())
        assertFalse("thinking_token_budget" in server.takeRequest().body.readUtf8())
        assertEquals(AacResult.Success("笔记二"), p.askForNotes("s", "u"))
        assertFalse("记住了:不再带", "thinking_token_budget" in server.takeRequest().body.readUtf8())
    }

    @Test
    fun a_server_that_rejects_the_thinking_switch_is_not_asked_again_after_running_out() = runBlocking {
        server.enqueue(completion("", "length"))                 // 第一次:带思考上限,用完了
        server.enqueue(completion("", code = 400))                // 关思考:不收
        server.enqueue(completion("", "length"))                 // 去掉开关再问:还是用完了 → 记住不收开关
        val p = notesProvider()
        assertEquals(NotesCall.RAN_OUT, (p.askForNotes("s", "u") as AacResult.Failure).error.message)
        assertEquals(3, server.requestCount)

        server.enqueue(completion("", "length"))
        assertEquals(NotesCall.RAN_OUT_NO_SWITCH, (p.askForNotes("s", "u") as AacResult.Failure).error.message)
        assertEquals("关不了思考就不再重问", 4, server.requestCount)
    }

    @Test
    fun a_400_that_stays_without_the_extra_fields_is_a_plain_failure_without_the_error_text() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"too long: $SECRET"}"""))
        server.enqueue(MockResponse().setResponseCode(400).setBody("""{"error":"too long: $SECRET"}"""))
        server.enqueue(completion("笔记"))
        val p = notesProvider()

        assertEquals("本地 LLM 400", (p.askForNotes("s", "u") as AacResult.Failure).error.message)
        assertEquals(AacResult.Success("笔记"), p.askForNotes("s", "u"))
        server.takeRequest(); server.takeRequest()
        assertTrue("没问成就不记成不收", "thinking_token_budget" in server.takeRequest().body.readUtf8())
    }

    @Test
    fun an_unreachable_server_is_a_failure() = runBlocking {
        val url = server.url("/").toString()
        server.shutdown()
        val r = LocalLlmProvider.from(LocalLlmConfig(url, "m"))!!.ask("", "hi")
        assertTrue(r is AacResult.Failure)
    }
}
