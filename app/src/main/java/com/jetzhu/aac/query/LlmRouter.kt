package com.jetzhu.aac.query

import android.content.Context
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger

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

    /** 一次答复,和答的是链上的哪一档。 */
    data class Answered(val text: String, val provider: ApiKeyStore.LlmProviderId)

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

    /** [runChain] 的本体:多返回一个"是哪一档答的"。 */
    internal suspend fun runChainDetailed(
        chain: List<ApiKeyStore.LlmProviderId>,
        systemPrompt: String,
        userMessage: String,
        bulk: Boolean,
        rpmOf: (rlKey: String) -> Double,
        build: (ApiKeyStore.LlmProviderId) -> LLMProvider?,
        onAttempt: Attempt = { _, _, _, _, _ -> },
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
            val r = provider.ask(systemPrompt, userMessage)
            onAttempt(id, r is AacResult.Success, (r as? AacResult.Success)?.value?.length ?: 0, startedAt, System.currentTimeMillis() - startedAt)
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
