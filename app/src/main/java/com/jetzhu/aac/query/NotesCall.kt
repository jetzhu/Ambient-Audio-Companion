package com.jetzhu.aac.query

import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import java.util.concurrent.ConcurrentHashMap

/**
 * 写笔记、日摘要问**自己的模型**(走地址 [LocalLlmProvider] 和走直连 [LinkLlmProvider] 共用;NOTE-11)。
 * 和电脑上的 companion/aac_companion/notesworker.py 是同一套做法:
 *
 * - **会思考的模型**(如 vLLM 上的 ornith-35b:思考在 message.reasoning,答复在 message.content)不加限制时常把
 *   max_tokens 全花在思考上,答复是空的、finish_reason 是 length。所以这里 max_tokens 是 [MAX_TOKENS],
 *   并带 `thinking_token_budget`([THINKING_BUDGET])。
 * - **还是用完了 token**(finish_reason 是 length:答复是空的或者被截断了):带
 *   `"chat_template_kwargs": {"enable_thinking": false}` 关掉思考再问一次。关了还是用完了,算失败,
 *   原因写 [RAN_OUT](不是"返回无 message content"),笔记生成器照它记账。
 *   这里不读笔记,所以和电脑不完全一样:电脑只在读不出一条答复时重问、第二次用完了但读得出的照写;
 *   这里只要 finish_reason 是 length 就重问,第二次还是 length 就算失败(被截断的 JSON 本来也读不出)。
 * - **模型服务不认这些字段**(回 400 / 422):去掉再问一次;去掉之后问成了,就记住(按地址,App 活着的时候)以后不再带。
 *   去掉还是不行就不记(400 也可能是别的原因,比如提示太长)。关思考的开关被拒过之后,用完了 token 就直接算失败,不再重问。
 * - **模型服务收下了却不理**(vLLM 对不认识的字段就是这样,回 200):带了思考上限,答复却空着就用完了 token、生成的比上限多出一截
 *   → 上限不起作用,记住,以后不带、第一次问用 [FALLBACK_MAX_TOKENS](同以前);关了思考重问,答复里却还有思考、
 *   或者还是空着用完了 token → 开关不起作用,记住,以后用完了 token 不再重问。
 * - 真的发出去的每一个请求都经 onSent 报一次(COST-1 记账:一次笔记调用里可能发了两三个)。
 *
 * 日志和失败原因里只有码、数目和用时,没有转写和答复的内容,也不带模型服务报错的正文。
 * 问答和对话不走这里:它们流式、等不得,用 [QuestionCall](同样的字段和重问规则,上限按 [ReplyLimits] 分路分档);
 * "这个模型服务不收 / 不理哪些字段"两边记在一起(同一个模型服务)。
 */
internal object NotesCall {
    private const val TAG = "NotesCall"

    /** 写笔记、日摘要的 max_tokens(同电脑 AAC_COMPANION_NOTES_MAX_TOKENS 的默认值) */
    const val MAX_TOKENS = 8192

    /** 思考上限不起作用(模型服务不收或者不理)时第一次问用的 max_tokens:同以前,别让思考个没完的请求白跑两倍久 */
    const val FALLBACK_MAX_TOKENS = 4096

    /** 思考最多花多少 token(同电脑 AAC_COMPANION_NOTES_THINKING_BUDGET 的默认值)。实测 ornith-35b 上一段 520 行的转写约 20 秒 */
    const val THINKING_BUDGET = 3000

    /** 答复空着、生成的比思考上限多出这么多还多:上限没起作用(起作用时思考到上限就收尾作答) */
    internal const val BUDGET_SLACK = 512

    const val BUDGET_FIELD = "thinking_token_budget"
    const val SWITCH_FIELD = "chat_template_kwargs"

    /** 失败原因:关了思考重问还是把 token 用完了 */
    const val RAN_OUT = "本地 LLM 答复用完了 token(length)"

    /** 失败原因:用完了 token,而这个模型服务关不了思考(不收或者不理那个开关) */
    const val RAN_OUT_NO_SWITCH = "本地 LLM 答复用完了 token(length;关不了思考)"

    /** 模型服务不收请求里的某个字段时常回的码(vLLM 400,用 pydantic 严格校验的 422) */
    internal val REJECTED_CODES = setOf(400, 422)

    /** 每个地址(或者直连)不收或者不理的字段 */
    private val rejected = ConcurrentHashMap<String, MutableSet<String>>()

    /** 发一次请求的结果:收到了应答(任何状态码),或者没发成(连不上等,原样交回去) */
    sealed interface Sent {
        class Answer(val status: Int, val body: String) : Sent
        class Failed(val failure: AacResult.Failure) : Sent
    }

    /**
     * @param where 这个模型服务是谁(地址的 "主机:端口",直连写 "link"),记"不收哪些字段"用
     * @param onSent 每发出一个请求报一次(记账)
     * @param send 发一个请求体,等应答收齐
     */
    suspend fun ask(
        where: String, model: String, systemPrompt: String, userMessage: String, onSent: NotesSent = NO_REPORT,
        send: suspend (body: String) -> Sent,
    ): AacResult<String> {
        val budgetSent = !isRejected(where, BUDGET_FIELD)
        val firstMax = if (budgetSent) MAX_TOKENS else FALLBACK_MAX_TOKENS
        val first = when (val r = once(where, model, systemPrompt, userMessage, thinkingOff = false, firstMax, onSent, send)) {
            is AacResult.Success -> r.value
            is AacResult.Failure -> return r
        }
        if (first.finish != "length") {
            return first.content?.let { AacResult.Success(it) } ?: AacResult.Failure(AacError.Unknown("本地 LLM 返回无 message content"))
        }
        if (budgetSent && !isRejected(where, BUDGET_FIELD) && noAnswer(first.content) &&
            (first.completionTokens ?: firstMax) > THINKING_BUDGET + BUDGET_SLACK
        ) {
            ignored(where, BUDGET_FIELD, "答复空着就用完了 token,生成的比思考上限多")
        }
        if (isRejected(where, SWITCH_FIELD)) return AacResult.Failure(AacError.Unknown(RAN_OUT_NO_SWITCH))
        val again = when (val r = once(where, model, systemPrompt, userMessage, thinkingOff = true, MAX_TOKENS, onSent, send)) {
            is AacResult.Success -> r.value
            is AacResult.Failure -> return r
        }
        if (!isRejected(where, SWITCH_FIELD)) {
            when {
                showsThinking(again) -> ignored(where, SWITCH_FIELD, "关了思考还在思考")
                again.finish == "length" && noAnswer(again.content) -> ignored(where, SWITCH_FIELD, "关了思考答复还是空着用完了 token")
            }
        }
        return when {
            again.finish == "length" -> AacResult.Failure(AacError.Unknown(RAN_OUT))
            again.content == null -> AacResult.Failure(AacError.Unknown("本地 LLM 返回无 message content"))
            else -> AacResult.Success(again.content)
        }
    }

    /** 问一次:回 400 / 422 而请求里带了额外字段时去掉再问一次。每发一个请求经 [onSent] 报一次。 */
    private suspend fun once(
        where: String, model: String, systemPrompt: String, userMessage: String, thinkingOff: Boolean, maxTokens: Int,
        onSent: NotesSent, send: suspend (body: String) -> Sent,
    ): AacResult<LocalChat.Completion> {
        val budget = if (!thinkingOff && !isRejected(where, BUDGET_FIELD)) THINKING_BUDGET else null
        val extra = listOfNotNull(BUDGET_FIELD.takeIf { budget != null }, SWITCH_FIELD.takeIf { thinkingOff })
        var t0 = System.currentTimeMillis()
        fun failed() = onSent(false, 0, t0, System.currentTimeMillis() - t0)
        var answer = when (val s = send(LocalChat.requestBody(model, maxTokens, systemPrompt, userMessage, thinkingBudget = budget, thinkingOff = thinkingOff))) {
            is Sent.Failed -> { failed(); return s.failure }
            is Sent.Answer -> s
        }
        if (answer.status in REJECTED_CODES && extra.isNotEmpty()) {
            failed()
            Logger.i(TAG, "模型服务回 ${answer.status},去掉 ${extra.joinToString("、")} 再问一次")
            t0 = System.currentTimeMillis()
            answer = when (val s = send(LocalChat.requestBody(model, maxTokens, systemPrompt, userMessage))) {
                is Sent.Failed -> { failed(); return s.failure }
                is Sent.Answer -> s
            }
            if (answer.status in 200..299) remember(where, extra)
        }
        // 报错的正文不要:里面可能带着请求的内容
        if (answer.status !in 200..299) {
            failed()
            return AacResult.Failure(AacError.Unknown("本地 LLM ${answer.status}"))
        }
        val c = try {
            LocalChat.completion(answer.body)
        } catch (e: Exception) {
            failed()
            return AacResult.Failure(AacError.Unknown("本地 LLM 的应答看不懂", e))
        }
        val ms = System.currentTimeMillis() - t0
        onSent(c.finish != "length" && c.content != null, c.content?.length ?: 0, t0, ms)
        Logger.i(
            TAG,
            "写笔记调用${if (thinkingOff) "(关了思考重问)" else ""}:结束原因 ${c.finish ?: "无"},提示 ${c.promptTokens ?: "?"} / 生成 ${c.completionTokens ?: "?"} token," +
                "$ms ms,答复 ${c.content?.length ?: 0} 字、思考 ${c.reasoningChars} 字",
        )
        return AacResult.Success(c)
    }

    /** 没解析思考的模型服务把思考写在答复里(<think>……</think>):返回里面那段;不是这样开头的返回 null */
    private fun thinkPart(content: String?): String? {
        val t = content?.trimStart() ?: return null
        if (!t.startsWith("<think>")) return null
        return t.removePrefix("<think>").substringBefore("</think>")
    }

    /** 答复是空的(或者只有一段没写完的 <think>) */
    private fun noAnswer(content: String?): Boolean =
        content == null || (thinkPart(content) != null && "</think>" !in content)

    /** 答复带着思考(reasoning 里有字,或者答复以不空的 <think> 开头) */
    private fun showsThinking(c: LocalChat.Completion): Boolean =
        c.reasoningChars > 0 || thinkPart(c.content)?.isNotBlank() == true

    /** 模型服务不收这几个字段(回 400 / 422):记住,以后不再带(App 活着的时候;提问那一套也用) */
    internal fun remember(where: String, fields: Collection<String>) {
        rejected.getOrPut(where) { ConcurrentHashMap.newKeySet() }.addAll(fields)
        Logger.i(TAG, "以后不再带 ${fields.joinToString("、")}(模型服务不收)")
    }

    /** 模型服务收下了这个字段却不理(回 200):记住,以后不再带(App 活着的时候;提问那一套也用) */
    internal fun ignored(where: String, field: String, why: String) {
        rejected.getOrPut(where) { ConcurrentHashMap.newKeySet() }.add(field)
        Logger.i(TAG, "模型服务不理 $field($why),以后不再带")
    }

    internal fun isRejected(where: String, field: String): Boolean = rejected[where]?.contains(field) == true

    /** 只给测试用:忘掉记下的"不收哪些字段" */
    internal fun forgetRejected() = rejected.clear()
}
