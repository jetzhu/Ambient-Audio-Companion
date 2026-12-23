package com.jetzhu.aac.query

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.link.DcHttp
import com.jetzhu.aac.link.LinkChannel
import com.jetzhu.aac.link.LinkReply
import com.jetzhu.aac.query.ApiKeyStore.LlmProviderId
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 问答和对话的模型选择(CONV-9):先试选的;只有出字之前不行(报错、连不上、几秒没出字)才按顺序换;出了字以后不半路换。
 * 外加流式应答的读法(SSE)和经直连的流式。
 */
@RunWith(AndroidJUnit4::class)
class PickedChainTest {

    private val asked = mutableListOf<String>()

    /** 一档假的模型:先等 [firstAfterMs] 出第一块,再等 [restAfterMs] 出完;[failAfterStart] 出了字以后失败 */
    private fun fake(
        name: String, text: String = "来自$name", firstAfterMs: Long = 0, restAfterMs: Long = 0,
        fail: Boolean = false, failAfterStart: Boolean = false, streams: Boolean = true,
    ) = object : LLMProvider {
        override val name = name
        override val streams = streams
        override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> =
            askStreaming(systemPrompt, userMessage, model, null) {}

        override suspend fun askStreaming(
            systemPrompt: String, userMessage: String, model: String?, maxTokens: Int?, onDelta: (String) -> Unit,
        ): AacResult<String> {
            asked += name
            delay(firstAfterMs)
            if (fail) return AacResult.Failure(AacError.Unknown("$name 报错"))
            onDelta(text.take(1))
            delay(restAfterMs)
            if (failAfterStart) return AacResult.Failure(AacError.Unknown("$name 中途断了"))
            onDelta(text.drop(1))
            return AacResult.Success(text)
        }
    }

    private fun run(
        tries: List<LlmProviderId>, providers: Map<LlmProviderId, LLMProvider>, firstMs: Long = 300,
        deltas: StringBuilder = StringBuilder(), failed: MutableList<Pair<LlmProviderId, Boolean>> = mutableListOf(),
    ) = runBlocking {
        LlmRouter.runPicked(
            tries, "s", "u", rpmOf = { 0.0 }, build = { providers[it] }, firstOutputMs = firstMs,
            onDelta = { synchronized(deltas) { deltas.append(it) } }, failed = { id, bad -> failed += id to bad },
        )
    }

    @Test
    fun the_picked_model_answers_when_it_works() {
        val r = run(listOf(LlmProviderId.LOCAL_2, LlmProviderId.LOCAL), mapOf(
            LlmProviderId.LOCAL_2 to fake("二"), LlmProviderId.LOCAL to fake("一"),
        ))
        val a = (r as AacResult.Success).value
        assertEquals(LlmProviderId.LOCAL_2, a.provider)
        assertEquals(emptyList<LlmProviderId>(), a.fallbackFrom)
        assertEquals(listOf("二"), asked)
    }

    @Test
    fun an_error_before_any_output_falls_back_to_the_next_in_order() {
        val r = run(listOf(LlmProviderId.LOCAL, LlmProviderId.CLAUDE), mapOf(
            LlmProviderId.LOCAL to fake("自己的", fail = true), LlmProviderId.CLAUDE to fake("云端"),
        ))
        val a = (r as AacResult.Success).value
        assertEquals(LlmProviderId.CLAUDE, a.provider)
        assertEquals(listOf(LlmProviderId.LOCAL), a.fallbackFrom)
    }

    @Test
    fun no_first_output_in_time_cancels_and_falls_back_and_only_the_answering_model_reaches_the_caller() {
        val deltas = StringBuilder()
        val failed = mutableListOf<Pair<LlmProviderId, Boolean>>()
        val t0 = System.currentTimeMillis()
        val r = run(listOf(LlmProviderId.LOCAL, LlmProviderId.LOCAL_2), mapOf(
            LlmProviderId.LOCAL to fake("慢的", firstAfterMs = 5_000), LlmProviderId.LOCAL_2 to fake("快的"),
        ), firstMs = 300, deltas = deltas, failed = failed)
        val a = (r as AacResult.Success).value
        assertEquals(LlmProviderId.LOCAL_2, a.provider)
        assertEquals(listOf(LlmProviderId.LOCAL), a.fallbackFrom)
        assertEquals("来自快的", deltas.toString())
        assertTrue("慢的那个被取消了,不该等满 5 秒", System.currentTimeMillis() - t0 < 3_000)
        assertEquals(listOf(LlmProviderId.LOCAL to true, LlmProviderId.LOCAL_2 to false), failed)
    }

    @Test
    fun a_model_that_started_answering_is_never_switched_mid_answer() {
        val r = run(listOf(LlmProviderId.LOCAL, LlmProviderId.CLAUDE), mapOf(
            LlmProviderId.LOCAL to fake("自己的", failAfterStart = true), LlmProviderId.CLAUDE to fake("云端"),
        ))
        assertTrue(r is AacResult.Failure)
        assertEquals("云端不该被问到", listOf("自己的"), asked)
    }

    @Test
    fun a_slow_but_started_model_is_waited_for() {
        val r = run(listOf(LlmProviderId.LOCAL, LlmProviderId.CLAUDE), mapOf(
            LlmProviderId.LOCAL to fake("自己的", restAfterMs = 800), LlmProviderId.CLAUDE to fake("云端"),
        ), firstMs = 300)
        assertEquals(LlmProviderId.LOCAL, (r as AacResult.Success).value.provider)
    }

    /** 调的人中途不要了:取消在第一个字出来以后 */
    private fun cancelAfterFirstDelta(provider: LLMProvider, reply: ReplyLimits.Call?): List<Pair<Boolean, Int>> = runBlocking {
        val rows = java.util.Collections.synchronizedList(ArrayList<Pair<Boolean, Int>>())
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val job = launch(kotlinx.coroutines.Dispatchers.Default) {
            LlmRouter.runPicked(
                listOf(LlmProviderId.LOCAL), "s", "u", rpmOf = { 0.0 }, build = { provider }, reply = reply,
                onAttempt = { _, ok, chars, _, _ -> rows += ok to chars }, onDelta = { started.complete(Unit) },
            )
        }
        started.await()
        delay(100)
        job.cancelAndJoin()
        rows.toList()
    }

    @Test
    fun a_request_cut_off_by_the_caller_still_gets_one_cost_row() {
        // 说的一轮流到一半看出来不是回答、被掐掉:正发着的那个请求记一行(COST-1)
        assertEquals(listOf(false to 0), cancelAfterFirstDelta(fake("自己的", restAfterMs = 10_000), reply = null))
    }

    @Test
    fun a_reply_already_reported_is_not_given_a_second_row_when_the_caller_cancels() {
        // 整条一次给的回复(不流式):先报过了才轮到掐,不能再多记一行失败的
        val whole = object : LLMProvider {
            override val name = "整条给的"
            override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> = error("不走这里")
            override suspend fun askStreaming(
                systemPrompt: String, userMessage: String, model: String?, maxTokens: Int?, onDelta: (String) -> Unit,
            ): AacResult<String> = error("不走这里")

            override suspend fun askQuestion(
                systemPrompt: String, userMessage: String, model: String?, reply: ReplyLimits.Call, onSent: NotesSent, onDelta: (String) -> Unit,
            ): AacResult<String> {
                onDelta("整条回复")
                onSent(true, 4, 0L, 1L)
                delay(10_000)
                return AacResult.Success("整条回复")
            }
        }
        assertEquals(listOf(true to 4), cancelAfterFirstDelta(whole, ReplyLimits.Call(ReplyLimits.Path.CONVERSATION, hard = false, thinking = false)))
    }

    @Test
    fun the_last_candidate_has_no_first_output_limit() {
        val r = run(listOf(LlmProviderId.LOCAL), mapOf(LlmProviderId.LOCAL to fake("唯一的", firstAfterMs = 700)), firstMs = 300)
        assertEquals(LlmProviderId.LOCAL, (r as AacResult.Success).value.provider)
    }

    @Test
    fun a_model_that_does_not_stream_is_not_cut_off_by_the_first_output_limit() {
        val r = run(listOf(LlmProviderId.CLAUDE, LlmProviderId.LOCAL), mapOf(
            LlmProviderId.CLAUDE to fake("云端", firstAfterMs = 700, streams = false), LlmProviderId.LOCAL to fake("自己的"),
        ), firstMs = 300)
        assertEquals(LlmProviderId.CLAUDE, (r as AacResult.Success).value.provider)
    }

    @Test
    fun the_order_puts_the_pick_first_and_recent_failures_last() {
        val chain = listOf(LlmProviderId.LOCAL, LlmProviderId.LOCAL_2, LlmProviderId.CLAUDE)
        assertEquals(listOf(LlmProviderId.CLAUDE, LlmProviderId.LOCAL, LlmProviderId.LOCAL_2), LlmRouter.order(LlmProviderId.CLAUDE, chain) { false })
        assertEquals("没选 = 设置里的顺序", chain, LlmRouter.order(null, chain) { false })
        assertEquals("选的不在链上(比如远程开关关了)= 当没选", chain, LlmRouter.order(LlmProviderId.GEMINI, chain) { false })
        assertEquals(listOf(LlmProviderId.LOCAL_2, LlmProviderId.CLAUDE, LlmProviderId.LOCAL),
            LlmRouter.order(LlmProviderId.LOCAL, chain) { it == LlmProviderId.LOCAL })
    }

    // ---- 流式应答(SSE) ----

    private fun sse(vararg pieces: String) = buildString {
        append("data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}\n\n")
        for (p in pieces) append("data: {\"choices\":[{\"delta\":{\"content\":${org.json.JSONObject.quote(p)}}}]}\n\n")
        append("data: [DONE]\n\n")
    }

    @Test
    fun the_stream_reader_gives_pieces_as_they_come_even_split_in_the_middle_of_a_character() {
        val got = mutableListOf<String>()
        val s = ChatStream { got += it }
        val bytes = sse("你好", ",世界").toByteArray()
        // 每 3 个字节喂一次:会把汉字和行切开
        var i = 0
        while (i < bytes.size) { val n = minOf(3, bytes.size - i); s.feed(bytes, i, n); i += n }
        assertEquals("你好,世界", s.finish())
        assertEquals("先报「活着」(只有角色的那一块),再给字", listOf("", "你好", ",世界"), got)
    }

    @Test
    fun a_server_that_ignores_stream_still_works() {
        val got = mutableListOf<String>()
        val s = ChatStream { got += it }
        s.feed("""{"choices":[{"message":{"role":"assistant","content":"整段"}}]}""".toByteArray())
        assertEquals("整段", s.finish())
        assertEquals(listOf("整段"), got)
    }

    @Test
    fun streaming_over_the_link_hands_pieces_over_as_the_pc_sends_them() = runBlocking {
        var sentBody = ""
        val body = sse("经", "直连").toByteArray()
        val p = LinkLlmProvider("m", null, postStreaming = { _, _, b, onBody ->
            sentBody = String(b)
            onBody(body.copyOfRange(0, 40)); onBody(body.copyOfRange(40, body.size))
            LinkReply(DcHttp.Response(200, mapOf("content-type" to "text/event-stream"), body), LinkChannel.Via.UDP)
        }) { _, _, _ -> error("不该走不流式的那条") }
        val got = mutableListOf<String>()
        val r = p.askStreaming("s", "u", null, null) { got += it }
        assertEquals("经直连", (r as AacResult.Success).value)
        assertEquals(listOf("", "经", "直连"), got)
        assertTrue(sentBody, "\"stream\":true" in sentBody)
    }

    @Test
    fun a_stream_with_only_thinking_is_asked_again_without_streaming_on_the_same_model() = runBlocking {
        val thinkingOnly = ("data: {\"choices\":[{\"delta\":{\"reasoning\":\"想一想\"}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n").toByteArray()
        var wholeAsked = 0
        val p = LinkLlmProvider("m", null, postStreaming = { _, _, _, onBody ->
            onBody(thinkingOnly)
            LinkReply(DcHttp.Response(200, mapOf("content-type" to "text/event-stream"), thinkingOnly), LinkChannel.Via.UDP)
        }) { _, _, _ ->
            wholeAsked++
            LinkReply(DcHttp.Response(200, mapOf("content-type" to "application/json"),
                """{"choices":[{"message":{"role":"assistant","content":"整段的回答"}}]}""".toByteArray()), LinkChannel.Via.UDP)
        }
        val got = mutableListOf<String>()
        val r = p.askStreaming("s", "u", null, null) { got += it }
        assertEquals("整段的回答", (r as AacResult.Success).value)
        assertEquals(1, wholeAsked)
        assertEquals(listOf("", "整段的回答"), got)
    }
}
