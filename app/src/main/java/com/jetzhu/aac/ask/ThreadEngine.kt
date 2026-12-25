package com.jetzhu.aac.ask

import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.CallTag
import com.jetzhu.aac.query.ReplyLimits
import com.jetzhu.aac.records.SearchText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.text.Normalizer

/** 问一次模型,回答边出边给(对话那条线用)。正式用的是 [AskRunner.TurnModel],测试里是假的。 */
fun interface ThreadModel {
    suspend fun ask(system: String, user: String, tag: CallTag, onDelta: (String) -> Unit): AacResult<String>

    /**
     * 同上,另外带上这一轮是哪一路(打字 / 对话)、哪一档(普通 / 难)、这次提问还剩多少时间:
     * 自己的模型照它定 max_tokens、思考上限和等多久([ReplyLimits])。不管这些的(测试里假的)照上面那个。
     */
    suspend fun ask(system: String, user: String, tag: CallTag, reply: ReplyLimits.Call, onDelta: (String) -> Unit): AacResult<String> =
        ask(system, user, tag, onDelta)
}

/**
 * 对话页那一条线的引擎(CONV-10):打的和说的问题都由它答。
 *
 * 和问答([AskEngine])不同的地方:
 * - 模型每一轮自己定:回复的第一个字是 `{` = 调用一个只读工具查记录;别的 = 这就是回答(能边出边显示、边出边念)。
 *   随口聊的一轮只问模型一次,一条记录都不发出去。
 * - 用户说了"查一下我的记录……"之类的话,代码先替它检索一次,并要求它根据材料回答。
 * - 每个回答都记下查没查过记录([AskResult.lookedUp]),页面上写出来。
 * - 说的一轮上限小一些(要快):工具 3 次、材料 8000 字;打的一轮和问答一样。
 * - 每一轮问模型之前算一下这一轮算不算难题([ReplyLimits.isHard]:问题本身、问的天数、这一轮给的材料有多少字),
 *   连同哪一路(打的 = 打字提问,说的 = 对话)交给模型那边定 max_tokens、思考上限和等多久;
 *   材料一轮比一轮多,后面几轮可能变成难档,整个提问的时限照出现过的最高一档(docs/conversation-design.md 第 10.9 节)。
 * - **说的一轮平时不思考**(CONV-19,2026-12-23):快,而且思考被上限掐断时模型有时把没想完的写进回答里。
 *   用户说了"帮我找找""仔细想想"一类的话([asksForCare])才思考,那时按难档。
 * - **说的一轮,回答交出去之前先看一眼**([SpokenGuard],CONV-19):像是想的过程、语言不对、太长的,丢掉,
 *   不思考再问一次(告诉模型直接、简短地回答);第二次还这样就按答不上来结束([NOT_AN_ANSWER])。
 *   边出边给也收紧了:一句话要后面又来了几个字才交出去,调工具之前说的那一句不交;流到一半看出来不对就掐掉这次调用。
 *   打的一轮不查(屏幕上看得到全文,自己会判断)。
 *
 * 出处核对沿用问答的办法。日志里只有轮数、工具名、条数、用时,没有问题、材料和回答。
 */
class ThreadEngine(
    private val tools: AskTools,
    private val model: ThreadModel,
    private val now: () -> Long = System::currentTimeMillis,
) {
    data class Limits(val maxToolCalls: Int, val maxExcerptChars: Int)

    /**
     * 进度:第几轮、在用哪个工具、回答已经出来的部分(还没开始回答时为空)。
     * @param reset 不为 null:之前交出去的那部分回答作废(见 [Reset]),后面的 [partial] 从头算
     */
    data class Progress(val step: Int, val tool: String?, val partial: String = "", val reset: Reset? = null)

    /** 之前交出去的那部分回答怎么作废(只有说的一轮会有) */
    enum class Reset {
        /** 之前交出去的是调工具之前说的话,不是回答的开头:后面的文字从头算(已经念了的就念了) */
        NEW_TEXT,

        /** 之前交出去的不是给用户的回答(像是想的过程):正在念的停下,记下的那几句也不算 */
        TAKE_BACK,
    }

    private val desk = ToolDesk(tools, now)

    /** 一个提问走到哪儿了:整个提问被停掉时([stopped])靠它留下已经出来的那部分 */
    private class Live(val t0: Long) {
        /** 交给界面的那部分回答(每一步从头算;作废了就清空) */
        @Volatile var handed = ""
        @Volatile var shown: Map<String, Excerpt> = emptyMap()
        @Volatile var log: List<String> = emptyList()
        @Volatile var lookedUp = false
        /** 这个提问已经被停下、结果已经定了:那次模型调用是在别的线程上出字的,取消以后还可能再交来一两个字,不算 */
        @Volatile var over = false
    }

    /**
     * 回答一个问题。
     *
     * 调的人把这个协程取消了(说的一轮:用户让 AAC 停下,或者对话结束了,见 [AskRunner.stopSpoken]),不抛出去:
     * 已经交给界面的那部分回答作为一轮留在 [session] 里,标着 [AskResult.stopped],并把它返回。
     * 这样屏幕上还看得到问了什么、答到哪儿,追问("说短一点")时模型也知道。返回以后调的人不能再挂起。
     */
    suspend fun answer(
        session: AskSession, question: String, spoken: Boolean, forceLookup: Boolean = false,
        recordsAllowed: Boolean = true,
        onProgress: (Progress) -> Unit = {},
    ): AskResult {
        val live = Live(now())
        return try {
            work(session, question, spoken, forceLookup, recordsAllowed, live) { p ->
                if (!live.over) {
                    live.handed = if (p.reset != null) "" else p.partial
                    onProgress(p)
                }
            }
        } catch (e: CancellationException) {
            // 只是里面某一步自己超时、被掐(这个协程还活着):照旧抛出去
            if (currentCoroutineContext().isActive) throw e
            live.over = true
            stopped(session, question, spoken, live)
        }
    }

    private suspend fun work(
        session: AskSession, question: String, spoken: Boolean, forceLookup: Boolean,
        recordsAllowed: Boolean, live: Live,
        onProgress: (Progress) -> Unit,
    ): AskResult {
        val t0 = live.t0
        val zone = tools.zone()
        val zh = AskEngine.isChinese(question)
        val today = TimeResolver.today(t0, zone)
        val spans = TimeResolver.resolve(question, t0, zone)
        val range = TimeResolver.union(spans)?.let { (f, t) -> TimeResolver.toMillis(f, t, zone) }
        val limits = if (spoken) SPOKEN else TYPED
        val forced = recordsAllowed && (forceLookup || asksToLookUp(question))
        // 分档(和电脑的 ask.py 一样):问的天数含头尾;没有时间说法就不算
        val path = if (spoken) ReplyLimits.Path.CONVERSATION else ReplyLimits.Path.TYPED
        val rangeDays = TimeResolver.union(spans)?.let { (f, t) -> (java.time.temporal.ChronoUnit.DAYS.between(f, t) + 1).toInt() }
        Logger.i(TAG, "提问分档:${if (ReplyLimits.isHard(question, 0, rangeDays)) "难" else "普通"}" +
            "(${ReplyLimits.signals(question, 0, rangeDays).joinToString("、").ifEmpty { "没有信号" }})")
        var hardSeen = false
        // 说的一轮平时不思考;用户要它仔细找、好好想才思考(按难档)。回复被 SpokenGuard 丢掉过以后,这次提问都不再思考
        val careful = spoken && asksForCare(question)
        var quiet = spoken && !careful
        var guardTrips = 0
        if (spoken) Logger.i(TAG, if (careful) "说的一轮:用户要仔细,这一轮思考(难档)" else "说的一轮:不思考")

        val ledger = session.ledger
        val shown = LinkedHashMap<String, Excerpt>()
        val log = ArrayList<String>()
        live.shown = shown
        live.log = log
        var truncated = false
        var lookedUp = false
        var notices = ArrayList<String>()
        if (!recordsAllowed) notices += "手机锁着,这一轮不能查记录。问到用户自己的事,就说要先解锁手机才能查;别的照常回答。"

        fun show(r: AskTools.Result, what: String) {
            var added = 0
            for (e in r.excerpts) {
                if (e.handle in shown) continue
                if (shown.values.sumOf { ReplyLimits.textChars(it.text) } + ReplyLimits.textChars(e.text) > limits.maxExcerptChars) {
                    notices += "材料已经很多了,$what 的结果没有全部放进来。"
                    break
                }
                shown[e.handle] = e
                added++
            }
            notices += "$what:${r.note}" + if (r.excerpts.isEmpty()) "" else ",新给出 $added 条"
            if (r.note.contains("命中太多")) truncated = true
        }

        // 追问:最近几轮引用过的材料继续给模型看
        for (turn in session.turns.takeLast(CITED_TURNS)) {
            for (c in turn.citations) shown.putIfAbsent(c.excerpt.handle, c.excerpt)
        }

        // 用户要求查记录:代码先检索一次(整句,在问题说的时间里),并告诉模型必须根据材料答
        if (forced) {
            onProgress(Progress(0, "search"))
            lookedUp = true
            live.lookedUp = true
            val (f0, t0r) = range ?: (0L to Long.MAX_VALUE)
            show(tools.search(ledger, stripLookupPrefix(question), f0, t0r, mode = SearchText.Mode.LOOSE), "先按问题检索")
            if (range != null && range.second - range.first <= 8 * DAY_MS) show(tools.listNotes(ledger, range.first, range.second), "这段时间的笔记")
            notices += "用户要求查记录:必须根据材料回答;材料不够就再查,查不到就说没找到。"
        }

        var toolCalls = 0
        var overBudget = 0
        var badFormat = 0
        var step = 0
        while (true) {
            step++
            val user = userMessage(session, question, spoken, spans, today, zh, shown.values, notices,
                if (recordsAllowed) limits.maxToolCalls - toolCalls else 0)
            // 这一次带出去的提醒:这一次的回复不能用、要原样再问时(格式坏了、工具次数用完、不像回答),连同新的一条再带一次。
            // 讲"上一条回复"的那几条不再带:到下一次它说的已经不是上一条了
            val sentNotices = notices.filterNot { it.startsWith(ABOUT_LAST_REPLY) }
            notices = ArrayList()
            onProgress(Progress(step, null))
            // 这一轮的档:材料(正文的字数)多了可能变难;整个提问的时限照出现过的最高一档
            // 字数按码点数(和电脑上的 len() 一样,ReplyLimits.textChars)
            val hard = careful || ReplyLimits.isHard(question, shown.values.sumOf { ReplyLimits.textChars(it.text) }, rangeDays)
            if (hard && !hardSeen) Logger.i(TAG, "第 $step 轮起算难题(材料 ${shown.size} 条)")
            hardSeen = hardSeen || hard
            val left = t0 + ReplyLimits.limits(path, hardSeen).questionS * 1000L - now()
            val reply = ReplyLimits.Call(path, hard, left, thinking = !quiet)
            // 流着看第一个字:不是 { < ` 的,这就是回答,边出边给界面。
            // 说的一轮(会念出来)先过 SpokenGuard:看着像回答的,一句一句交(后面又来了几个字才交);不像的掐掉这次调用
            val buf = StringBuilder()
            var answering: Boolean? = null
            var released = 0
            val trip = CompletableDeferred<SpokenGuard.Judged>()
            // 判断"像不像回答"要看的这一轮的情况(材料每一步可能变多,所以每一步算一次)
            // 认得的材料编号:这一轮给的,连同之前的对话里引过的(模型在历史里看得见,可能拿来说)
            val known = shown.keys.toHashSet()
            for (t in recentHistory(session)) known += AskEngine.citedHandles(t.answer)
            val turn = SpokenGuard.turn(question, zh, careful, if (spoken) shown.values.map { it.text } else emptyList(), known)
            val watch = SpokenGuard.Watch(turn)
            val onDelta: (String) -> Unit = { d ->
                buf.append(d)
                if (!trip.isCompleted) {
                    if (answering == null) {
                        val first = buf.firstOrNull { !it.isWhitespace() }
                        if (first != null) answering = first !in "{<`"
                    }
                    if (answering == true) {
                        val soFar = buf.toString().trimStart()
                        if (!spoken) onProgress(Progress(step, null, soFar))
                        else {
                            // 边出边看([SpokenGuard.Watch]):像回答的一句一句交;不是回答的掐掉;"先说一句再调工具"的
                            // 等整条出完由 classify 分(是调工具就照常执行;是回答,下面出完再判一次)
                            val j = watch.on(soFar)
                            if (j != null) trip.complete(j)
                            else if (watch.released > released) { released = watch.released; onProgress(Progress(step, null, soFar.substring(0, released))) }
                        }
                    }
                }
            }
            val r: AacResult<String>? = coroutineScope {
                val call = async { model.ask(ConversePrompts.SYSTEM, user, dataTag(session, shown.values), reply, onDelta) }
                // 流到一半就看出来不是回答:不等它写完(可能是几千个 token),掐掉
                select<AacResult<String>?> {
                    trip.onAwait { null }
                    call.onAwait { it }
                }.also { if (it == null) call.cancel() }
            }
            // 这一条回复不是给用户的回答:丢掉。第一次:不思考再问一次(告诉模型直接、简短地答);第二次:答不上来
            fun notAnAnswer(j: SpokenGuard.Judged, units: Int): AskResult? {
                guardTrips++
                Logger.w(TAG, "第 $step 轮的回复不像回答(${j.why},长 $units,已经交出去 $released 个字):丢掉," +
                    if (guardTrips >= 2) "又是这样,不再问了" else "不思考再问一次")
                if (released > 0) onProgress(Progress(step, null, "", Reset.TAKE_BACK))
                if (guardTrips >= 2) return fail(question, spoken, NOT_AN_ANSWER, zh, log, toolCalls, shown.size, lookedUp, t0)
                quiet = true
                notices += sentNotices
                // 用户要的就是长的(讲个故事、详细说说)就不要求"一两句话",只说不用太长(第二次短一些,更不容易又被丢);
                // 太长被丢的除外
                val brief = if (turn.longOk && j.why != SpokenGuard.WHY_TOO_LONG) "不用太长," else "一两句话,"
                // 还能查记录才提怎么查(工具次数用完了、手机锁着就不提,免得和"不要再调用工具"打架)
                val lookup = if (recordsAllowed && toolCalls < limits.maxToolCalls) ";要查记录就整条只回复一个 JSON 对象" else ""
                notices += "${ABOUT_LAST_REPLY}不能用:写的像是你自己想的过程,或者太长,或者语言不对,不是说给用户听的回答。" +
                    "现在直接回答用户,${brief}不要写你怎么想的$lookup。"
                return null
            }
            if (r == null) {
                notAnAnswer(trip.await(), SpokenGuard.units(buf.toString()))?.let { return it }
                continue
            }
            val text = when (r) {
                is AacResult.Success -> r.value
                is AacResult.Failure -> {
                    Logger.w(TAG, "模型没答上来(第 $step 轮): ${r.error.message}")
                    if (released > 0) onProgress(Progress(step, null, "", Reset.NEW_TEXT))
                    return fail(question, spoken, r.error.message ?: "模型出错", zh, log, toolCalls, shown.size, lookedUp, t0)
                }
            }
            val move = classify(text)
            if (spoken && move is Move.Answer) {
                val j = SpokenGuard.judge(move.text, turn, done = true)
                if (j.verdict == SpokenGuard.Verdict.LEAK) {
                    notAnAnswer(j, SpokenGuard.units(move.text))?.let { return it }
                    continue
                }
            }
            // 这一轮不是回答(要调工具、格式坏了),却已经交出去过几个字(调工具之前说的话):后面的回答从头算
            if (released > 0 && move !is Move.Answer) onProgress(Progress(step, null, "", Reset.NEW_TEXT))
            when (move) {
                is Move.Bad -> {
                    // 像是要调工具,却写坏了(JSON 不完整、标签重复):提醒一次格式再问;还不行就按没找到结束
                    badFormat++
                    if (badFormat >= 2) {
                        val text = if (zh) "没找到能回答这个问题的记录。" else "I couldn't find this in your records."
                        return finish(session, question, spoken, text, zh, shown, log, toolCalls, lookedUp, truncated, t0)
                    }
                    notices += sentNotices
                    notices += "${ABOUT_LAST_REPLY}像是要调用工具,但格式不对。要查记录就整条只回复一个 JSON 对象,比如 {\"tool\": \"search\", \"query\": \"关键词\"};不查就直接回答。"
                    continue
                }
                is Move.Answer -> return finish(session, question, spoken, move.text, zh, shown, log, toolCalls,
                    lookedUp || AskEngine.citedHandles(move.text).any { it in shown }, truncated, t0)
                is Move.Tool -> {
                    if (!recordsAllowed || toolCalls >= limits.maxToolCalls) {
                        overBudget++
                        if (overBudget >= 2) {
                            val text = if (zh) "没找到能回答这个问题的记录。" else "I couldn't find this in your records."
                            return finish(session, question, spoken, text, zh, shown, log, toolCalls, lookedUp, truncated, t0)
                        }
                        notices += sentNotices
                        notices += "工具次数已经用完,现在直接回答,不要再调用工具。"
                        continue
                    }
                    toolCalls++
                    lookedUp = true
                    live.lookedUp = true
                    log += move.name
                    onProgress(Progress(step, move.name))
                    desk.run(ledger, move.name, move.args, range)?.let { (res, what) -> show(res, what) }
                        ?: run { notices += "工具 ${move.name} 的参数不对(日期要写成 YYYY-MM-DD,编号要是给过的),没有执行。" }
                }
            }
        }
    }

    private fun userMessage(
        session: AskSession, question: String, spoken: Boolean, spans: List<TimeResolver.Span>, today: java.time.LocalDate,
        zh: Boolean, shown: Collection<Excerpt>, notices: List<String>, toolsLeft: Int,
    ): String = buildString {
        append(AskPrompts.timeBlock(spans, today, zh)).append('\n')
        val history = recentHistory(session)
        if (history.isNotEmpty()) {
            append("之前的对话(追问可能指这里面的事;「AAC」是你以前的回答):\n")
            for (t in history) {
                append(if (t.spoken) "用户(说):" else "用户(打字):").append(t.question.take(500)).append('\n')
                append("AAC:").append(t.answer.take(600))
                if (t.stopped) append(if (t.answer.isBlank()) "(还没开始回答,用户就让它停下了)" else "……(说到这里,用户让它停下了)")
                append('\n')
            }
            append('\n')
        }
        append(if (spoken) "这一轮是说出来的:回答会被念出来,要短、口语、不用列表和符号。\n" else "这一轮是打字的。\n")
        append("用户:").append(question).append("\n\n")
        if (shown.isNotEmpty()) {
            append("材料(按时间先后):\n")
            for (e in shown.sortedWith(compareBy({ it.startMs }, { it.handle }))) append(desk.render(e)).append('\n')
        }
        if (notices.isNotEmpty()) {
            append("\n刚才:\n")
            for (n in notices) append("- ").append(n).append('\n')
        }
        append('\n')
        if (toolsLeft > 0) append("还可以调用 $toolsLeft 次工具;要查就整条只回复一个 JSON 对象,不要先说\"我查一下\"。")
        else append("工具次数用完了,现在根据已有的材料直接回答,不要再调用工具。")
        append(if (zh) "用中文回答。" else "Answer in English.")
    }

    /** 带进去的上文:最近 6 轮,合计不超过 4000 字(从近往远数) */
    private fun recentHistory(session: AskSession): List<AskResult> {
        val out = ArrayList<AskResult>()
        var chars = 0
        for (t in session.turns.asReversed()) {
            if (t.error != null) continue
            val c = minOf(t.question.length, 500) + minOf(t.answer.length, 600)
            if (out.size >= HISTORY_TURNS || chars + c > HISTORY_CHARS) break
            out += t
            chars += c
        }
        return out.asReversed()
    }

    private fun dataTag(session: AskSession, shown: Collection<Excerpt>): CallTag {
        val spans = (shown.asSequence() + recentHistory(session).asSequence().flatMap { t -> t.citations.asSequence().map { it.excerpt } })
            .map { it.startMs to it.endMs }.asIterable()
        return CallTag.covering(CallTag.CONVERSE, spans)
    }

    private fun finish(
        session: AskSession, question: String, spoken: Boolean, answer: String, zh: Boolean, shown: Map<String, Excerpt>,
        log: List<String>, toolCalls: Int, lookedUp: Boolean, truncated: Boolean, t0: Long,
    ): AskResult {
        val known = ArrayList<Citation>()
        val unknown = ArrayList<String>()
        for (h in AskEngine.citedHandles(answer)) {
            val e = shown[h]
            if (e != null) known += Citation(known.size + 1, e) else unknown += h
        }
        val notFound = AskEngine.saysNotFound(answer)
        val result = AskResult(
            question = question, answer = answer,
            found = lookedUp && !notFound && answer.isNotBlank(),
            citations = known, unknownHandles = unknown,
            // 查过记录、说了事却一个出处都没写;没查记录的闲聊不算
            uncited = lookedUp && !notFound && known.isEmpty() && answer.isNotBlank(),
            toolCalls = toolCalls, toolLog = log, looseFormat = false, truncated = truncated,
            excerptsShown = shown.size, elapsedMs = now() - t0, zh = zh, coverage = tools.coverage(),
            spoken = spoken, lookedUp = lookedUp, shownSpans = mergeSpans(shown.values.map { it.startMs to it.endMs }),
        )
        session.turns += result
        Logger.i(TAG, "回答: ${if (spoken) "说" else "打"}的一轮, 查记录=$lookedUp, 工具 $toolCalls 次 $log, 材料 ${shown.size} 条, " +
            "出处 ${known.size} 个" + (if (unknown.isNotEmpty()) ", 没给过的编号 ${unknown.size} 个" else "") + ", 用时 ${result.elapsedMs} ms")
        return result
    }

    /**
     * 这个提问没答完就被停掉了(见 [answer]):已经交给界面的那部分作为一轮留在对话里,标着 [AskResult.stopped]。
     * 出处照样核对(那部分里已经写了的编号还能点开);没答完,所以不算"找到了",也不提醒"没写出处"。
     * 不挂起(调它的协程已经被取消了)。
     */
    private fun stopped(session: AskSession, question: String, spoken: Boolean, live: Live): AskResult {
        val answer = live.handed.trim()
        val shown = live.shown
        val log = live.log.toList()
        val known = ArrayList<Citation>()
        val unknown = ArrayList<String>()
        for (h in AskEngine.citedHandles(answer)) {
            val e = shown[h]
            if (e != null) known += Citation(known.size + 1, e) else unknown += h
        }
        val result = AskResult(
            question = question, answer = answer, found = false,
            citations = known, unknownHandles = unknown, uncited = false,
            toolCalls = log.size, toolLog = log, looseFormat = false, truncated = false,
            excerptsShown = shown.size, elapsedMs = now() - live.t0, zh = AskEngine.isChinese(question), coverage = tools.coverage(),
            spoken = spoken, lookedUp = live.lookedUp, shownSpans = mergeSpans(shown.values.map { it.startMs to it.endMs }),
            stopped = true,
        )
        session.turns += result
        Logger.i(TAG, "回答被停下: ${if (spoken) "说" else "打"}的一轮, 查记录=${live.lookedUp}, 工具 ${log.size} 次, 材料 ${shown.size} 条, " +
            "已经出来 ${answer.length} 个字, 用时 ${result.elapsedMs} ms")
        return result
    }

    private fun fail(
        question: String, spoken: Boolean, why: String, zh: Boolean, log: List<String>, toolCalls: Int, shown: Int, lookedUp: Boolean, t0: Long,
    ) = AskResult(
        question = question, answer = "", found = false, citations = emptyList(), unknownHandles = emptyList(),
        uncited = false, toolCalls = toolCalls, toolLog = log, looseFormat = false, truncated = false,
        excerptsShown = shown, elapsedMs = now() - t0, zh = zh, error = why, coverage = tools.coverage(),
        spoken = spoken, lookedUp = lookedUp,
    )

    /** 模型这一轮的回复:调一个工具,或者回答 */
    sealed interface Move {
        data class Tool(val name: String, val args: JsonObject) : Move
        data class Answer(val text: String) : Move
        /** 像是要调工具,却写坏了 */
        data object Bad : Move
    }

    companion object {
        private const val TAG = "Thread"
        private const val DAY_MS = 24 * 3600_000L
        private const val HISTORY_TURNS = 6
        private const val HISTORY_CHARS = 4000
        private const val CITED_TURNS = 3

        /** 讲"上一条回复怎么不对"的提醒都这样起头:只管紧接着的那一次 */
        private const val ABOUT_LAST_REPLY = "上一条回复"
        val SPOKEN = Limits(maxToolCalls = 3, maxExcerptChars = 8_000)
        val TYPED = Limits(maxToolCalls = 4, maxExcerptChars = 16_000)

        /** 失败原因:说的一轮,模型两次的回复都不像是给用户的回答([SpokenGuard]),没有念 */
        const val NOT_AN_ANSWER = "模型的回复不像是给你的回答(像是它想的过程,或者太长),没有念出来"

        private val FUNCTION = Regex("<function=([a-z_]+)>", RegexOption.IGNORE_CASE)
        private val PARAMETER = Regex("<parameter=([a-z_]+)>\\s*(.*?)\\s*</parameter>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))

        /**
         * 分清这一轮是调工具还是回答。认这几种调工具的写法(模型不一定照提示词):
         * 整条是 JSON;```json 包着的 JSON;<tool_call> 包着的 JSON 或 <function=…><parameter=…> 那种写法。
         * 老格式 {"answer": …} 当回答。别的都是回答原文。
         */
        /** 合并重叠、相邻(1 秒内)的时间区间 */
        fun mergeSpans(spans: List<Pair<Long, Long>>): List<Pair<Long, Long>> {
            val out = ArrayList<Pair<Long, Long>>()
            for ((a, b) in spans.sortedBy { it.first }) {
                val last = out.lastOrNull()
                if (last != null && a <= last.second + 1_000) out[out.size - 1] = last.first to maxOf(last.second, b)
                else out += a to b
            }
            return out
        }

        fun classify(reply: String): Move {
            val t = reply.trim()
            val head = t.firstOrNull()
            val toolish = head == '{' || t.startsWith("```") || t.startsWith("<tool_call>", ignoreCase = true)
            // 先说了一小句("我查一下记录")再写 JSON 的,也算调工具
            val callAt = TOOL_KEY.find(t)?.range?.first?.let { t.lastIndexOf('{', it) }?.takeIf { it >= 0 }
            val preamble = callAt != null && !toolish && callAt <= SpokenGuard.PREAMBLE_MAX
            if (toolish || preamble) {
                val body = if (preamble) t.substring(callAt!!) else t
                AskEngine.parseObject(body)?.let { obj ->
                    val tool = (obj["tool"] as? JsonPrimitive)?.contentOrNull
                    val answer = (obj["answer"] as? JsonPrimitive)?.contentOrNull
                    // 计时测试里见过 {"tool": "answer", "answer": …}、{"tool": null, "answer": …}:不是真的工具又带着回答的,当回答
                    if (tool != null && (answer == null || tool in TOOL_NAMES)) return Move.Tool(tool, obj)
                    answer?.let { return Move.Answer(it.trim()) }
                }
                FUNCTION.find(body)?.let { f ->
                    val args = buildJsonObject {
                        put("tool", f.groupValues[1])
                        for (m in PARAMETER.findAll(body)) put(m.groupValues[1], m.groupValues[2])
                    }
                    return Move.Tool(f.groupValues[1], args)
                }
                // JSON 写坏了(少引号、少括号):把认得出的字段捞出来
                TOOL_KEY.find(body)?.let { m ->
                    val name = m.groupValues[1]
                    val args = buildJsonObject {
                        put("tool", name)
                        for (f in LOOSE_FIELD.findAll(body)) if (f.groupValues[1] != "tool") put(f.groupValues[1], f.groupValues[2].trim())
                    }
                    return Move.Tool(name, args)
                }
                if (toolish) return Move.Bad
            }
            return Move.Answer(t)
        }

        /** [ToolDesk.run] 认的工具 */
        private val TOOL_NAMES = setOf("search", "list_notes", "list_items", "read", "read_day")

        private val TOOL_KEY = Regex("\"tool\"\\s*:\\s*\"([a-z_]+)\"")
        /** 坏 JSON 里的 "key": "value":值到下一个引号、或者 } 、或者结尾 */
        private val LOOSE_FIELD = Regex("\"([a-z_]+)\"\\s*:\\s*\"([^\"}]*)")

        /** 用户说了"查一下我的记录……"之类(CONV-10):中英文;说的话是识别出来的,按归一后的文字比 */
        fun asksToLookUp(question: String): Boolean {
            val q = norm(question)
            return LOOKUP_PHRASES.any { q.startsWith(it) || (it.length >= 4 && q.take(it.length + 6).contains(it)) }
        }

        /**
         * 用户要它仔细找、好好想(CONV-19):说的一轮平时不思考,说了这些话的那一轮才思考。
         * 说的话是识别出来的:中文按归一后的文字比(去掉了空格和标点),在哪儿出现都算;英文按词比
         * ("main details"不是 "in detail","thoroughfare"不是 "thorough")。
         */
        fun asksForCare(question: String): Boolean {
            val q = norm(question)
            if (CARE_ZH.any { it in q }) return true
            val words = Normalizer.normalize(question, Normalizer.Form.NFKC).lowercase()
                .map { if (it in 'a'..'z' || it in '0'..'9') it else ' ' }.joinToString("").trim().replace(Regex(" +"), " ")
            return CARE_EN.containsMatchIn(words)
        }

        private fun stripLookupPrefix(question: String): String {
            val q = question.trim()
            val n = norm(q)
            val p = LOOKUP_PHRASES.firstOrNull { n.startsWith(it) } ?: return q
            // 原文里去掉同样多的"有效字"(归一时去掉了空格和标点)
            var kept = 0
            var i = 0
            while (i < q.length && kept < p.length) { if (norm(q[i].toString()).isNotEmpty()) kept++; i++ }
            return q.substring(i).trimStart(' ', ',', ',', ':', ':', '。', '.').ifBlank { q }
        }

        private fun norm(s: String): String = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase()
            .filter { it.isLetterOrDigit() }
            .replace("纪录", "记录")

        private val LOOKUP_PHRASES = listOf(
            "查一下我的记录", "查查我的记录", "查一查我的记录", "查我的记录", "查一下记录", "查查记录", "查记录",
            "在记录里找", "在记录里查", "看看我的记录", "翻一下记录",
            "checkmyrecords", "lookinmyrecords", "searchmyrecords", "checkmynotes", "searchmynotes", "checktherecords",
        ).map { norm(it) }

        // "找找""查查""想想"这种叠字本身就是"费点心"的意思(jet 举的例子:"帮我找找");"找一下""查一下"不算。
        // "认真""详细""全面""深入"单说不算("你是认真的吗""详细地址""全面屏"),跟着找、查、说、讲才算
        private val CARE_ZH = listOf(
            "找找", "找一找", "查查", "查一查", "想想", "想一想", "搜搜", "搜一搜", "翻翻", "翻一翻",
            "仔细", "好好想", "好好找", "好好查", "好好看", "慢慢想", "慢慢找", "想清楚",
            "认真找", "认真查", "认真想", "认真看", "认真点", "认真一点",
            "详细说", "详细讲", "详细点", "详细一点", "详细地说", "详细地讲", "详细的说", "详细的讲", "详细介绍", "详细解释", "说详细", "讲详细", "详细总结",
            "深入分析", "深入讲", "深入说", "深入一点", "全面总结", "全面分析", "全面介绍", "全面一点", "全面点",
        ).map { norm(it) }

        private val CARE_EN = Regex(
            "\\b(?:carefully|careful|thoroughly|thorough|think hard|think it through|think it over|take your time|" +
                "in detail|detailed|double check|look closely|dig deeper|dig into|look harder|search harder|deep dive)\\b",
        )
    }
}
