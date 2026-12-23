package com.jetzhu.aac.query

import android.content.Context
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 文本 LLM 路由器(翻译 / 问答共用)。
 *
 * 按用户在设置里配置的**兜底顺序 + 开关**,依次尝试 自己的模型 / Claude / Gemini / OpenRouter:
 * 命中某档成功即返回;失败(配额耗尽 429、网络错误、无 key)则记日志并落到下一档。
 * 全链路失败返回最后一个错误。
 *
 * 第一刀只路由**文本**;音频转写(Gemini-audio)由独立 STT provider 处理。
 */
/** 发出去一次:哪一档、成没成、回了多少字、什么时候开始、用了多久 */
internal typealias Attempt = (ApiKeyStore.LlmProviderId, Boolean, Int, Long, Long) -> Unit

object LlmRouter {
    private const val TAG = "LlmRouter"

    /**
     * 按兜底链问答。
     * @return 第一档成功的结果;全失败则最后一档的 Failure;链为空则配置错误 Failure。
     */
    suspend fun ask(
        context: Context,
        systemPrompt: String,
        userMessage: String,
        bulk: Boolean = false,   // true=批量/后台(翻译);false=交互(问答)。阶段C:批量为交互预留额度
        tag: CallTag = CallTag.UNTAGGED,
    ): AacResult<String> {
        val chain = ApiKeyStore.getLlmChain(context)
        if (chain.isEmpty()) {
            return AacResult.Failure(
                AacError.Unknown("未配置可用的 LLM(请在设置里填 key 或自己的模型地址,并启用至少一档)")
            )
        }
        return runChain(
            chain, systemPrompt, userMessage, bulk,
            rpmOf = { ApiKeyStore.getRpm(context, it).toDouble() },
            build = { build(context, it, bulk) },
            onAttempt = logger(context, tag, systemPrompt, userMessage),
        )
    }

    /** 每发一次记一行账(COST-1):长度和时间,没有内容 */
    private fun logger(context: Context, tag: CallTag, system: String, user: String): Attempt =
        { id, ok, replyChars, startedAt, elapsedMs ->
            ModelCallLog.record(
                context, tag, id, describe(context, id).substringAfter('/'),
                sentChars = system.length + user.length, replyChars = replyChars,
                ok = ok, startedAt = startedAt, elapsedMs = elapsedMs,
            )
        }

    /**
     * 一次答复,和答的是链上的哪一档。
     * @param fallbackFrom 这一次在它之前试过、出字之前就不行了的那几档(按试的先后);空 = 第一个就答了
     */
    data class Answered(
        val text: String,
        val provider: ApiKeyStore.LlmProviderId,
        val fallbackFrom: List<ApiKeyStore.LlmProviderId> = emptyList(),
    )

    /** 选的那一档几毫秒内没出第一个字就换下一档(CONV-9;只对会流式的档起作用,排在最后的那一档不设) */
    const val FIRST_OUTPUT_MS = 4_000L

    /** 出字之前失败过的一档,这么久之内排到最后再试(不然它坏着的时候每一轮都白等) */
    const val RECENT_FAILURE_MS = 120_000L

    private val failedAt = ConcurrentHashMap<ApiKeyStore.LlmProviderId, Long>()

    /** 只给模拟器上的对比测试用:不流式,整段要回来(debug 动作 ask_pick --es stream off) */
    @Volatile var debugNoStream = false

    /**
     * 问答和对话用的(CONV-9):先试 [pick](页面上选的;null =「无」,跟设置里的顺序),再按设置里的顺序往下换。
     * 只有**出任何字之前**的失败才换(连不上、报错、[firstOutputMs] 内没出字);出了字以后失败就是这一轮失败,不半路换。
     * @param only 哪些档可以用(远程开关,QA-3a);[pick] 不在里面就当没选
     * @param onDelta 回答一块一块地交出(可能在任何线程);只会来自最后答的那一档
     * @param reply 提问和对话:哪一路、哪一档、这次提问还剩多少时间(自己的模型照它定上限,见 [ReplyLimits]);null = 照旧
     */
    suspend fun askPicked(
        context: Context,
        systemPrompt: String,
        userMessage: String,
        pick: ApiKeyStore.LlmProviderId?,
        only: (ApiKeyStore.LlmProviderId) -> Boolean = { true },
        tag: CallTag = CallTag.UNTAGGED,
        firstOutputMs: Long = FIRST_OUTPUT_MS,
        maxTokens: Int? = null,
        reply: ReplyLimits.Call? = null,
        onDelta: (String) -> Unit = {},
    ): AacResult<Answered> {
        val chain = ApiKeyStore.getLlmChain(context).filter(only)
        if (chain.isEmpty()) {
            return AacResult.Failure(AacError.Unknown("没有可以用的模型(请在设置里配置,并启用至少一档;云端的要「允许云端模型回答」打开)"))
        }
        val now = System.currentTimeMillis()
        return runPicked(
            order(pick, chain) { id -> failedAt[id]?.let { now - it < RECENT_FAILURE_MS } == true },
            systemPrompt, userMessage,
            rpmOf = { ApiKeyStore.getRpm(context, it).toDouble() },
            build = { build(context, it, bulk = false) },
            firstOutputMs = firstOutputMs,
            maxTokens = maxTokens,
            reply = reply,
            onAttempt = logger(context, tag, systemPrompt, userMessage),
            onDelta = onDelta,
            failed = { id, bad -> if (bad) failedAt[id] = System.currentTimeMillis() else failedAt.remove(id) },
        )
    }

    /** 这一轮按什么顺序试:选的那个在最前(在链上才算),然后是设置里的顺序;刚失败过的挪到最后(顺序不变)。 */
    internal fun order(
        pick: ApiKeyStore.LlmProviderId?,
        chain: List<ApiKeyStore.LlmProviderId>,
        recentlyFailed: (ApiKeyStore.LlmProviderId) -> Boolean,
    ): List<ApiKeyStore.LlmProviderId> {
        val all = listOfNotNull(pick?.takeIf { it in chain }) + chain.filter { it != pick }
        return all.filterNot(recentlyFailed) + all.filter(recentlyFailed)
    }

    /**
     * [askPicked] 的本体(和设置的读取分开,便于测试)。
     * @param failed 一档出字之前不行了(true)或者答上了(false)
     */
    internal suspend fun runPicked(
        tries: List<ApiKeyStore.LlmProviderId>,
        systemPrompt: String,
        userMessage: String,
        rpmOf: (rlKey: String) -> Double,
        build: (ApiKeyStore.LlmProviderId) -> LLMProvider?,
        firstOutputMs: Long = FIRST_OUTPUT_MS,
        maxTokens: Int? = null,
        reply: ReplyLimits.Call? = null,
        onAttempt: Attempt = { _, _, _, _, _ -> },
        onDelta: (String) -> Unit = {},
        failed: (ApiKeyStore.LlmProviderId, Boolean) -> Unit = { _, _ -> },
    ): AacResult<Answered> {
        val gaveUp = ArrayList<ApiKeyStore.LlmProviderId>()
        var lastFailure: AacResult.Failure? = null
        for ((idx, id) in tries.withIndex()) {
            val rlKey = rlKey(id)
            com.jetzhu.aac.core.RateLimiter.configure(rlKey, rpmOf(rlKey))
            if (!com.jetzhu.aac.core.RateLimiter.tryAcquire(rlKey, false)) {
                Logger.i(TAG, "限速跳过 ${id.name}")
                continue
            }
            val provider = build(id) ?: continue
            val last = idx == tries.lastIndex
            val started = AtomicBoolean(false)
            val first = CompletableDeferred<Unit>()
            val startedAt = System.currentTimeMillis()
            // 提问和对话:自己的模型一次可能发两三个请求(去掉不收的字段再问、关了思考重问……),每个都记账(COST-1)
            val reported = AtomicInteger(0)
            // 出了字、还没报过的请求(掐掉时要补记的就是它);报过就清掉
            val pending = AtomicBoolean(false)
            val sent: NotesSent = { ok, chars, at, ms -> reported.incrementAndGet(); pending.set(false); onAttempt(id, ok, chars, at, ms) }
            val r: AacResult<String>? = try { coroutineScope {
                val job = async {
                    if (debugNoStream) provider.ask(systemPrompt, userMessage, null).also { r ->
                        if (r is AacResult.Success) { started.set(true); first.complete(Unit); onDelta(r.value) }
                    } else {
                        val delta: (String) -> Unit = { d ->
                            if (started.compareAndSet(false, true)) first.complete(Unit)
                            pending.set(true)
                            onDelta(d)
                        }
                        // 提问和对话:自己的模型按路和档定上限(云端几家的默认实现照旧走 askStreaming)
                        if (reply != null) provider.askQuestion(systemPrompt, userMessage, null, reply, sent, delta)
                        else provider.askStreaming(systemPrompt, userMessage, null, maxTokens, delta)
                    }
                }
                if (last || !provider.streams || firstOutputMs <= 0) return@coroutineScope job.await()
                val inTime = withTimeoutOrNull(firstOutputMs) { select<Unit> { first.onAwait {}; job.onAwait {} } } != null
                if (inTime) job.await() else { job.cancel(); null }
            } } catch (e: CancellationException) {
                // 调的人不要了(说的一轮流到一半看出来不是回答,ThreadEngine 掐掉的):正发着的那个请求还没报过,记一行(COST-1)。
                // 整条一次给的回复(不流式)是先报了才轮到掐的:已经有它那一行了,不再记
                if (pending.get() || reported.get() == 0) onAttempt(id, false, 0, startedAt, System.currentTimeMillis() - startedAt)
                throw e
            }
            val elapsed = System.currentTimeMillis() - startedAt
            if (r == null) {
                // 正发着的那一个被取消了:它还没报过,记一行
                onAttempt(id, false, 0, startedAt, elapsed)
                Logger.w(TAG, "${id.name} ${firstOutputMs / 1000} 秒没出第一个字,换下一档")
                lastFailure = AacResult.Failure(AacError.Unknown("${describeShort(id)} 没在 ${firstOutputMs / 1000} 秒内开始回答"))
                failed(id, true)
                gaveUp += id
                continue
            }
            // 没有一个个报的(云端几家;还没发就不行了):照以前整个记一次
            if (reported.get() == 0) onAttempt(id, r is AacResult.Success, (r as? AacResult.Success)?.value?.length ?: 0, startedAt, elapsed)
            when (r) {
                is AacResult.Success -> {
                    com.jetzhu.aac.core.RateLimiter.onResult(rlKey, success = true, is429 = false)
                    failed(id, false)
                    if (gaveUp.isNotEmpty()) Logger.i(TAG, "换到 ${id.name} 答上了(前面 ${gaveUp.size} 档不行)")
                    return AacResult.Success(Answered(r.value, id, gaveUp.toList()))
                }
                is AacResult.Failure -> {
                    val is429 = r.error.message?.contains("429") == true
                    com.jetzhu.aac.core.RateLimiter.onResult(rlKey, success = false, is429 = is429)
                    if (started.get()) {
                        // 已经出了字:不半路换,这一轮就是失败了
                        Logger.w(TAG, "${id.name} 答到一半失败了,不换")
                        return r
                    }
                    if (r.error.cause is QuestionCall.TimeUp) {
                        // 这次提问的时间用完了:不是这个模型的错,不记成失败过;换下一档也没有时间了
                        Logger.i(TAG, "${id.name}:这次提问的时间用完了,不换")
                        return r
                    }
                    Logger.w(TAG, "${id.name} 出字之前失败,换下一档: ${r.error.message}")
                    failed(id, true)
                    gaveUp += id
                    lastFailure = r
                }
            }
        }
        return lastFailure ?: AacResult.Failure(AacError.Unknown("LLM 全链路限速/失败"))
    }

    /**
     * 叫醒一档(CONV-9:进问答页时):发一个只要 1 个字的小请求,把路打开(直连、Tailscale)、把冷着的本地模型载入。
     * 不带任何记录;结果不管。只对自己的模型做(云端的没有"冷着"这回事,也不该白花一次调用)。
     */
    suspend fun warm(context: Context, id: ApiKeyStore.LlmProviderId) {
        if (!id.isOwnModel) return
        val provider = build(context, id, bulk = false) ?: return
        val startedAt = System.currentTimeMillis()
        val r = withTimeoutOrNull(30_000) { provider.askStreaming("", "ping", null, 1) {} }
        val ok = r is AacResult.Success
        logger(context, CallTag(CallTag.WARM), "", "ping")(id, ok, 0, startedAt, System.currentTimeMillis() - startedAt)
        Logger.i(TAG, "叫醒 ${id.name}:${if (ok) "好了" else "没应答"}(${System.currentTimeMillis() - startedAt} ms)")
    }

    /** 报错里用的短名字 */
    private fun describeShort(id: ApiKeyStore.LlmProviderId): String = id.name.lowercase()

    /**
     * 同 [ask],但只用 [only] 允许的那几档,并且告诉调用方是哪一档答的。
     * 写笔记用:「允许云端模型写笔记」关着时只用自己的模型(NOTE-13);笔记上要记下是谁写的。
     */
    suspend fun askDetailed(
        context: Context,
        systemPrompt: String,
        userMessage: String,
        bulk: Boolean = false,
        only: (ApiKeyStore.LlmProviderId) -> Boolean = { true },
        tag: CallTag = CallTag.UNTAGGED,
        forNotes: Boolean = false,
    ): AacResult<Answered> {
        val chain = ApiKeyStore.getLlmChain(context).filter(only)
        if (chain.isEmpty()) {
            return AacResult.Failure(AacError.Unknown("没有可以用的模型(请在设置里配置,并启用至少一档)"))
        }
        return runChainDetailed(
            chain, systemPrompt, userMessage, bulk,
            rpmOf = { ApiKeyStore.getRpm(context, it).toDouble() },
            build = { build(context, it, bulk) },
            onAttempt = logger(context, tag, systemPrompt, userMessage),
            forNotes = forNotes,
        )
    }

    /** 给人看 / 记到记录上的"这一档是谁":服务商 + 模型名。不含地址和 key。 */
    fun describe(context: Context, id: ApiKeyStore.LlmProviderId): String = when (id) {
        ApiKeyStore.LlmProviderId.CLAUDE -> "anthropic.claude/" + ApiKeyStore.getModel(context)
        ApiKeyStore.LlmProviderId.GEMINI -> "google.gemini/" + GeminiProvider.DEFAULT_MODEL
        ApiKeyStore.LlmProviderId.OPENROUTER -> "openrouter/" + ApiKeyStore.getOpenRouterModel(context)
        ApiKeyStore.LlmProviderId.LOCAL -> "local/" + (ApiKeyStore.getLocalLlm(context, id)?.model ?: "?")
        ApiKeyStore.LlmProviderId.LOCAL_2 -> "local2/" + (ApiKeyStore.getLocalLlm(context, id)?.model ?: "?")
    }

    /**
     * 兜底链本身:按顺序一档一档试,成功即返回;失败(连不上、超时、报错、限速)就试下一档。
     * 每一档自己都有时限(见各 provider 和 [com.jetzhu.aac.tailscale.TailscaleWake]),所以整条链不会卡在某一档上。
     * 和设置的读取分开,便于测试。
     */
    internal suspend fun runChain(
        chain: List<ApiKeyStore.LlmProviderId>,
        systemPrompt: String,
        userMessage: String,
        bulk: Boolean,
        rpmOf: (rlKey: String) -> Double,
        build: (ApiKeyStore.LlmProviderId) -> LLMProvider?,
        onAttempt: Attempt = { _, _, _, _, _ -> },
    ): AacResult<String> = when (val r = runChainDetailed(chain, systemPrompt, userMessage, bulk, rpmOf, build, onAttempt)) {
        is AacResult.Success -> AacResult.Success(r.value.text)
        is AacResult.Failure -> r
    }

    /**
     * [runChain] 的本体:多返回一个"是哪一档答的"。
     * @param forNotes 写笔记、日摘要:各档用 [LLMProvider.askForNotes](自己的模型带思考上限、用完了 token 关掉思考重问)
     */
    internal suspend fun runChainDetailed(
        chain: List<ApiKeyStore.LlmProviderId>,
        systemPrompt: String,
        userMessage: String,
        bulk: Boolean,
        rpmOf: (rlKey: String) -> Double,
        build: (ApiKeyStore.LlmProviderId) -> LLMProvider?,
        onAttempt: Attempt = { _, _, _, _, _ -> },
        forNotes: Boolean = false,
    ): AacResult<Answered> {
        var lastFailure: AacResult.Failure? = null
        for ((idx, id) in chain.withIndex()) {
            val rlKey = rlKey(id)
            // 用户手动 RPM(0=自动忽略)同步给限速器
            com.jetzhu.aac.core.RateLimiter.configure(rlKey, rpmOf(rlKey))
            // 限速:无令牌/冷却中(批量还需留交互余量)→ 直接跳过该档(省一次必撞 429 的往返)
            if (!com.jetzhu.aac.core.RateLimiter.tryAcquire(rlKey, bulk)) {
                Logger.i(TAG, "限速跳过 ${id.name}${if (bulk) "(批量留余量)" else ""}")
                continue
            }
            val provider = build(id) ?: continue
            if (idx > 0) Logger.i(TAG, "兜底 → 第${idx + 1}档 ${id.name}")
            val startedAt = System.currentTimeMillis()
            // 写笔记:自己的模型一次可能发两三个请求(去掉不收的字段再问、关了思考重问),每个都记账(COST-1)
            var reported = 0
            val r = if (forNotes) {
                provider.askForNotes(systemPrompt, userMessage) { ok, chars, at, ms -> reported++; onAttempt(id, ok, chars, at, ms) }
            } else {
                provider.ask(systemPrompt, userMessage)
            }
            // 没有一个个报的(问答;云端几家;还没发就不行了):照以前整个记一次
            if (reported == 0) {
                onAttempt(id, r is AacResult.Success, (r as? AacResult.Success)?.value?.length ?: 0, startedAt, System.currentTimeMillis() - startedAt)
            }
            when (r) {
                is AacResult.Success -> {
                    com.jetzhu.aac.core.RateLimiter.onResult(rlKey, success = true, is429 = false)
                    if (idx > 0) Logger.i(TAG, "兜底命中 ${id.name}")
                    return AacResult.Success(Answered(r.value, id))
                }
                is AacResult.Failure -> {
                    val is429 = r.error.message?.contains("429") == true
                    com.jetzhu.aac.core.RateLimiter.onResult(rlKey, success = false, is429 = is429)
                    Logger.w(TAG, "${id.name} 失败,尝试下一档: ${r.error.message}")
                    lastFailure = r
                }
            }
        }
        return lastFailure ?: AacResult.Failure(AacError.Unknown("LLM 全链路限速/失败"))
    }

    /** 是否至少有一档可用(有 key + 启用)。供 UI 判断是否提示用户配置。 */
    fun hasAnyProvider(context: Context): Boolean = ApiKeyStore.getLlmChain(context).isNotEmpty()

    /** 供应商 → RateLimiter key(Gemini 文本与音频共用 google 项目额度,同桶 "gemini")。 */
    private fun rlKey(id: ApiKeyStore.LlmProviderId): String = when (id) {
        ApiKeyStore.LlmProviderId.CLAUDE -> "claude"
        ApiKeyStore.LlmProviderId.GEMINI -> "gemini"
        ApiKeyStore.LlmProviderId.OPENROUTER -> "openrouter"
        ApiKeyStore.LlmProviderId.LOCAL -> "local"
        ApiKeyStore.LlmProviderId.LOCAL_2 -> "local2"
    }

    /** 用对应的 key 构造 provider;无 key 返回 null(由调用方跳过)。 */
    private fun build(context: Context, id: ApiKeyStore.LlmProviderId, bulk: Boolean): LLMProvider? = when (id) {
        ApiKeyStore.LlmProviderId.CLAUDE ->
            ApiKeyStore.getApiKey(context)?.let { ClaudeProvider(it, ApiKeyStore.getModel(context)) }
        ApiKeyStore.LlmProviderId.GEMINI ->
            ApiKeyStore.getGeminiKey(context)?.let { GeminiProvider(it) }
        ApiKeyStore.LlmProviderId.OPENROUTER ->
            ApiKeyStore.getOpenRouterKey(context)?.let {
                OpenRouterProvider(it, ApiKeyStore.getOpenRouterModel(context))
            }
        ApiKeyStore.LlmProviderId.LOCAL, ApiKeyStore.LlmProviderId.LOCAL_2 ->
            ApiKeyStore.getLocalLlm(context, id)?.let {
                // 调用前先确认连得上(有时限);地址在 Tailscale 里而 Tailscale 没连着时先请它连接
                LocalLlmProvider.from(context, it, interactive = !bulk, wakeTailscale = ApiKeyStore.getTailscaleWake(context))
            }
    }
}
