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
import kotlinx.coroutines.runBlocking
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
        val partials = ArrayList<String>()
        val r = engine().answer(AskSession(), "一公里是多少米", spoken = true) { if (it.partial.isNotEmpty()) partials += it.partial }
        assertEquals("一公里大约是一千米。", r.answer)
        assertFalse(r.lookedUp)
        assertEquals(1, asked.size)
        assertFalse("没发记录", asked[0].contains("材料"))
        assertTrue("说的一轮要提醒短", asked[0].contains("说出来的"))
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
        assertEquals(ReplyLimits.Call(ReplyLimits.Path.CONVERSATION, hard = true, questionLeftMs = 180_000L), calls.single())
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

    @Test
    fun answer_shaped_json_with_a_fake_tool_name_is_an_answer() {
        assertEquals(ThreadEngine.Move.Answer("八十万"), ThreadEngine.classify("""{"tool": "answer", "answer": "八十万"}"""))
        assertEquals(ThreadEngine.Move.Answer("八十万"), ThreadEngine.classify("\n{\"tool\": null, \"answer\": \"八十万\"}"))
        assertTrue(ThreadEngine.classify("""{"tool": "search", "query": "预算", "answer": "x"}""") is ThreadEngine.Move.Tool)
    }
}
