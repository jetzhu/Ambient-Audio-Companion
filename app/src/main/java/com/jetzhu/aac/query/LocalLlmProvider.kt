package com.jetzhu.aac.query

import android.content.Context
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.tailscale.TailscaleWake
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/** 用户在设置里填的自建 / 本地 LLM。 */
data class LocalLlmConfig(
    /** 用户填的地址,原样保存(如 `http://100.101.102.103:11434` 或 `https://pc.tailnet.ts.net/v1`) */
    val url: String,
    /** 模型名,服务端认什么就填什么(如 `qwen2.5:14b`) */
    val model: String,
    /** 可选:服务端要 Bearer token 时填 */
    val apiKey: String? = null,
)

/**
 * 自建 / 本地 LLM 的地址规则。
 *
 * 用户填的是"服务在哪",这里把它变成 chat-completions 的完整 URL,并决定能不能用明文 HTTP:
 * 本地模型服务(Ollama、LM Studio、llama.cpp、vLLM)默认都是 HTTP。**明文只允许发往私有地址**
 * (本机、局域网、Tailscale)—— 转写内容不能明文走公网;公网地址必须是 https。
 */
object LocalLlmEndpoint {

    enum class Problem {
        /** 没填 */
        EMPTY,

        /** 不是一个能用的 http(s) 地址 */
        NOT_A_URL,

        /** http:// 指向公网地址:不允许,要用 https */
        PUBLIC_CLEARTEXT,
    }

    sealed interface Parsed {
        /** @param cleartext true = 明文 HTTP(只可能是私有地址) */
        data class Ok(val chatUrl: String, val cleartext: Boolean) : Parsed
        data class Bad(val problem: Problem) : Parsed
    }

    /**
     * 把用户填的地址变成 chat-completions URL。没写协议时按 http 处理(本地服务的常态)。
     * - `http://host:11434`                      → `…/v1/chat/completions`
     * - `http://host:1234/v1`                    → `…/v1/chat/completions`
     * - `https://host/api/v3`                    → `…/api/v3/chat/completions`
     * - `https://host/v1/chat/completions`       → 原样
     */
    fun parse(input: String): Parsed {
        val raw = input.trim()
        if (raw.isEmpty()) return Parsed.Bad(Problem.EMPTY)
        val withScheme = if ("://" in raw) raw else "http://$raw"
        val url = withScheme.toHttpUrlOrNull() ?: return Parsed.Bad(Problem.NOT_A_URL)
        val cleartext = !url.isHttps
        if (cleartext && !isPrivateHost(url.host)) return Parsed.Bad(Problem.PUBLIC_CLEARTEXT)

        val path = url.encodedPath.trimEnd('/')
        val chatPath = when {
            path.endsWith("/chat/completions") -> path
            path.isEmpty() -> "/v1/chat/completions"
            else -> "$path/chat/completions"
        }
        // 丢掉用户地址里的 query / fragment / 账号密码:这里只要"服务在哪"
        val chatUrl = url.newBuilder().encodedPath(chatPath).query(null).fragment(null)
            .username("").password("").build().toString()
        return Parsed.Ok(chatUrl, cleartext)
    }

    /** 用户填的地址指向的主机和端口(探测连通性用);地址不可用返回 null。 */
    fun hostPort(input: String): Pair<String, Int>? {
        val ok = parse(input) as? Parsed.Ok ?: return null
        val url = ok.chatUrl.toHttpUrlOrNull() ?: return null
        return url.host to url.port
    }

    /**
     * 这个主机名 / IP 是不是只在私有网络里可达:本机、局域网、Tailscale。
     * 保守判断 —— 认不出来的一律当公网。
     */
    fun isPrivateHost(host: String): Boolean {
        val h = host.trim().trimStart('[').trimEnd(']').lowercase()
        if (h.isEmpty()) return false
        if (':' in h) {
            // IPv6 字面量:回环、唯一本地地址 fc00::/7(Tailscale 的 fd7a:… 在内)、链路本地 fe80::/10
            return h == "::1" || h.startsWith("fc") || h.startsWith("fd") ||
                h.startsWith("fe8") || h.startsWith("fe9") || h.startsWith("fea") || h.startsWith("feb")
        }
        IPV4.matchEntire(h)?.let { m ->
            val o = m.groupValues.drop(1).map { it.toInt() }
            if (o.any { it > 255 }) return false
            return when {
                o[0] == 10 -> true
                o[0] == 127 -> true
                o[0] == 172 && o[1] in 16..31 -> true
                o[0] == 192 && o[1] == 168 -> true
                o[0] == 169 && o[1] == 254 -> true
                // 100.64.0.0/10:运营商级 NAT 段,Tailscale 的地址在这里
                o[0] == 100 && o[1] in 64..127 -> true
                else -> false
            }
        }
        if (h == "localhost" || '.' !in h) return true // 单标签主机名:局域网 / MagicDNS 短名,公网解析不了
        return PRIVATE_SUFFIXES.any { h.endsWith(it) }
    }

    private val IPV4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

    /** `.ts.net` = Tailscale MagicDNS 的全名,只在 tailnet 里解析到 100.x 地址 */
    private val PRIVATE_SUFFIXES = listOf(".localhost", ".local", ".lan", ".home.arpa", ".internal", ".ts.net")
}

/**
 * 自建 / 本地 LLM provider:任何说 OpenAI chat-completions 协议的服务。
 *
 * 和云端各家的区别:地址是用户填的(见 [LocalLlmEndpoint]),key 可有可无,
 * 超时放得很宽(没有 GPU 的机器上出一段回答可能要几分钟)。
 *
 * @param chatUrl 完整的 chat-completions URL(用 [LocalLlmEndpoint.parse] 得到)
 */
class LocalLlmProvider(
    private val chatUrl: String,
    private val model: String,
    private val apiKey: String? = null,
    private val maxTokens: Int = 4096,
) : LLMProvider {

    override val name: String = "local"

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(300, TimeUnit.SECONDS)
        .callTimeout(300, TimeUnit.SECONDS)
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
                if (systemPrompt.isNotBlank()) add(LocalMessage(role = "system", content = systemPrompt))
                add(LocalMessage(role = "user", content = userMessage))
            }
            val req = LocalRequest(model = model ?: this@LocalLlmProvider.model, maxTokens = maxTokens, messages = messages)
            // 日志里不写地址之外的东西:不记 key,不记内容
            Logger.d(TAG, "请求: model=${req.model}, system=${systemPrompt.length}字, user=${userMessage.length}字")

            val httpReq = Request.Builder()
                .url(chatUrl)
                .post(json.encodeToString(req).toRequestBody(JSON_MEDIA))
                .header("content-type", "application/json")
                .apply { apiKey?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") } }
                .build()

            val t0 = System.currentTimeMillis()
            http.newCall(httpReq).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val dt = System.currentTimeMillis() - t0
                if (!resp.isSuccessful) {
                    Logger.e(TAG, "本地 LLM ${resp.code} (${dt}ms): ${text.take(500)}")
                    return@withContext AacResult.Failure(
                        AacError.Unknown("本地 LLM ${resp.code}: ${text.take(300)}")
                    )
                }
                val parsed = json.decodeFromString<LocalResponse>(text)
                val answer = parsed.choices.firstOrNull()?.message?.content?.takeIf { it.isNotBlank() }
                    ?: return@withContext AacResult.Failure(AacError.Unknown("本地 LLM 返回无 message content"))
                Logger.i(TAG, "回答 OK (${dt}ms): len=${answer.length}")
                AacResult.Success(answer)
            }
        } catch (e: Throwable) {
            Logger.e(TAG, "本地 LLM 异常", e)
            AacResult.Failure(AacError.Unknown("本地 LLM 异常: ${e.message}", e))
        }
    }

    companion object {
        private const val TAG = "LocalLlmProvider"
        private val JSON_MEDIA = "application/json".toMediaType()

        /** 配置能用就造一个 provider;地址不合规(见 [LocalLlmEndpoint])或没填模型返回 null。 */
        fun from(cfg: LocalLlmConfig): LocalLlmProvider? {
            val parsed = LocalLlmEndpoint.parse(cfg.url) as? LocalLlmEndpoint.Parsed.Ok ?: return null
            if (cfg.model.isBlank()) return null
            return LocalLlmProvider(parsed.chatUrl, cfg.model.trim(), cfg.apiKey)
        }

        /**
         * 同上,但地址在 Tailscale 里时(100.x / *.ts.net)包一层 [TailnetGuardedProvider]:
         * 调用前先确认连得上,连不上就请 Tailscale 连接。
         * @param interactive 用户正等着结果(问答、设置里的"测试")
         * @param wakeTailscale 设置里的开关
         */
        fun from(context: Context, cfg: LocalLlmConfig, interactive: Boolean, wakeTailscale: Boolean): LLMProvider? {
            val provider = from(cfg) ?: return null
            if (!wakeTailscale) return provider
            val (host, port) = LocalLlmEndpoint.hostPort(cfg.url) ?: return provider
            if (!TailscaleWake.isTailnetHost(host)) return provider
            val app = context.applicationContext
            return TailnetGuardedProvider(provider) { TailscaleWake.recover(app, host, port, interactive) }
        }
    }
}

// --- API JSON 模型(OpenAI 兼容,private)---

@Serializable
private data class LocalRequest(
    val model: String,
    @SerialName("max_tokens") val maxTokens: Int,
    val messages: List<LocalMessage>,
)

@Serializable
private data class LocalMessage(
    val role: String,
    val content: String? = null,
)

@Serializable
private data class LocalResponse(
    val choices: List<LocalChoice> = emptyList(),
)

@Serializable
private data class LocalChoice(
    val message: LocalMessage? = null,
)

/**
 * 调用前先确认 Tailscale 里的地址连得上(见 [TailscaleWake])。
 *
 * 放在调用**之前**而不是失败之后:Tailscale 没连时,直接调用要等满连接超时才失败;
 * 先探测一下只要一两秒,连着的时候几乎不花时间。
 * 确认连不上(叫了也没起来)就直接失败,让兜底链落到下一档,不再白等一次超时。
 */
class TailnetGuardedProvider(
    private val inner: LLMProvider,
    private val wake: suspend () -> TailscaleWake.Recovery.Outcome,
) : LLMProvider {
    override val name: String get() = inner.name

    override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> {
        when (wake()) {
            TailscaleWake.Recovery.Outcome.STILL_DOWN ->
                return AacResult.Failure(AacError.Unknown("连不上自己的模型:Tailscale 没有连接(已请它连接;通知栏里点一下即可)"))
            TailscaleWake.Recovery.Outcome.SKIPPED ->
                return AacResult.Failure(AacError.Unknown("连不上自己的模型:Tailscale 没有连接"))
            else -> Unit // 连得上、刚叫起来、没装 Tailscale:照常调用,结果由调用本身说了算
        }
        return inner.ask(systemPrompt, userMessage, model)
    }
}
