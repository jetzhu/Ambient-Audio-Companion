package com.jetzhu.aac.ask

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.RecordingEntity
import com.jetzhu.aac.data.TranscriptSegmentEntity
import com.jetzhu.aac.query.CallTag
import com.jetzhu.aac.query.ReplyLimits
import com.jetzhu.aac.records.RecordStore
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 对话那条线(CONV-10):模型自己定查不查记录;说了"查一下我的记录"就一定查;回答边出边给;出处照样核对。
 */
@RunWith(AndroidJUnit4::class)
class ThreadEngineTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private lateinit var db: AacDatabase
    private lateinit var tools: AskTools

    private val asked = ArrayList<String>()
    private val tags = ArrayList<CallTag>()
    private var replies = ArrayDeque<String>()
    /** 假模型:按 3 个字一块地流出回复 */
    private val model = ThreadModel { system, user, tag, onDelta ->
        assertEquals(ConversePrompts.SYSTEM, system)
        asked += user; tags += tag
        val r = replies.removeFirstOrNull() ?: "没找到。"
        r.chunked(3).forEach(onDelta)
        AacResult.Success(r)
    }
    private val now = LocalDateTime.of(2026, 12, 9, 15, 0).atZone(shanghai).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AacDatabase::class.java).allowMainThreadQueries().build()
        tools = AskTools(db, RecordStore(db, now = { now }), zone = { shanghai })
        runBlocking {
            val start = now - 26 * 3600_000L
            db.recordingDao().insert(RecordingEntity(id = "rec-1", startTime = start, endTime = start + 60_000, durationMs = 60_000,
                filePath = "", fileSizeBytes = 0, sampleRate = 16_000, bitrateBps = 64_000, timeZone = "Asia/Shanghai"))
            listOf("预算这次先按八十万报", "研发那块要砍一点").forEachIndexed { i, t ->
                db.transcriptDao().insert(TranscriptSegmentEntity(recordingId = "rec-1", text = t, startMs = i * 20_000L, endMs = i * 20_000L + 15_000))
            }
        }
    }

    @After
    fun tearDown() = db.close()

    private fun engine() = ThreadEngine(tools, model, now = { now })

    @Test
    fun small_talk_is_answered_in_one_call_without_sending_any_records() = runBlocking {
        replies += "一公里大约是一千米。"
        val r = engine().answer(AskSession(), "一公里是多少米", spoken = true)
        assertEquals("一公里大约是一千米。", r.answer)
        assertFalse(r.lookedUp)
        assertEquals(1, asked.size)
        assertFalse("没发记录", asked[0].contains("材料"))
        assertTrue("说的一轮要提醒短", asked[0].contains("说出来的"))
        // 打的一轮:回答边出边给,一块一块原样上屏
        replies += "一公里大约是一千米。"
        val partials = ArrayList<String>()
        engine().answer(AskSession(), "一公里是多少米", spoken = false) { if (it.partial.isNotEmpty()) partials += it.partial }
        assertTrue("回答边出边给", partials.size >= 3 && partials.last() == "一公里大约是一千米。")
        assertEquals(CallTag.CONVERSE, tags[0].task)
        assertEquals(null, tags[0].fromMs)
    }

    @Test
    fun a_tool_call_is_not_streamed_to_the_screen_and_marks_the_turn_as_looked_up() = runBlocking {
        replies += """{"tool": "search", "query": "预算 budget"}"""
        replies += "预算先按八十万报 [S1]。"
        val partials = ArrayList<String>()
        val r = engine().answer(AskSession(), "我们上次说预算多少", spoken = false) { if (it.partial.isNotEmpty()) partials += it.partial }
        assertTrue("调工具的那一轮不往界面上流", partials.none { it.startsWith("{") })
        assertEquals(2, asked.size)
        assertTrue(asked[1].contains("八十万"))
        assertTrue(r.lookedUp)
        assertEquals(1, r.citations.size)
    }

    @Test
    fun citations_in_a_looked_up_answer_are_checked() = runBlocking {
        replies += """{"tool": "search", "query": "预算 budget"}"""
        replies += "预算先按八十万报 [S1],另外 [S99] 是编的。"
        val r = engine().answer(AskSession(), "我们上次说预算多少", spoken = false)
        assertTrue(r.lookedUp)
        assertEquals(1, r.citations.size)
        assertEquals(listOf("S99"), r.unknownHandles)
        assertTrue(tags[1].fromMs != null)
    }

    /** 存一条 AAC 以前说的话(CONV-7),检索时作为 A 开头的材料给模型 */
    private suspend fun saveAacReply(id: String, text: String) {
        val at = now - 20 * 3600_000L
        assertTrue(RecordStore(db, now = { now }).saveAssistantTurn(com.jetzhu.aac.data.AssistantTurnEntity(
            id = id, threadId = "th", seq = 1, startMs = at, endMs = at + 4_000, replyToStartMs = at - 10_000, replyToEndMs = at - 5_000,
            text = text, language = "zh", spoken = true, interrupted = false, lookedUp = false, sources = "[]",
            generator = "LOCAL/m", fallbackFrom = null, promptVersion = "conv-1", createdAt = at, updatedAt = at,
        )))
    }

    @Test
    fun a_source_number_of_aacs_own_reply_is_recognised_and_flagged_when_it_is_the_only_source() = runBlocking {
        // 2026-12-24 以前出处的规则只认 S I N D:回答里的 [A1] 认不出来(不是出处、点不开),"出处只有 AAC 自己的话"的提醒永远出不来
        saveAacReply("t1", "猫的名字可以叫 Whiskers。")
        replies += """{"tool": "search", "query": "Whiskers"}"""
        replies += "AAC 当时建议叫 Whiskers [A1]。"
        val r = engine().answer(AskSession(), "AAC 之前建议猫叫什么名字", spoken = false)
        assertTrue("AAC 的话作为材料给了模型,写明是 AAC 当时说的", asked[1].contains("[A1]") && asked[1].contains("AAC 当时说"))
        assertEquals(1, r.citations.size)
        assertEquals(Excerpt.Kind.ASSISTANT, r.citations[0].excerpt.kind)
        assertEquals("A1", r.citations[0].excerpt.handle)
        assertEquals(emptyList<String>(), r.unknownHandles)
        assertFalse(r.uncited)
        assertTrue("出处只有 AAC 自己以前的回答:标出来", r.onlyAacSources)

        // 出处里还有记录里的原话:不标
        replies += """{"tool": "search", "query": "预算 Whiskers"}"""
        replies += "预算先按八十万报 [S1],AAC 也说过 [A1]。"
        val both = engine().answer(AskSession(), "预算和猫的名字", spoken = false)
        assertEquals(listOf(Excerpt.Kind.SENTENCE, Excerpt.Kind.ASSISTANT), both.citations.map { it.excerpt.kind })
        assertFalse(both.onlyAacSources)
    }

    @Test
    fun every_kind_of_source_number_is_recognised_in_brackets_only() {
        // 每一种材料的字母都认(照 Excerpt.Kind 列,以后多一种不会漏),大小写、全角括号、一个括号里几个都行
        for (k in Excerpt.Kind.entries) assertEquals(listOf("${k.prefix}7"), AskEngine.citedHandles("见 [${k.prefix}7]。"))
        assertEquals(listOf("A1", "S2", "A3"), AskEngine.citedHandles("AAC 说过 [A1],原话是【S2, a3】,又见 [A1]"))
        assertEquals("正文里的 A4、S21 不是出处", emptyList<String>(), AskEngine.citedHandles("用 A4 纸打印,手机是 S21。"))
        val marks = AskEngine.cites("前面 [A1][S2] 后面 [不是编号] 结尾【D3】")
        assertEquals(listOf(listOf("A1"), listOf("S2"), listOf("D3")), marks.map { it.handles })
        assertEquals("[A1]", "前面 [A1][S2] 后面 [不是编号] 结尾【D3】".substring(marks[0].range))
        // 和电脑、网页同一条规则:挨着汉字、标点的认;挨着英文字母或数字的不认;数字只认半角
        assertEquals(listOf("S1", "S2", "S3", "N4"), AskEngine.citedHandles("预算八十万 [见S1] 还有 [S1和S2]、【S3、N4】"))
        assertEquals(emptyList<String>(), AskEngine.citedHandles("[XS1] [S1x] [S12345678] [S１] [2S3]"))
        // 还没开始问模型就被停下的一轮:空白的"已停下"
        val early = AskResult.stoppedBeforeAsking("钥匙在哪", spoken = true, elapsedMs = 3)
        assertTrue(early.stopped && early.answer.isEmpty() && early.spoken && !early.lookedUp && early.error == null && early.zh)
    }

    /** 假模型:流出 [said] 以后停在那里不动,直到这次调用被取消(像一个还在写的回答) */
    private class Hanging(private val said: String, private val before: ArrayDeque<String> = ArrayDeque()) : ThreadModel {
        val streaming = CompletableDeferred<Unit>()
        val asked = ArrayList<String>()
        /** 最后一次调用往外交字的口子:真的模型是在别的线程上出字的,调用被取消以后还可能再交来一两个字 */
        @Volatile var late: ((String) -> Unit)? = null
        override suspend fun ask(system: String, user: String, tag: CallTag, onDelta: (String) -> Unit): AacResult<String> {
            asked += user
            before.removeFirstOrNull()?.let { r -> r.chunked(3).forEach(onDelta); return AacResult.Success(r) }
            late = onDelta
            said.chunked(3).forEach(onDelta)
            streaming.complete(Unit)
            awaitCancellation()
        }
    }

    @Test
    fun a_reply_stopped_while_it_is_arriving_stays_in_the_thread_marked_stopped() = runBlocking {
        // 说的一轮,回答还在出的时候用户让 AAC 停下(或者对话结束了):AskRunner 取消这个协程。已经交给界面的那部分留下来
        val hanging = Hanging("预算这次先按八十万报 [S1]。研发那块要砍一点,具体砍多少还要再",
            ArrayDeque(listOf("""{"tool": "search", "query": "预算 budget"}""")))
        val session = AskSession()
        val handed = ArrayList<String>()
        // 和 AskRunner 一样:结果在被取消的那个协程里面接着用(从外面 await 一个被取消的协程只会拿到取消)
        var got: AskResult? = null
        val call = launch(Dispatchers.Default) {
            got = ThreadEngine(tools, hanging, now = { now }).answer(session, "我们上次说预算多少", spoken = true) { if (it.partial.isNotEmpty()) handed += it.partial }
        }
        withTimeout(10_000) { hanging.streaming.await() }
        call.cancel()
        withTimeout(10_000) { call.join() }
        val r = got!!
        assertTrue("标着被停下", r.stopped)
        assertTrue("留下的是已经交给界面的那部分,不是模型写了还没交的", handed.isNotEmpty() && r.answer == handed.last().trim() && r.answer.startsWith("预算这次先按八十万报"))
        assertFalse("没交出去的半句不在里面", r.answer.contains("还要再"))
        assertEquals("那部分里写了的出处照样核对、能点开", listOf("S1"), r.citations.map { it.excerpt.handle })
        assertTrue(r.lookedUp)
        assertEquals(listOf("search"), r.toolLog)
        assertFalse("没答完:不算找到了,也不提醒没写出处", r.found || r.uncited)
        assertEquals(null, r.error)
        assertTrue("留在对话里", session.turns.single() === r)
        // 被取消的那次调用晚到的字:不再往外交(2026-12-24 在模拟器上:它把"正在回答"写了回去,后面的问题都提不了)
        val before = handed.size
        hanging.late!!("讨论。下周一再定这件事情好了。后面还有很多很多话要说的。")
        assertEquals("晚到的字不算进度", before, handed.size)
        assertEquals(1, session.turns.size)

        // 追问:模型看得见刚才问了什么、答到哪儿、是被用户停下的
        replies += "八十万。"
        val next = engine().answer(session, "说短一点", spoken = true)
        assertEquals("八十万。", next.answer)
        assertFalse(next.stopped)
        assertTrue(asked.last(), asked.last().contains("我们上次说预算多少") && asked.last().contains("说到这里,用户让它停下了"))
    }

    @Test
    fun a_reply_stopped_before_any_of_it_arrived_is_kept_as_an_empty_stopped_turn() = runBlocking {
        val hanging = Hanging("")
        val session = AskSession()
        var got: AskResult? = null
        val call = launch(Dispatchers.Default) { got = ThreadEngine(tools, hanging, now = { now }).answer(session, "一公里是多少米", spoken = true) }
        withTimeout(10_000) { hanging.streaming.await() }
        call.cancel()
        withTimeout(10_000) { call.join() }
        val r = got!!
        assertTrue(r.stopped)
        assertEquals("", r.answer)
        assertFalse(r.lookedUp)
        replies += "一千米。"
        engine().answer(session, "那一公里呢", spoken = true)
        assertTrue(asked.last(), asked.last().contains("还没开始回答,用户就让它停下了"))
    }

    @Test
    fun saying_check_my_records_makes_the_code_search_first() = runBlocking {
        replies += "预算先按八十万报 [S1]。"
        val r = engine().answer(AskSession(), "查一下我的记录,预算是多少", spoken = true)
        assertTrue(r.lookedUp)
        assertEquals(1, asked.size)
        assertTrue("材料先给了", asked[0].contains("八十万"))
        assertTrue(asked[0].contains("用户要求查记录"))
        assertTrue(r.found)
    }

    @Test
    fun the_lookup_request_is_recognised_in_its_variants() {
        for (q in listOf("查一下我的记录 预算", "查查记录:预算", "AAC,查我的记录,预算", "Check my records: the budget", "search my records for budget", "查一下我的纪录"))
            assertTrue(q, ThreadEngine.asksToLookUp(q))
        for (q in listOf("一公里是多少米", "帮我写一首诗", "我记录一下:明天开会"))
            assertFalse(q, ThreadEngine.asksToLookUp(q))
    }

    @Test
    fun the_model_s_own_tool_call_formats_are_understood() {
        fun tool(r: String) = (ThreadEngine.classify(r) as ThreadEngine.Move.Tool)
        assertEquals("search", tool("""{"tool": "search", "query": "x"}""").name)
        assertEquals("list_notes", tool("\n```json\n{\"tool\": \"list_notes\", \"from\": \"2026-12-01\"}\n```").name)
        assertEquals("search", tool("<tool_call>\n{\"tool\": \"search\", \"query\": \"预算\"}\n</tool_call>").name)
        val f = tool("<tool_call>\n<function=search>\n<parameter=query>\n预算 budget\n</parameter>\n</function>\n</tool_call>")
        assertEquals("search", f.name)
        assertEquals("\"预算 budget\"", f.args["query"].toString())
        // 坏 JSON(少了引号和括号)也认
        val broken = tool("{\"tool\": \"search\", \"query\": \"市场投放 超 预算}")
        assertEquals("\"市场投放 超 预算\"", broken.args["query"].toString())
        // 先说一小句再写 JSON
        assertEquals("search", tool("I'll look through your records.\n\n{\"tool\": \"search\", \"query\": \"hike\"}").name)
        // 重复的标签、写不出东西:算格式错
        assertEquals(ThreadEngine.Move.Bad, ThreadEngine.classify("<tool_call> <tool_call> <tool_call>"))
        assertEquals(ThreadEngine.Move.Answer("就这样。"), ThreadEngine.classify("就这样。"))
        assertEquals(ThreadEngine.Move.Answer("好"), ThreadEngine.classify("""{"answer": "好", "found": true}"""))
    }

    @Test
    fun spoken_turns_get_fewer_tool_calls_and_stop_asking_for_more_tools() = runBlocking {
        repeat(6) { replies += """{"tool": "search", "query": "预算"}""" }
        val r = engine().answer(AskSession(), "预算的事", spoken = true)
        assertEquals(ThreadEngine.SPOKEN.maxToolCalls, r.toolCalls)
        assertTrue(r.answer.isNotBlank())
    }

    @Test
    fun earlier_turns_are_carried_both_typed_and_spoken() = runBlocking {
        val s = AskSession()
        replies += "你好。"
        engine().answer(s, "你好", spoken = true)
        replies += "好的。"
        engine().answer(s, "再说一遍", spoken = false)
        assertTrue(asked[1].contains("用户(说):你好"))
        assertTrue(asked[1].contains("AAC:你好。"))
        assertTrue(asked[1].contains("这一轮是打字的"))
    }

    @Test
    fun a_garbled_tool_call_gets_one_format_reminder_then_ends_as_not_found() = runBlocking {
        replies += "<tool_call> <tool_call>"
        replies += "预算先按八十万报 [S1]。"
        val r = engine().answer(AskSession(), "预算的事", spoken = false)
        assertTrue(asked[1].contains("格式不对"))
        assertEquals("预算先按八十万报 [S1]。", r.answer)
    }

    @Test
    fun a_follow_up_answered_from_carried_sources_counts_as_looked_up() = runBlocking {
        val s = AskSession()
        replies += """{"tool": "search", "query": "预算"}"""
        replies += "预算先按八十万报 [S1]。"
        engine().answer(s, "预算是多少", spoken = false)
        replies += "上次说的是八十万 [S1]。"
        val r = engine().answer(s, "再说一遍", spoken = false)
        assertTrue(r.lookedUp)
        assertEquals(0, r.toolCalls)
    }

    @Test
    fun while_locked_with_chat_only_it_never_looks_in_records() = runBlocking {
        replies += """{"tool": "search", "query": "预算"}"""
        replies += "要先解锁手机才能查。"
        val r = engine().answer(AskSession(), "查一下我的记录:预算是多少", spoken = true, recordsAllowed = false)
        assertTrue(asked[0].contains("手机锁着"))
        assertEquals(false, r.lookedUp)
        assertEquals(0, r.toolCalls)
        assertEquals("要先解锁手机才能查。", r.answer)
    }

    // ---------------------------------------------------------------- 答复上限的分档(2026-12-13)

    private val calls = ArrayList<ReplyLimits.Call>()

    /** 假模型:记下每一轮给的路和档 */
    private val tiered = object : ThreadModel {
        override suspend fun ask(system: String, user: String, tag: CallTag, onDelta: (String) -> Unit): AacResult<String> =
            error("提问的循环要带上路和档")

        override suspend fun ask(system: String, user: String, tag: CallTag, reply: ReplyLimits.Call, onDelta: (String) -> Unit): AacResult<String> {
            calls += reply
            return model.ask(system, user, tag, onDelta)
        }
    }

    private fun tieredEngine() = ThreadEngine(tools, tiered, now = { now })

    @Test
    fun typed_turns_use_the_typed_path_and_spoken_turns_the_conversation_path() = runBlocking {
        replies += "一千米。"
        tieredEngine().answer(AskSession(), "一公里是多少米", spoken = false)
        replies += "一千米。"
        tieredEngine().answer(AskSession(), "一公里是多少米", spoken = true)
        assertEquals(listOf(ReplyLimits.Path.TYPED, ReplyLimits.Path.CONVERSATION), calls.map { it.path })
        assertEquals(listOf(false, false), calls.map { it.hard })
        assertEquals("整个提问的时间照普通档", listOf(300_000L, 120_000L), calls.map { it.questionLeftMs })
    }

    @Test
    fun a_question_about_a_whole_month_is_hard() = runBlocking {
        replies += "没找到。"
        tieredEngine().answer(AskSession(), "上个月我都跟谁开过会", spoken = true)
        assertEquals(ReplyLimits.Call(ReplyLimits.Path.CONVERSATION, hard = true, questionLeftMs = 180_000L, thinking = false), calls.single())
    }

    @Test
    fun a_round_with_a_lot_of_material_becomes_hard_and_the_question_time_follows_it() = runBlocking {
        runBlocking {
            db.transcriptDao().insert(TranscriptSegmentEntity(recordingId = "rec-1", text = "季度预算" + "很长的一段话".repeat(1400),
                startMs = 40_000L, endMs = 55_000L))
        }
        replies += """{"tool": "search", "query": "季度预算"}"""
        replies += "预算先按八十万报 [S1]。"
        tieredEngine().answer(AskSession(), "季度预算是多少", spoken = false)
        assertEquals(2, calls.size)
        assertFalse("第一轮还没有材料", calls[0].hard)
        assertTrue("材料到了 8000 字,这一轮算难", asked[1].length > 8000 && calls[1].hard)
        assertEquals(listOf(300_000L, 600_000L), calls.map { it.questionLeftMs })
    }

    // ---------------------------------------------------------------- 说的一轮:平时不思考,回答交出去之前先看一眼(CONV-19)

    private companion object {
        /** 编的:思考被掐断以后漏进回答里的样子(英文的) */
        const val LEAK_EN = "one s three\" - the user wants me to check which excerpt they mean. I should look at the records first. " +
            "Let me call the tool with a short query. Actually, the rules say a spoken answer has to be short, so I need to keep it brief. " +
            "The user is asking about the dictionary again, and the materials given mention the study and the living room."

        /** 编的:中文的 */
        const val LEAK_ZH = "的记录。其实材料里已经给了一些,但我不应该只依赖给出的材料。让我查一下昨天的完整记录。" +
            "用户问的是昨天说过的事,我应该列出这一天的笔记,让我调用工具。"
    }

    /** 记下交出去的回答和"作废"的信号 */
    private class Seen {
        val partials = ArrayList<String>()
        val resets = ArrayList<ThreadEngine.Reset>()
        val on: (ThreadEngine.Progress) -> Unit = { p -> p.reset?.let { resets += it }; if (p.partial.isNotEmpty()) partials += p.partial }
    }

    @Test
    fun spoken_turns_do_not_think_unless_the_user_asks_for_care() = runBlocking {
        replies += "一千米。"
        tieredEngine().answer(AskSession(), "一公里是多少米", spoken = true)
        replies += "没找到。"
        tieredEngine().answer(AskSession(), "帮我找找词典在哪里", spoken = true)
        replies += "没找到。"
        tieredEngine().answer(AskSession(), "帮我找找词典在哪里", spoken = false)
        assertEquals("说的平时不思考;说了\"帮我找找\"才思考;打的照旧思考", listOf(false, true, true), calls.map { it.thinking })
        assertEquals("要仔细的那一轮按对话的难档", ReplyLimits.Call(ReplyLimits.Path.CONVERSATION, hard = true, questionLeftMs = 180_000L), calls[1])
        assertFalse("平时说的一轮还是普通档", calls[0].hard)
    }

    @Test
    fun asking_for_care_is_recognised_in_its_variants() {
        for (q in listOf(
            "帮我找找", "帮我找找词典在哪", "你仔细想想", "好好找一下", "查查我昨天说了什么", "认真看一下", "再想一想",
            "Help me search carefully.", "think about it carefully", "Take your time", "can you double-check that", "look at it in detail",
        )) assertTrue(q, ThreadEngine.asksForCare(q))
        for (q in listOf("词典在哪里", "一公里是多少米", "帮我找一下词典", "明天几点开会", "where is the dictionary", "what time is it", "thanks"))
            assertFalse(q, ThreadEngine.asksForCare(q))
        // 英文按词比:不会在别的词里面、跨着词凑出来;"认真""详细""全面"单说不算
        for (q in listOf(
            "What do you think about it?", "I'll think about it, what's next?", "the main details are fine", "Is the thoroughfare open",
            "你是认真的吗", "全面屏手机多少钱", "详细地址是什么",
        )) assertFalse(q, ThreadEngine.asksForCare(q))
        for (q in listOf("Think it through.", "be thorough", "详细说说昨天的会", "认真找一下", "全面总结一下")) assertTrue(q, ThreadEngine.asksForCare(q))
        // 识别出来的话:英文词后面直接贴着汉字;"详细的说"(识别器常把"地"写成"的")
        for (q in listOf("CAREFULLY找一下", "帮我look closely看看", "详细的说一下昨天的会", "详细的讲讲")) assertTrue(q, ThreadEngine.asksForCare(q))
    }

    @Test
    fun a_spoken_reply_that_reads_like_thinking_is_dropped_and_asked_again_without_thinking() = runBlocking {
        replies += LEAK_EN
        replies += "词典在书房书架第二层。"
        val seen = Seen()
        val r = tieredEngine().answer(AskSession(), "帮我找找词典在哪里", spoken = true, onProgress = seen.on)
        assertEquals("词典在书房书架第二层。", r.answer)
        assertEquals(null, r.error)
        assertEquals("先思考着问;被丢掉以后这次提问不再思考", listOf(true, false), calls.map { it.thinking })
        assertTrue("告诉模型上一条不能用、要直接答", asked[1].contains("上一条回复不能用") && asked[1].contains("直接回答用户"))
        assertTrue("想的过程一个字都没交出去", seen.partials.isEmpty() && seen.resets.isEmpty())
        assertEquals("被丢掉的那一轮不算用了工具", 0, r.toolCalls)
    }

    @Test
    fun a_reply_that_only_shows_itself_as_not_an_answer_once_complete_is_dropped_too() = runBlocking {
        // 流的时候看不出来、出完才看得出来的(整条只有一个编号;包在 {"answer": …} 里、流的时候没判的)
        for (first in listOf("[ S1 ]", "{\"answer\": \"The user is asking about the dictionary.\"}")) {
            asked.clear(); calls.clear()
            replies += first
            replies += "词典在书房书架第二层。"
            val seen = Seen()
            val r = tieredEngine().answer(AskSession(), "帮我找找词典在哪里", spoken = true, onProgress = seen.on)
            assertEquals(first, "词典在书房书架第二层。", r.answer)
            assertEquals(first, listOf(true, false), calls.map { it.thinking })
            assertTrue(first, asked[1].contains("上一条回复不能用"))
            assertTrue(first, seen.partials.isEmpty() && seen.resets.isEmpty())
        }
    }

    @Test
    fun a_planning_sentence_followed_by_a_tool_call_is_run_as_a_tool_call() = runBlocking {
        // "让我查一下……" + 工具调用:是调工具,不是想的过程漏出来(只有那句话、后面没有调用的才是)
        for (first in listOf(
            "让我查一下昨天的记录。\n\n{\"tool\": \"list_notes\", \"from\": \"2026-12-08\", \"to\": \"2026-12-08\"}",
            "Let me search the records for recent mentions of what someone said.\n\n{\"tool\": \"search\", \"query\": \"预算\"}",
            "I need to check S3 for the exact words.\n\n{\"tool\": \"read\", \"handle\": \"S3\"}",
        )) {
            asked.clear()
            replies += first
            replies += "预算先按八十万报。"
            val seen = Seen()
            val r = engine().answer(AskSession(), "昨天说了什么", spoken = true, onProgress = seen.on)
            assertEquals(first, 1, r.toolCalls)
            assertEquals(first, "预算先按八十万报。", r.answer)
            assertEquals(first, 2, asked.size)
            assertFalse(first, asked[1].contains("上一条回复不能用"))
            assertTrue(first, seen.partials.none { "让我" in it || "Let me" in it || "I need" in it })
        }
    }

    @Test
    fun a_sentence_that_already_reads_like_thinking_is_still_run_when_a_tool_call_follows() = runBlocking {
        // 先看这一轮给的材料编号是什么(代码先检索了一次)
        replies += "预算先按八十万报。"
        engine().answer(AskSession(), "查一下我的记录,预算是多少", spoken = true)
        val handle = Regex("\\[(S\\d+)]").find(asked[0])!!.groupValues[1]
        // 那句话拿给过的编号当词用:三样迹象,还没到 { 就够得上"不是回答"了——但才开头,后面跟着的是工具调用,不能掐
        val preamble = "Let me look up the original words for $handle again."
        assertEquals(SpokenGuard.Verdict.LEAK,
            SpokenGuard.judge(preamble, SpokenGuard.Turn(zh = false, handles = setOf(handle)), done = false).verdict)
        asked.clear()
        replies += "$preamble\n\n{\"tool\": \"read\", \"handle\": \"$handle\"}"
        replies += "预算先按八十万报。"
        val seen = Seen()
        val r = engine().answer(AskSession(), "查一下我的记录,预算是多少", spoken = true, onProgress = seen.on)
        assertEquals("预算先按八十万报。", r.answer)
        assertEquals("工具调用照常执行", 1, r.toolCalls)
        assertEquals(2, asked.size)
        assertFalse("没有被当成想的过程重问", asked[1].contains("上一条回复不能用"))
        assertTrue("那句话一个字都没交出去", seen.partials.none { "Let me" in it })
        // 只有那句话、后面没有调用:出完以后丢掉重问
        asked.clear()
        replies += preamble
        replies += "预算先按八十万报。"
        assertEquals("预算先按八十万报。", engine().answer(AskSession(), "查一下我的记录,预算是多少", spoken = true).answer)
        assertTrue(asked[1].contains("上一条回复不能用"))
    }

    @Test
    fun the_re_ask_after_a_dropped_reply_carries_the_same_notices() = runBlocking {
        replies += LEAK_EN
        replies += "要先解锁手机才能查。"
        val r = engine().answer(AskSession(), "词典在哪里", spoken = true, recordsAllowed = false)
        assertTrue(asked[0].contains("手机锁着"))
        assertTrue("重问时还带着锁屏的提醒", asked[1].contains("手机锁着") && asked[1].contains("上一条回复不能用"))
        assertEquals("要先解锁手机才能查。", r.answer)
    }

    @Test
    fun a_notice_about_the_previous_reply_is_not_repeated_a_round_late() = runBlocking {
        // 手机锁着(不能查记录):第一条被丢掉 → 第二条去调工具(不让调)→ 第三次问
        replies += LEAK_EN
        replies += "{\"tool\": \"search\", \"query\": \"词典\"}"
        replies += "要先解锁手机才能查。"
        val r = engine().answer(AskSession(), "词典在哪里", spoken = true, recordsAllowed = false)
        assertEquals("要先解锁手机才能查。", r.answer)
        assertEquals(3, asked.size)
        assertTrue("第二次:上一条不能用;查不了记录就不提怎么查", asked[1].contains("上一条回复不能用") && !asked[1].contains("要查记录就整条"))
        assertTrue("第三次:锁屏的提醒还在,工具用完的提醒是新的", asked[2].contains("手机锁着") && asked[2].contains("不要再调用工具"))
        assertFalse("讲上一条回复的那条只管一次(这时上一条是工具调用,不是想的过程)", asked[2].contains("上一条回复不能用"))
        // 还能查记录的时候,丢掉以后的提醒里说怎么查
        asked.clear()
        replies += LEAK_EN
        replies += "词典在书房书架第二层。"
        engine().answer(AskSession(), "词典在哪里", spoken = true)
        assertTrue(asked[1].contains("上一条回复不能用") && asked[1].contains("要查记录就整条只回复一个 JSON 对象"))
    }

    @Test
    fun a_bare_handle_from_an_earlier_turn_still_counts_as_a_sign() = runBlocking {
        // 前一轮引过 [S1];这一轮模型只写了一句打算、拿编号当词用("…for S1"):三样迹象,丢掉重问
        val s = AskSession()
        replies += "{\"tool\": \"search\", \"query\": \"预算\"}"
        replies += "上次说预算先按八十万报 [S1]。"
        engine().answer(s, "我们上次说预算多少", spoken = true)
        assertTrue(s.turns.last().answer.contains("[S1]"))
        // 中间隔几轮:引过的材料不再给了,但历史里还看得见
        repeat(3) { replies += "一公里是一千米。"; engine().answer(s, "一公里是多少米", spoken = true) }
        asked.clear()
        replies += "Let me look up the original words for S1 again."
        replies += "The budget was eight hundred thousand."
        val r = engine().answer(s, "what was the first one again", spoken = true)
        assertEquals("The budget was eight hundred thousand.", r.answer)
        assertEquals(2, asked.size)
        assertFalse("这一轮没有再给 S1 的材料", asked[0].contains("材料(按时间先后)"))
    }

    @Test
    fun a_long_reply_the_user_asked_for_is_kept_even_with_one_such_phrase() = runBlocking {
        val story = "好的,让我来给你讲个故事。" + "从前有一座山,山里有一座庙。".repeat(26)
        replies += story
        assertEquals(story, engine().answer(AskSession(), "给我讲个故事", spoken = true).answer)
        assertEquals(1, asked.size)
        // 没要长的:同样的回复不要,重问时要它一两句话
        replies += story
        replies += "词典在书房书架第二层。"
        assertEquals("词典在书房书架第二层。", engine().answer(AskSession(), "词典在哪里", spoken = true).answer)
        assertTrue(asked.last().contains("上一条回复不能用") && asked.last().contains("一两句话"))
    }

    @Test
    fun ordinary_answers_that_used_to_look_suspicious_are_kept() = runBlocking {
        // 英文原话 + 中文解释;问的就是用户的事;用户要的英文句子
        for ((q, a) in listOf(
            "Let me get back to you on that 是什么意思" to "\"Let me get back to you on that\" 意思是他晚点再回复你。",
            "昨天产品会上用户有什么反馈" to "用户说加载太慢,还希望能离线用。",
            "用 should 造个句子" to "I should go to bed early tonight.",
        )) {
            asked.clear()
            replies += a
            val r = engine().answer(AskSession(), q, spoken = true)
            assertEquals(q, a, r.answer)
            assertEquals(q, 1, asked.size)
        }
    }

    @Test
    fun the_chinese_kind_is_dropped_too() = runBlocking {
        replies += LEAK_ZH
        replies += "昨天说了体检改到周四上午。"
        val seen = Seen()
        val r = engine().answer(AskSession(), "昨天说了什么", spoken = true, onProgress = seen.on)
        assertEquals("昨天说了体检改到周四上午。", r.answer)
        assertTrue(seen.partials.toString(), seen.partials.none { "让我" in it || "用户" in it })
    }

    @Test
    fun two_such_replies_in_a_row_end_the_turn_without_an_answer() = runBlocking {
        replies += LEAK_EN
        replies += LEAK_ZH
        val r = engine().answer(AskSession(), "词典在哪里", spoken = true)
        assertEquals(ThreadEngine.NOT_AN_ANSWER, r.error)
        assertEquals("", r.answer)
        assertEquals("只重问一次", 2, asked.size)
    }

    @Test
    fun a_long_english_reply_to_a_chinese_question_is_dropped_and_typed_turns_are_not_judged() = runBlocking {
        val english = "The dictionary is on the second shelf of the bookcase in the study. ".repeat(14)
        replies += english
        replies += "词典在书房书架第二层。"
        assertEquals("词典在书房书架第二层。", engine().answer(AskSession(), "词典在哪里", spoken = true).answer)
        // 用英文问的,同样的回答就是回答
        replies += "The dictionary is on the second shelf of the bookcase in the study."
        assertEquals(null, engine().answer(AskSession(), "where is the dictionary", spoken = true).error)
        // 打的一轮不查:屏幕上看得到全文
        replies += LEAK_EN
        assertEquals(LEAK_EN, engine().answer(AskSession(), "词典在哪里", spoken = false).answer)
    }

    @Test
    fun a_spoken_answer_is_handed_over_a_sentence_at_a_time_once_more_has_arrived() = runBlocking {
        val s1 = "词典在书房书架第二层。"
        val s2 = "下午你又问过是不是在客厅茶几上。"
        val s3 = "这个后来没有确认过,先去书房看看。"
        replies += s1 + s2 + s3
        val seen = Seen()
        val r = engine().answer(AskSession(), "词典在哪里", spoken = true, onProgress = seen.on)
        assertEquals("最后一句等回答出完再给", listOf(s1, s1 + s2), seen.partials)
        assertEquals(s1 + s2 + s3, r.answer)
        assertTrue(seen.resets.isEmpty())
    }

    @Test
    fun what_is_said_before_a_tool_call_is_not_handed_over() = runBlocking {
        replies += "我查一下你的记录。\n\n{\"tool\": \"search\", \"query\": \"预算\"}"
        replies += "预算先按八十万报 [S1]。另外研发那块要砍一点 [S2],这两条是同一天说的。"
        val seen = Seen()
        val r = engine().answer(AskSession(), "预算是多少", spoken = true, onProgress = seen.on)
        assertTrue(r.lookedUp)
        assertEquals("调工具之前那一句没交出去", listOf("预算先按八十万报 [S1]。"), seen.partials)
        assertTrue(seen.resets.isEmpty())
    }

    @Test
    fun words_handed_over_before_a_tool_call_are_followed_by_a_fresh_start() = runBlocking {
        // 调工具之前说了两句:第一句后面不是 {,交出去了;这一轮结果是调工具,后面的回答要从头算
        replies += "好的,我先看一下你的记录。稍等一下我马上查。\n{\"tool\": \"search\", \"query\": \"预算\"}"
        replies += "预算先按八十万报 [S1]。"
        val seen = Seen()
        val r = engine().answer(AskSession(), "预算是多少", spoken = true, onProgress = seen.on)
        assertEquals(listOf("好的,我先看一下你的记录。"), seen.partials)
        assertEquals(listOf(ThreadEngine.Reset.NEW_TEXT), seen.resets)
        assertEquals("预算先按八十万报 [S1]。", r.answer)
    }

    @Test
    fun text_already_handed_over_is_taken_back_when_the_reply_turns_out_to_be_thinking() = runBlocking {
        // 开头两句像回答,后面才露出来是想的过程:第一句已经交出去了(第二句后面跟着的就不对了,没交)
        replies += "词典应该在书房的书架上面。下午你又问过一次是不是在客厅。" + LEAK_EN.substringAfter("- ")
        replies += "词典在书房书架第二层。"
        val seen = Seen()
        val r = engine().answer(AskSession(), "词典在哪里", spoken = true, onProgress = seen.on)
        assertEquals(listOf("词典应该在书房的书架上面。"), seen.partials)
        assertEquals("交出去的那一句要收回", listOf(ThreadEngine.Reset.TAKE_BACK), seen.resets)
        assertEquals("词典在书房书架第二层。", r.answer)
    }

    @Test
    fun a_reply_that_is_clearly_thinking_is_cut_off_instead_of_waited_for() = runBlocking {
        var turn = 0
        var emitted = 0
        var cancelled = false
        val runaway = LEAK_EN.repeat(40)
        val slow = ThreadModel { _, _, _, onDelta ->
            if (turn++ > 0) return@ThreadModel AacResult.Success("词典在书房书架第二层。".also(onDelta))
            try {
                for (piece in runaway.chunked(20)) { onDelta(piece); emitted += piece.length; kotlinx.coroutines.yield() }
            } catch (e: kotlinx.coroutines.CancellationException) { cancelled = true; throw e }
            AacResult.Success(runaway)
        }
        val r = ThreadEngine(tools, slow, now = { now }).answer(AskSession(), "词典在哪里", spoken = true)
        assertTrue("这次调用被掐掉了", cancelled)
        assertTrue("没等它写完:只出了 $emitted 个字", emitted < 1_000)
        assertEquals("词典在书房书架第二层。", r.answer)
    }

    @Test
    fun answer_shaped_json_with_a_fake_tool_name_is_an_answer() {
        assertEquals(ThreadEngine.Move.Answer("八十万"), ThreadEngine.classify("""{"tool": "answer", "answer": "八十万"}"""))
        assertEquals(ThreadEngine.Move.Answer("八十万"), ThreadEngine.classify("\n{\"tool\": null, \"answer\": \"八十万\"}"))
        assertTrue(ThreadEngine.classify("""{"tool": "search", "query": "预算", "answer": "x"}""") is ThreadEngine.Move.Tool)
    }
}
