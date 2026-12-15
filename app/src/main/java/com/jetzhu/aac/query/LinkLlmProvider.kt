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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull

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
 * @param postStreaming 同 [post],但应答正文每到一块就交给 onBody;null = 不流式([askStreaming] 等整段)
 */
class LinkLlmProvider(
    private val model: String,
    private val apiKey: String?,
    private val maxTokens: Int = 4096,
    private val postStreaming: (suspend (path: String, headers: Map<String, String>, body: ByteArray, onBody: (ByteArray) -> Unit) -> LinkReply)? = null,
    private val post: suspend (path: String, headers: Map<String, String>, body: ByteArray) -> LinkReply,
) : LLMProvider {

    override val name: String = "local"

    /** 最近一次调用走的是哪条路(打洞直连还是中继);没连上是 null */
    @Volatile
    var lastVia: LinkChannel.Via? = null
        private set

    override val streams: Boolean get() = postStreaming != null

    override suspend fun askStreaming(
        systemPrompt: String, userMessage: String, model: String?, maxTokens: Int?, onDelta: (String) -> Unit,
    ): AacResult<String> {
        val ps = postStreaming ?: return super.askStreaming(systemPrompt, userMessage, model, maxTokens, onDelta)
        val stream = ChatStream(onDelta)
        val body = LocalChat.requestBody(model ?: this.model, maxTokens ?: this.maxTokens, systemPrompt, userMessage, stream = true)
        return send(body, systemPrompt, userMessage) { path, headers, bytes ->
            ps(path, headers + ("accept" to "text/event-stream, application/json"), bytes) { piece -> stream.feed(piece) }
        }.let { r -> if (r !is Reply.Ok) r.failure!! else finish(r, stream) }
            .let { r ->
                if (!stream.lostAnswer) r
                else {
                    // 同 LocalLlmProvider:流式时回答被服务丢了,还没出过字,不流式再问一次
                    Logger.w(TAG, "流式应答只有思考、没有回答文字,不流式再问一次")
                    ask(systemPrompt, userMessage, model).also { a -> if (a is AacResult.Success && a.value.isNotEmpty()) onDelta(a.value) }
                }
            }
    }

    /**
     * 提问和对话([QuestionCall]):max_tokens、思考上限按路和档定;经直连等应答的总时限 = 这一次调用的时限,
     * 流式时另外看着第一块应答:等第一个 token 的时间(含电脑那边模型服务上的排队)内一块都没来就放弃。
     * 电脑的前门原样转发请求(model_proxy,总时限 330 秒,不小于这里最长的一次调用 + 30 秒)。
     */
    override suspend fun askQuestion(
        systemPrompt: String, userMessage: String, model: String?, reply: ReplyLimits.Call, onSent: NotesSent, onDelta: (String) -> Unit,
    ): AacResult<String> {
        Logger.d(TAG, "请求(直连,${reply.tierName}): system=${systemPrompt.length}字, user=${userMessage.length}字")
        return QuestionCall.ask(WHERE, model ?: this.model, systemPrompt, userMessage, reply, onDelta, onSent = onSent) { body, sink, firstByteMs, callMs ->
            val ps = postStreaming
            // 这一次调用的总时限:直连自己的时限(RESPONSE_LIMIT_MS)不比它短,所以在这里卡(取消协程就取消这次请求)
            val r = withTimeoutOrNull(callMs) {
                if (ps == null) exchange(body, post)
                else exchange(body) { path, headers, bytes ->
                    firstPieceWithin(firstByteMs) { got -> ps(path, headers + ("accept" to "text/event-stream, application/json"), bytes) { piece -> got(); sink.feed(piece) } }
                }
            }
            when (r) {
                null -> {
                    Logger.w(TAG, "直连等了 ${callMs / 1000} 秒没有收齐应答(提问)")
                    QuestionCall.Sent.Failed(AacResult.Failure(AacError.Unknown("直连等了 ${callMs / 1000} 秒没有收齐应答")))
                }
                is Exchanged.Failed -> QuestionCall.Sent.Failed(r.failure)
                is Exchanged.Got -> {
                    // 不流式的那条路:整段应答收齐了才喂进去;流式的已经一块一块喂过了
                    if (ps == null && r.status in 200..299) sink.feed(r.bytes)
                    // 回 400 时只取报错里说的上下文长度(正文不留不记)
                    QuestionCall.Sent.Answer(r.status, if (r.status == 400) ReplyLimits.contextLimitIn(r.text.take(16_384)) else null)
                }
            }
        }
    }

    /**
     * 跑 [block](流式的请求),[firstMs] 内一块应答都没来就取消它、抛 [java.io.IOException](算连上了但模型没应答,
     * 不算直连没连上)。block 每收到一块调一次 got()。
     */
    private suspend fun firstPieceWithin(firstMs: Long, block: suspend (got: () -> Unit) -> LinkReply): LinkReply = coroutineScope {
        val first = CompletableDeferred<Unit>()
        val job = async { block { first.complete(Unit) } }
        val inTime = withTimeoutOrNull(firstMs) { select<Unit> { first.onAwait {}; job.onAwait {} } } != null
        if (!inTime) {
            job.cancel()
            throw java.io.IOException("等了 ${firstMs / 1000} 秒还没有开始应答")
        }
        job.await()
    }

    override suspend fun ask(systemPrompt: String, userMessage: String, model: String?): AacResult<String> {
        val body = LocalChat.requestBody(model ?: this.model, maxTokens, systemPrompt, userMessage)
        val r = send(body, systemPrompt, userMessage, post)
        if (r !is Reply.Ok) return r.failure!!
        val answer = try {
            LocalChat.answer(r.text)
        } catch (e: Exception) {
            return AacResult.Failure(AacError.Unknown("本地 LLM 的应答看不懂: ${e.message}", e))
        } ?: return AacResult.Failure(AacError.Unknown("本地 LLM 返回无 message content"))
        Logger.i(TAG, "回答 OK(${r.how},${r.ms}ms): len=${answer.length}")
        return AacResult.Success(answer)
    }

    /** 写笔记、日摘要(见 [NotesCall]):经直连,不流式。直连没连上时失败里照旧带着 [LinkUnavailable](调用方据此去试别的路)。 */
    override suspend fun askForNotes(systemPrompt: String, userMessage: String, onSent: NotesSent): AacResult<String> {
        Logger.d(TAG, "请求(直连,写笔记): system=${systemPrompt.length}字, user=${userMessage.length}字")
        return NotesCall.ask(WHERE, model, systemPrompt, userMessage, onSent) { body ->
            when (val r = exchange(body, post)) {
                is Exchanged.Failed -> NotesCall.Sent.Failed(r.failure)
                is Exchanged.Got -> NotesCall.Sent.Answer(r.status, r.text)
            }
        }
    }

    private fun finish(r: Reply.Ok, stream: ChatStream): AacResult<String> {
        val answer = try {
            stream.finish()
        } catch (e: Exception) {
            return AacResult.Failure(AacError.Unknown("本地 LLM 的应答看不懂: ${e.message}", e))
        } ?: return AacResult.Failure(AacError.Unknown("本地 LLM:${stream.why}")).also { Logger.w(TAG, stream.why) }
        Logger.i(TAG, "回答 OK(${r.how},流式,${r.ms}ms): len=${answer.length}")
        return AacResult.Success(answer)
    }

    private sealed class Reply {
        open val failure: AacResult.Failure? get() = null
        class Ok(val text: String, val how: String, val ms: Long) : Reply()
        class Bad(override val failure: AacResult.Failure) : Reply()
    }

    /** 发出去、等应答收齐;没连上、出错、状态码不对都变成 [Reply.Bad]。 */
    private suspend fun send(
        body: String, systemPrompt: String, userMessage: String,
        transport: suspend (String, Map<String, String>, ByteArray) -> LinkReply,
    ): Reply {
        Logger.d(TAG, "请求(直连): system=${systemPrompt.length}字, user=${userMessage.length}字")
        return when (val r = exchange(body, transport)) {
            is Exchanged.Failed -> Reply.Bad(r.failure)
            is Exchanged.Got -> if (r.status !in 200..299) {
                Logger.e(TAG, "本地 LLM(${r.how})${r.status} (${r.ms}ms): ${r.text.take(500)}")
                Reply.Bad(AacResult.Failure(AacError.Unknown("本地 LLM ${r.status}: ${r.text.take(300)}")))
            } else Reply.Ok(r.text, r.how, r.ms)
        }
    }

    private sealed class Exchanged {
        class Got(val status: Int, val bytes: ByteArray, val how: String, val ms: Long) : Exchanged() {
            val text: String get() = String(bytes)
        }
        class Failed(val failure: AacResult.Failure) : Exchanged()
    }

    /** 发出去、等应答收齐(任何状态码都交回);没连上、出错变成 [Exchanged.Failed]。 */
    private suspend fun exchange(body: String, transport: suspend (String, Map<String, String>, ByteArray) -> LinkReply): Exchanged {
        val headers = buildMap {
            put("content-type", "application/json")
            apiKey?.takeIf { it.isNotBlank() }?.let { put("authorization", "Bearer $it") }
        }
        val t0 = System.currentTimeMillis()
        lastVia = null
        val reply = try {
            transport(PATH, headers, body.toByteArray())
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkUnavailable) {
            return Exchanged.Failed(AacResult.Failure(AacError.Unknown("直连没连上:${e.message}", e)))
        } catch (e: Exception) {
            Logger.e(TAG, "直连出错(${System.currentTimeMillis() - t0}ms): ${e.message}")
            return Exchanged.Failed(AacResult.Failure(AacError.Unknown("直连出错:${e.message}", e)))
        }
        lastVia = reply.via
        val how = if (reply.via == LinkChannel.Via.RELAY) "中继" else "直连"
        return Exchanged.Got(reply.response.status, reply.response.body, how, System.currentTimeMillis() - t0)
    }

    companion object {
        private const val TAG = "LinkLlmProvider"

        /** 记"这个模型服务不收 / 不理哪些字段"时直连这条路的名字(写笔记和提问共用) */
        private const val WHERE = "link"

        /** 电脑端的直连服务只转发 `/v1/` 下面的请求 */
        const val PATH = "/v1/chat/completions"

        /** 等应答的总时限,和走地址时一样(没有 GPU 的机器上出一段回答可能要几分钟) */
        const val RESPONSE_LIMIT_MS = 300_000L

        /** 配置里有可用的直连码(和模型名)就造一个;没有返回 null。 */
        fun from(context: Context, cfg: LocalLlmConfig): LinkLlmProvider? {
            if (cfg.model.isBlank()) return null
            val code = LinkCode.parse(cfg.linkCode) ?: return null
            val app = context.applicationContext
            return LinkLlmProvider(
                cfg.model.trim(), cfg.apiKey,
                postStreaming = { path, headers, body, onBody -> DirectLinks.post(app, code, path, headers, body, RESPONSE_LIMIT_MS, onBody) },
            ) { path, headers, body ->
                DirectLinks.post(app, code, path, headers, body, RESPONSE_LIMIT_MS)
            }
        }
    }
}
