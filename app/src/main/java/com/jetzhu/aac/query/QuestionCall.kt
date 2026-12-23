package com.jetzhu.aac.query

import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import java.util.concurrent.ConcurrentHashMap

/**
 * 提问和对话问**自己的模型**(走地址 [LocalLlmProvider] 和走直连 [LinkLlmProvider] 共用;2026-12-13)。
 * 和写笔记([NotesCall])、电脑上的 notesworker.py `ask_call` 是同一套做法,只是这里流式、上限按 [ReplyLimits] 分路分档:
 *
 * - max_tokens 和思考上限(`thinking_token_budget`)查 [ReplyLimits] 的表,再按模型的上下文长度收一下([ReplyLimits.clamp])。
 * - **模型服务不收思考上限**(回 400 / 422):去掉再问一次,问成了就记住(按地址,和写笔记记在一起)以后不再带。
 * - **收下了却不理**:报了思考的 token 数而且比上限多 512 以上;没报时,答复空着就用完了 token 而生成的比上限多 512 以上、
 *   或者"生成的 − 答复的字数"比上限多 512 以上;流式又没报 token 数时,看思考的块数(一块至少一个 token,只会少算)。
 *   看出来以后不再带,max_tokens 收到"思考上限 + 4096"。
 * - **答复空着就用完了 token**(结束原因 length,而且还没收到任何答复的字):关掉思考、同样的 max_tokens 再问**一次**。
 *   答复已经开始流出来了就不重问(对话可能已经念出来了)。开关被拒过或者不理时不重问;剩下的时间不到 10 秒不重问;
 *   关了思考重问被回 400 / 422:记住关不了,不去掉开关再问(那只是把同一个问题再问一遍)。还是空的 → 失败 [THOUGHT_TOO_LONG]。
 * - 流式应答有思考、正常结束却没有答复的字(vLLM 遇到模型写 <tool_call> 时会这样):同一个请求不流式再问一次(以前就这样)。
 * - **不让思考的一轮**([ReplyLimits.Call.thinking] = false,说话的对话平时这样,2026-12-23):第一次就关着思考问、不带思考上限。
 *   模型服务不收这个开关(回 400 / 422):去掉再问一次,问成了就记住,以后这样的一轮照平常的路(带思考上限)。
 *   收下了却还在思考:记住不理。一个答复的字都没有:照平常的路再问一次(剩下的时间不到 10 秒不问)。
 *   为什么:思考被上限掐断时,模型有时把没想完的接着写进答复(一大段英文),对话会把它念出来;实测关着思考没有这种事,也快。
 * - **等多久**:等第一个 token [ReplyLimits.firstTokenMs](表里的 firstTokenS 含排队,再加按慢机器读完提示的时间),
 *   一次调用 [ReplyLimits.Limits.callS],也不超过这次提问剩下的时间;重问和第一次问共用这一次调用的时间。
 * - **这次提问的时间用完了**:失败原因 [OUT_OF_TIME],cause 是 [TimeUp]。兜底链据此不把这个模型记成坏了、也不换下一档
 *   (不是模型的错)。时限因为提问剩下的时间被缩短、到点还没等到应答,也算这一种。
 * - **放不下**(上下文长度不知道,按 131072 收的):模型服务回 400、报错里说了真的上下文长度([ReplyLimits.contextLimitIn])→
 *   记住(按模型服务,App 活着的时候),按它收一收再问一次;不去掉思考上限再问(那不是字段的事)。
 * - **记账**(COST-1):真的发出去的每一个请求都经 onSent 报一次(去掉字段再问、关了思考重问、不流式重问、放不下再问都算)。
 *
 * 每发一个请求记一行日志:哪一路哪一档、max_tokens、思考上限、结束原因、token 数(知道的话)、用时、答复和思考的字数。
 * 日志和失败原因里没有问题、材料、思考和答复的内容,也不带模型服务报错的正文(流里报的错也只说"模型报了错")。
 */
internal object QuestionCall {
    private const val TAG = "QuestionCall"

    /** 失败原因:答复空着就用完了 token,关了思考也没答出来(或者关不了思考、来不及重问);和电脑上的一样 */
    const val THOUGHT_TOO_LONG = "模型想得太久,没来得及回答"

    /** 失败原因:这次提问的时间用完了(和电脑上的一样);cause 是 [TimeUp] */
    const val OUT_OF_TIME = "这次提问的时间用完了"

    /** 失败原因:这一次调用的时间用完了(提问还有时间,是模型慢) */
    const val CALL_OUT_OF_TIME = "模型这一次太久没答完"

    /** 剩下的时间不到这么多就不再关了思考重问(同电脑 MIN_RETRY_S) */
    const val MIN_RETRY_MS = 10_000L

    /** 一次调用最少给这么多时间,不到就算时间用完了 */
    private const val MIN_CALL_MS = 1_000L

    /** 没问成时离时限只差这么多以内:算时限到了(计时器和钟差一点) */
    private const val DEADLINE_SLACK_MS = 500L

    /** 失败的 cause:这次提问的时间用完了。不是模型的错:兜底链不把它记成坏了,也不换下一档 */
    class TimeUp : Exception(OUT_OF_TIME)

    /** 发一次请求的结果:收到了应答(任何状态码;2xx 时正文已经全部喂进了给的 [ChatStream]),或者没发成(原样交回去) */
    sealed interface Sent {
        /** @param contextLimit 非 2xx 时报错里说的上下文长度([ReplyLimits.contextLimitIn]:只取这个数,正文不留);没有为 null */
        class Answer(val status: Int, val contextLimit: Int? = null) : Sent
        class Failed(val failure: AacResult.Failure) : Sent
    }

    /**
     * 发一个请求:请求体、收应答的 [ChatStream](只在 2xx 时喂)、等第一个字节最多多久、整个请求最多多久(毫秒)。
     * 不流式的请求 firstByteMs 等于 callMs(整段要等生成完才来)。
     */
    fun interface Transport {
        suspend fun send(body: String, sink: ChatStream, firstByteMs: Long, callMs: Long): Sent
    }

    /** 模型服务因为放不下回 400 时报的上下文长度(按 where 记;App 活着的时候) */
    private val learnedContext = ConcurrentHashMap<String, Int>()

    /** 记下的上下文长度;没有为 null */
    internal fun learnedContext(where: String): Int? = learnedContext[where]

    /** 测试用 */
    internal fun forgetContexts() = learnedContext.clear()

    /** 一次请求问下来的样子(只有数) */
    private class Got(val stream: ChatStream, val answer: String?) {
        val noAnswer: Boolean get() = stream.answerChars == 0
        val ranOut: Boolean get() = stream.finishReason == "length"
        val showsThinking: Boolean get() = stream.thinkingChunkCount > 0 || stream.thinkingCharCount > 0 || stream.answerStartsWithThink
    }

    /** 这一次用多大的 max_tokens、思考上限是多少(收过的)、带不带 */
    private class Plan(val maxTokens: Int, val budget: Int?, val useBudget: Boolean)

    /**
     * @param where 这个模型服务是谁(地址的 "主机:端口",直连写 "link"),记"不收哪些字段"、上下文长度用(和 [NotesCall] 共用)
     * @param maxModelLen 模型的上下文长度;不知道写 null(用记下的,再没有按 [ReplyLimits.DEFAULT_MAX_MODEL_LEN])
     * @param onDelta 答复一块一块地交出(和 askStreaming 一样:收到第一块时先给一次 "")
     * @param onSent 每发出一个请求报一次(记账)
     */
    suspend fun ask(
        where: String, model: String, systemPrompt: String, userMessage: String, call: ReplyLimits.Call,
        onDelta: (String) -> Unit, maxModelLen: Int? = null, onSent: NotesSent = NO_REPORT,
        now: () -> Long = System::currentTimeMillis, transport: Transport,
    ): AacResult<String> {
        val t0 = now()
        val lim = call.limits
        val left = call.questionLeftMs ?: Long.MAX_VALUE
        if (left < MIN_CALL_MS) {
            Logger.w(TAG, "${call.tierName}:这次提问的时间用完了,不再问模型")
            return timeUp()
        }
        // 这一次调用(含重问)最晚到什么时候;比表里的短 = 被这次提问剩下的时间缩短了
        val questionBound = left < lim.callS * 1000L
        val callEnd = t0 + minOf(lim.callS * 1000L, left)
        val promptChars = ReplyLimits.textChars(systemPrompt) + ReplyLimits.textChars(userMessage)
        val firstTokenMs = ReplyLimits.firstTokenMs(lim, promptChars)

        fun plan(mml: Int?): Plan {
            val (clamped, budget) = ReplyLimits.clamp(lim.maxTokens, lim.thinkingBudget, promptChars, mml)
            val useBudget = budget != null && !NotesCall.isRejected(where, NotesCall.BUDGET_FIELD)
            // 思考上限不起作用(以前看出来过):别让一个思考个没完的请求占满整个 max_tokens
            val maxTokens = if (budget != null && !useBudget) {
                minOf(clamped, maxOf(ReplyLimits.MIN_MAX_TOKENS, budget + ReplyLimits.NO_BUDGET_ANSWER_ROOM))
            } else clamped
            return Plan(maxTokens, budget, useBudget)
        }
        var p = plan(maxModelLen ?: learnedContext[where])
        var resized = false

        suspend fun once(stream: Boolean, withBudget: Boolean, thinkingOff: Boolean, retryBare: Boolean, label: String): AacResult<Got> {
            fun attempt() = Attempt(
                where, model, systemPrompt, userMessage, p.maxTokens, stream,
                if (withBudget && p.useBudget && !NotesCall.isRejected(where, NotesCall.BUDGET_FIELD)) p.budget else null,
                thinkingOff, retryBare, "${call.tierName}$label", firstTokenMs, callEnd, questionBound,
                onDelta, onSent, now, transport,
            )
            val a = attempt()
            val r = a.run()
            val limit = a.contextLimit ?: return r
            // 放不下:记住真的上下文长度,按它收一收再问一次(一次提问里只一次)
            learnedContext[where] = limit
            val q = plan(limit)
            if (resized || q.maxTokens >= p.maxTokens) return r
            resized = true
            Logger.i(TAG, "${call.tierName}$label:模型服务说放不下(上下文 $limit),max_tokens ${p.maxTokens} → ${q.maxTokens} 再问一次")
            p = q
            return attempt().run()
        }

        // 不让思考的一轮(说话的对话平时这样,[ReplyLimits.Call.thinking]):先关着思考问。
        // 模型服务关不了思考(以前拒过、或者收下不理)就照平常的路问
        if (!call.thinking && !NotesCall.isRejected(where, NotesCall.SWITCH_FIELD)) {
            val quiet = when (val r = once(stream = true, withBudget = false, thinkingOff = true, retryBare = true, "")) {
                is AacResult.Success -> r.value
                is AacResult.Failure -> return r
            }
            if (quiet.showsThinking && !NotesCall.isRejected(where, NotesCall.SWITCH_FIELD)) {
                NotesCall.ignored(where, NotesCall.SWITCH_FIELD, "关了思考还在思考")
            }
            quiet.answer?.let { return AacResult.Success(it) }
            // 流出来的全是空白:不是答复,也不重问(已经交出去过)
            if (!quiet.noAnswer) return fail("本地 LLM:${quiet.stream.whyCounts}")
            // 一个答复的字都没有(模型写的东西被服务吞掉了,或者不理开关、想到用完了 token):照平常的路(带思考上限)再问一次
            if (callEnd - now() < MIN_RETRY_MS) {
                Logger.i(TAG, "${call.tierName}:关着思考没有答复,剩下的时间不够再问一次")
                return fail(if (quiet.ranOut) THOUGHT_TOO_LONG else "本地 LLM:${quiet.stream.whyCounts}")
            }
            Logger.i(TAG, "${call.tierName}:关着思考没有答复,照平常的路(带思考上限)再问一次")
        }

        val first = when (val r = once(stream = true, withBudget = true, thinkingOff = false, retryBare = true, "")) {
            is AacResult.Success -> r.value
            is AacResult.Failure -> return r
        }
        val budget = p.budget
        if (p.useBudget && budget != null && !NotesCall.isRejected(where, NotesCall.BUDGET_FIELD) && ranPast(first, budget, p.maxTokens)) {
            NotesCall.ignored(where, NotesCall.BUDGET_FIELD, "思考比上限多出一截")
        }
        first.answer?.let { return AacResult.Success(it) }
        if (!first.noAnswer) {
            // 流出来的全是空白:不是答复,也不重问(已经交出去过)
            return fail("本地 LLM:${first.stream.whyCounts}")
        }
        if (first.ranOut) {
            if (NotesCall.isRejected(where, NotesCall.SWITCH_FIELD)) {
                Logger.i(TAG, "${call.tierName}:答复空着就用完了 token,模型服务关不了思考,不再重问")
                return fail(THOUGHT_TOO_LONG)
            }
            if (callEnd - now() < MIN_RETRY_MS) {
                Logger.i(TAG, "${call.tierName}:答复空着就用完了 token,剩下的时间不够再问一次")
                return fail(THOUGHT_TOO_LONG)
            }
            val again = when (val r = once(stream = true, withBudget = false, thinkingOff = true, retryBare = false, "(关了思考重问)")) {
                is AacResult.Success -> r.value
                is AacResult.Failure -> return r
            }
            if (!NotesCall.isRejected(where, NotesCall.SWITCH_FIELD)) {
                when {
                    again.showsThinking -> NotesCall.ignored(where, NotesCall.SWITCH_FIELD, "关了思考还在思考")
                    again.ranOut && again.noAnswer -> NotesCall.ignored(where, NotesCall.SWITCH_FIELD, "关了思考答复还是空着用完了 token")
                }
            }
            return again.answer?.let { AacResult.Success(it) } ?: fail(THOUGHT_TOO_LONG)
        }
        if (first.stream.lostAnswer) {
            // 有的服务流式时会把思考之后的回答整个丢掉(vLLM 遇到模型写 <tool_call> 时):还没给人看过任何字,同一个请求不流式再问一次
            Logger.w(TAG, "${call.tierName}:流式应答只有思考、没有回答文字,不流式再问一次")
            if (callEnd - now() < MIN_CALL_MS) return outOfTime(questionBound)
            val whole = when (val r = once(stream = false, withBudget = true, thinkingOff = false, retryBare = true, "(不流式重问)")) {
                is AacResult.Success -> r.value
                is AacResult.Failure -> return r
            }
            whole.answer?.let { return AacResult.Success(it) }
            return fail(if (whole.ranOut) THOUGHT_TOO_LONG else "本地 LLM:${whole.stream.whyCounts}")
        }
        return fail("本地 LLM:${first.stream.whyCounts}")
    }

    /**
     * 带了思考上限,思考却明显比上限多(上限不起作用)。同电脑的 `_ran_past`;
     * 流式又没报 token 数时多一条:有思考的块数比上限多 [NotesCall.BUDGET_SLACK] 以上(一块至少一个 token)。
     */
    private fun ranPast(g: Got, budget: Int, maxTokens: Int): Boolean {
        val limit = budget + NotesCall.BUDGET_SLACK
        val u = g.stream.reported
        u?.reasoningTokens?.let { return it > limit }
        val ctok = u?.completionTokens
        if (g.ranOut && g.noAnswer) return (ctok ?: maxTokens) > limit
        if (ctok != null) return ctok - g.stream.answerChars > limit
        return g.stream.thinkingChunkCount > limit
    }

    private fun fail(why: String) = AacResult.Failure(AacError.Unknown(why))

    /** 这次提问的时间用完了:带 [TimeUp] */
    private fun timeUp() = AacResult.Failure(AacError.Unknown(OUT_OF_TIME, TimeUp()))

    /** 时间用完了:这一次调用的时限是被提问剩下的时间缩短的 → 提问的时间用完了;不然是模型这一次太慢 */
    private fun outOfTime(questionBound: Boolean) = if (questionBound) timeUp() else fail(CALL_OUT_OF_TIME)

    /** 问一次(回 400 / 422 而请求里带了额外字段时,照 retryBare 去掉再问一次或者记住不收)。 */
    private class Attempt(
        val where: String, val model: String, val system: String, val user: String, val maxTokens: Int,
        val stream: Boolean, val budget: Int?, val thinkingOff: Boolean, val retryBare: Boolean, val what: String,
        val firstTokenMs: Long, val callEnd: Long, val questionBound: Boolean,
        val onDelta: (String) -> Unit, val onSent: NotesSent, val now: () -> Long, val transport: Transport,
    ) {
        /** 模型服务回 400 说放不下时报的上下文长度;没有为 null */
        var contextLimit: Int? = null
            private set

        suspend fun run(): AacResult<Got> {
            val extra = listOfNotNull(NotesCall.BUDGET_FIELD.takeIf { budget != null }, NotesCall.SWITCH_FIELD.takeIf { thinkingOff })
            var r = post(LocalChat.requestBody(model, maxTokens, system, user, stream, budget, thinkingOff), budget, thinkingOff)
            if (r is Posted.Status && r.status == 400 && r.contextLimit != null) {
                // 放不下:不是字段的事,别去掉字段再问;由 ask 按真的上下文长度收一收再问
                contextLimit = r.contextLimit
                return fail("本地 LLM 400(放不下)")
            }
            if (r is Posted.Status && r.status in NotesCall.REJECTED_CODES && extra.isNotEmpty()) {
                if (!retryBare) {
                    // 关了思考重问:同样的提示刚刚问成过,回 400 / 422 只能是这个开关的事
                    Logger.i(TAG, "$what:模型服务回 ${r.status},以后不再带 ${extra.joinToString("、")}")
                    NotesCall.remember(where, extra)
                    return fail("本地 LLM ${r.status}")
                }
                Logger.i(TAG, "$what:模型服务回 ${r.status},去掉 ${extra.joinToString("、")} 再问一次")
                r = post(LocalChat.requestBody(model, maxTokens, system, user, stream), null, false)
                if (r is Posted.Ok) NotesCall.remember(where, extra)
            }
            return when (r) {
                is Posted.Failed -> r.failure
                // 报错的正文不要:里面可能带着请求的内容
                is Posted.Status -> fail("本地 LLM ${r.status}")
                is Posted.Ok -> AacResult.Success(r.got)
            }
        }

        private sealed interface Posted {
            class Ok(val got: Got) : Posted
            class Status(val status: Int, val contextLimit: Int?) : Posted
            class Failed(val failure: AacResult.Failure) : Posted
        }

        private suspend fun post(body: String, sentBudget: Int?, off: Boolean): Posted {
            val t0 = now()
            val callMs = callEnd - t0
            if (callMs < MIN_CALL_MS) return Posted.Failed(outOfTime(questionBound))
            val firstMs = if (stream) minOf(firstTokenMs, callMs) else callMs
            val sink = ChatStream(onDelta)
            val sent = transport.send(body, sink, firstMs, callMs)
            val ms = now() - t0
            val budgetText = if (off) "关了思考" else sentBudget?.toString() ?: "不带"
            return when (sent) {
                is Sent.Failed -> {
                    onSent(false, 0, t0, ms)
                    // 关着思考问的,没问成之前却已经在流思考:这个开关它收下不理。记住,下一次照平常的路(带思考上限)问,
                    // 不然每一轮都是不带上限地想到超时
                    // (有的服务不分开给思考,直接写在答复里、以 <think> 起头:也算)
                    if (off && (sink.thinkingChunkCount > 0 || sink.thinkingCharCount > 0 || sink.answerStartsWithThink) &&
                        !NotesCall.isRejected(where, NotesCall.SWITCH_FIELD)
                    ) {
                        NotesCall.ignored(where, NotesCall.SWITCH_FIELD, "关了思考还在思考")
                    }
                    // 时限被提问剩下的时间缩短了、到点还没等到:是提问的时间用完了,不是模型坏了
                    val expired = questionBound && now() >= callEnd - DEADLINE_SLACK_MS
                    Logger.w(TAG, "提问调用($what):max_tokens $maxTokens,思考上限 $budgetText;没问成${if (expired) "(提问的时间到了)" else ""},$ms ms")
                    Posted.Failed(if (expired) timeUp() else sent.failure)
                }
                is Sent.Answer -> if (sent.status !in 200..299) {
                    onSent(false, 0, t0, ms)
                    Logger.w(TAG, "提问调用($what):max_tokens $maxTokens,思考上限 $budgetText;模型服务回 ${sent.status}" +
                        "${sent.contextLimit?.let { "(说上下文是 $it)" } ?: ""},$ms ms")
                    Posted.Status(sent.status, sent.contextLimit)
                } else {
                    val answer = try {
                        sink.finish()
                    } catch (e: Exception) {
                        onSent(false, 0, t0, ms)
                        return Posted.Failed(AacResult.Failure(AacError.Unknown("本地 LLM 的应答看不懂", e)))
                    }
                    onSent(answer != null, sink.answerChars, t0, ms)
                    val u = sink.reported
                    fun n(v: Int?) = v?.toString() ?: "?"
                    // 只有数字:哪一路哪一档、上限、结束原因、token 数、用时、字数
                    Logger.i(
                        TAG,
                        "提问调用($what):max_tokens $maxTokens,思考上限 $budgetText;结束原因 ${sink.finishReason ?: "无"}," +
                            "提示 ${n(u?.promptTokens)} / 生成 ${n(u?.completionTokens)} token(思考 ${n(u?.reasoningTokens)})," +
                            "$ms ms,答复 ${sink.answerChars} 字、思考 ${sink.thinkingCharCount} 字 ${sink.thinkingChunkCount} 块",
                    )
                    Posted.Ok(Got(sink, answer))
                }
            }
        }
    }
}
