package com.jetzhu.aac.query

import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.HybridTls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * OpenRouter(OpenAI 兼容网关)文本 provider。
 *
 * 一把 `sk-or-…` key 路由到 Claude / Gemini / GPT 等多家模型,作为直连各家配额耗尽后的
 * **统一兜底**。第一刀只做文本 LLM(翻译 / 问答)。
 *
 * 默认模型走 `google/gemini-2.5-flash` —— 与直连 Gemini 对齐,免费层耗尽后用 OpenRouter
 * 付费 credit 继续用同一个 Gemini。用户可后续在设置里改。
 *
 * @param apiKey OpenRouter key(`sk-or-…`)
 * @param defaultModel 不传 model 时用,默认 [DEFAULT_MODEL]
 * @param maxTokens 返回长度上限
 */
class OpenRouterProvider(
    private val apiKey: String,
    private val defaultModel: String = DEFAULT_MODEL,
    private val maxTokens: Int = 4096,
) : LLMProvider {

    override val name: String = "openrouter"

    private val http: OkHttpClient = HybridTls.on(OkHttpClient.Builder())
        .callTimeout(120, TimeUnit.SECONDS)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    private val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    override suspend fun ask(
        systemPrompt: String,
        userMessage: String,
        model: String?,
    ): AacResult<String> = withContext(Dispatchers.IO) {
        try {
            val messages = buildList {
                if (systemPrompt.isNotBlank()) add(OrMessage(role = "system", content = systemPrompt))
                add(OrMessage(role = "user", content = userMessage))
            }
            val req = OrRequest(model = model ?: defaultModel, maxTokens = maxTokens, messages = messages)
            val bodyJson = json.encodeToString(req)
            Logger.d(TAG, "请求: model=${req.model}, system=${systemPrompt.length}字, user=${userMessage.length}字")

            val httpReq = Request.Builder()
                .url(ENDPOINT)
                .post(bodyJson.toRequestBody(JSON_MEDIA))
                .header("Authorization", "Bearer $apiKey")
                .header("content-type", "application/json")
                // OpenRouter 推荐带上来源标识(用于其排行榜;可选)
                .header("HTTP-Referer", "https://github.com/jetzhu/aac-models")
                .header("X-Title", "AAC")
                .build()

            val t0 = System.currentTimeMillis()
            http.newCall(httpReq).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val dt = System.currentTimeMillis() - t0
                if (!resp.isSuccessful) {
                    Logger.e(TAG, "OpenRouter API ${resp.code} (${dt}ms): ${text.take(500)}")
                    return@withContext AacResult.Failure(
                        AacError.Unknown("OpenRouter API ${resp.code}: ${text.take(300)}")
                    )
                }
                val parsed = json.decodeFromString<OrResponse>(text)
                val answer = parsed.choices.firstOrNull()?.message?.content?.takeIf { it.isNotBlank() }
                    ?: return@withContext AacResult.Failure(
                        AacError.Unknown("OpenRouter API 返回无 message content")
                    )
                Logger.i(TAG, "回答 OK (${dt}ms): len=${answer.length}")
                AacResult.Success(answer)
            }
        } catch (e: Throwable) {
            Logger.e(TAG, "OpenRouter API 异常", e)
            AacResult.Failure(AacError.Unknown("OpenRouter API 异常: ${e.message}", e))
        }
    }

    override val streams: Boolean get() = true

    /** 流式(C9):OpenAI 那套 SSE,和自己的模型共用 [ChatStream];取消协程就断开 */
    override suspend fun askStreaming(
        systemPrompt: String, userMessage: String, model: String?, maxTokens: Int?, onDelta: (String) -> Unit,
    ): AacResult<String> {
        val useModel = model ?: defaultModel
        Logger.d(TAG, "请求(流式): model=$useModel, system=${systemPrompt.length}字, user=${userMessage.length}字")
        val httpReq = Request.Builder()
            .url(ENDPOINT)
            .post(LocalChat.requestBody(useModel, maxTokens ?: this.maxTokens, systemPrompt, userMessage, stream = true).toRequestBody(JSON_MEDIA))
            .header("Authorization", "Bearer $apiKey")
            .header("content-type", "application/json")
            .header("accept", "text/event-stream")
            .header("HTTP-Referer", "https://github.com/jetzhu/aac-models")
            .header("X-Title", "AAC")
            .build()
        val stream = ChatStream(onDelta)
        val t0 = System.currentTimeMillis()
        var answer: String? = null
        val r = SseCall.bytes(http, httpReq, "OpenRouter API", TAG, { b, n -> stream.feed(b, 0, n) }, { answer = stream.finish() })
        if (r is AacResult.Failure) return r
        val a = answer ?: return AacResult.Failure(AacError.Unknown("OpenRouter API:${stream.why}"))
        Logger.i(TAG, "回答 OK(流式,${System.currentTimeMillis() - t0}ms): len=${a.length}")
        return AacResult.Success(a)
    }

    companion object {
        private const val TAG = "OpenRouterProvider"
        private const val ENDPOINT = "https://openrouter.ai/api/v1/chat/completions"
        private val JSON_MEDIA = "application/json".toMediaType()

        /** 默认模型 — 与直连 Gemini 对齐 */
        const val DEFAULT_MODEL = "google/gemini-2.5-flash"
    }
}

// --- API JSON 模型(OpenAI 兼容,private)---

@Serializable
private data class OrRequest(
    val model: String,
    @SerialName("max_tokens") val maxTokens: Int,
    val messages: List<OrMessage>,
)

@Serializable
private data class OrMessage(
    val role: String,
    val content: String,
)

@Serializable
private data class OrResponse(
    val choices: List<OrChoice> = emptyList(),
)

@Serializable
private data class OrChoice(
    val message: OrMessage? = null,
)
