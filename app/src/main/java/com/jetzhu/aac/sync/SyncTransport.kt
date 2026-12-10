package com.jetzhu.aac.sync

import android.content.Context
import com.jetzhu.aac.companion.CompanionConfig
import com.jetzhu.aac.companion.CompanionConnector
import com.jetzhu.aac.companion.CompanionTls
import com.jetzhu.aac.link.DirectLinks
import com.jetzhu.aac.link.LinkChannel
import com.jetzhu.aac.link.LinkCode
import com.jetzhu.aac.query.ApiKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** 电脑的应答。[relayed] = 这次走的是碰头点的中继(流量经它,而且每天有限额)。 */
class SyncReply(val status: Int, val body: ByteArray, val relayed: Boolean = false) {
    val text: String get() = String(body)
}

/**
 * 到自己那台电脑前门的一条路(同步只用 POST:直连那条路只支持 POST)。
 * 走哪条路都一样:前门按钥匙认出这台设备、算在哪个成员名下,记录进这个成员的归档。
 */
interface SyncTransport {
    /** 给用户看的:局域网 / 直连 */
    val label: String

    /** @param pathAndQuery 如 `/v1/sync/audio?capture=…` */
    suspend fun post(pathAndQuery: String, contentType: String, body: ByteArray, timeoutMs: Long): SyncReply
}

/** 局域网里 PIN 配对的那台电脑(自签证书按指纹钉住,token 是配对时发的)。 */
class LanTransport(private val cfg: CompanionConfig) : SyncTransport {
    override val label = "lan"
    private val client: OkHttpClient = CompanionTls.pinned(
        OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS)
            .writeTimeout(120, TimeUnit.SECONDS),
        cfg.certFp,
    )

    override suspend fun post(pathAndQuery: String, contentType: String, body: ByteArray, timeoutMs: Long): SyncReply =
        withContext(Dispatchers.IO) {
            val req = Request.Builder().url(cfg.baseUrl + pathAndQuery)
                .header("Authorization", "Bearer ${cfg.token}")
                .post(body.toRequestBody(contentType.toMediaType()))
                .build()
            client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build().newCall(req).execute().use { r ->
                SyncReply(r.code, r.body?.bytes() ?: ByteArray(0))
            }
        }
}

/** 直连(打洞,打不通走中继)。钥匙就是直连码里的那把;电脑端的直连服务把请求转给前门。 */
class LinkTransport(private val context: Context, private val code: LinkCode) : SyncTransport {
    override val label = "link"

    override suspend fun post(pathAndQuery: String, contentType: String, body: ByteArray, timeoutMs: Long): SyncReply {
        val reply = DirectLinks.post(context.applicationContext, code, pathAndQuery, mapOf("content-type" to contentType), body, timeoutMs)
        return SyncReply(reply.response.status, reply.response.body, reply.via == LinkChannel.Via.RELAY)
    }
}

object SyncTransports {
    /**
     * 能试的路,先近后远:局域网配对的电脑,然后是"自己的模型"两档里填的直连码。
     * 是不是同一台电脑由 hello 回的实例 id 判断([SyncRunner] 只认第一次同步的那一台)。
     */
    suspend fun candidates(context: Context): List<SyncTransport> {
        val out = ArrayList<SyncTransport>()
        if (ApiKeyStore.getCompanion(context) != null) {
            CompanionConnector.current(context)?.takeIf { it.certFp.isNotBlank() }?.let { out += LanTransport(it) }
        }
        // 「我的电脑」的设备码排在自己的模型设置里的直连码前面(后者是早先的做法,Pixel 上还在用)
        val codes = (listOfNotNull(ApiKeyStore.getComputerLink(context)) +
            listOf(ApiKeyStore.LlmProviderId.LOCAL, ApiKeyStore.LlmProviderId.LOCAL_2).mapNotNull { ApiKeyStore.getLocalLlm(context, it)?.linkCode })
            .mapNotNull { LinkCode.parse(it) }
            .distinctBy { it.secret }
        codes.forEach { out += LinkTransport(context, it) }
        return out
    }
}
