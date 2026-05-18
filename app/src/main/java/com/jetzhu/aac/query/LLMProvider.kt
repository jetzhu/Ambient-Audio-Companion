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
}
