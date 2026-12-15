package com.jetzhu.aac.query

import android.content.Context
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.HybridTls
import com.jetzhu.aac.link.DirectLinks
import com.jetzhu.aac.link.LinkChannel
import com.jetzhu.aac.link.LinkCode
import com.jetzhu.aac.link.LinkUnavailable
import com.jetzhu.aac.tailscale.TailscaleWake
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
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
    /**
     * 同一个模型的其它地址(可不填),按顺序排在 [url] 后面。
     * 同一台机器在不同网络里地址不一样:在家是局域网地址,在外面是 Tailscale 里的地址或者公网的 https 地址。
     */
    val moreUrls: List<String> = emptyList(),
    /**
     * 直连码(可不填):电脑端给出的一串字,有了它就能不靠 Tailscale 直接连到那台电脑(见 link 包)。
     * 它就是钥匙,和 API key 一样对待:加密保存,不写日志。
     */
    val linkCode: String? = null,
) {
    /** 这个模型的全部地址,按用户排的顺序:去掉没填的和重复的,最多 [MAX_ADDRESSES] 个。 */
    val addresses: List<String>
        get() = (listOf(url) + moreUrls).map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(MAX_ADDRESSES)

    companion object {
        /** 一个模型最多填几个地址 */
        const val MAX_ADDRESSES = 3
    }
}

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

    /** 日志和报错里用的 "主机:端口" */
    val hostPort: String = chatUrl.toHttpUrlOrNull()?.let { "${it.host}:${it.port}" } ?: chatUrl

    override suspend fun ask(
        systemPrompt: String,
        userMessage: String,
        model: String?,
    ): AacResult<String> = withContext(Dispatchers.IO) {
        try {
            val useModel = model ?: this@LocalLlmProvider.model
            // 日志里不写地址之外的东西:不记 key,不记内容
            Logger.d(TAG, "请求: model=$useModel, system=${systemPrompt.length}字, user=${userMessage.length}字")

            val httpReq = Request.Builder()
                .url(chatUrl)
                .post(LocalChat.requestBody(useModel, maxTokens, systemPrompt, userMessage).toRequestBody(JSON_MEDIA))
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
                val answer = LocalChat.answer(text)
                    ?: return@withContext AacResult.Failure(AacError.Unknown("本地 LLM 返回无 message content"))
                Logger.i(TAG, "回答 OK (${dt}ms): len=${answer.length}")
                AacResult.Success(answer)
            }
        } catch (e: Throwable) {
            Logger.e(TAG, "本地 LLM 异常", e)
            AacResult.Failure(AacError.Unknown("本地 LLM 异常: ${e.message}", e))
        }
    }

    /** 写笔记、日摘要(见 [NotesCall]):不流式,max_tokens 大些、带思考上限,用完了 token 关掉思考重问一次。 */
    override suspend fun askForNotes(systemPrompt: String, userMessage: String, onSent: NotesSent): AacResult<String> = withContext(Dispatchers.IO) {
        Logger.d(TAG, "请求(写笔记): model=$model, system=${systemPrompt.length}字, user=${userMessage.length}字")
        NotesCall.ask(hostPort, model, systemPrompt, userMessage, onSent) { body ->
            try {
                val httpReq = Request.Builder()
                    .url(chatUrl)
                    .post(body.toRequestBody(JSON_MEDIA))
                    .header("content-type", "application/json")
                    .apply { apiKey?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") } }
                    .build()
                http.newCall(httpReq).execute().use { resp -> NotesCall.Sent.Answer(resp.code, resp.body?.string().orEmpty()) }
            } catch (e: Exception) {
                Logger.w(TAG, "本地 LLM 异常(写笔记):${e.javaClass.simpleName}")
                NotesCall.Sent.Failed(AacResult.Failure(AacError.Unknown("本地 LLM 异常: ${e.javaClass.simpleName}", e)))
            }
        }
    }

    override val streams: Boolean get() = true

    /**
     * 流式:请求里带 `stream: true`,应答一块一块读([ChatStream])。取消协程就取消这次 HTTP 调用(兜底链 4 秒没出字时要用)。
     */
    override suspend fun askStreaming(
        systemPrompt: String,
        userMessage: String,
        model: String?,
        maxTokens: Int?,
        onDelta: (String) -> Unit,
    ): AacResult<String> {
        val stream = ChatStream(onDelta)
        val r = streamOnce(systemPrompt, userMessage, model, maxTokens, stream)
        if (!stream.lostAnswer) return r
        // 有的服务流式时会把思考之后的回答整个丢掉(vLLM 遇到模型写 <tool_call> 时):还没给人看过任何字,不流式再问同一个模型一次
        Logger.w(TAG, "流式应答只有思考、没有回答文字,不流式再问一次")
        return ask(systemPrompt, userMessage, model).also { a -> if (a is AacResult.Success && a.value.isNotEmpty()) onDelta(a.value) }
    }

    /**
     * 提问和对话([QuestionCall]):max_tokens、思考上限按路和档定;等第一个字节(OkHttp 的 readTimeout)和整个调用
     * (callTimeout)的时限也按档给,不再是固定的 300 秒。
     */
    override suspend fun askQuestion(
        systemPrompt: String, userMessage: String, model: String?, reply: ReplyLimits.Call, onSent: NotesSent, onDelta: (String) -> Unit,
    ): AacResult<String> {
        val useModel = model ?: this.model
        Logger.d(TAG, "请求(${reply.tierName}): model=$useModel, system=${systemPrompt.length}字, user=${userMessage.length}字")
        return QuestionCall.ask(hostPort, useModel, systemPrompt, userMessage, reply, onDelta, onSent = onSent) { body, sink, firstByteMs, callMs ->
            sendInto(body, sink, firstByteMs, callMs)
        }
    }

    /**
     * 发一个请求,2xx 的应答一边到一边喂进 [sink];别的状态码只交回码,和报错里说的上下文长度(只取这个数,正文不留不记)
     */
    private suspend fun sendInto(body: String, sink: ChatStream, firstByteMs: Long, callMs: Long): QuestionCall.Sent {
        val httpReq = Request.Builder()
            .url(chatUrl)
            .post(body.toRequestBody(JSON_MEDIA))
            .header("content-type", "application/json")
            .header("accept", "text/event-stream, application/json")
            .apply { apiKey?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") } }
            .build()
        val call = timed(firstByteMs, callMs).newCall(httpReq)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    Logger.w(TAG, "本地 LLM 异常(提问):${e.javaClass.simpleName}")
                    if (cont.isActive) cont.resume(QuestionCall.Sent.Failed(AacResult.Failure(AacError.Unknown("本地 LLM 异常: ${e.javaClass.simpleName}", e))))
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val r: QuestionCall.Sent = try {
                        response.use { resp ->
                            if (resp.isSuccessful) {
                                val src = resp.body?.byteStream()
                                val buf = ByteArray(8192)
                                if (src != null) while (true) {
                                    val n = src.read(buf)
                                    if (n < 0) break
                                    sink.feed(buf, 0, n)
                                }
                                QuestionCall.Sent.Answer(resp.code)
                            } else {
                                val limit = if (resp.code == 400) ReplyLimits.contextLimitIn(resp.peekBody(ERROR_PEEK_BYTES).string()) else null
                                QuestionCall.Sent.Answer(resp.code, limit)
                            }
                        }
                    } catch (e: Exception) {
                        Logger.w(TAG, "本地 LLM 异常(提问,读应答):${e.javaClass.simpleName}")
                        QuestionCall.Sent.Failed(AacResult.Failure(AacError.Unknown("本地 LLM 异常: ${e.javaClass.simpleName}", e)))
                    }
                    if (cont.isActive) cont.resume(r)
                }
            })
        }
    }

    private suspend fun streamOnce(
        systemPrompt: String, userMessage: String, model: String?, maxTokens: Int?, stream: ChatStream,
    ): AacResult<String> {
        val useModel = model ?: this.model
        Logger.d(TAG, "请求(流式): model=$useModel, system=${systemPrompt.length}字, user=${userMessage.length}字")
        val httpReq = Request.Builder()
            .url(chatUrl)
            .post(LocalChat.requestBody(useModel, maxTokens ?: this.maxTokens, systemPrompt, userMessage, stream = true).toRequestBody(JSON_MEDIA))
            .header("content-type", "application/json")
            .header("accept", "text/event-stream, application/json")
            .apply { apiKey?.takeIf { it.isNotBlank() }?.let { header("Authorization", "Bearer $it") } }
            .build()
        val call = http.newCall(httpReq)
        val t0 = System.currentTimeMillis()
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) cont.resume(AacResult.Failure(AacError.Unknown("本地 LLM 异常: ${e.message}", e)))
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    val r: AacResult<String> = try {
                        response.use { resp ->
                            if (!resp.isSuccessful) {
                                val text = resp.body?.string().orEmpty()
                                Logger.e(TAG, "本地 LLM ${resp.code} (${System.currentTimeMillis() - t0}ms): ${text.take(500)}")
                                AacResult.Failure(AacError.Unknown("本地 LLM ${resp.code}: ${text.take(300)}"))
                            } else {
                                val src = resp.body?.byteStream()
                                val buf = ByteArray(8192)
                                if (src != null) while (true) {
                                    val n = src.read(buf)
                                    if (n < 0) break
                                    stream.feed(buf, 0, n)
                                }
                                val answer = stream.finish()
                                if (answer == null) AacResult.Failure(AacError.Unknown("本地 LLM:${stream.why}").also { Logger.w(TAG, stream.why) })
                                else {
                                    Logger.i(TAG, "回答 OK(流式,${System.currentTimeMillis() - t0}ms): len=${answer.length}")
                                    AacResult.Success(answer)
                                }
                            }
                        }
                    } catch (e: Exception) {
                        AacResult.Failure(AacError.Unknown("本地 LLM 异常: ${e.message}", e))
                    }
                    if (cont.isActive) cont.resume(r)
                }
            })
        }
    }

    companion object {
        private const val TAG = "LocalLlmProvider"
        private val JSON_MEDIA = "application/json".toMediaType()

        /** 报错的应答最多看这么多字节(只为找里面的上下文长度) */
        private const val ERROR_PEEK_BYTES = 16_384L

        /**
         * 所有"自己的模型"共用一个 client,用到时才建:建一个 client 不便宜(要准备证书校验那一套),
         * 而一个模型的每个地址都有一个 provider,多数根本不会被调用。共用还能复用已经建好的连接。
         */
        private val http: OkHttpClient by lazy {
            HybridTls.on(OkHttpClient.Builder())
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(300, TimeUnit.SECONDS)
                .callTimeout(300, TimeUnit.SECONDS)
                .build()
        }

        /**
         * 提问和对话用的:同一个 client(连接、证书校验那一套共用),只换两个时限 ——
         * readTimeout = 等第一个字节(流开始以后 token 几毫秒一个,读超时只在开头起作用),callTimeout = 这一次调用最多多久。
         */
        internal fun timed(firstByteMs: Long, callMs: Long): OkHttpClient = http.newBuilder()
            .readTimeout(firstByteMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
            .callTimeout(callMs.coerceAtLeast(1), TimeUnit.MILLISECONDS)
            .build()

        /**
         * 每个可用的地址一个 provider,按用户排的顺序。地址不合规(见 [LocalLlmEndpoint])的跳过;
         * 没填模型、或者一个可用的地址都没有,返回空。
         */
        fun perAddress(cfg: LocalLlmConfig): List<LocalLlmProvider> {
            if (cfg.model.isBlank()) return emptyList()
            return cfg.addresses.mapNotNull { address ->
                (LocalLlmEndpoint.parse(address) as? LocalLlmEndpoint.Parsed.Ok)
                    ?.let { LocalLlmProvider(it.chatUrl, cfg.model.trim(), bearerFor(cfg)) }
            }
        }

        /**
         * 走地址时带的 key:用户填了就用他填的;没填、但有设备码时,用从设备钥匙推出来的 token ——
         * 地址指着家里电脑的前门时,前门靠它认出是哪台设备(household.py)。
         */
        internal fun bearerFor(cfg: LocalLlmConfig): String? =
            cfg.apiKey?.takeIf { it.isNotBlank() }
                ?: com.jetzhu.aac.link.LinkCode.parse(cfg.linkCode)?.takeIf { it.version == 2 }?.httpToken()

        /** 配置能用就造一个 provider(用第一个可用的地址,不探测);没有可用的地址或没填模型返回 null。 */
        fun from(cfg: LocalLlmConfig): LocalLlmProvider? = perAddress(cfg).firstOrNull()

        /** 这份配置能不能用:有模型名,并且至少有一个合规的地址或者一个认得出来的直连码。 */
        fun isUsable(cfg: LocalLlmConfig): Boolean =
            cfg.model.isNotBlank() && (perAddress(cfg).isNotEmpty() || LinkCode.parse(cfg.linkCode) != null)

        /**
         * 真正调用时用的:外面包一层 [ReachabilityGuardedProvider],调用前先看哪条路连得上(每一步都有时限)。
         * 顺序见 [ReachabilityGuardedProvider]:填的地址 → 直连(填了直连码时)→ 请 Tailscale 连接。
         * 还是连不上就立刻失败,让兜底链去试下一家。
         * @param interactive 用户正等着结果(问答、设置里的"测试")
         * @param wakeTailscale 设置里的开关;关了只探测、不叫 Tailscale
         */
        fun from(
            context: Context, cfg: LocalLlmConfig, interactive: Boolean, wakeTailscale: Boolean,
        ): ReachabilityGuardedProvider? {
            val routes = perAddress(cfg)
            val targets = routes.map { route ->
                val (host, port) = LocalLlmEndpoint.hostPort(route.chatUrl) ?: return null
                TailscaleWake.Recovery.Target(host, port)
            }
            val link = LinkLlmProvider.from(context, cfg)
            if (routes.isEmpty() && link == null) return null
            val app = context.applicationContext
            val code = LinkCode.parse(cfg.linkCode)
            return ReachabilityGuardedProvider(
                routes = routes,
                target = targets.joinToString("、"),
                link = link,
                linkReady = { code != null && DirectLinks.isOpen(code) },
                quick = { TailscaleWake.quickProbe(app, targets) },
                check = { skipQuickProbe -> TailscaleWake.recover(app, targets, interactive, wakeTailscale, skipQuickProbe) },
            )
        }
    }
}

/** OpenAI chat-completions 的请求 / 应答 JSON。自己的模型走地址([LocalLlmProvider])和走直连([LinkLlmProvider])共用。 */
internal object LocalChat {
    private val json: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
    }

    /**
     * @param thinkingBudget 带 `thinking_token_budget`(vLLM 认:思考最多花这么多 token);null = 不带
     * @param thinkingOff 带 `"chat_template_kwargs": {"enable_thinking": false}`(vLLM / Qwen 一类认:不思考)
     */
    fun requestBody(
        model: String, maxTokens: Int, systemPrompt: String, userMessage: String, stream: Boolean = false,
        thinkingBudget: Int? = null, thinkingOff: Boolean = false,
    ): String {
        val messages = buildList {
            if (systemPrompt.isNotBlank()) add(LocalMessage(role = "system", content = systemPrompt))
            add(LocalMessage(role = "user", content = userMessage))
        }
        return json.encodeToString(
            LocalRequest(
                model = model, maxTokens = maxTokens, messages = messages, stream = if (stream) true else null,
                thinkingTokenBudget = thinkingBudget, chatTemplateKwargs = if (thinkingOff) mapOf("enable_thinking" to false) else null,
            )
        )
    }

    /**
     * 不流式的一整段应答里的东西:回答(没有或者是空的为 null)、结束原因、token 数、思考有多少字(只要字数)。
     * 应答不是合法 JSON 时抛异常。
     */
    class Completion(
        val content: String?, val finish: String?, val promptTokens: Int?, val completionTokens: Int?, val reasoningChars: Int,
    )

    fun completion(responseText: String): Completion {
        val r = json.decodeFromString<LocalResponse>(responseText)
        val c = r.choices.firstOrNull()
        val m = c?.message
        return Completion(
            content = m?.content?.takeIf { it.isNotBlank() },
            finish = c?.finishReason,
            promptTokens = r.usage?.promptTokens,
            completionTokens = r.usage?.completionTokens,
            reasoningChars = (m?.reasoning ?: m?.reasoningContent)?.length ?: 0,
        )
    }

    /** 流式应答里的一块(`data: {...}` 那一行的 JSON):这一块新出来的回答文字;没有返回 ""。看不懂抛异常。 */
    fun delta(chunkJson: String): String = chunk(chunkJson).content

    /**
     * 一块里有什么:回答文字、有没有思考过程、结束原因、报错;有的服务在最后一块里带 token 数(usage),没有为 null。
     * @param thinkingChars 这一块思考过程的字数(只要字数)
     */
    class Chunk(
        val content: String, val thinking: Boolean, val finish: String?, val error: String?,
        val thinkingChars: Int = 0, val usage: Usage? = null,
    )

    /** 应答里报的 token 数(提示、生成、其中思考);没报的为 null */
    class Usage(val promptTokens: Int?, val completionTokens: Int?, val reasoningTokens: Int?)

    fun chunk(chunkJson: String): Chunk {
        val o = json.parseToJsonElement(chunkJson).jsonObject
        val err = (o["error"] as? JsonObject)?.let { (it["message"] as? JsonPrimitive)?.contentOrNull ?: "error" }
            ?: (o["error"] as? JsonPrimitive)?.contentOrNull
        val usage = usage(o["usage"] as? JsonObject)
        val choice = (o["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return Chunk("", false, null, err, usage = usage)
        val d = choice["delta"] as? JsonObject
        val content = (d?.get("content") as? JsonPrimitive)?.contentOrNull.orEmpty()
        val thought = listOf("reasoning", "reasoning_content").sumOf { (d?.get(it) as? JsonPrimitive)?.contentOrNull?.length ?: 0 }
        return Chunk(content, thought > 0, (choice["finish_reason"] as? JsonPrimitive)?.contentOrNull, err, thought, usage)
    }

    private fun usage(u: JsonObject?): Usage? {
        u ?: return null
        fun count(e: kotlinx.serialization.json.JsonElement?): Int? = (e as? JsonPrimitive)?.contentOrNull?.toIntOrNull()?.takeIf { it >= 0 }
        val details = u["completion_tokens_details"] as? JsonObject
        return Usage(count(u["prompt_tokens"]), count(u["completion_tokens"]), count(details?.get("reasoning_tokens")))
    }

    /** 不流式的一整段应答里报的 token 数(含思考的 token 数);没有 usage 为 null。应答不是合法 JSON 时抛异常。 */
    fun usageOf(responseText: String): Usage? = usage(json.parseToJsonElement(responseText).jsonObject["usage"] as? JsonObject)

    /** 应答里的回答文本;没有(或者是空的)返回 null。应答不是合法 JSON 时抛异常。 */
    fun answer(responseText: String): String? =
        json.decodeFromString<LocalResponse>(responseText).choices.firstOrNull()?.message?.content?.takeIf { it.isNotBlank() }
}

// --- API JSON 模型(OpenAI 兼容,private)---

@Serializable
private data class LocalRequest(
    val model: String,
    @SerialName("max_tokens") val maxTokens: Int,
    val messages: List<LocalMessage>,
    val stream: Boolean? = null,
    /** null 不写出来(explicitNulls = false):不认这个字段的服务看不到它 */
    @SerialName("thinking_token_budget") val thinkingTokenBudget: Int? = null,
    @SerialName("chat_template_kwargs") val chatTemplateKwargs: Map<String, Boolean>? = null,
)

/**
 * 读 OpenAI 那套的流式应答(SSE:一行一行的 `data: {...}`,最后 `data: [DONE]`),一边读一边把新出来的文字交给 [onDelta]。
 * 字节一块一块喂进来([feed]),块的边界可以在任何地方。
 *
 * 只要收到一块(哪怕只有角色、或者只是思考过程,没有回答文字)就调用一次 onDelta(""):这说明模型活着、开始干了,
 * 兜底链靠它判断"出没出第一个字"。
 * 对方没理会 stream、照旧回一整段 JSON 时也能用:[finish] 时按整段解析,一次交出。
 */
internal class ChatStream(private val onDelta: (String) -> Unit) {
    private val line = java.io.ByteArrayOutputStream()
    private val raw = java.io.ByteArrayOutputStream()
    private val text = StringBuilder()
    private var sse = false
    private var alive = false
    private var chunks = 0
    private var thinkingChunks = 0
    private var finish: String? = null
    private var error: String? = null
    private var thinkingChars = 0
    private var usage: LocalChat.Usage? = null

    /** 应答正常结束、有思考、却一个回答字都没有:多半是服务流式时把回答丢了(不流式再问能拿到) */
    val lostAnswer: Boolean
        get() = sse && text.isEmpty() && thinkingChunks > 0 && error == null && (finish == "stop" || finish == "length")

    // ---- 给提问那一套([QuestionCall])看的:只有数,没有内容 ----

    /** 结束原因(最后报的那个);没报为 null */
    val finishReason: String? get() = finish

    /** 已经收到(并交给 onDelta)的回答有多少字;一个字都没有 = 回答还没开始流出来 */
    val answerChars: Int get() = text.length

    /** 有思考过程的块数(流式时一块大约一个 token,只会少算,用来往少里估计思考了多少 token) */
    val thinkingChunkCount: Int get() = thinkingChunks

    /** 思考过程一共多少字 */
    val thinkingCharCount: Int get() = thinkingChars

    /** 应答里报的 token 数(流式时只有服务自己带上 usage 才有) */
    val reported: LocalChat.Usage? get() = usage

    /** 回答以 <think> 开头(没解析思考的模型服务把思考写在答复里) */
    val answerStartsWithThink: Boolean get() = text.trimStart().startsWith("<think>")

    /** 没有回答文字时,说明一下应答是怎么结束的(不含内容) */
    val why: String
        get() = error?.let { "模型报错:${it.take(200)}" }
            ?: "应答里没有回答文字(${chunks} 块,其中思考 ${thinkingChunks} 块,结束原因 ${finish ?: "无"})"

    /** 同 [why],但只有数,不带模型服务报错的正文(提问那一套用:报错里可能回显着请求的内容) */
    val whyCounts: String
        get() = "应答里没有回答文字(${chunks} 块,其中思考 ${thinkingChunks} 块,结束原因 ${finish ?: "无"}" +
            "${if (error != null) ",模型报了错" else ""})"

    fun feed(bytes: ByteArray, off: Int = 0, len: Int = bytes.size - off) {
        if (!sse && raw.size() < MAX_RAW) raw.write(bytes, off, len)
        for (i in off until off + len) {
            val b = bytes[i]
            if (b == '\n'.code.toByte()) {
                take(String(line.toByteArray(), Charsets.UTF_8))
                line.reset()
            } else {
                line.write(b.toInt())
            }
        }
    }

    private fun take(l: String) {
        val t = l.trimEnd('\r')
        if (!t.startsWith("data:")) return
        sse = true
        raw.reset()
        val d = t.removePrefix("data:").trim()
        if (d.isEmpty() || d == "[DONE]") return
        val c = try { LocalChat.chunk(d) } catch (e: Exception) { return }
        chunks++
        if (c.thinking) thinkingChunks++
        thinkingChars += c.thinkingChars
        c.finish?.let { finish = it }
        c.error?.let { error = it }
        c.usage?.let { usage = it }
        val piece = c.content
        if (piece.isNotEmpty()) {
            text.append(piece)
            alive = true
            onDelta(piece)
        } else if (!alive) {
            alive = true
            onDelta("")
        }
    }

    /** 收完了:整段回答;没有回答返回 null。不是流式的应答在这里整段解析(看不懂抛异常)。 */
    fun finish(): String? {
        if (line.size() > 0) { take(String(line.toByteArray(), Charsets.UTF_8)); line.reset() }
        if (sse) return text.toString().takeIf { it.isNotBlank() }
        val body = String(raw.toByteArray(), Charsets.UTF_8)
        val c = LocalChat.completion(body)
        // 不是流式的整段:结束原因、token 数、思考字数也记下(提问那一套要看)
        finish = c.finish
        thinkingChars = c.reasoningChars
        if (c.reasoningChars > 0) thinkingChunks = 1
        usage = runCatching { LocalChat.usageOf(body) }.getOrNull()
        val whole = c.content ?: return null
        text.append(whole)
        onDelta(whole)
        return whole
    }

    private companion object {
        const val MAX_RAW = 8 * 1024 * 1024
    }
}

@Serializable
private data class LocalMessage(
    val role: String,
    val content: String? = null,
)

@Serializable
private data class LocalResponse(
    val choices: List<LocalChoice> = emptyList(),
    val usage: LocalUsage? = null,
)

@Serializable
private data class LocalChoice(
    val message: LocalReplyMessage? = null,
    @SerialName("finish_reason") val finishReason: String? = null,
)

/** 应答里的 message:思考过程(vLLM 放在 reasoning,有的服务叫 reasoning_content)只拿来数字数 */
@Serializable
private data class LocalReplyMessage(
    val content: String? = null,
    val reasoning: String? = null,
    @SerialName("reasoning_content") val reasoningContent: String? = null,
)

@Serializable
private data class LocalUsage(
    @SerialName("prompt_tokens") val promptTokens: Int? = null,
    @SerialName("completion_tokens") val completionTokens: Int? = null,
)

/**
 * 调用自己的模型之前先确认有一条路连得上(见 [TailscaleWake] 和 link 包),每一步都有时限。
 *
 * 放在调用**之前**:对方不应答时,直接调用要等满连接超时才失败;先探测只要几秒,连得上的时候几乎不花时间。
 * 确认连不上(该试的都试过了)就直接失败,兜底链马上去试顺序里的下一家 —— 下一家可以是另一台自己的模型。
 *
 * 几条路的顺序(jet 2026-12-08 定):
 * 1. 用户填的地址(家里局域网的、Tailscale 里的、公网 https 的),一起探测,排在前面的优先;
 * 2. 直连(填了直连码时):都不通才用,最多等几秒;
 * 3. 请 Tailscale 连接(有 Tailscale 里的地址、而 Tailscale 没连着时);
 * 4. 失败,交给顺序里的下一家。
 *
 * 没填直连码时就是原来的做法:[check] 一次做完探测和叫 Tailscale。
 *
 * 一个例外:**直连现成开着**(刚用过,还没闲到被关掉)时直接用它,不先探测地址。
 * 不然人在外面连着问几个问题,每一个都要先为"家里的地址"等满探测的时限,才轮到那条已经开着的直连。
 * 直连闲下来关掉之后,下一次调用又从第 1 步开始。
 */
class ReachabilityGuardedProvider(
    /** 同一个模型的每个地址一个 provider,顺序和 [check] 探测的一致;只填了直连码时为空 */
    private val routes: List<LLMProvider>,
    /** 报错里给用户看的 "主机:端口"(几个地址时用顿号隔开) */
    private val target: String,
    /** 经直连调用;没填直连码为 null。直连没连上时,它的失败带着 [LinkUnavailable] */
    private val link: LLMProvider? = null,
    /** 只做第 1 步的快速探测:返回 [routes] 里该用哪一个,都不通返回 null。有直连时才用得上 */
    private val quick: (suspend () -> Int?)? = null,
    /** 直连是不是现成开着 */
    private val linkReady: (suspend () -> Boolean)? = null,
    /**
     * 探测,该叫 Tailscale 时叫;返回的下标指 [routes] 里该用哪一个。
     * skipQuickProbe = 快速探测刚做过了(见 [quick]),不用再做一遍
     */
    private val check: suspend (skipQuickProbe: Boolean) -> TailscaleWake.Recovery.Found,
) : LLMProvider {
    override val name: String get() = routes.firstOrNull()?.name ?: link?.name ?: "local"

    /** 最近一次调用走的是哪个地址("主机:端口");还没调用过、那次没连上、或者走的是直连,为 null。设置里的"测试"用它告诉用户。 */
    @Volatile
    var usedAddress: String? = null
        private set

    /** 最近一次调用走的是不是直连(打洞,或者中继) */
    @Volatile
    var usedLink: Boolean = false
        private set

    /** 最近一次调用走的是不是中继(流量经过碰头点,内容端到端加密);是的话 [usedLink] 也是 true */
    val usedRelay: Boolean
        get() = usedLink && (link as? LinkLlmProvider)?.lastVia == LinkChannel.Via.RELAY

    override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> =
        guarded { it.ask(systemPrompt, userMessage, model) }

    override suspend fun askForNotes(systemPrompt: String, userMessage: String, onSent: NotesSent): AacResult<String> =
        guarded { it.askForNotes(systemPrompt, userMessage, onSent) }

    /** 走地址的和走直连的都能流式 */
    override val streams: Boolean get() = true

    override suspend fun askStreaming(
        systemPrompt: String, userMessage: String, model: String?, maxTokens: Int?, onDelta: (String) -> Unit,
    ): AacResult<String> = guarded { it.askStreaming(systemPrompt, userMessage, model, maxTokens, onDelta) }

    override suspend fun askQuestion(
        systemPrompt: String, userMessage: String, model: String?, reply: ReplyLimits.Call, onSent: NotesSent, onDelta: (String) -> Unit,
    ): AacResult<String> = guarded { it.askQuestion(systemPrompt, userMessage, model, reply, onSent, onDelta) }

    /** 先找一条连得上的路,再在那条路上调用 [call]。 */
    private suspend fun guarded(call: suspend (LLMProvider) -> AacResult<String>): AacResult<String> {
        usedAddress = null
        usedLink = false
        var linkProblem = ""
        var probed = false
        if (link != null) {
            if (routes.isNotEmpty() && linkReady?.invoke() != true) {
                probed = true
                quick?.invoke()?.let { return viaRoute(it, call) }
            }
            val result = call(link)
            val notConnected = result is AacResult.Failure && result.error.cause is LinkUnavailable
            if (!notConnected) {
                // 连上了:不管模型答得对不对,都算走过直连;模型出错不再去叫 Tailscale(那台机器是通的)
                usedLink = true
                return result
            }
            linkProblem = ";${(result as AacResult.Failure).error.message}"
            if (routes.isEmpty()) return AacResult.Failure(AacError.Unknown("连不上自己的模型:${result.error.message}", result.error.cause))
        }
        val found = check(probed)
        val others = if (routes.size > 1) ",其它地址也没有应答" else ""
        val why = when (found.outcome) {
            TailscaleWake.Recovery.Outcome.REACHABLE,
            TailscaleWake.Recovery.Outcome.RECOVERED -> return viaRoute(found.index, call)
            TailscaleWake.Recovery.Outcome.HOST_DOWN -> "$target 没有应答"
            TailscaleWake.Recovery.Outcome.NO_TAILSCALE -> "$target 没有应答(有 Tailscale 里的地址,而手机上没有装 Tailscale)"
            TailscaleWake.Recovery.Outcome.STILL_DOWN -> "Tailscale 没有连接(已请它连接;通知栏里点一下即可)$others"
            TailscaleWake.Recovery.Outcome.SKIPPED -> "Tailscale 没有连接$others"
        }
        return AacResult.Failure(AacError.Unknown("连不上自己的模型:$why$linkProblem"))
    }

    private suspend fun viaRoute(index: Int, call: suspend (LLMProvider) -> AacResult<String>): AacResult<String> {
        // 探测说"通",下标却不对:不该发生;退回第一个地址,让调用自己去报错
        val route = routes.getOrNull(index) ?: routes.first()
        usedAddress = (route as? LocalLlmProvider)?.hostPort
        return call(route)
    }
}
