package com.jetzhu.aac.companion

import android.os.Build
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * companion 控制面客户端:一次性配对(`/v1/pair`)+ 探活(`/health`)。
 * 转写走 [com.jetzhu.aac.stt.PcCompanionSttProvider]。协议 v1 见 protocol/sync-protocol.md。
 */
object CompanionClient {
    private const val TAG = "CompanionClient"
    private val JSON_MEDIA = "application/json".toMediaType()
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private val http: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(10, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)
        .build()

    /** 配对成功:返回连接信息(含 token),可直接存进 ApiKeyStore。 */
    suspend fun pair(host: String, port: Int, pin: String): AacResult<CompanionConfig> =
        withContext(Dispatchers.IO) {
            try {
                val body = json.encodeToString(PairReq(device_name = Build.MODEL ?: "Android", pin = pin))
                val req = Request.Builder()
                    .url("http://$host:$port/v1/pair")
                    .post(body.toRequestBody(JSON_MEDIA))
                    .build()
                http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val code = runCatching { json.decodeFromString<ErrResp>(text).error }.getOrNull()
                        val msg = if (code == "bad_pin") "PIN 不对" else "配对失败 ${resp.code}"
                        return@withContext AacResult.Failure(AacError.Unknown(msg))
                    }
                    val r = json.decodeFromString<PairResp>(text)
                    if (r.token.isNullOrBlank()) {
                        return@withContext AacResult.Failure(AacError.Unknown("配对响应缺 token"))
                    }
                    Logger.i(TAG, "配对成功:${r.companion_name}@$host:$port id=${r.id?.take(6)}")
                    AacResult.Success(
                        CompanionConfig(
                            name = r.companion_name ?: host,
                            host = host,
                            port = port,
                            token = r.token,
                            id = r.id.orEmpty(),
                        )
                    )
                }
            } catch (e: Throwable) {
                Logger.e(TAG, "配对异常", e)
                AacResult.Failure(AacError.Unknown("配对异常: ${e.message}", e))
            }
        }

    /** 探活:返回 companion 自报的引擎 id(stub/faster-whisper)等。失败=不可达。 */
    suspend fun health(cfg: CompanionConfig): AacResult<HealthInfo> = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder().url("${cfg.baseUrl}/health").get().build()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return@withContext AacResult.Failure(AacError.Unknown("health ${resp.code}"))
                }
                AacResult.Success(json.decodeFromString<HealthInfo>(text))
            }
        } catch (e: Throwable) {
            AacResult.Failure(AacError.Unknown("不可达: ${e.message}", e))
        }
    }
}

@Serializable
private data class PairReq(val device_name: String, val pin: String)

@Serializable
private data class PairResp(val token: String? = null, val companion_name: String? = null, val id: String? = null)

@Serializable
private data class ErrResp(val error: String? = null)

@Serializable
data class HealthInfo(
    val service: String? = null,
    val version: String? = null,
    val engine: String? = null,
    val ready: Boolean = false,
    val id: String? = null,
)
