package com.jetzhu.aac.query

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.link.DcHttp
import com.jetzhu.aac.link.LinkChannel
import com.jetzhu.aac.link.LinkReply
import com.jetzhu.aac.link.LinkUnavailable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 提问和对话问自己的模型(QuestionCall,2026-12-13):按路和档带 max_tokens 和思考上限;不收 / 不理思考上限的服务;
 * 答复空着就用完了 token 时关掉思考重问一次(答复已经流出来了就不重问);等多久按档。
 * 模型服务用 MockWebServer 冒充(本机回环),全是编的话。
 */
@RunWith(AndroidJUnit4::class)
class QuestionCallTest {

    private companion object {
        /** 思考里带着它:失败原因里不能出现 */
        const val SECRET = "机密暗号"
        val TYPED = ReplyLimits.Call(ReplyLimits.Path.TYPED, hard = false)
        val TYPED_HARD = ReplyLimits.Call(ReplyLimits.Path.TYPED, hard = true)
        val CONV = ReplyLimits.Call(ReplyLimits.Path.CONVERSATION, hard = false)
        val CONV_HARD = ReplyLimits.Call(ReplyLimits.Path.CONVERSATION, hard = true)
        /** 说话的对话平时的样子:不思考 */
        val CONV_QUIET = ReplyLimits.Call(ReplyLimits.Path.CONVERSATION, hard = false, thinking = false)
    }

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        NotesCall.forgetRejected()
        QuestionCall.forgetContexts()
    }

    @After
    fun tearDown() {
        server.shutdown()
        NotesCall.forgetRejected()
        QuestionCall.forgetContexts()
    }

    /** 像 vLLM 上会思考的模型的流式应答:[thinking] 块思考、[content] 几块答复、结束原因;[usage] 不为空时最后一块带 token 数 */
    private fun sse(content: List<String> = emptyList(), thinking: Int = 1, finish: String = "stop", usage: String? = null) = buildString {
        append("data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}\n\n")
        repeat(thinking) { append("data: {\"choices\":[{\"delta\":{\"reasoning\":\"想$SECRET\"}}]}\n\n") }
        for (p in content) append("data: {\"choices\":[{\"delta\":{\"content\":${JSONObject.quote(p)}}}]}\n\n")
        append("data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"$finish\"}]}\n\n")
        if (usage != null) append("data: {\"choices\":[],\"usage\":$usage}\n\n")
        append("data: [DONE]\n\n")
    }

    private fun streamed(content: List<String> = emptyList(), thinking: Int = 1, finish: String = "stop", usage: String? = null) =
        MockResponse().setHeader("content-type", "text/event-stream").setBody(sse(content, thinking, finish, usage))

    private fun status(code: Int) = MockResponse().setResponseCode(code).setBody("""{"error":"bad: $SECRET"}""")

    private fun provider() = LocalLlmProvider.from(LocalLlmConfig(server.url("/").toString(), "m"))!!

    private fun body() = server.takeRequest().body.readUtf8()

    private fun ask(
        p: LLMProvider, call: ReplyLimits.Call, got: MutableList<String> = ArrayList(), user: String = "u", sent: NotesSent = NO_REPORT,
    ) = runBlocking { p.askQuestion("s", user, null, call, sent) { got += it } }

    /** 记下每个发出去的请求报的账:(问成没问成, 答复字数) */
    private class Reports {
        val rows = ArrayList<Pair<Boolean, Int>>()
        val sent: NotesSent = { ok, chars, _, _ -> rows += ok to chars }
    }

    // ---------------------------------------------------------------- 上限按路和档

    @Test
    fun each_path_and_tier_sends_its_own_max_tokens_and_thinking_budget() {
        val cases = listOf(TYPED to (16384 to 2000), TYPED_HARD to (32768 to 6000), CONV to (8192 to 500), CONV_HARD to (16384 to 1500))
        for ((call, want) in cases) {
            server.enqueue(streamed(listOf("答", "复")))
            val got = ArrayList<String>()
            assertEquals(AacResult.Success("答复"), ask(provider(), call, got))
            val b = body()
            assertTrue(b, "\"max_tokens\":${want.first}" in b && "\"thinking_token_budget\":${want.second}" in b)
            assertTrue(b, "\"stream\":true" in b)
            assertFalse(b, "chat_template_kwargs" in b)
            assertEquals("边出边给", listOf("", "答", "复"), got)
        }
    }

    @Test
    fun a_long_prompt_cuts_max_tokens_to_what_fits_in_the_context() {
        server.enqueue(streamed(listOf("答")))
        // 提示 12.5 万字:131072 − (125000 + 1 + 512) − 1024 = 4535;思考上限 2000 + 2000 还放得下
        val r = ask(provider(), TYPED, user = "字".repeat(125_000))
        assertEquals(AacResult.Success("答"), r)
        val b = body()
        assertTrue(b.take(300), "\"max_tokens\":4535" in b && "\"thinking_token_budget\":2000" in b)
    }

    @Test
    fun plain_ask_and_streaming_without_a_tier_stay_as_before() = runBlocking {
        server.enqueue(streamed(listOf("答")))
        assertEquals(AacResult.Success("答"), provider().askStreaming("s", "u", null, null) {})
        val b = body()
        assertTrue(b, "\"max_tokens\":4096" in b && "thinking_token_budget" !in b)
    }

    // ---------------------------------------------------------------- 用完了 token

    @Test
    fun running_out_before_any_answer_is_asked_again_once_with_thinking_off_and_the_same_max_tokens() {
        server.enqueue(streamed(thinking = 3, finish = "length"))
        server.enqueue(streamed(listOf("答"), thinking = 0))
        val got = ArrayList<String>()
        assertEquals(AacResult.Success("答"), ask(provider(), CONV_HARD, got))
        val first = body()
        val again = body()
        assertTrue(first, "\"max_tokens\":16384" in first && "\"thinking_token_budget\":1500" in first)
        assertTrue(again, "\"max_tokens\":16384" in again && "\"chat_template_kwargs\":{\"enable_thinking\":false}" in again)
        assertFalse("关了思考就不带思考上限", "thinking_token_budget" in again)
        assertEquals(2, server.requestCount)
        assertEquals("答", got.joinToString(""))
    }

    @Test
    fun an_answer_that_already_started_is_never_asked_again() {
        server.enqueue(streamed(listOf("说到一半"), finish = "length"))
        assertEquals(AacResult.Success("说到一半"), ask(provider(), CONV))
        assertEquals(1, server.requestCount)
    }

    @Test
    fun still_empty_after_the_retry_is_its_own_failure_and_a_switch_that_does_nothing_is_remembered() {
        server.enqueue(streamed(thinking = 3, finish = "length"))
        server.enqueue(streamed(thinking = 3, finish = "length"))    // 关了思考还在思考:开关不起作用
        val p = provider()
        val why = (ask(p, TYPED) as AacResult.Failure).error.message!!
        assertEquals(QuestionCall.THOUGHT_TOO_LONG, why)
        assertFalse(why.contains(SECRET))
        assertEquals(2, server.requestCount)

        server.enqueue(streamed(thinking = 3, finish = "length"))
        assertEquals(QuestionCall.THOUGHT_TOO_LONG, (ask(p, TYPED) as AacResult.Failure).error.message)
        assertEquals("关不了思考就不再重问", 3, server.requestCount)
    }

    @Test
    fun a_rejected_thinking_switch_is_remembered_and_not_asked_again_without_it() {
        server.enqueue(streamed(thinking = 3, finish = "length"))
        server.enqueue(status(422))
        val p = provider()
        val why = (ask(p, TYPED) as AacResult.Failure).error.message!!
        assertEquals("本地 LLM 422", why)
        assertEquals("不去掉开关再问同一个问题", 2, server.requestCount)
        assertTrue(NotesCall.isRejected(p.hostPort, NotesCall.SWITCH_FIELD))

        server.enqueue(streamed(thinking = 3, finish = "length"))
        assertEquals(QuestionCall.THOUGHT_TOO_LONG, (ask(p, TYPED) as AacResult.Failure).error.message)
        assertEquals(3, server.requestCount)
    }

    // ---------------------------------------------------------------- 不让思考的一轮(说话的对话平时这样)

    @Test
    fun a_turn_that_should_not_think_asks_with_thinking_off_and_no_budget() {
        server.enqueue(streamed(listOf("答", "复"), thinking = 0))
        val got = ArrayList<String>()
        assertEquals(AacResult.Success("答复"), ask(provider(), CONV_QUIET, got))
        val b = body()
        assertTrue(b, "\"max_tokens\":8192" in b && "\"chat_template_kwargs\":{\"enable_thinking\":false}" in b)
        assertFalse("不思考就不带思考上限", "thinking_token_budget" in b)
        assertEquals(1, server.requestCount)
        assertEquals("答复", got.joinToString(""))
    }

    @Test
    fun no_answer_with_thinking_off_is_asked_again_the_usual_way() {
        server.enqueue(streamed(thinking = 0))                 // 关着思考,一个答复的字都没有
        server.enqueue(streamed(listOf("答")))
        assertEquals(AacResult.Success("答"), ask(provider(), CONV_QUIET))
        val quiet = body()
        val usual = body()
        assertTrue(quiet, "enable_thinking" in quiet)
        assertTrue(usual, "\"thinking_token_budget\":500" in usual && "chat_template_kwargs" !in usual)
        assertEquals(2, server.requestCount)
    }

    @Test
    fun a_server_that_rejects_the_switch_is_remembered_and_such_turns_go_the_usual_way() {
        server.enqueue(status(400))
        server.enqueue(streamed(listOf("答")))
        val p = provider()
        assertEquals(AacResult.Success("答"), ask(p, CONV_QUIET))
        val first = body()
        val bare = body()
        assertTrue(first, "enable_thinking" in first)
        assertTrue(bare, "chat_template_kwargs" !in bare && "thinking_token_budget" !in bare)
        assertTrue(NotesCall.isRejected(p.hostPort, NotesCall.SWITCH_FIELD))

        server.enqueue(streamed(listOf("答")))
        assertEquals(AacResult.Success("答"), ask(p, CONV_QUIET))
        val next = body()
        assertTrue("关不了思考:照平常带思考上限", "\"thinking_token_budget\":500" in next && "chat_template_kwargs" !in next)
        assertEquals(3, server.requestCount)
    }

    @Test
    fun a_server_that_keeps_thinking_with_the_switch_off_is_remembered() {
        server.enqueue(streamed(listOf("答"), thinking = 2))   // 关了思考还在思考:开关不起作用
        val p = provider()
        assertEquals(AacResult.Success("答"), ask(p, CONV_QUIET))
        assertTrue(NotesCall.isRejected(p.hostPort, NotesCall.SWITCH_FIELD))
    }

    @Test
    fun a_turn_that_may_think_is_unchanged() {
        server.enqueue(streamed(listOf("答")))
        assertEquals(AacResult.Success("答"), ask(provider(), CONV))
        val b = body()
        assertTrue(b, "\"thinking_token_budget\":500" in b && "chat_template_kwargs" !in b)
    }

    // ---------------------------------------------------------------- 不收、不理思考上限

    @Test
    fun a_rejected_budget_is_dropped_remembered_and_shared_with_notes() = runBlocking {
        server.enqueue(status(400))
        server.enqueue(streamed(listOf("答")))
        server.enqueue(streamed(listOf("答二")))
        server.enqueue(MockResponse().setHeader("content-type", "application/json")
            .setBody("""{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"笔记"}}]}"""))
        val p = provider()

        assertEquals(AacResult.Success("答"), ask(p, TYPED))
        assertTrue("thinking_token_budget" in body())
        val bare = body()
        assertTrue(bare, "thinking_token_budget" !in bare && "\"max_tokens\":16384" in bare)
        assertEquals(AacResult.Success("答二"), ask(p, TYPED))
        val later = body()
        assertTrue("记住了:不再带,max_tokens 收到思考上限 + 4096", "thinking_token_budget" !in later && "\"max_tokens\":6096" in later)
        assertEquals(AacResult.Success("笔记"), p.askForNotes("s", "u"))
        val notes = body()
        assertTrue("写笔记也知道了", "thinking_token_budget" !in notes && "\"max_tokens\":4096" in notes)
    }

    @Test
    fun a_400_without_extra_fields_is_a_plain_failure_without_the_error_text() {
        server.enqueue(status(400))
        server.enqueue(status(400))
        val r = ask(provider(), TYPED) as AacResult.Failure
        assertEquals("本地 LLM 400", r.error.message)
        assertEquals(2, server.requestCount)
        assertFalse("没问成就不记成不收", NotesCall.isRejected(provider().hostPort, NotesCall.BUDGET_FIELD))
    }

    // ---------------------------------------------------------------- 放不下

    /** vLLM 放不下时真的回的(2026-12-14 在 jet 的服务上用编的提示试的);这里再在报错里回显一点请求 */
    private fun tooLong(limit: Int) = MockResponse().setResponseCode(400).setBody(
        """{"error":{"message":"This model's maximum context length is $limit tokens. However, you requested 32768 output tokens """ +
            """and your prompt contains at least 73 input tokens ($SECRET).","type":"BadRequestError","code":400}}""",
    )

    @Test
    fun a_server_with_a_smaller_context_is_learned_and_the_question_asked_again_cut_down() {
        server.enqueue(tooLong(32768))
        server.enqueue(streamed(listOf("答")))
        server.enqueue(streamed(listOf("答二")))
        val p = provider()
        val reports = Reports()
        assertEquals(AacResult.Success("答"), ask(p, TYPED_HARD, sent = reports.sent))
        val first = body()
        val again = body()
        // 提示 "s" + "u":32768 − (2 + 512) − 1024 = 31230;思考上限 6000 + 2000 放得下,还带着
        assertTrue(first, "\"max_tokens\":32768" in first)
        assertTrue(again, "\"max_tokens\":31230" in again && "\"thinking_token_budget\":6000" in again)
        assertEquals(32768, QuestionCall.learnedContext(p.hostPort))
        assertFalse("放不下不是字段的事", NotesCall.isRejected(p.hostPort, NotesCall.BUDGET_FIELD))
        assertEquals("两个请求都记账", listOf(false to 0, true to 1), reports.rows)

        assertEquals(AacResult.Success("答二"), ask(p, TYPED_HARD))
        assertTrue("记住了:一开始就收好", "\"max_tokens\":31230" in body())
        assertEquals(3, server.requestCount)
    }

    @Test
    fun max_tokens_above_the_whole_context_is_learned_too() {
        // vLLM:max_tokens 本身就比上下文长度大时,报错的写法不一样
        server.enqueue(MockResponse().setResponseCode(400).setBody(
            """{"error":{"message":"max_tokens=32768 cannot be greater than max_model_len=max_total_tokens=16384. Please request fewer output tokens.","code":400}}""",
        ))
        server.enqueue(streamed(listOf("答")))
        assertEquals(AacResult.Success("答"), ask(provider(), TYPED_HARD))
        body()
        val again = body()
        assertTrue(again, "\"max_tokens\":${16384 - 514 - 1024}" in again)
    }

    @Test
    fun a_prompt_that_does_not_fit_at_all_fails_after_one_cut_down_try() {
        server.enqueue(tooLong(2048))
        server.enqueue(tooLong(2048))
        val r = ask(provider(), TYPED, user = "字".repeat(5000)) as AacResult.Failure
        assertTrue(r.error.message, r.error.message!!.startsWith("本地 LLM 400") && SECRET !in r.error.message!!)
        assertEquals("不去掉字段再问,只收一次", 2, server.requestCount)
        body()
        assertTrue("收到最少 1024", "\"max_tokens\":1024" in body())
    }

    // ---------------------------------------------------------------- 记账、失败原因

    @Test
    fun every_request_sent_is_reported_once() {
        // 用完了 token → 关了思考重问:两个请求,两行账
        server.enqueue(streamed(thinking = 3, finish = "length"))
        server.enqueue(streamed(listOf("答复"), thinking = 0))
        val reports = Reports()
        assertEquals(AacResult.Success("答复"), ask(provider(), TYPED, sent = reports.sent))
        assertEquals(listOf(false to 0, true to 2), reports.rows)

        // 不收思考上限 → 去掉再问:两个请求,两行账(上面那次没报 token 数、空着用完了,思考上限已经记成不理了,先忘掉)
        NotesCall.forgetRejected()
        server.enqueue(status(400))
        server.enqueue(streamed(listOf("答")))
        val bare = Reports()
        assertEquals(AacResult.Success("答"), ask(provider(), TYPED, sent = bare.sent))
        assertEquals(listOf(false to 0, true to 1), bare.rows)
    }

    @Test
    fun an_error_reported_inside_the_stream_does_not_reach_the_failure_reason() {
        server.enqueue(MockResponse().setHeader("content-type", "text/event-stream").setBody(
            "data: {\"error\":{\"message\":\"bad request: $SECRET\"}}\n\ndata: [DONE]\n\n",
        ))
        val r = ask(provider(), CONV) as AacResult.Failure
        assertTrue(r.error.message, "模型报了错" in r.error.message!!)
        assertFalse(r.error.message, SECRET in r.error.message!!)
    }

    @Test
    fun a_server_that_reports_reasoning_far_past_the_budget_is_noticed() {
        // 打字普通档:上限 2000,多出 512 以上 = 不理
        server.enqueue(streamed(listOf("答"), usage = """{"prompt_tokens":900,"completion_tokens":3000,"completion_tokens_details":{"reasoning_tokens":2600}}"""))
        server.enqueue(streamed(listOf("答")))
        val p = provider()
        ask(p, TYPED); body()
        ask(p, TYPED)
        val later = body()
        assertTrue(later, "thinking_token_budget" !in later && "\"max_tokens\":6096" in later)
    }

    @Test
    fun reasoning_within_the_slack_keeps_the_budget() {
        server.enqueue(streamed(listOf("答"), usage = """{"completion_tokens":2600,"completion_tokens_details":{"reasoning_tokens":2400}}"""))
        server.enqueue(streamed(listOf("答")))
        val p = provider()
        ask(p, TYPED); body()
        ask(p, TYPED)
        assertTrue("\"thinking_token_budget\":2000" in body())
    }

    @Test
    fun without_token_counts_a_stream_with_far_more_thinking_chunks_than_the_budget_is_noticed() {
        // 对话普通档:上限 500;一块思考至少一个 token。1012 块不算,1013 块算
        server.enqueue(streamed(listOf("答"), thinking = 1012))
        server.enqueue(streamed(listOf("答"), thinking = 1013))
        server.enqueue(streamed(listOf("答")))
        val p = provider()
        ask(p, CONV); body()
        ask(p, CONV)
        assertTrue("1012 块还在余量里", "\"thinking_token_budget\":500" in body())
        ask(p, CONV)
        val later = body()
        assertTrue(later, "thinking_token_budget" !in later && "\"max_tokens\":4596" in later)
    }

    // ---------------------------------------------------------------- 流式把答复丢了

    @Test
    fun a_stream_with_only_thinking_is_asked_again_without_streaming_with_the_same_limits() {
        server.enqueue(streamed(thinking = 2, finish = "stop"))
        server.enqueue(MockResponse().setHeader("content-type", "application/json")
            .setBody("""{"choices":[{"index":0,"finish_reason":"stop","message":{"role":"assistant","content":"整段的回答"}}]}"""))
        val got = ArrayList<String>()
        assertEquals(AacResult.Success("整段的回答"), ask(provider(), TYPED, got))
        body()
        val whole = body()
        assertTrue(whole, "\"stream\"" !in whole && "\"thinking_token_budget\":2000" in whole && "\"max_tokens\":16384" in whole)
        assertEquals("整段的回答", got.joinToString(""))
    }

    // ---------------------------------------------------------------- 等多久

    private class Seen(val firstByteMs: Long, val callMs: Long)

    /** 不发请求:记下给的时限,照 [reply] 喂一段流式应答;[spend] = 这次请求"用了"多少毫秒(拨假钟) */
    private fun fake(seen: MutableList<Seen>, clock: LongArray, vararg replies: String, spend: Long = 0) =
        QuestionCall.Transport { _, sink, firstByteMs, callMs ->
            seen += Seen(firstByteMs, callMs)
            clock[0] += spend
            sink.feed(replies[seen.size - 1].toByteArray())
            QuestionCall.Sent.Answer(200)
        }

    private fun direct(call: ReplyLimits.Call, transport: QuestionCall.Transport, clock: LongArray) = runBlocking {
        QuestionCall.ask("fake", "m", "s", "u", call, {}, now = { clock[0] }, transport = transport)
    }

    @Test
    fun a_thinking_off_call_that_fails_while_still_thinking_marks_the_switch_as_ignored() {
        // 关着思考问,模型服务收下开关却不理:只流思考,到点还没有答复。记住它,下一轮照平常的路(带思考上限)问
        val clock = longArrayOf(1_000_000)
        val bodies = ArrayList<String>()
        val transport = QuestionCall.Transport { body, sink, _, _ ->
            bodies += body
            if (bodies.size == 1) {
                sink.feed("data: {\"choices\":[{\"delta\":{\"reasoning\":\"想\"}}]}\n\n".toByteArray())
                QuestionCall.Sent.Failed(AacResult.Failure(com.jetzhu.aac.core.AacError.Unknown("到点了")))
            } else {
                sink.feed(sse(listOf("答")).toByteArray())
                QuestionCall.Sent.Answer(200)
            }
        }
        assertTrue(direct(CONV_QUIET, transport, clock) is AacResult.Failure)
        assertTrue("enable_thinking" in bodies[0])
        assertTrue(NotesCall.isRejected("fake", NotesCall.SWITCH_FIELD))
        assertEquals(AacResult.Success("答"), direct(CONV_QUIET, transport, clock))
        assertTrue(bodies[1], "enable_thinking" !in bodies[1] && "thinking_token_budget" in bodies[1])
        // 思考不是分开给的、直接写在答复里(以 <think> 起头)的服务:一样记
        NotesCall.forgetRejected()
        val inline = QuestionCall.Transport { _, sink, _, _ ->
            sink.feed("data: {\"choices\":[{\"delta\":{\"content\":\"<think>想\"}}]}\n\n".toByteArray())
            QuestionCall.Sent.Failed(AacResult.Failure(com.jetzhu.aac.core.AacError.Unknown("到点了")))
        }
        assertTrue(direct(CONV_QUIET, inline, clock) is AacResult.Failure)
        assertTrue(NotesCall.isRejected("fake", NotesCall.SWITCH_FIELD))
        // 没看到思考就失败的(连不上):不记
        NotesCall.forgetRejected()
        val down = QuestionCall.Transport { _, _, _, _ -> QuestionCall.Sent.Failed(AacResult.Failure(com.jetzhu.aac.core.AacError.Unknown("连不上"))) }
        assertTrue(direct(CONV_QUIET, down, clock) is AacResult.Failure)
        assertFalse(NotesCall.isRejected("fake", NotesCall.SWITCH_FIELD))
    }

    @Test
    fun the_waits_follow_the_table() {
        // 提示 "s" + "u" 两个字:按慢机器读提示多给 2 × 1000 / 200 = 10 毫秒
        val cases = listOf(CONV to (45_010L to 90_000L), CONV_HARD to (45_010L to 120_000L), TYPED to (60_010L to 180_000L), TYPED_HARD to (60_010L to 300_000L))
        for ((call, want) in cases) {
            val seen = ArrayList<Seen>()
            val clock = longArrayOf(1_000_000)
            assertEquals(AacResult.Success("答"), direct(call, fake(seen, clock, sse(listOf("答"))), clock))
            assertEquals(call.tierName, want, seen[0].firstByteMs to seen[0].callMs)
        }
        // OkHttp 那边:读超时 = 等第一个字节,总时限 = 这一次调用
        val c = LocalLlmProvider.timed(45_000, 90_000)
        assertEquals(45_000, c.readTimeoutMillis)
        assertEquals(90_000, c.callTimeoutMillis)
    }

    @Test
    fun a_long_prompt_gets_time_to_be_read_before_the_first_token() {
        // 1 万字的提示:按慢机器每秒读 200 个 token 多给 50 秒;再长也不超过这一次调用的时限
        val seen = ArrayList<Seen>()
        val clock = longArrayOf(1_000_000)
        runBlocking { QuestionCall.ask("fake", "m", "s", "字".repeat(9_999), TYPED, {}, now = { clock[0] }, transport = fake(seen, clock, sse(listOf("答")))) }
        assertEquals(60_000L + 50_000L, seen[0].firstByteMs)
        val seen2 = ArrayList<Seen>()
        runBlocking { QuestionCall.ask("fake", "m", "s", "字".repeat(99_999), CONV, {}, now = { clock[0] }, transport = fake(seen2, clock, sse(listOf("答")))) }
        assertEquals(90_000L, seen2[0].firstByteMs)
        val typed = ReplyLimits.limits(ReplyLimits.Path.TYPED, false)
        assertEquals(typed.firstTokenS * 1000L, ReplyLimits.firstTokenMs(typed, 0))
    }

    @Test
    fun a_call_never_outlasts_what_is_left_of_the_question() {
        val seen = ArrayList<Seen>()
        val clock = longArrayOf(1_000_000)
        direct(TYPED.copy(questionLeftMs = 20_000), fake(seen, clock, sse(listOf("答"))), clock)
        assertEquals(20_000L, seen[0].callMs)
        assertEquals(20_000L, seen[0].firstByteMs)

        val none = ArrayList<Seen>()
        val r = direct(TYPED.copy(questionLeftMs = 500), fake(none, clock, sse(listOf("答"))), clock)
        assertEquals(QuestionCall.OUT_OF_TIME, (r as AacResult.Failure).error.message)
        assertTrue("时间用完了就不再问", none.isEmpty())
    }

    @Test
    fun the_thinking_off_retry_shares_the_call_s_time_and_is_skipped_when_under_ten_seconds_are_left() {
        // 对话普通档一次调用 90 秒:第一次用了 75 秒,还剩 15 秒 → 重问,时限是剩下的 15 秒
        val seen = ArrayList<Seen>()
        val clock = longArrayOf(1_000_000)
        val r = direct(CONV, fake(seen, clock, sse(thinking = 2, finish = "length"), sse(listOf("答"), thinking = 0), spend = 75_000), clock)
        assertEquals(AacResult.Success("答"), r)
        assertEquals(2, seen.size)
        assertEquals(15_000L, seen[1].callMs)

        // 第一次用了 85 秒,只剩 5 秒:不重问
        val seen2 = ArrayList<Seen>()
        val r2 = direct(CONV, fake(seen2, clock, sse(thinking = 2, finish = "length"), spend = 85_000), clock)
        assertEquals(QuestionCall.THOUGHT_TOO_LONG, (r2 as AacResult.Failure).error.message)
        assertEquals(1, seen2.size)
    }

    @Test
    fun a_server_that_ignores_stream_still_works_and_its_finish_reason_is_read() {
        val seen = ArrayList<Seen>()
        val clock = longArrayOf(0)
        val whole = """{"choices":[{"finish_reason":"length","message":{"role":"assistant","content":null,"reasoning":"想"}}],"usage":{"completion_tokens":16384}}"""
        val r = direct(TYPED, fake(seen, clock, whole, sse(listOf("答"), thinking = 0)), clock)
        assertEquals("整段回来的也看得出用完了 token,关了思考重问", AacResult.Success("答"), r)
        assertEquals(2, seen.size)
    }

    // ---------------------------------------------------------------- 直连

    private fun ok(sse: String) = LinkReply(DcHttp.Response(200, mapOf("content-type" to "text/event-stream"), sse.toByteArray()), LinkChannel.Via.UDP)

    @Test
    fun over_the_link_the_same_limits_and_retry_are_used() {
        val bodies = ArrayList<String>()
        val replies = ArrayDeque(listOf(sse(thinking = 2, finish = "length"), sse(listOf("经直连"), thinking = 0)))
        val p = LinkLlmProvider("m", null, postStreaming = { _, _, b, onBody ->
            bodies += String(b)
            val s = replies.removeFirst()
            onBody(s.toByteArray())
            ok(s)
        }) { _, _, _ -> error("不该走不流式的那条") }
        val got = ArrayList<String>()
        assertEquals(AacResult.Success("经直连"), ask(p, CONV, got))
        assertTrue(bodies[0], "\"max_tokens\":8192" in bodies[0] && "\"thinking_token_budget\":500" in bodies[0])
        assertTrue(bodies[1], "\"enable_thinking\":false" in bodies[1])
        assertEquals("经直连", got.joinToString(""))
    }

    @Test
    fun over_the_link_a_model_that_does_not_start_in_time_is_given_up_without_blaming_the_link() {
        val p = LinkLlmProvider("m", null, postStreaming = { _, _, _, _ -> delay(30_000); error("不该等到这里") }) { _, _, _ -> error("不该走") }
        val t0 = System.currentTimeMillis()
        val r = ask(p, CONV.copy(questionLeftMs = 1_500)) as AacResult.Failure
        assertTrue("1.5 秒就放弃", System.currentTimeMillis() - t0 < 10_000)
        assertFalse("连上了,不算直连没连上", r.error.cause is LinkUnavailable)
    }

    @Test
    fun over_the_link_not_connected_still_says_so() {
        val p = LinkLlmProvider("m", null, postStreaming = { _, _, _, _ -> throw LinkUnavailable("没通") }) { _, _, _ -> throw LinkUnavailable("没通") }
        val r = ask(p, TYPED) as AacResult.Failure
        assertTrue("兜底的那一层据此去试别的路", r.error.cause is LinkUnavailable)
    }

    // ---------------------------------------------------------------- 兜底链

    @Test
    fun the_chain_hands_the_tier_to_own_models_and_cloud_providers_stay_as_before() = runBlocking {
        var seenCall: ReplyLimits.Call? = null
        val own = object : LLMProvider {
            override val name = "local"
            override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> = error("不该走")
            override suspend fun askQuestion(systemPrompt: String, userMessage: String, model: String?, reply: ReplyLimits.Call, onSent: NotesSent, onDelta: (String) -> Unit): AacResult<String> {
                seenCall = reply; onDelta("自己的"); return AacResult.Success("自己的")
            }
        }
        var cloudMax: Int? = -1
        val cloud = object : LLMProvider {
            override val name = "claude"
            override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> = error("不该走")
            override suspend fun askStreaming(systemPrompt: String, userMessage: String, model: String?, maxTokens: Int?, onDelta: (String) -> Unit): AacResult<String> {
                cloudMax = maxTokens; return AacResult.Success("云端的")
            }
        }
        val call = CONV_HARD.copy(questionLeftMs = 100_000)
        val r1 = LlmRouter.runPicked(listOf(ApiKeyStore.LlmProviderId.LOCAL), "s", "u", { 0.0 }, { own }, reply = call)
        assertEquals("自己的", (r1 as AacResult.Success).value.text)
        assertEquals(call, seenCall)
        val r2 = LlmRouter.runPicked(listOf(ApiKeyStore.LlmProviderId.CLAUDE), "s", "u", { 0.0 }, { cloud }, reply = call)
        assertEquals("云端的", (r2 as AacResult.Success).value.text)
        assertNull("云端照旧用自己的 4096", cloudMax)
    }

    @Test
    fun running_out_of_question_time_is_not_the_model_s_fault() = runBlocking {
        val tired = object : LLMProvider {
            override val name = "local"
            override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> = error("不该走")
            override suspend fun askQuestion(systemPrompt: String, userMessage: String, model: String?, reply: ReplyLimits.Call, onSent: NotesSent, onDelta: (String) -> Unit): AacResult<String> =
                AacResult.Failure(com.jetzhu.aac.core.AacError.Unknown(QuestionCall.OUT_OF_TIME, QuestionCall.TimeUp()))
        }
        var cloudAsked = false
        val cloud = object : LLMProvider {
            override val name = "claude"
            override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> { cloudAsked = true; return AacResult.Success("云端的") }
        }
        val marked = ArrayList<Pair<ApiKeyStore.LlmProviderId, Boolean>>()
        val r = LlmRouter.runPicked(
            listOf(ApiKeyStore.LlmProviderId.LOCAL, ApiKeyStore.LlmProviderId.CLAUDE), "s", "u", { 0.0 },
            { if (it == ApiKeyStore.LlmProviderId.LOCAL) tired else cloud }, firstOutputMs = 0, reply = TYPED.copy(questionLeftMs = 500),
            failed = { id, bad -> marked += id to bad },
        )
        assertEquals(QuestionCall.OUT_OF_TIME, (r as AacResult.Failure).error.message)
        assertFalse("没时间了:不换到云端", cloudAsked)
        assertTrue("不把自己的模型记成坏了", marked.none { it.second })
    }
}
