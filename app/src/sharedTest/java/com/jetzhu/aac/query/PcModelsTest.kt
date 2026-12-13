package com.jetzhu.aac.query

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.link.DcHttp
import com.jetzhu.aac.link.LinkChannel
import com.jetzhu.aac.link.LinkDropped
import com.jetzhu.aac.link.LinkRemoteError
import com.jetzhu.aac.link.LinkReply
import com.jetzhu.aac.link.LinkUnavailable
import com.jetzhu.aac.query.PcModels.Fill
import com.jetzhu.aac.query.PcModels.Outcome
import com.jetzhu.aac.query.PcModels.Problem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException

/**
 * 从电脑取模型名:`/v1/models` 应答的解析、状态码的归类、"填不填、问不问"的规矩,以及发出去的请求。不碰网络。
 */
@RunWith(AndroidJUnit4::class)
class PcModelsTest {

    // ---------- 解析 ----------

    @Test
    fun parsesOpenAiList() {
        val json = """{"object":"list","data":[{"id":"ornith-35b","object":"model","owned_by":"vllm","max_model_len":32768}]}"""
        assertEquals(listOf("ornith-35b"), PcModels.parse(json))
    }

    @Test
    fun keepsOrderDropsBlanksAndDuplicates() {
        val json = """{"data":[{"id":"b"},{"id":" "},{"id":"a"},{"object":"model"},{"id":"b"},"junk",{"id":" c "}]}"""
        assertEquals(listOf("b", "a", "c"), PcModels.parse(json))
    }

    @Test
    fun emptyDataIsEmptyList() {
        assertEquals(emptyList<String>(), PcModels.parse("""{"data":[]}"""))
    }

    @Test
    fun unreadableRepliesAreNull() {
        assertNull(PcModels.parse(""))
        assertNull(PcModels.parse("not json"))
        assertNull(PcModels.parse("""["ornith-35b"]"""))
        assertNull(PcModels.parse("""{"error":"no_model"}"""))
        assertNull(PcModels.parse("""{"data":"ornith-35b"}"""))
        // Ollama 原生的 /api/tags 格式不认(问的是 /v1/models,Ollama 在那里答的是 data[])
        assertNull(PcModels.parse("""{"models":[{"name":"qwen2.5:14b"}]}"""))
    }

    // ---------- 状态码 → 结果 ----------

    @Test
    fun statusMapsToOutcome() {
        assertEquals(Outcome.Ok(listOf("m")), PcModels.outcome(200, """{"data":[{"id":"m"}]}"""))
        assertEquals(Outcome.Failed(Problem.EMPTY), PcModels.outcome(200, """{"data":[]}"""))
        assertEquals(Outcome.Failed(Problem.BAD_REPLY), PcModels.outcome(200, "<html>"))
        assertEquals(Outcome.Failed(Problem.REFUSED), PcModels.outcome(401, """{"error":"unauthorized"}"""))
        assertEquals(Outcome.Failed(Problem.REFUSED), PcModels.outcome(403, ""))
        assertEquals(Outcome.Failed(Problem.NO_MODEL_SERVICE), PcModels.outcome(503, """{"error":"no_model"}"""))
        assertEquals(Outcome.Failed(Problem.NO_MODEL_SERVICE), PcModels.outcome(502, """{"error":"model_unreachable"}"""))
        assertEquals(Outcome.Failed(Problem.NO_MODEL_SERVICE), PcModels.outcome(504, ""))
        assertEquals(Outcome.Failed(Problem.UNSUPPORTED), PcModels.outcome(404, """{"error":"not_found"}"""))
        assertEquals(Outcome.Failed(Problem.UNSUPPORTED), PcModels.outcome(405, ""))
        assertEquals(Outcome.Failed(Problem.BAD_REPLY), PcModels.outcome(500, "oops"))
    }

    // ---------- 填的规矩 ----------

    @Test
    fun oneModelFillsEmptyField() {
        assertEquals(Fill.Set("ornith-35b"), PcModels.decide("", listOf("ornith-35b")))
        assertEquals(Fill.Set("ornith-35b"), PcModels.decide("   ", listOf("ornith-35b")))
    }

    @Test
    fun oneModelSameAsFieldChangesNothing() {
        assertEquals(Fill.Already("ornith-35b"), PcModels.decide(" ornith-35b ", listOf("ornith-35b")))
    }

    @Test
    fun oneModelDifferentFromFieldAsksFirst() {
        assertEquals(Fill.AskReplace("qwen2.5:14b", "ornith-35b"), PcModels.decide("qwen2.5:14b", listOf("ornith-35b")))
    }

    @Test
    fun severalModelsLetTheUserChoose() {
        assertEquals(Fill.Choose(listOf("a", "b"), ""), PcModels.decide("", listOf("a", "b")))
        assertEquals(Fill.Choose(listOf("a", "b"), "b"), PcModels.decide(" b", listOf("a", "b")))
    }

    @Test(expected = IllegalArgumentException::class)
    fun noModelsIsNotADecision() {
        PcModels.decide("", emptyList())
    }

    // ---------- 发出去的请求 ----------

    private fun reply(status: Int, body: String) =
        LinkReply(DcHttp.Response(status, emptyMap(), body.toByteArray()), LinkChannel.Via.UDP)

    @Test
    fun asksModelsPathWithKeyWhenGiven() = runBlocking {
        var seenPath: String? = null
        var seenHeaders: Map<String, String> = emptyMap()
        val out = PcModels.fetchWith(" sk-local ") { path, headers ->
            seenPath = path; seenHeaders = headers
            reply(200, """{"data":[{"id":"ornith-35b"}]}""")
        }
        assertEquals(Outcome.Ok(listOf("ornith-35b")), out)
        assertEquals("/v1/models", seenPath)
        assertEquals("Bearer sk-local", seenHeaders["authorization"])
        assertEquals("application/json", seenHeaders["accept"])
    }

    @Test
    fun noKeyNoAuthorizationHeader() = runBlocking {
        var seenHeaders: Map<String, String> = emptyMap()
        PcModels.fetchWith(null) { _, headers -> seenHeaders = headers; reply(200, """{"data":[{"id":"m"}]}""") }
        assertNull(seenHeaders["authorization"])
        PcModels.fetchWith("  ") { _, headers -> seenHeaders = headers; reply(200, """{"data":[{"id":"m"}]}""") }
        assertNull(seenHeaders["authorization"])
    }

    @Test
    fun notConnectedIsUnreachable() = runBlocking {
        assertEquals(Outcome.Failed(Problem.UNREACHABLE), PcModels.fetchWith(null) { _, _ -> throw LinkUnavailable("电脑端没有回应") })
        assertEquals(Outcome.Failed(Problem.UNREACHABLE), PcModels.fetchWith(null) { _, _ -> throw LinkDropped("直连断了") })
    }

    @Test
    fun remoteErrorIsNoModelService() = runBlocking {
        // 旧的直连码直通模型服务、模型服务没开:直连服务回 RES_ERROR
        assertEquals(
            Outcome.Failed(Problem.NO_MODEL_SERVICE),
            PcModels.fetchWith(null) { _, _ -> throw LinkRemoteError("电脑端报错:upstream: ClientConnectorError") },
        )
    }

    @Test
    fun remoteErrorFrameBecomesLinkRemoteError() {
        val collector = DcHttp.Collector()
        val f = DcHttp.parse(java.nio.ByteBuffer.wrap(DcHttp.frame(DcHttp.RES_ERROR, 7, "upstream: ClientConnectorError".toByteArray())))!!
        try {
            collector.accept(f)
            throw AssertionError("应当抛 LinkRemoteError")
        } catch (e: LinkRemoteError) {
            assertEquals("电脑端报错:upstream: ClientConnectorError", e.message)
        }
    }

    @Test
    fun connectedButNoFullAnswerIsNoAnswer() = runBlocking {
        assertEquals(Outcome.Failed(Problem.NO_ANSWER), PcModels.fetchWith(null) { _, _ -> throw IOException("等了 10 秒没有收齐应答") })
        assertEquals(Outcome.Failed(Problem.NO_ANSWER), PcModels.fetchWith(null) { _, _ -> throw IOException("直连中途断了") })
    }

    @Test
    fun errorStatusPassesThrough() = runBlocking {
        assertEquals(Outcome.Failed(Problem.NO_MODEL_SERVICE), PcModels.fetchWith(null) { _, _ -> reply(503, """{"error":"no_model"}""") })
    }
}
