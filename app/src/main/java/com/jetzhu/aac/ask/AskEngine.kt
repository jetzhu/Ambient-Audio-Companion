package com.jetzhu.aac.ask

import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.records.SearchText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.time.LocalDate
import java.time.ZoneId

/** 问模型一次:系统提示 + 用户消息 → 回答文本。正式用的是 LlmRouter,测试里是假的。 */
fun interface AskModel {
    /** @param tag 用途和这一轮发出去的材料的时间范围(记账用,COST-1) */
    suspend fun ask(system: String, user: String, tag: com.jetzhu.aac.query.CallTag): AacResult<String>

    /** 同上,另外带上这一轮是哪一路哪一档(自己的模型照它定上限,[com.jetzhu.aac.query.ReplyLimits]);不管这些的照上面那个 */
    suspend fun ask(system: String, user: String, tag: com.jetzhu.aac.query.CallTag, reply: com.jetzhu.aac.query.ReplyLimits.Call): AacResult<String> =
        ask(system, user, tag)
}

/** 一次对话(可以追问,QA-5)。只在内存里:问答和对话记录不进记录库,也不进检索(QA-4b)。 */
class AskSession {
    val ledger = Ledger()
    val turns = ArrayList<AskResult>()
}

/** 回答里引用的一条出处 */
data class Citation(val number: Int, val excerpt: Excerpt)

/** 一次回答的结果。 */
data class AskResult(
    val question: String,
    /** 回答原文(出处还是 [S12] 这样的编号;显示时换成 [Citation.number]) */
    val answer: String,
    /** 模型说找到了答案 */
    val found: Boolean,
    /** 回答里引用的、确实给过模型的出处,按第一次出现的先后 */
    val citations: List<Citation>,
    /** 回答里引用了、但从没给过模型的编号(QA-4a:要提醒用户) */
    val unknownHandles: List<String>,
    /** 回答里有陈述但一个出处都没写 */
    val uncited: Boolean,
    /** 模型调用了几次工具(不含代码先做的那次检索) */
    val toolCalls: Int,
    /** 每次工具调用:名字(不含参数和内容;日志用) */
    val toolLog: List<String>,
    /** 模型没照 JSON 格式回答,把它的原话当成了回答 */
    val looseFormat: Boolean,
    /** 某次检索命中太多、结果不全 */
    val truncated: Boolean,
    /** 给模型看过的材料条数 */
    val excerptsShown: Int,
    val elapsedMs: Long,
    val zh: Boolean,
    /** 出错了(模型连不上等);这时 [answer] 为空 */
    val error: String? = null,
    /** 查了哪些记录(电脑上的全部 / 只有手机上的) */
    val coverage: AskTools.Coverage = AskTools.Coverage.PHONE,
    /** 是哪个模型答的(给人看的名字,CONV-9);没问到模型为 null */
    val answeredBy: String? = null,
    /** 在它之前试过、出字之前就不行的模型(给人看的名字) */
    val fallbackFrom: List<String> = emptyList(),
    /** 这一轮是说的(要念出来)还是打的(CONV-1) */
    val spoken: Boolean = false,
    /** 这一轮给模型看过的记录各是哪段时间(合并成区间;只有时间,忘掉一段时用,CONV-15) */
    val shownSpans: List<Pair<Long, Long>> = emptyList(),
    /** 答的模型:服务商/模型(记进 AAC 的话,和笔记的 generator 一样);没问到模型为 null */
    val generator: String? = null,
    /** 本来选的、出字前就不行的第一个模型(服务商/模型) */
    val fallbackGenerator: String? = null,
    /** 查没查过记录(CONV-10);问答那边每次都先查,所以默认 true */
    val lookedUp: Boolean = true,
    /**
     * 这个回答没出完就被停下了(说的一轮:用户让 AAC 停下,或者对话结束了)。[answer] 是停下之前已经出来的那部分(可能为空)。
     * 留在对话里是为了追问时模型知道刚才问了什么、答到哪儿;屏幕上标明"已停下"。
     */
    val stopped: Boolean = false,
) {
    /** 出处只有 AAC 自己以前的回答(CONV-7):屏幕上要标出来,不能当依据 */
    val onlyAacSources: Boolean get() = citations.isNotEmpty() && citations.all { it.excerpt.kind == Excerpt.Kind.ASSISTANT }

    companion object {
        /** 还没开始问模型就被停下的一轮(见 [AskRunner.ask]):什么都没查、没答,只留下问了什么 */
        fun stoppedBeforeAsking(question: String, spoken: Boolean, elapsedMs: Long) = AskResult(
            question = question, answer = "", found = false, citations = emptyList(), unknownHandles = emptyList(), uncited = false,
            toolCalls = 0, toolLog = emptyList(), looseFormat = false, truncated = false, excerptsShown = 0,
            elapsedMs = elapsedMs, zh = AskEngine.isChinese(question), spoken = spoken, lookedUp = false, stopped = true,
        )
    }
}

/**
 * 回答问题(QA-1、QA-2、QA-4、QA-5、QA-7)。
 *
 * 1. 代码先把问题里的时间说法算成日期([TimeResolver]),再用整句问题在这段时间里检索一次(第一次检索不交给模型)。
 * 2. 模型看材料,每一轮要么调用一个只读工具([AskTools]),要么回答。轮数、材料总量的上限在这里卡死。
 * 3. 回答里的出处编号逐个核对:给过模型的才算出处,没给过的单独列出来提醒用户。
 *
 * 日志里只记轮数、工具名、条数、用时,不记问题、材料和回答。
 */
class AskEngine(
    private val tools: AskTools,
    private val model: AskModel,
    private val now: () -> Long = System::currentTimeMillis,
    private val limits: Limits = Limits(),
) {
    private val desk = ToolDesk(tools, now)
    data class Limits(
        /** 代码检索之后,模型最多调用几次工具 */
        val maxToolCalls: Int = 4,
        /** 给模型看的材料最多多少字;到了就不再加,让模型回答 */
        val maxExcerptChars: Int = 16_000,
        /** 追问时带上前几轮的问答 */
        val historyTurns: Int = 3,
    )

    /** 进度(给界面显示):第几轮、在做什么 */
    data class Progress(val step: Int, val tool: String?)

    suspend fun ask(session: AskSession, question: String, onProgress: (Progress) -> Unit = {}): AskResult {
        val t0 = now()
        val zone = tools.zone()
        val zh = isChinese(question)
        val today = TimeResolver.today(t0, zone)
        val spans = TimeResolver.resolve(question, t0, zone)
        val range = TimeResolver.union(spans)?.let { (f, t) -> TimeResolver.toMillis(f, t, zone) }

        val ledger = session.ledger
        val shown = LinkedHashMap<String, Excerpt>()      // 这一轮问答给模型看过的,按编号
        val log = ArrayList<String>()
        var truncated = false
        var notices = ArrayList<String>()

        fun show(r: AskTools.Result, what: String) {
            var added = 0
            for (e in r.excerpts) {
                if (e.handle in shown) continue
                if (chars(shown.values) + com.jetzhu.aac.query.ReplyLimits.textChars(e.text) > limits.maxExcerptChars) {
                    notices += "材料已经很多了,$what 的结果没有全部放进来。"
                    break
                }
                shown[e.handle] = e
                added++
            }
            notices += "$what:${r.note}" + if (r.excerpts.isEmpty()) "" else ",新给出 $added 条"
            if (r.excerpts.isEmpty() && what.startsWith("检索")) {
                notices += "没检索到:换些说法再试(中文、英文都写),或者用 list_notes 看看那段时间有哪些谈话。"
            }
            if (r.note.contains("命中太多")) truncated = true
        }

        // 追问:上几轮引用过的材料继续给模型看
        for (turn in session.turns.takeLast(limits.historyTurns)) {
            for (c in turn.citations) shown.putIfAbsent(c.excerpt.handle, c.excerpt)
        }

        // 1) 代码先检索一次:整句问题,在问题说的时间里(没说就不限)
        onProgress(Progress(0, "search"))
        val (from0, to0) = range ?: (0L to Long.MAX_VALUE)
        show(tools.search(ledger, question, from0, to0, mode = SearchText.Mode.LOOSE), "先按问题检索")
        // 问的是某几天(一周以内)的事:把那几天的笔记也给上
        if (range != null && range.second - range.first <= 8 * DAY_MS) {
            show(tools.listNotes(ledger, range.first, range.second), "这段时间的笔记")
        }

        // 分档(和电脑的 ask.py、ThreadEngine 一样;问答是打字的那一路)
        val rangeDays = TimeResolver.union(spans)?.let { (f, t) -> (java.time.temporal.ChronoUnit.DAYS.between(f, t) + 1).toInt() }
        var hardSeen = false

        // 2) 和模型来回
        var toolCalls = 0
        var badFormat = 0
        var overBudget = 0          // 工具次数用完了还要调用的次数(和格式错分开数:格式对的回复会把 badFormat 清零)
        var step = 0
        while (true) {
            step++
            val user = userMessage(session, question, spans, today, zh, shown.values, notices, limits.maxToolCalls - toolCalls, badFormat > 0)
            notices = ArrayList()
            onProgress(Progress(step, null))
            val hard = com.jetzhu.aac.query.ReplyLimits.isHard(question, chars(shown.values), rangeDays)
            hardSeen = hardSeen || hard
            val path = com.jetzhu.aac.query.ReplyLimits.Path.TYPED
            val call = com.jetzhu.aac.query.ReplyLimits.Call(path, hard,
                t0 + com.jetzhu.aac.query.ReplyLimits.limits(path, hardSeen).questionS * 1000L - now())
            val reply = when (val r = model.ask(AskPrompts.SYSTEM, user, dataTag(session, shown.values), call)) {
                is AacResult.Success -> r.value
                is AacResult.Failure -> {
                    Logger.w(TAG, "模型没答上来(第 $step 轮): ${r.error.message}")
                    return fail(question, r.error.message ?: "模型出错", zh, log, toolCalls, shown.size, t0)
                }
            }
            val obj = parseObject(reply)
            if (obj == null) {
                badFormat++
                if (badFormat >= 2 || step > limits.maxToolCalls + 2) {
                    // 两次都不是 JSON:把它的原话当回答(多半是不会这套格式的模型直接答了)
                    return finish(session, question, reply.trim(), found = true, zh, shown, log, toolCalls, loose = true, truncated, t0)
                }
                continue
            }
            badFormat = 0
            val answer = obj.str("answer")
            if (answer != null) {
                val found = (obj["found"] as? JsonPrimitive)?.booleanOrNull ?: true
                return finish(session, question, answer.trim(), found, zh, shown, log, toolCalls, loose = false, truncated, t0)
            }
            val tool = obj.str("tool")
            if (tool == null || toolCalls >= limits.maxToolCalls) {
                // 工具用完了还要调:再给一次机会回答,还不答就按"没找到"结束
                overBudget++
                if (overBudget >= 2) return finish(session, question, "", found = false, zh, shown, log, toolCalls, loose = true, truncated, t0)
                notices += "工具次数已经用完,请直接回答。"
                continue
            }
            toolCalls++
            log += tool
            onProgress(Progress(step, tool))
            desk.run(ledger, tool, obj, range)?.let { (r, what) -> show(r, what) }
                ?: run { notices += "工具 $tool 的参数不对(日期要写成 YYYY-MM-DD,编号要是给过的),没有执行。" }
        }
    }

    private fun userMessage(
        session: AskSession, question: String, spans: List<TimeResolver.Span>, today: LocalDate, zh: Boolean,
        shown: Collection<Excerpt>, notices: List<String>, toolsLeft: Int, formatWarning: Boolean,
    ): String = buildString {
        append(AskPrompts.timeBlock(spans, today, zh)).append('\n')
        val history = session.turns.takeLast(limits.historyTurns).filter { it.error == null }
        if (history.isNotEmpty()) {
            append("之前的对话(追问可能指这里面的事):\n")
            for (t in history) {
                append("问:").append(t.question.take(300)).append('\n')
                append("答:").append(t.answer.take(600)).append('\n')
            }
            append('\n')
        }
        append("问题:").append(question).append("\n\n")
        append("材料(按时间先后):\n")
        if (shown.isEmpty()) append("(还没有)\n")
        for (e in shown.sortedWith(compareBy({ it.startMs }, { it.handle }))) append(desk.render(e)).append('\n')
        if (notices.isNotEmpty()) {
            append("\n刚才:\n")
            for (n in notices) append("- ").append(n).append('\n')
        }
        append('\n')
        if (formatWarning) append(AskPrompts.FORMAT_REMINDER).append('\n')
        append(AskPrompts.roundFooter(toolsLeft.coerceAtLeast(0), zh))
    }

    /** 这一轮发出去的记录是哪段时间的:给上的材料,加上带过去的前几轮回答引用过的 */
    private fun dataTag(session: AskSession, shown: Collection<Excerpt>): com.jetzhu.aac.query.CallTag {
        val history = session.turns.takeLast(limits.historyTurns).filter { it.error == null }
        val spans = (shown.asSequence() + history.asSequence().flatMap { t -> t.citations.asSequence().map { it.excerpt } })
            .map { it.startMs to it.endMs }.asIterable()
        return com.jetzhu.aac.query.CallTag.covering(com.jetzhu.aac.query.CallTag.ASK, spans)
    }

    private fun finish(
        session: AskSession, question: String, answer: String, found: Boolean, zh: Boolean,
        shown: Map<String, Excerpt>, log: List<String>, toolCalls: Int, loose: Boolean, truncated: Boolean, t0: Long,
    ): AskResult {
        val cited = citedHandles(answer)
        val known = ArrayList<Citation>()
        val unknown = ArrayList<String>()
        for (h in cited) {
            // 只认这一轮(含追问带过来的)真的给模型看过的
            val e = shown[h]
            if (e != null) known += Citation(known.size + 1, e) else unknown += h
        }
        val result = AskResult(
            question = question,
            answer = answer,
            // 回答开头就说没找到,却标了 found(评测里见过):按回答说的算
            found = found && !saysNotFound(answer),
            citations = known,
            unknownHandles = unknown,
            uncited = found && known.isEmpty() && answer.isNotBlank(),
            toolCalls = toolCalls,
            toolLog = log,
            looseFormat = loose,
            truncated = truncated,
            excerptsShown = shown.size,
            elapsedMs = now() - t0,
            zh = zh,
            coverage = tools.coverage(),
        )
        session.turns += result
        Logger.i(
            TAG,
            "回答: 工具 $toolCalls 次 $log, 材料 ${shown.size} 条, 出处 ${known.size} 个" +
                (if (unknown.isNotEmpty()) ", 没给过的编号 ${unknown.size} 个" else "") +
                (if (result.uncited) ", 没写出处" else "") + (if (loose) ", 格式不对按原话收" else "") +
                ", 找到=$found, 用时 ${result.elapsedMs} ms",
        )
        return result
    }

    private fun fail(question: String, why: String, zh: Boolean, log: List<String>, toolCalls: Int, shown: Int, t0: Long) = AskResult(
        question = question, answer = "", found = false, citations = emptyList(), unknownHandles = emptyList(),
        uncited = false, toolCalls = toolCalls, toolLog = log, looseFormat = false, truncated = false,
        excerptsShown = shown, elapsedMs = now() - t0, zh = zh, error = why, coverage = tools.coverage(),
    )

    companion object {
        private const val TAG = "Ask"
        private const val DAY_MS = 24 * 3600_000L
        private val ITEM_KINDS = setOf("action", "decision", "person", "fact")
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
        /**
         * 一个出处编号:材料的种类字母([Excerpt.Kind.prefix],S I N D A)加数字。字母照 [Excerpt.Kind] 列,
         * 以后多一种材料不用再改这里(2026-12-24 以前这里漏了 A,AAC 自己以前的回答引了也认不出来)。
         * 电脑(ask.py 的 cited_handles)和网页(app.js 的 renderAnswer)各有一份同样的规则。
         */
        // 前后不能紧挨着英文字母或数字(挨着汉字、标点可以:「见S1」「S1和S2」都认),数字只认半角:
        // 电脑(ask.py 的 _HANDLE)和网页(app.js)用的是同一条规则
        private val HANDLE = Regex("(?<![A-Za-z0-9])([" + Excerpt.Kind.entries.joinToString("") { it.prefix.toString() } + "])([0-9]{1,5})(?![A-Za-z0-9])")
        private val BRACKET = Regex("[\\[【]([^\\]】]{1,80})[\\]】]")

        /** 回答里一处写出处的方括号:它在原文里的位置,和里面的编号(按先后;一个括号里可以有几个) */
        data class Cite(val range: IntRange, val handles: List<String>)

        /** 回答里写出处的地方,按先后。只认方括号里的(避免把正文里的 "N2" 之类当成出处);括号里没有编号的不算。 */
        fun cites(answer: String): List<Cite> = BRACKET.findAll(answer).mapNotNull { b ->
            val hs = HANDLE.findAll(b.groupValues[1].uppercase()).map { it.groupValues[1] + it.groupValues[2] }.toList()
            if (hs.isEmpty()) null else Cite(b.range, hs)
        }.toList()

        /** 回答里写的出处编号,按第一次出现的先后,不重复。 */
        fun citedHandles(answer: String): List<String> = cites(answer).flatMapTo(LinkedHashSet()) { it.handles }.toList()

        /** 回答一开头就说"没找到"(提示词要求没找到的回答这样开头)。只看开头,中间提到"没找到"不算。 */
        fun saysNotFound(answer: String): Boolean {
            val head = answer.trimStart().take(24).lowercase()
            return NOT_FOUND_OPENINGS.any { head.startsWith(it) }
        }

        private val NOT_FOUND_OPENINGS = listOf(
            "没找到", "没有找到", "找不到", "没查到", "没有查到", "材料里没有", "记录里没有",
            "i couldn't find", "i could not find", "i didn't find", "i did not find", "not found", "no record",
            "there is no record", "there's no record", "the records don't", "the records do not",
        )

        /** 问题是不是中文(QA-7:用问题的语言回答)。有中日韩文字就算中文。 */
        fun isChinese(text: String): Boolean = text.any { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }

        /** 从模型的回复里找出第一个完整的 JSON 对象(容忍前后多出来的话和 ``` 包裹)。 */
        fun parseObject(reply: String): JsonObject? {
            var start = reply.indexOf('{')
            while (start >= 0) {
                var depth = 0
                var inString = false
                var escape = false
                for (i in start until reply.length) {
                    val c = reply[i]
                    if (inString) {
                        when {
                            escape -> escape = false
                            c == '\\' -> escape = true
                            c == '"' -> inString = false
                        }
                        continue
                    }
                    when (c) {
                        '"' -> inString = true
                        '{' -> depth++
                        '}' -> {
                            depth--
                            if (depth == 0) {
                                val obj = runCatching { json.parseToJsonElement(reply.substring(start, i + 1)).jsonObject }.getOrNull()
                                if (obj != null && (obj.containsKey("answer") || obj.containsKey("tool"))) return obj
                                break
                            }
                        }
                    }
                }
                start = reply.indexOf('{', start + 1)
            }
            return null
        }

        private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun parseDate(s: String): LocalDate? = runCatching { LocalDate.parse(s.trim().take(10)) }.getOrNull()

        /** 材料一共多少字:按码点数,和电脑上的 len() 一样(分档两端要对得上,见 [com.jetzhu.aac.query.ReplyLimits.textChars]) */
        private fun chars(es: Collection<Excerpt>) = es.sumOf { com.jetzhu.aac.query.ReplyLimits.textChars(it.text) }

        fun itemKindName(kind: String?): String = when (kind) {
            "action" -> "待办"
            "decision" -> "决定"
            "person" -> "人物"
            "fact" -> "事实"
            else -> "条目"
        }

        /** 一个时区里的"现在"属于哪一天,给测试和调试用 */
        fun todayIn(nowMs: Long, zone: ZoneId): LocalDate = TimeResolver.today(nowMs, zone)
    }
}
