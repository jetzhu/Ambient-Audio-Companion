package com.jetzhu.aac.converse

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.ask.AskResult
import com.jetzhu.aac.ask.AskTools
import com.jetzhu.aac.ask.Citation
import com.jetzhu.aac.ask.Excerpt
import com.jetzhu.aac.ask.Ledger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.AssistantTurnEntity
import com.jetzhu.aac.notes.NotePrompts
import com.jetzhu.aac.notes.Section
import com.jetzhu.aac.notes.TranscriptLine
import com.jetzhu.aac.records.RecordStore
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.ZoneId

/**
 * AAC 说过的话被找到、写进笔记的样子(CONV-7,C5):找得到,永远标着出处是 AAC;
 * 写笔记时不编行号(条目不从它出);回答的出处只有它时要标出来。
 */
@RunWith(AndroidJUnit4::class)
class AssistantRecordTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val t0 = 1_765_270_800_000L
    private lateinit var db: AacDatabase
    private lateinit var store: RecordStore

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AacDatabase::class.java).build()
        store = RecordStore(db)
    }

    @After
    fun tearDown() = db.close()

    private fun turn(id: String, at: Long, text: String) = AssistantTurnEntity(
        id = id, threadId = "th", seq = 1, startMs = at, endMs = at + 4_000, replyToStartMs = at - 10_000, replyToEndMs = at - 5_000,
        text = text, language = "zh", spoken = true, interrupted = false, lookedUp = false, sources = "[]",
        generator = "LOCAL/m", fallbackFrom = null, promptVersion = "conv-1", createdAt = at, updatedAt = at,
    )

    @Test
    fun aac_replies_are_found_by_search_as_their_own_kind() = runBlocking {
        assertTrue(store.saveAssistantTurn(turn("t1", t0, "市场部的预算大概是三十万。")))
        val r = AskTools(db, store, zone = { zone }).search(Ledger(), "预算", 0, Long.MAX_VALUE)
        val e = r.excerpts.single()
        assertEquals(Excerpt.Kind.ASSISTANT, e.kind)
        assertTrue(e.handle.startsWith("A"))
        assertEquals("t1", e.ref)
    }

    @Test
    fun an_answer_resting_only_on_aac_is_flagged() {
        fun ex(kind: Excerpt.Kind) = Excerpt(kind.prefix + "1", kind, t0, t0, "x", null, "r")
        fun result(vararg kinds: Excerpt.Kind) = AskResult(
            question = "q", answer = "a", found = true, citations = kinds.mapIndexed { i, k -> Citation(i + 1, ex(k)) },
            unknownHandles = emptyList(), uncited = false, toolCalls = 0, toolLog = emptyList(), looseFormat = false,
            truncated = false, excerptsShown = kinds.size, elapsedMs = 0, zh = true,
        )
        assertTrue(result(Excerpt.Kind.ASSISTANT).onlyAacSources)
        assertFalse(result(Excerpt.Kind.ASSISTANT, Excerpt.Kind.SENTENCE).onlyAacSources)
        assertFalse(result().onlyAacSources)
    }

    @Test
    fun note_input_puts_aac_lines_in_time_order_without_line_numbers() {
        fun line(at: Long, text: String) = TranscriptLine(at, at + 5_000, text, 0, false, zone)
        val section = Section(listOf(line(t0, "珠峰多高?"), line(t0 + 30_000, "好的谢谢。")), closed = true)
        val lines = NotePrompts.noteUser(section, listOf(turn("t1", t0 + 10_000, "大约 8849 米。"))).lines().filter { it.isNotBlank() }
        val tail = lines.takeLast(3)
        assertTrue(tail[0], tail[0].startsWith("[1 "))
        assertTrue(tail[1], tail[1].startsWith("[AAC ") && tail[1].endsWith("AAC:大约 8849 米。"))
        assertTrue(tail[2], tail[2].startsWith("[2 "))
        assertTrue(NotePrompts.NOTE_SYSTEM.contains("items 只从人说的话"))
    }
}
