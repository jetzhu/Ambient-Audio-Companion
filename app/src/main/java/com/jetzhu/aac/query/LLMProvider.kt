package com.jetzhu.aac.query

import com.jetzhu.aac.core.AacResult

/**
 * LLM 提供者抽象。
 *
 * 主实现(v0.1):[ClaudeProvider] — Anthropic Messages API
 * 后续可扩展:
 * - OpenAIProvider(用户自带 OpenAI key)
 * - LocalLlamaProvider(端侧 ggml 推理,Step 6+)
 */
interface LLMProvider {

    /** Provider 标识(日志用) */
    val name: String

    /**
     * 单轮问答。
     * @param systemPrompt 系统角色提示(身份、规则、上下文资料等)
     * @param userMessage 用户消息
     * @param model null = 用 Provider 的默认 model
     */
    suspend fun ask(
        systemPrompt: String,
        userMessage: String,
        model: String? = null,
    ): AacResult<String>

    /**
     * 会不会一边生成一边交回来([askStreaming] 里的 onDelta 在第一个字出来时就调用)。
     * 不会的(云端三家,C9 之前)在整段回答回来时一次交出;兜底链据此决定"几秒没出第一个字就换"对它起不起作用。
     */
    val streams: Boolean get() = false

    /**
     * 同 [ask],但回答一块一块地交给 [onDelta](可能在任何线程上调用),最后返回整段。
     * 默认实现:等 [ask] 回来,一次交出。
     * @param maxTokens null = provider 自己的上限;叫醒模型用的小请求给 1
     */
    suspend fun askStreaming(
        systemPrompt: String,
        userMessage: String,
        model: String? = null,
        maxTokens: Int? = null,
        onDelta: (String) -> Unit,
    ): AacResult<String> = ask(systemPrompt, userMessage, model).also { r ->
        if (r is AacResult.Success && r.value.isNotEmpty()) onDelta(r.value)
    }
}
