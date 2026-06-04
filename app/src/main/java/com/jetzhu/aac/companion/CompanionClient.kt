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

    private fun baseBuilder() = OkHttpClient.Builder()
        .callTimeout(10, TimeUnit.SECONDS)
        .connectTimeout(5, TimeUnit.SECONDS)

    /**
     * 配对成功:返回连接信息(含 token + 自签证书指纹)。TOFU:trust-all 连 HTTPS,PIN 通过后**抓取实际
     * 服务器证书指纹**存为 pin(§5.2)。可直接存进 ApiKeyStore。
     */
    suspend fun pair(host: String, port: Int, pin: String): AacResult<CompanionConfig> =
        withContext(Dispatchers.IO) {
            try {
                val client = CompanionTls.trustAll(baseBuilder())
                val body = json.encodeToString(PairReq(device_name = Build.MODEL ?: "Android", pin = pin))
                val req = Request.Builder()
                    .url("https://$host:$port/v1/pair")
                    .post(body.toRequestBody(JSON_MEDIA))
                    .build()
                client.newCall(req).execute().use { resp ->
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        val code = runCatching { json.decodeFromString<ErrResp>(text).error }.getOrNull()
                        val msg = when (code) {
                            "bad_pin" -> "PIN 不对"
                            "pairing_closed" -> "对方未开配对窗口(PC 端用 --pair 重启)"
                            "locked" -> "PIN 错太多次,已锁定,稍后再试"
                            else -> "配对失败 ${resp.code}"
                        }
                        return@withContext AacResult.Failure(AacError.Unknown(msg))
                    }
                    val r = json.decodeFromString<PairResp>(text)
                    if (r.token.isNullOrBlank()) {
                        return@withContext AacResult.Failure(AacError.Unknown("配对响应缺 token"))
                    }
                    // TOFU pin:优先用握手抓到的真实证书指纹;某些栈下 peerCertificates 可能为空,
                    // 退回 daemon 自报的 body cert_fp(同一 TLS 连接送达,PIN 已鉴权,TOFU 可接受)。
                    val handshakeFp = resp.handshake?.peerCertificates?.firstOrNull()?.encoded
                        ?.let { CompanionTls.sha256Hex(it) }
                    val fp = (handshakeFp ?: r.cert_fp)?.lowercase()
                    if (fp.isNullOrBlank()) {
                        return@withContext AacResult.Failure(AacError.Unknown("未取到服务器证书指纹"))
                    }
                    if (handshakeFp != null && !r.cert_fp.isNullOrBlank() && !r.cert_fp.equals(handshakeFp, ignoreCase = true)) {
                        Logger.w(TAG, "握手指纹与响应体不符(以握手为准):body=${r.cert_fp.take(12)} tls=${handshakeFp.take(12)}")
                    }
                    Logger.i(TAG, "配对成功:${r.companion_name}@$host:$port id=${r.id?.take(6)} fp=${fp.take(12)}")
                    AacResult.Success(
                        CompanionConfig(
                            name = r.companion_name ?: host,
                            host = host,
                            port = port,
                            token = r.token,
                            id = r.id.orEmpty(),
                            certFp = fp,
                        )
                    )
                }
            } catch (e: Throwable) {
                Logger.e(TAG, "配对异常", e)
                AacResult.Failure(AacError.Unknown("配对异常: ${e.message}", e))
            }
        }

    /** 探活:返回 companion 自报的引擎 id 等。用 pin 校验证书。失败=不可达/指纹不符。 */
    suspend fun health(cfg: CompanionConfig): AacResult<HealthInfo> = withContext(Dispatchers.IO) {
        try {
            if (cfg.certFp.isBlank()) {
                return@withContext AacResult.Failure(AacError.Unknown("无证书指纹,请重新配对"))
            }
            val client = CompanionTls.pinned(baseBuilder(), cfg.certFp)
            val req = Request.Builder().url("${cfg.baseUrl}/health").get().build()
            client.newCall(req).execute().use { resp ->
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
private data class PairResp(
    val token: String? = null,
    val companion_name: String? = null,
    val id: String? = null,
    val cert_fp: String? = null,
)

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
