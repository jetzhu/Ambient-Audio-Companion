package com.jetzhu.aac.stt

import com.jetzhu.aac.companion.CompanionConfig
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 近端 PC companion 的云端 STT provider(ADR-018,slice 2)。
 *
 * 把 16k mono WAV POST 到局域网 daemon 的 `/v1/transcribe`(镜像 [CloudSttProvider.transcribe])
 * 与 `/v1/transcribe-translate`(镜像 [CloudSttProvider.transcribeAndTranslate])。
 * 带配对换来的 bearer token。协议 v1 见 protocol/sync-protocol.md。
 *
 * companion = 用户自有 PC:零 token、不耗手机电、数据不出局域网 → 隐私/省钱档的 💻 升级。
 */
class PcCompanionSttProvider(private val cfg: CompanionConfig) : CloudSttProvider {

    override val name: String = "pc.companion(${cfg.name})"

    // 局域网直连但 PC 跑大模型可能慢;给足超时。slice 4:HTTPS + 按证书指纹 pin(§5.2)
    private val http: OkHttpClient = com.jetzhu.aac.companion.CompanionTls.pinned(
        OkHttpClient.Builder()
            .callTimeout(180, TimeUnit.SECONDS)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS),
        cfg.certFp,
    )

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    override suspend fun transcribe(wav: ByteArray, languageHint: String): AacResult<String> =
        withContext(Dispatchers.IO) {
            post("/v1/transcribe", wav, languageHint, target = null) { body ->
                json.decodeFromString<TranscribeResp>(body).text.orEmpty()
            }
        }

    override suspend fun transcribeAndTranslate(
        wav: ByteArray,
        languageHint: String,
        target: String?,
    ): AacResult<CloudSttResult> = withContext(Dispatchers.IO) {
        post("/v1/transcribe-translate", wav, languageHint, target) { body ->
            val r = json.decodeFromString<TranslateResp>(body)
            // translated 可能为 null(companion 暂无本地翻译引擎)→ 调用方再走文本翻译
            CloudSttResult(r.original.orEmpty(), r.translated)
        }
    }

    private fun <T> post(
        path: String,
        wav: ByteArray,
        languageHint: String,
        target: String?,
        parse: (String) -> T,
    ): AacResult<T> {
        return try {
            val url = StringBuilder(cfg.baseUrl).append(path).append("?lang=").append(languageHint)
            if (!target.isNullOrBlank()) url.append("&target=").append(target)
            val req = Request.Builder()
                .url(url.toString())
                .post(wav.toRequestBody(OCTET))
                .header("Authorization", "Bearer ${cfg.token}")
                .build()
            val t0 = System.currentTimeMillis()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val dt = System.currentTimeMillis() - t0
                if (!resp.isSuccessful) {
                    Logger.e(TAG, "companion ${resp.code} (${dt}ms): ${text.take(300)}")
                    return AacResult.Failure(AacError.Unknown("companion ${resp.code}: ${text.take(200)}"))
                }
                Logger.i(TAG, "companion OK $path (${dt}ms)")
                AacResult.Success(parse(text))
            }
        } catch (e: Throwable) {
            Logger.e(TAG, "companion 异常", e)
            AacResult.Failure(AacError.Unknown("companion 异常: ${e.message}", e))
        }
    }

    companion object {
        private const val TAG = "PcCompanionStt"
        private val OCTET = "application/octet-stream".toMediaType()
    }
}

@Serializable
private data class TranscribeResp(val text: String? = null, val lang: String? = null)

@Serializable
private data class TranslateResp(
    val original: String? = null,
    val translated: String? = null,
    val lang: String? = null,
)
