package com.jetzhu.aac.stt

import android.util.Base64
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
 * Gemini 云端音频转写(高质量重转默认档)。
 *
 * 走 Generative Language API 的 `generateContent`,parts = [转写指令 + inline WAV]。
 * 单段音频远小于 20MB inline 上限,无需 Files API。复用第一刀已存的 Gemini key。
 *
 * @param apiKey Google AI Studio key(`AIza…`)
 * @param model 默认 [DEFAULT_MODEL]
 */
class GeminiAudioProvider(
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
) : CloudSttProvider {

    override val name: String = "google.gemini.audio"

    private val http: OkHttpClient = HybridTls.on(OkHttpClient.Builder())
        .callTimeout(120, TimeUnit.SECONDS)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    override suspend fun transcribe(wav: ByteArray, languageHint: String): AacResult<String> {
        val instruction =
            "Transcribe the audio verbatim. Keep the original language(s) exactly as spoken " +
                "(may mix Chinese and English); do NOT translate. Output only the transcript text — " +
                "no timestamps, no speaker labels, no notes, no quotes." + langClause(languageHint)
        return rawGenerate(instruction, wav, jsonOut = false)
    }

    /** 转写语言提示:zh/en 时给一句主语言提示提升准确率;auto 不加。 */
    private fun langClause(hint: String): String = when (hint) {
        "zh" -> " The speaker is primarily speaking Chinese."
        "en" -> " The speaker is primarily speaking English."
        else -> ""
    }

    /**
     * R2:一次调用同时转写 + 翻译。target 为 null 时退化为只转写。
     * 让 Gemini 直接吐 JSON `{"original":..,"translated":..}`,省一次往返。
     */
    override suspend fun transcribeAndTranslate(
        wav: ByteArray,
        languageHint: String,
        target: String?,
    ): AacResult<CloudSttResult> {
        if (target == null) {
            return when (val r = transcribe(wav, languageHint)) {
                is AacResult.Success -> AacResult.Success(CloudSttResult(r.value, null))
                is AacResult.Failure -> r
            }
        }
        val tgtName = if (target == "zh") "Simplified Chinese" else "English"
        val instruction =
            "Transcribe the audio verbatim (keep original language(s), may mix Chinese and English), " +
                "AND translate that transcript to $tgtName.${langClause(languageHint)} " +
                "Respond with ONLY a JSON object: {\"original\":\"<verbatim transcript>\",\"translated\":\"<$tgtName translation>\"}. " +
                "No markdown, no code fences, no extra text."
        return when (val r = rawGenerate(instruction, wav, jsonOut = true)) {
            is AacResult.Success -> {
                val parsed = runCatching { json.decodeFromString<TransJson>(stripFences(r.value)) }.getOrNull()
                if (parsed != null) {
                    AacResult.Success(CloudSttResult(parsed.original.trim(), parsed.translated.trim().ifBlank { null }))
                } else {
                    // 解析失败:退而求其次,把整段当原文,翻译留空(调用方会再走文本翻译)
                    Logger.w(TAG, "一次调用 JSON 解析失败,降级为只转写")
                    AacResult.Success(CloudSttResult(r.value.trim(), null))
                }
            }
            is AacResult.Failure -> r
        }
    }

    private suspend fun rawGenerate(instruction: String, wav: ByteArray, jsonOut: Boolean): AacResult<String> =
        withContext(Dispatchers.IO) {
            try {
                val b64 = Base64.encodeToString(wav, Base64.NO_WRAP)
                val req = GenReq(
                    contents = listOf(
                        GenContent(
                            role = "user",
                            parts = listOf(
                                GenPart(text = instruction),
                                GenPart(inlineData = InlineData(mimeType = "audio/wav", data = b64)),
                            ),
                        )
                    ),
                    generationConfig = GenCfg(
                        temperature = 0f,
                        responseMimeType = if (jsonOut) "application/json" else null,
                    ),
                )
                val body = json.encodeToString(req)
                val url = "$ENDPOINT_BASE/models/$model:generateContent?key=$apiKey"
                val httpReq = Request.Builder()
                    .url(url)
                    .post(body.toRequestBody(JSON_MEDIA))
                    .header("content-type", "application/json")
                    .build()

                val t0 = System.currentTimeMillis()
                http.newCall(httpReq).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    val dt = System.currentTimeMillis() - t0
                    if (!resp.isSuccessful) {
                        Logger.e(TAG, "Gemini-audio ${resp.code} (${dt}ms): ${text.take(400)}")
                        return@withContext AacResult.Failure(
                            AacError.Unknown("Gemini-audio ${resp.code}: ${text.take(300)}")
                        )
                    }
                    val parsed = json.decodeFromString<GenResp>(text)
                    val out = parsed.candidates.firstOrNull()?.content?.parts
                        ?.mapNotNull { it.text }?.joinToString("")?.trim().orEmpty()
                    Logger.i(TAG, "Gemini-audio OK (${dt}ms): len=${out.length}")
                    AacResult.Success(out)
                }
            } catch (e: Throwable) {
                Logger.e(TAG, "Gemini-audio 异常", e)
                AacResult.Failure(AacError.Unknown("Gemini-audio 异常: ${e.message}", e))
            }
        }

    /** 去掉模型偶尔加的 ```json ... ``` 围栏 */
    private fun stripFences(s: String): String {
        val t = s.trim()
        if (!t.startsWith("```")) return t
        return t.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    }

    companion object {
        private const val TAG = "GeminiAudioProvider"
        private const val ENDPOINT_BASE = "https://generativelanguage.googleapis.com/v1beta"
        private val JSON_MEDIA = "application/json".toMediaType()
        const val DEFAULT_MODEL = "gemini-2.5-flash"
    }
}

@Serializable
private data class GenReq(
    val contents: List<GenContent>,
    @SerialName("generationConfig") val generationConfig: GenCfg? = null,
)

@Serializable
private data class GenContent(val role: String? = null, val parts: List<GenPart>)

@Serializable
private data class GenPart(
    val text: String? = null,
    @SerialName("inline_data") val inlineData: InlineData? = null,
)

@Serializable
private data class InlineData(
    @SerialName("mime_type") val mimeType: String,
    val data: String,
)

@Serializable
private data class GenCfg(
    val temperature: Float,
    @SerialName("responseMimeType") val responseMimeType: String? = null,
)

@Serializable
private data class GenResp(val candidates: List<GenCand> = emptyList())

@Serializable
private data class GenCand(val content: GenContent? = null)

@Serializable
private data class TransJson(val original: String = "", val translated: String = "")
