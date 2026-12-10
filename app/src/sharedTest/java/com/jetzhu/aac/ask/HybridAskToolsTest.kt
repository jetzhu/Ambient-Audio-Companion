package com.jetzhu.aac.ask

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.RecordingEntity
import com.jetzhu.aac.data.TranscriptSegmentEntity
import com.jetzhu.aac.records.RecordStore
import com.jetzhu.aac.records.SearchText
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 先问电脑、再问自己(QA-9):分界线前问电脑,之后问手机;电脑连不上整段只问手机并标出来;
 * 电脑上的材料"读原话"回电脑读;模型看到的说明和只查手机时一样的写法。电脑是照脚本回答的假电脑。
 */
@RunWith(AndroidJUnit4::class)
class HybridAskToolsTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private lateinit var db: AacDatabase
    private lateinit var store: RecordStore

    private val now = at(2026, 12, 9, 15, 0)
    private val cutoff = at(2026, 12, 9, 14, 0)

    /** 假电脑收到的调用:工具名 + 请求体 */
    private val calls = ArrayList<Pair<String, JSONObject>>()
    private var down = false
    private var replies: (String, JSONObject) -> JSONObject? = { _, _ -> JSONObject().put("excerpts", JSONArray()) }
    private val pc = object : PcRecordsApi {
        override suspend fun call(tool: String, body: JSONObject): JSONObject? {
            calls += tool to body
            if (down) throw IOException("records_unreachable")
            return replies(tool, body)
        }
    }

    private fun at(y: Int, mo: Int, d: Int, h: Int, mi: Int): Long =
        LocalDateTime.of(y, mo, d, h, mi).atZone(shanghai).toInstant().toEpochMilli()

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AacDatabase::class.java).allowMainThreadQueries().build()
        store = RecordStore(db, now = { now })
    }

    @After
    fun tearDown() = db.close()

    private fun tools() = HybridAskTools(db, store, pc, cutoff, zone = { shanghai })

    private fun talk(id: String, startMs: Long, vararg lines: String) = runBlocking {
        db.recordingDao().insert(
            RecordingEntity(
                id = id, startTime = startMs, endTime = startMs + lines.size * 20_000L, durationMs = lines.size * 20_000L,
                filePath = "", fileSizeBytes = 0, sampleRate = 16_000, bitrateBps = 64_000, timeZone = "Asia/Shanghai",
            )
        )
        lines.forEachIndexed { i, text ->
            db.transcriptDao().insert(TranscriptSegmentEntity(recordingId = id, text = text, startMs = i * 20_000L, endMs = i * 20_000L + 15_000))
        }
    }

    private fun ex(kind: String, ref: String, atMs: Long, text: String, label: String? = null) = JSONObject()
        .put("kind", kind).put("ref", ref).put("startMs", atMs).put("endMs", atMs + 1000).put("text", text)
        .put("label", label ?: JSONObject.NULL).put("extra", JSONObject.NULL)

    @Test
    fun before_the_cutoff_asks_the_pc_and_after_it_asks_the_phone() = runBlocking {
        // 手机上:分界线之后正在录的一段(电脑还没有);分界线之前的一段手机上也还有,但不该再从手机拿
        talk("old", at(2026, 12, 9, 9, 0), "早上说预算是三十万")
        talk("live", at(2026, 12, 9, 14, 30), "刚才说预算改成四十万")
        replies = { tool, _ ->
            if (tool == "search") JSONObject().put("hits", 1).put("excerpts", JSONArray().put(ex("sentence", "c1:0", at(2026, 12, 1, 9, 0), "上周说预算是二十万")))
            else null
        }
        val ledger = Ledger()
        val r = tools().search(ledger, "预算", 0, Long.MAX_VALUE, mode = SearchText.Mode.ANY)
        val texts = r.excerpts.map { it.text }
        assertTrue("电脑上的老记录", "上周说预算是二十万" in texts)
        assertTrue("手机上还没交的", "刚才说预算改成四十万" in texts)
        assertFalse("分界线之前的不从手机拿(电脑那份为准)", "早上说预算是三十万" in texts)
        assertEquals("最近的放前面", "刚才说预算改成四十万", texts.first())
        val (tool, body) = calls.single()
        assertEquals("search", tool)
        assertEquals(cutoff - 1, body.getLong("toMs"))
        assertEquals("ANY", body.getString("mode"))
        assertTrue(r.note.startsWith("找到 1 处;最近还没交给电脑的里找到 1 处"))
        assertEquals(AskTools.Coverage.PC_AND_PHONE, tools().coverage())
        // 电脑上的材料 ref 带 pc: 前缀,编号照常
        val pcEx = r.excerpts.first { it.text == "上周说预算是二十万" }
        assertTrue(PcRecords.isPc(pcEx))
        assertEquals("c1:0", PcRecords.pcRef(pcEx))
        assertTrue(pcEx.handle.startsWith("S"))
    }

    @Test
    fun a_range_entirely_after_the_cutoff_never_asks_the_pc() = runBlocking {
        talk("live", at(2026, 12, 9, 14, 30), "刚才说预算改成四十万")
        val r = tools().search(Ledger(), "预算", cutoff, Long.MAX_VALUE, mode = SearchText.Mode.ANY)
        assertEquals(listOf("刚才说预算改成四十万"), r.excerpts.map { it.text })
        assertTrue(calls.isEmpty())
    }

    @Test
    fun pc_down_falls_back_to_the_whole_range_on_the_phone_and_says_so() = runBlocking {
        talk("old", at(2026, 12, 9, 9, 0), "早上说预算是三十万")
        down = true
        val t = tools()
        val r = t.search(Ledger(), "预算", 0, Long.MAX_VALUE, mode = SearchText.Mode.ANY)
        assertEquals(listOf("早上说预算是三十万"), r.excerpts.map { it.text })
        assertEquals(AskTools.Coverage.PHONE_PC_UNREACHABLE, t.coverage())
        // 之后这次对话不再试电脑
        t.listNotes(Ledger(), 0, Long.MAX_VALUE)
        assertEquals(1, calls.size)
    }

    @Test
    fun reading_a_pc_excerpt_asks_the_pc_and_a_vanished_one_is_null() = runBlocking {
        replies = { tool, body ->
            when (tool) {
                "search" -> JSONObject().put("hits", 1).put("excerpts", JSONArray().put(ex("note", "n1", at(2026, 12, 1, 9, 0), "预算会", "会")))
                "read" -> if (body.getString("ref") == "n1") JSONObject().put("excerpts", JSONArray()
                    .put(ex("sentence", "c1:0", at(2026, 12, 1, 9, 0), "第一句")).put(ex("sentence", "c1:20000", at(2026, 12, 1, 9, 0) + 20_000, "第二句")))
                    else null
                else -> null
            }
        }
        val ledger = Ledger()
        val t = tools()
        val note = t.search(ledger, "预算", 0, cutoff - 1, mode = SearchText.Mode.ANY).excerpts.single()
        val read = t.read(ledger, note.handle)!!
        assertEquals(listOf("第一句", "第二句"), read.excerpts.map { it.text })
        assertEquals("note", calls.last().second.getString("kind"))
        assertEquals("原话 2 句", read.note)
        // 电脑上已经不在了(410 → null)
        val gone = ledger.add(Excerpt.Kind.NOTE, 0, 1, "x", "t", PcRecords.PC_PREFIX + "nGone")
        assertNull(t.read(ledger, gone.handle))
    }

    @Test
    fun notes_on_both_sides_of_the_cutoff_are_listed_once() = runBlocking {
        val crossingId = store.saveGeneratedNote(
            com.jetzhu.aac.records.NoteInput(startMs = cutoff - 60_000, endMs = cutoff + 60_000, title = "跨线的会", summary = "s"),
        ).id
        replies = { tool, _ ->
            if (tool == "notes") JSONObject().put("total", 2).put("excerpts", JSONArray()
                .put(ex("note", "nOld", at(2026, 12, 1, 9, 0), "老会", "老会")).put(ex("note", crossingId, cutoff - 60_000, "s", "跨线的会")))
            else null
        }
        val r = tools().listNotes(Ledger(), 0, Long.MAX_VALUE)
        assertEquals(listOf("老会", "跨线的会"), r.excerpts.map { it.label })
        assertEquals("有 2 条笔记", r.note)
    }

    @Test
    fun an_old_day_is_read_from_the_pc_and_today_from_the_phone() = runBlocking {
        replies = { tool, body ->
            if (tool == "day" && body.getString("date") == "2026-12-01")
                JSONObject().put("digest", true).put("excerpts", JSONArray().put(ex("day", "pg1", at(2026, 12, 1, 4, 0), "那天开了预算会", "2026-12-01")))
            else JSONObject().put("digest", false).put("total", 0).put("excerpts", JSONArray())
        }
        val t = tools()
        val old = t.readDay(Ledger(), LocalDate.of(2026, 12, 1))
        assertEquals("日摘要", old.note)
        assertEquals(listOf("那天开了预算会"), old.excerpts.map { it.text })
        calls.clear()
        val today = t.readDay(Ledger(), LocalDate.of(2026, 12, 9))
        // 今天跨过分界线:先看手机;手机上没有日摘要,再问电脑;电脑也没有,就列那天的笔记(两边各查一次)
        assertEquals(listOf("day", "notes"), calls.map { it.first })
        assertTrue(today.note.startsWith("这天没有日摘要"))
    }

    @Test
    fun the_engine_reports_coverage_on_the_answer() = runBlocking {
        replies = { _, _ -> JSONObject().put("hits", 0).put("excerpts", JSONArray()).put("total", 0) }
        val engine = AskEngine(tools(), AskModel { _, _, _ -> AacResult.Success("""{"answer": "没找到", "found": false}""") }, now = { now })
        val r = engine.ask(AskSession(), "预算是多少?")
        assertEquals(AskTools.Coverage.PC_AND_PHONE, r.coverage)
        down = true
        val r2 = AskEngine(tools(), AskModel { _, _, _ -> AacResult.Success("""{"answer": "没找到", "found": false}""") }, now = { now })
            .ask(AskSession(), "预算是多少?")
        assertEquals(AskTools.Coverage.PHONE_PC_UNREACHABLE, r2.coverage)
    }
}
