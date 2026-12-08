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
 * 阿里云 DashScope · Qwen3-ASR-Flash 云端音频转写(中文/中英混最强)。
 *
 * REST:`POST .../multimodal-generation/generation`,messages 里 user content 放
 * `audio` = base64 data-URL;响应取 `output.choices[0].message.content[].text`。
 * 默认走**国际站** endpoint;国内 key 可改用 dashscope.aliyuncs.com。
 *
 * ⚠️ 数据出境:音频会上传到阿里云。UI 上默认关、用户显式开。
 *
 * @param apiKey DashScope key(`sk-…`)
 * @param model 默认 [DEFAULT_MODEL]
 */
class DashScopeAsrProvider(
    private val apiKey: String,
    private val model: String = DEFAULT_MODEL,
) : CloudSttProvider {

    override val name: String = "alibaba.dashscope.qwen3-asr"

    private val http: OkHttpClient = HybridTls.on(OkHttpClient.Builder())
        .callTimeout(120, TimeUnit.SECONDS)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .build()

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    override suspend fun transcribe(wav: ByteArray, languageHint: String): AacResult<String> =
        withContext(Dispatchers.IO) {
            try {
                val b64 = Base64.encodeToString(wav, Base64.NO_WRAP)
                val dataUrl = "data:audio/wav;base64,$b64"
                val req = DsReq(
                    model = model,
                    input = DsInput(
                        messages = listOf(
                            DsMessage(role = "system", content = listOf(DsContent(text = ""))),
                            DsMessage(role = "user", content = listOf(DsContent(audio = dataUrl))),
                        )
                    ),
                    parameters = DsParams(
                        asrOptions = AsrOptions(
                            enableItn = true,
                            language = languageHint.takeIf { it == "zh" || it == "en" },
                        )
                    ),
                )
                val body = json.encodeToString(req)
                val httpReq = Request.Builder()
                    .url(ENDPOINT)
                    .post(body.toRequestBody(JSON_MEDIA))
                    .header("Authorization", "Bearer $apiKey")
                    .header("content-type", "application/json")
                    .build()

                val t0 = System.currentTimeMillis()
                http.newCall(httpReq).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    val dt = System.currentTimeMillis() - t0
                    if (!resp.isSuccessful) {
                        Logger.e(TAG, "DashScope ASR ${resp.code} (${dt}ms): ${text.take(400)}")
                        return@withContext AacResult.Failure(
                            AacError.Unknown("DashScope ASR ${resp.code}: ${text.take(300)}")
                        )
                    }
                    val parsed = json.decodeFromString<DsResp>(text)
                    val out = parsed.output?.choices?.firstOrNull()?.message?.content
                        ?.mapNotNull { it.text }?.joinToString("")?.trim().orEmpty()
                    Logger.i(TAG, "转写 OK (${dt}ms): len=${out.length}")
                    AacResult.Success(out)
                }
            } catch (e: Throwable) {
                Logger.e(TAG, "DashScope ASR 异常", e)
                AacResult.Failure(AacError.Unknown("DashScope ASR 异常: ${e.message}", e))
            }
        }

    companion object {
        private const val TAG = "DashScopeAsrProvider"
        // 国际站;国内 key 用 https://dashscope.aliyuncs.com/...
        private const val ENDPOINT =
            "https://dashscope-intl.aliyuncs.com/api/v1/services/aigc/multimodal-generation/generation"
        private val JSON_MEDIA = "application/json".toMediaType()
        const val DEFAULT_MODEL = "qwen3-asr-flash"
    }
}

@Serializable
private data class DsReq(
    val model: String,
    val input: DsInput,
    val parameters: DsParams? = null,
)

@Serializable
private data class DsInput(val messages: List<DsMessage>)

@Serializable
private data class DsMessage(val role: String, val content: List<DsContent>)

@Serializable
private data class DsContent(
    val text: String? = null,
    val audio: String? = null,
)

@Serializable
private data class DsParams(
    @SerialName("asr_options") val asrOptions: AsrOptions? = null,
)

@Serializable
private data class AsrOptions(
    @SerialName("enable_itn") val enableItn: Boolean = true,
    val language: String? = null,
)

@Serializable
private data class DsResp(val output: DsOutput? = null)

@Serializable
private data class DsOutput(val choices: List<DsChoice> = emptyList())

@Serializable
private data class DsChoice(val message: DsMessage? = null)
