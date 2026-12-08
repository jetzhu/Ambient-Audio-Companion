package com.jetzhu.aac.query

import android.content.Context
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.link.DcHttp
import com.jetzhu.aac.link.DirectLinks
import com.jetzhu.aac.link.LinkCode
import com.jetzhu.aac.link.LinkReply
import com.jetzhu.aac.link.LinkChannel
import com.jetzhu.aac.link.LinkUnavailable
import kotlinx.coroutines.CancellationException

/**
 * 经**直连**调用自己的模型(见 link 包):不靠 Tailscale,手机和电脑各自在路由器上打洞,直接连上。
 *
 * 说的还是 OpenAI chat-completions 那一套(和 [LocalLlmProvider] 共用 [LocalChat]),只是请求不走 HTTP 地址,
 * 而是经直连交给电脑端的直连服务,由它转给本机的模型服务。所以手机这边不需要知道模型服务的地址。
 *
 * 失败分两种,调用方([ReachabilityGuardedProvider])要区分:
 * - 直连没连上:[AacError.cause] 是 [LinkUnavailable] —— 还可以去试别的路(叫 Tailscale);
 * - 连上了但那边出错(模型报错、超时):和走地址时一样,算这个模型失败。
 *
 * "直连"在这里包括两条路:打洞(点对点),和打洞不通时经碰头点的中继(内容端到端加密)。走了哪条看 [lastVia]。
 *
 * @param post 经直连发一个 POST 并等应答收齐;两条路都没连上时抛 [LinkUnavailable]
 */
class LinkLlmProvider(
    private val model: String,
    private val apiKey: String?,
    private val maxTokens: Int = 4096,
    private val post: suspend (path: String, headers: Map<String, String>, body: ByteArray) -> LinkReply,
) : LLMProvider {

    override val name: String = "local"

    /** 最近一次调用走的是哪条路(打洞直连还是中继);没连上是 null */
    @Volatile
    var lastVia: LinkChannel.Via? = null
        private set

    override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> {
        val useModel = model ?: this.model
        val body = LocalChat.requestBody(useModel, maxTokens, systemPrompt, userMessage)
        val headers = buildMap {
            put("content-type", "application/json")
            apiKey?.takeIf { it.isNotBlank() }?.let { put("authorization", "Bearer $it") }
        }
        Logger.d(TAG, "请求(直连): model=$useModel, system=${systemPrompt.length}字, user=${userMessage.length}字")
        val t0 = System.currentTimeMillis()
        lastVia = null
        val reply = try {
            post(PATH, headers, body.toByteArray())
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkUnavailable) {
            return AacResult.Failure(AacError.Unknown("直连没连上:${e.message}", e))
        } catch (e: Exception) {
            Logger.e(TAG, "直连出错(${System.currentTimeMillis() - t0}ms): ${e.message}")
            return AacResult.Failure(AacError.Unknown("直连出错:${e.message}", e))
        }
        lastVia = reply.via
        val resp = reply.response
        val how = if (reply.via == LinkChannel.Via.RELAY) "中继" else "直连"
        val dt = System.currentTimeMillis() - t0
        val text = String(resp.body)
        if (resp.status !in 200..299) {
            Logger.e(TAG, "本地 LLM($how)${resp.status} (${dt}ms): ${text.take(500)}")
            return AacResult.Failure(AacError.Unknown("本地 LLM ${resp.status}: ${text.take(300)}"))
        }
        val answer = try {
            LocalChat.answer(text)
        } catch (e: Exception) {
            return AacResult.Failure(AacError.Unknown("本地 LLM 的应答看不懂: ${e.message}", e))
        } ?: return AacResult.Failure(AacError.Unknown("本地 LLM 返回无 message content"))
        Logger.i(TAG, "回答 OK($how,${dt}ms): len=${answer.length}")
        return AacResult.Success(answer)
    }

    companion object {
        private const val TAG = "LinkLlmProvider"

        /** 电脑端的直连服务只转发 `/v1/` 下面的请求 */
        const val PATH = "/v1/chat/completions"

        /** 等应答的总时限,和走地址时一样(没有 GPU 的机器上出一段回答可能要几分钟) */
        const val RESPONSE_LIMIT_MS = 300_000L

        /** 配置里有可用的直连码(和模型名)就造一个;没有返回 null。 */
        fun from(context: Context, cfg: LocalLlmConfig): LinkLlmProvider? {
            if (cfg.model.isBlank()) return null
            val code = LinkCode.parse(cfg.linkCode) ?: return null
            val app = context.applicationContext
            return LinkLlmProvider(cfg.model.trim(), cfg.apiKey) { path, headers, body ->
                DirectLinks.post(app, code, path, headers, body, RESPONSE_LIMIT_MS)
            }
        }
    }
}
