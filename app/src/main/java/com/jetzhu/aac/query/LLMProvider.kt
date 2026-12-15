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
/** 写笔记的一个请求发出去了(COST-1 记账用):答成了没有、答复多少字、什么时候发的、用了多久(毫秒) */
typealias NotesSent = (ok: Boolean, replyChars: Int, startedAt: Long, elapsedMs: Long) -> Unit

/** 不记账 */
val NO_REPORT: NotesSent = { _, _, _, _ -> }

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
     * 写笔记、日摘要用的(NOTE-11):答复长、不用流式、可以多等一会儿。
     * 自己的模型([LocalLlmProvider]、[LinkLlmProvider])在这里用大一些的 max_tokens、带思考上限,
     * 用完了 token 关掉思考重问一次(见 [NotesCall]);云端几家照 [ask]。
     * @param onSent 真的发出去的每一个请求都报一次(COST-1:一次笔记调用里可能发了两三个请求);
     *   一个都没报的(云端几家、还没发就不行了),由兜底链照以前记一次
     */
    suspend fun askForNotes(systemPrompt: String, userMessage: String, onSent: NotesSent = NO_REPORT): AacResult<String> =
        ask(systemPrompt, userMessage)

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

    /**
     * 提问和对话的一次模型调用(2026-12-13):同 [askStreaming],另外告诉 provider 这是哪一路(打字 / 对话)、哪一档(普通 / 难)、
     * 这次提问还剩多少时间。自己的模型([LocalLlmProvider]、[LinkLlmProvider])照 [ReplyLimits] 的表定 max_tokens、思考上限、
     * 等多久,用完了 token 关掉思考重问一次(见 [QuestionCall]);云端几家不管这些,照旧 [askStreaming](4096)。
     * @param onSent 自己的模型一次可能发两三个请求(去掉不收的字段再问、关了思考重问……):每发一个报一次(记账,COST-1)。
     *   一个都没报的(云端几家),由调用方照以前整个记一次
     */
    suspend fun askQuestion(
        systemPrompt: String,
        userMessage: String,
        model: String? = null,
        reply: ReplyLimits.Call,
        onSent: NotesSent = NO_REPORT,
        onDelta: (String) -> Unit,
    ): AacResult<String> = askStreaming(systemPrompt, userMessage, model, null, onDelta)
}
