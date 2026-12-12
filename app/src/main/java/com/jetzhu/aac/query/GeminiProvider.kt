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
 * Gemini(Google Generative Language API)文本 provider。
 *
 * 第一刀只做**文本 LLM**(翻译 / 问答),复用 [LLMProvider] 抽象。
 * 音频转写(Gemini-audio,inline `generateContent`)是第二刀,另起 STT provider。
 *
 * 直连 AI Studio key(`AIza…`):免费层有 RPM/RPD 限额,耗尽返回 429 →
 * [LlmRouter] 据此自动切下一档(如 OpenRouter)。
 *
 * @param apiKey Google AI Studio key(`AIza…`)
 * @param defaultModel 不传 model 时用,默认 [DEFAULT_MODEL]
 * @param maxTokens 返回长度上限
 */
class GeminiProvider(
    private val apiKey: String,
    private val defaultModel: String = DEFAULT_MODEL,
    private val maxTokens: Int = 4096,
) : LLMProvider {

    override val name: String = "google.gemini"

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
            val useModel = model ?: defaultModel
            val req = GeminiRequest(
                systemInstruction = systemPrompt.takeIf { it.isNotBlank() }
                    ?.let { GeminiContent(parts = listOf(GeminiPart(it))) },
                contents = listOf(GeminiContent(role = "user", parts = listOf(GeminiPart(userMessage)))),
                generationConfig = GenConfig(maxOutputTokens = maxTokens),
            )
            val bodyJson = json.encodeToString(req)
            Logger.d(TAG, "请求: model=$useModel, system=${systemPrompt.length}字, user=${userMessage.length}字")

            // key 走 query param(Generative Language API 约定)
            val url = "$ENDPOINT_BASE/models/$useModel:generateContent?key=$apiKey"
            val httpReq = Request.Builder()
                .url(url)
                .post(bodyJson.toRequestBody(JSON_MEDIA))
                .header("content-type", "application/json")
                .build()

            val t0 = System.currentTimeMillis()
            http.newCall(httpReq).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val dt = System.currentTimeMillis() - t0
                if (!resp.isSuccessful) {
                    Logger.e(TAG, "Gemini API ${resp.code} (${dt}ms): ${text.take(500)}")
                    // 429 = 配额/限频耗尽;由 LlmRouter 判 code 决定是否兜底
                    return@withContext AacResult.Failure(
                        AacError.Unknown("Gemini API ${resp.code}: ${text.take(300)}")
                    )
                }
                val parsed = json.decodeFromString<GeminiResponse>(text)
                val answer = parsed.candidates.firstOrNull()
                    ?.content?.parts?.firstOrNull { !it.text.isNullOrBlank() }?.text
                    ?: return@withContext AacResult.Failure(
                        AacError.Unknown("Gemini API 返回无 text content")
                    )
                Logger.i(TAG, "回答 OK (${dt}ms): len=${answer.length}")
                AacResult.Success(answer)
            }
        } catch (e: Throwable) {
            Logger.e(TAG, "Gemini API 异常", e)
            AacResult.Failure(AacError.Unknown("Gemini API 异常: ${e.message}", e))
        }
    }

    override val streams: Boolean get() = true

    /** 流式(C9):`streamGenerateContent?alt=sse`,每行一个完整应答,取里面新出来的字;取消协程就断开 */
    override suspend fun askStreaming(
        systemPrompt: String, userMessage: String, model: String?, maxTokens: Int?, onDelta: (String) -> Unit,
    ): AacResult<String> {
        val useModel = model ?: defaultModel
        val req = GeminiRequest(
            systemInstruction = systemPrompt.takeIf { it.isNotBlank() }
                ?.let { GeminiContent(parts = listOf(GeminiPart(it))) },
            contents = listOf(GeminiContent(role = "user", parts = listOf(GeminiPart(userMessage)))),
            generationConfig = GenConfig(maxOutputTokens = maxTokens ?: this.maxTokens),
        )
        Logger.d(TAG, "请求(流式): model=$useModel, system=${systemPrompt.length}字, user=${userMessage.length}字")
        val httpReq = Request.Builder()
            .url("$ENDPOINT_BASE/models/$useModel:streamGenerateContent?alt=sse")
            .post(json.encodeToString(req).toRequestBody(JSON_MEDIA))
            // 流式这条 key 放在头里,不放进地址(地址可能出现在报错和日志里)
            .header("x-goog-api-key", apiKey)
            .header("content-type", "application/json")
            .build()
        val stream = GeminiStream(onDelta)
        val t0 = System.currentTimeMillis()
        return when (val r = SseCall.run(http, httpReq, "Gemini API", TAG) { stream.data(it) }) {
            is AacResult.Failure -> r
            is AacResult.Success -> stream.finish()?.let { a ->
                Logger.i(TAG, "回答 OK(流式,${System.currentTimeMillis() - t0}ms): len=${a.length}")
                AacResult.Success(a)
            } ?: AacResult.Failure(AacError.Unknown("Gemini API ${stream.why}"))
        }
    }

    companion object {
        private const val TAG = "GeminiProvider"
        private const val ENDPOINT_BASE = "https://generativelanguage.googleapis.com/v1beta"
        private val JSON_MEDIA = "application/json".toMediaType()

        /** 默认模型 — 2.5 Flash:快、便宜、原生多模态(后续音频转写也用它) */
        const val DEFAULT_MODEL = "gemini-2.5-flash"
    }
}

// --- API JSON 模型(private,只供本文件用)---

@Serializable
private data class GeminiRequest(
    @SerialName("system_instruction") val systemInstruction: GeminiContent? = null,
    val contents: List<GeminiContent>,
    @SerialName("generationConfig") val generationConfig: GenConfig? = null,
)

@Serializable
private data class GeminiContent(
    val role: String? = null,
    val parts: List<GeminiPart>,
)

@Serializable
private data class GeminiPart(
    val text: String? = null,
)

@Serializable
private data class GenConfig(
    @SerialName("maxOutputTokens") val maxOutputTokens: Int,
)

@Serializable
private data class GeminiResponse(
    val candidates: List<GeminiCandidate> = emptyList(),
)

@Serializable
private data class GeminiCandidate(
    val content: GeminiContent? = null,
)
