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
 * Claude(Anthropic Messages API)provider。
 *
 * 玩具版做 non-streaming;streaming + 多轮 chat history 进 backlog。
 *
 * @param apiKey Anthropic API key(`sk-ant-*`)
 * @param defaultModel 不传 model 参数时用,默认 `claude-sonnet-4-6`
 * @param maxTokens 返回长度上限,默认 4096
 */
class ClaudeProvider(
    private val apiKey: String,
    private val defaultModel: String = DEFAULT_MODEL,
    private val maxTokens: Int = 4096,
) : LLMProvider {

    override val name: String = "anthropic.claude"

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
            val req = MessagesRequest(
                model = model ?: defaultModel,
                maxTokens = maxTokens,
                system = systemPrompt.takeIf { it.isNotBlank() },
                messages = listOf(MessagePart(role = "user", content = userMessage)),
            )
            val bodyJson = json.encodeToString(req)
            Logger.d(TAG, "请求: model=${req.model}, system=${(systemPrompt.length)}字, user=${userMessage.length}字")

            val httpReq = Request.Builder()
                .url(ENDPOINT)
                .post(bodyJson.toRequestBody(JSON_MEDIA))
                .header("x-api-key", apiKey)
                .header("anthropic-version", API_VERSION)
                .header("content-type", "application/json")
                .build()

            val t0 = System.currentTimeMillis()
            http.newCall(httpReq).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val dt = System.currentTimeMillis() - t0
                if (!resp.isSuccessful) {
                    Logger.e(TAG, "Claude API ${resp.code} (${dt}ms): ${text.take(500)}")
                    return@withContext AacResult.Failure(
                        AacError.Unknown("Claude API ${resp.code}: ${text.take(300)}")
                    )
                }
                val parsed = json.decodeFromString<MessagesResponse>(text)
                val answer = parsed.content
                    .firstOrNull { it.type == "text" }
                    ?.text
                    ?: return@withContext AacResult.Failure(
                        AacError.Unknown("Claude API 返回无 text content")
                    )
                Logger.i(
                    TAG,
                    "回答 OK (${dt}ms): input=${parsed.usage?.inputTokens}, " +
                        "output=${parsed.usage?.outputTokens}, len=${answer.length}"
                )
                AacResult.Success(answer)
            }
        } catch (e: Throwable) {
            Logger.e(TAG, "Claude API 异常", e)
            AacResult.Failure(AacError.Unknown("Claude API 异常: ${e.message}", e))
        }
    }

    override val streams: Boolean get() = true

    /** 流式(C9):`stream: true`,读 SSE 里 `text_delta` 的字;取消协程就断开 */
    override suspend fun askStreaming(
        systemPrompt: String, userMessage: String, model: String?, maxTokens: Int?, onDelta: (String) -> Unit,
    ): AacResult<String> {
        val req = MessagesRequest(
            model = model ?: defaultModel,
            maxTokens = maxTokens ?: this.maxTokens,
            system = systemPrompt.takeIf { it.isNotBlank() },
            messages = listOf(MessagePart(role = "user", content = userMessage)),
            stream = true,
        )
        Logger.d(TAG, "请求(流式): model=${req.model}, system=${systemPrompt.length}字, user=${userMessage.length}字")
        val httpReq = Request.Builder()
            .url(ENDPOINT)
            .post(json.encodeToString(req).toRequestBody(JSON_MEDIA))
            .header("x-api-key", apiKey)
            .header("anthropic-version", API_VERSION)
            .header("content-type", "application/json")
            .header("accept", "text/event-stream")
            .build()
        val stream = ClaudeStream(onDelta)
        val t0 = System.currentTimeMillis()
        return when (val r = SseCall.run(http, httpReq, "Claude API", TAG) { stream.data(it) }) {
            is AacResult.Failure -> r
            is AacResult.Success -> stream.finish()?.let { a ->
                Logger.i(TAG, "回答 OK(流式,${System.currentTimeMillis() - t0}ms): len=${a.length}")
                AacResult.Success(a)
            } ?: AacResult.Failure(AacError.Unknown("Claude API ${stream.why}"))
        }
    }

    companion object {
        private const val TAG = "ClaudeProvider"
        private const val ENDPOINT = "https://api.anthropic.com/v1/messages"
        private const val API_VERSION = "2023-06-01"
        private val JSON_MEDIA = "application/json".toMediaType()

        /** 默认模型 — 最新 Sonnet,性价比好,200K context */
        const val DEFAULT_MODEL = "claude-sonnet-4-6"

        /** Settings 屏可选模型列表 */
        val AVAILABLE_MODELS: List<String> = listOf(
            "claude-sonnet-4-6",
            "claude-opus-4-7",
            "claude-haiku-4-5-20251001",
        )
    }
}

// --- API JSON 模型(private,只供本文件用)---

@Serializable
private data class MessagesRequest(
    val model: String,
    @SerialName("max_tokens") val maxTokens: Int,
    val system: String? = null,
    val messages: List<MessagePart>,
    val stream: Boolean? = null,
)

@Serializable
private data class MessagePart(
    val role: String,
    val content: String,
)

@Serializable
private data class MessagesResponse(
    val id: String,
    val role: String,
    val content: List<ContentBlock>,
    val usage: UsageInfo? = null,
)

@Serializable
private data class ContentBlock(
    val type: String,
    val text: String? = null,
)

@Serializable
private data class UsageInfo(
    @SerialName("input_tokens") val inputTokens: Int,
    @SerialName("output_tokens") val outputTokens: Int,
)
