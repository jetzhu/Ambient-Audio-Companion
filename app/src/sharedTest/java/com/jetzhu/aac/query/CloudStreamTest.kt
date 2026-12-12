package com.jetzhu.aac.query

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.core.AacResult
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

/**
 * 云端流式(C9):Claude / Gemini 的 SSE 事件解析、按行切分(块边界任意,包括汉字中间),
 * 以及发请求那一层(非 2xx 带状态码、取消就断开)。服务端用 MockWebServer 冒充。
 */
@RunWith(AndroidJUnit4::class)
class CloudStreamTest {

    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer(); server.start() }

    @After fun tearDown() { server.shutdown() }

    /** 把整段 SSE 一个字节一个字节喂进去:最坏的块边界 */
    private fun feedByteByByte(sse: String, onData: (String) -> Unit) {
        val lines = SseLines(onData)
        sse.toByteArray(Charsets.UTF_8).forEach { lines.feed(byteArrayOf(it)) }
        lines.end()
    }

    private val claudeSse = """
        event: message_start
        data: {"type":"message_start","message":{"id":"msg_1","type":"message","role":"assistant","content":[]}}

        event: content_block_start
        data: {"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}}

        event: content_block_delta
        data: {"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"想一想"}}

        event: content_block_start
        data: {"type":"content_block_start","index":1,"content_block":{"type":"text","text":""}}

        event: ping
        data: {"type":"ping"}

        event: content_block_delta
        data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"你好,"}}

        event: content_block_delta
        data: {"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"今天下午三点开会。"}}

        event: content_block_stop
        data: {"type":"content_block_stop","index":1}

        event: message_delta
        data: {"type":"message_delta","delta":{"stop_reason":"end_turn"},"usage":{"output_tokens":12}}

        event: message_stop
        data: {"type":"message_stop"}

    """.trimIndent()

    @Test
    fun claude_text_deltas_become_the_answer_and_thinking_is_left_out() {
        val got = ArrayList<String>()
        val s = ClaudeStream { got += it }
        feedByteByByte(claudeSse) { s.data(it) }
        assertEquals("", got.first())          // 第一件事一到就报"活着"
        assertEquals(listOf("你好,", "今天下午三点开会。"), got.drop(1))
        assertEquals("你好,今天下午三点开会。", s.finish())
        assertEquals("end_turn", s.stopReason)
    }

    @Test
    fun claude_error_event_and_refusal_give_no_answer() {
        val err = ClaudeStream {}
        feedByteByByte(
            """
            event: message_start
            data: {"type":"message_start","message":{"id":"m"}}

            event: content_block_delta
            data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"半"}}

            event: error
            data: {"type":"error","error":{"type":"overloaded_error","message":"Overloaded"}}

            """.trimIndent(),
        ) { err.data(it) }
        assertNull(err.finish())
        assertTrue(err.why, err.why.contains("overloaded_error"))

        val refused = ClaudeStream {}
        feedByteByByte(
            """
            data: {"type":"message_start","message":{"id":"m"}}
            data: {"type":"message_delta","delta":{"stop_reason":"refusal"}}
            data: {"type":"message_stop"}
            """.trimIndent(),
        ) { refused.data(it) }
        assertNull(refused.finish())
        assertTrue(refused.why, refused.why.contains("refusal"))
    }

    @Test
    fun gemini_parts_become_the_answer_and_thoughts_are_left_out() {
        val got = ArrayList<String>()
        val s = GeminiStream { got += it }
        feedByteByByte(
            "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"思考\",\"thought\":true}]}}]}\r\n\r\n" +
                "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"明天\"}]}}]}\r\n\r\n" +
                "data: {\"candidates\":[{\"content\":{\"role\":\"model\",\"parts\":[{\"text\":\"下雨。\"}]},\"finishReason\":\"STOP\"}]}\r\n\r\n",
        ) { s.data(it) }
        assertEquals(listOf("", "明天", "下雨。"), got)
        assertEquals("明天下雨。", s.finish())
        assertEquals("STOP", s.finishReason)
    }

    @Test
    fun gemini_error_gives_no_answer() {
        val s = GeminiStream {}
        feedByteByByte("data: {\"error\":{\"code\":429,\"message\":\"Resource exhausted\",\"status\":\"RESOURCE_EXHAUSTED\"}}\n") { s.data(it) }
        assertNull(s.finish())
        assertTrue(s.why, s.why.contains("Resource exhausted"))
    }

    @Test
    fun openrouter_style_chunks_go_through_the_shared_chat_parser() {
        val got = ArrayList<String>()
        val s = ChatStream { got += it }
        val sse = "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}\n\n" +
            ": OPENROUTER PROCESSING\n\n" +
            "data: {\"choices\":[{\"delta\":{\"content\":\"好的\"}}]}\n\n" +
            "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n" +
            "data: [DONE]\n\n"
        sse.toByteArray(Charsets.UTF_8).forEach { s.feed(byteArrayOf(it)) }
        assertEquals("好的", s.finish())
        assertEquals(listOf("", "好的"), got)
    }

    @Test
    fun the_call_streams_data_lines_and_reports_http_errors_with_the_status() = runBlocking {
        val http = OkHttpClient()
        fun req() = Request.Builder().url(server.url("/v1/x")).post("{}".toRequestBody()).build()

        server.enqueue(MockResponse().setHeader("content-type", "text/event-stream").setBody("data: a\n\ndata: b\n\ndata: [DONE]\n\n"))
        val lines = ArrayList<String>()
        val ok = SseCall.run(http, req(), "测试 API", "T") { lines += it }
        assertTrue(ok is AacResult.Success)
        assertEquals(listOf("a", "b"), lines)

        server.enqueue(MockResponse().setResponseCode(429).setBody("""{"error":"rate"}"""))
        val bad = SseCall.run(http, req(), "测试 API", "T") {}
        assertTrue(bad is AacResult.Failure)
        assertTrue((bad as AacResult.Failure).error.message!!.contains("测试 API 429"))
    }

    @Test
    fun cancelling_the_coroutine_cancels_the_call() = runBlocking {
        val http = OkHttpClient.Builder().readTimeout(30, TimeUnit.SECONDS).build()
        // 应答头先到,正文很久才来:模拟模型迟迟不出字
        server.enqueue(
            MockResponse().setHeader("content-type", "text/event-stream")
                .setBody("data: late\n\n").setBodyDelay(2, TimeUnit.SECONDS),
        )
        val req = Request.Builder().url(server.url("/v1/x")).post("{}".toRequestBody()).build()
        val got = ArrayList<String>()
        val t0 = System.currentTimeMillis()
        val job = async { SseCall.run(http, req, "测试 API", "T") { got += it } }
        delay(300)
        job.cancel()
        withTimeout(3_000) { job.join() }
        assertTrue("取消后很快结束", System.currentTimeMillis() - t0 < 1_500)
        assertTrue(got.isEmpty())
    }
}
