package com.jetzhu.aac.query

import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.coroutines.resume

/**
 * 云端三家的流式(C9):请求带上"流式",应答是 SSE(一行一行的 `data: ...`),边读边把新出来的字交出去。
 * 取消协程就取消这次 HTTP 调用(兜底链"4 秒没出第一个字就换"要用)。日志里不写内容。
 */
internal object SseCall {
    /** 发 [req],把每一行 `data:` 后面的东西交给 [onData] */
    suspend fun run(http: OkHttpClient, req: Request, label: String, tag: String, onData: (String) -> Unit): AacResult<Unit> {
        val lines = SseLines(onData)
        return bytes(http, req, label, tag, { b, n -> lines.feed(b, 0, n) }, { lines.end() })
    }

    /**
     * 发 [req],应答的字节一块一块交给 [feed],读完调用 [end]。HTTP 不是 2xx 时返回失败,
     * 说明写成 "[label] <状态码>: <应答开头>"(兜底链按状态码判断要不要换)。
     */
    suspend fun bytes(
        http: OkHttpClient, req: Request, label: String, tag: String,
        feed: (ByteArray, Int) -> Unit, end: () -> Unit,
    ): AacResult<Unit> {
        val call = http.newCall(req)
        val t0 = System.currentTimeMillis()
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) cont.resume(AacResult.Failure(AacError.Unknown("$label 异常: ${e.message}", e)))
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val r: AacResult<Unit> = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                val text = resp.body?.string().orEmpty()
                                Logger.e(tag, "$label ${resp.code}(流式,${System.currentTimeMillis() - t0}ms): ${text.take(500)}")
                                AacResult.Failure(AacError.Unknown("$label ${resp.code}: ${text.take(300)}"))
                            } else {
                                val src = resp.body?.byteStream()
                                val buf = ByteArray(8192)
                                if (src != null) while (true) {
                                    val n = src.read(buf)
                                    if (n < 0) break
                                    feed(buf, n)
                                }
                                end()
                                AacResult.Success(Unit)
                            }
                        }
                    } catch (e: Exception) {
                        AacResult.Failure(AacError.Unknown("$label 异常: ${e.message}", e))
                    }
                    if (cont.isActive) cont.resume(r)
                }
            })
        }
    }
}

/** 把字节流切成行,`data:` 行的内容交出去;块的边界可以在任何地方(包括一个汉字的中间) */
internal class SseLines(private val onData: (String) -> Unit) {
    private val line = java.io.ByteArrayOutputStream()

    fun feed(bytes: ByteArray, off: Int = 0, len: Int = bytes.size - off) {
        for (i in off until off + len) {
            val b = bytes[i]
            if (b == '\n'.code.toByte()) { take(); line.reset() } else line.write(b.toInt())
        }
    }

    fun end() { if (line.size() > 0) { take(); line.reset() } }

    private fun take() {
        val t = String(line.toByteArray(), Charsets.UTF_8).trimEnd('\r')
        if (!t.startsWith("data:")) return
        val d = t.removePrefix("data:").trim()
        if (d.isNotEmpty() && d != "[DONE]") onData(d)
    }
}

private val sseJson = Json { ignoreUnknownKeys = true; explicitNulls = false }

private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.obj(k: String): JsonObject? = this[k] as? JsonObject

/**
 * Anthropic Messages 的流式事件:`content_block_delta` 里 `text_delta` 的字是回答;
 * 思考块(`thinking_delta`)不算回答;`message_delta` 带结束原因;`error` 事件是中途出错。
 * 收到第一件事就调用一次 onDelta(""):模型活着(兜底链靠它判断"出没出第一个字",和 [ChatStream] 一样)。
 */
internal class ClaudeStream(private val onDelta: (String) -> Unit) {
    private val text = StringBuilder()
    private var alive = false
    var stopReason: String? = null; private set
    var error: String? = null; private set

    fun data(d: String) {
        val o = try { sseJson.parseToJsonElement(d).jsonObject } catch (e: Exception) { return }
        if (!alive) { alive = true; onDelta("") }
        when (o.str("type")) {
            "content_block_delta" -> {
                val delta = o.obj("delta") ?: return
                if (delta.str("type") == "text_delta") delta.str("text")?.takeIf { it.isNotEmpty() }?.let { text.append(it); onDelta(it) }
            }
            "message_delta" -> o.obj("delta")?.str("stop_reason")?.let { stopReason = it }
            "error" -> error = o.obj("error")?.let { e -> listOfNotNull(e.str("type"), e.str("message")).joinToString(": ") } ?: "error"
        }
    }

    /** 整段回答;没有回答文字时 null(看 [why]) */
    fun finish(): String? = text.toString().takeIf { it.isNotBlank() && error == null }

    val why: String
        get() = error?.let { "中途出错:${it.take(200)}" }
            ?: if (stopReason == "refusal") "模型拒绝回答(refusal)" else "应答里没有回答文字(结束原因 ${stopReason ?: "无"})"
}

/**
 * Gemini `streamGenerateContent?alt=sse`:每一行是一个完整的 GenerateContentResponse,
 * `candidates[0].content.parts[].text` 是新出来的字(`thought: true` 的是思考,不算);`finishReason`;`error` 是出错。
 */
internal class GeminiStream(private val onDelta: (String) -> Unit) {
    private val text = StringBuilder()
    private var alive = false
    var finishReason: String? = null; private set
    var error: String? = null; private set

    fun data(d: String) {
        val o = try { sseJson.parseToJsonElement(d).jsonObject } catch (e: Exception) { return }
        if (!alive) { alive = true; onDelta("") }
        o.obj("error")?.let { e -> error = e.str("message") ?: e.str("status") ?: "error"; return }
        val cand = (o["candidates"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return
        cand.str("finishReason")?.let { finishReason = it }
        val parts = cand.obj("content")?.get("parts") as? JsonArray ?: return
        for (p in parts) {
            val po = p as? JsonObject ?: continue
            if ((po["thought"] as? JsonPrimitive)?.contentOrNull == "true") continue
            po.str("text")?.takeIf { it.isNotEmpty() }?.let { text.append(it); onDelta(it) }
        }
    }

    fun finish(): String? = text.toString().takeIf { it.isNotBlank() && error == null }

    val why: String
        get() = error?.let { "中途出错:${it.take(200)}" } ?: "应答里没有回答文字(结束原因 ${finishReason ?: "无"})"
}
