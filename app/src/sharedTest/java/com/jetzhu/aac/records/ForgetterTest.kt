package com.jetzhu.aac.records

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.NoteSectionEntity
import com.jetzhu.aac.data.RecordingEntity
import com.jetzhu.aac.data.TranscriptSegmentEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 忘掉一段(FGT-1)。这里删的是用户的数据,而且不能撤销,所以两头都要守住:
 * 该删的一样不剩(转写、笔记、页面、索引、音频),不该删的一个字不动。
 * 音频文件用一个内存里的集合冒充;数据库是真的 SQLite。
 */
@RunWith(AndroidJUnit4::class)
class ForgetterTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val day = "2026-12-08"
    private val min = 60_000L

    private lateinit var db: AacDatabase
    private lateinit var store: RecordStore
    private lateinit var forgetter: Forgetter

    private var clock = 0L
    private var idSeq = 0

    /** 手机上"存在"的音频文件 */
    private val files = mutableSetOf<String>()

    /** 删不掉的文件(模拟 I/O 错误) */
    private val undeletable = mutableSetOf<String>()

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AacDatabase::class.java).build()
        store = RecordStore(db, now = { clock }, newId = { "id-${++idSeq}" })
        forgetter = Forgetter(
            db = db,
            store = store,
            deleteFile = { path -> if (path in undeletable) false else { files.remove(path); true } },
            now = { clock },
            newId = { "span-${++idSeq}" },
            deviceZone = { shanghai },
        )
        clock = at(12, 0)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ---------------------------------------------------------------- helpers

    /** 12 月 8 日(加 [dayOffset] 天)上海时间 [h]:[m]:[s] */
    private fun at(h: Int, m: Int, s: Int = 0, dayOffset: Long = 0): Long =
        LocalDateTime.of(2026, 12, 8, h, m, s).plusDays(dayOffset).atZone(shanghai).toInstant().toEpochMilli()

    private fun pathOf(id: String) = "recordings/$id.opus.enc"

    /** 一片录音:从 [startMs] 起 [lengthMs] 长。[audio] = 音频文件还在手机上。 */
    private suspend fun slice(id: String, startMs: Long, lengthMs: Long = 3 * min, audio: Boolean = true) {
        db.recordingDao().insert(
            RecordingEntity(
                id = id, startTime = startMs, endTime = startMs + lengthMs, durationMs = lengthMs,
                filePath = if (audio) pathOf(id) else "", fileSizeBytes = if (audio) 1_000 else 0,
                sampleRate = 16_000, bitrateBps = 64_000, timeZone = "Asia/Shanghai",
            )
        )
        if (audio) files += pathOf(id)
    }

    /** 这片录音里 [atMs](绝对时间)说的一句话,[lengthMs] 长。 */
    private suspend fun say(recId: String, atMs: Long, text: String, lengthMs: Long = 5_000, needsQwen: Boolean? = null): Long {
        val rec = db.recordingDao().getById(recId)!!
        return db.transcriptDao().insert(
            TranscriptSegmentEntity(
                recordingId = recId, text = text, startMs = atMs - rec.startTime, endMs = atMs - rec.startTime + lengthMs,
                needsQwen = needsQwen,
            )
        )
    }

    /** 三片连着的录音(10:00、10:03、10:06 各 3 分钟),每分钟一句话。 */
    private suspend fun nineMinutes() {
        slice("a", at(10, 0))
        slice("b", at(10, 3))
        slice("c", at(10, 6))
        for (m in 0..8) say("abc"[m / 3].toString(), at(10, m), "十点零${m}分说的预算")
    }

    private suspend fun texts(): List<String> =
        db.transcriptDao().listBetween(0, Long.MAX_VALUE).map { it.text }

    private suspend fun generatedNote(startMs: Long, endMs: Long, title: String): String =
        (store.saveGeneratedNote(NoteInput(startMs = startMs, endMs = endMs, title = title, summary = "$title 的摘要")) as SaveResult.Saved).id

    private suspend fun spans() = db.forgetDao().listAll()

    // ---------------------------------------------------------------- 转写和音频

    @Test
    fun the_transcript_inside_the_span_goes_and_nothing_outside_it_does() = runBlocking {
        nineMinutes()

        val r = forgetter.forget(at(10, 2), at(10, 7))

        assertEquals(listOf("十点零0分说的预算", "十点零1分说的预算", "十点零7分说的预算", "十点零8分说的预算"), texts())
        assertEquals(5, r.segments)
        assertEquals(listOf(day), r.days)
        assertTrue(r.complete)
    }

    @Test
    fun audio_pieces_that_touch_the_span_are_deleted_whole_and_their_remaining_text_stays() = runBlocking {
        nineMinutes()
        slice("d", at(10, 9))                                  // 紧挨着但不碰:10:09 开始
        say("d", at(10, 9), "十点零九分说的")

        val r = forgetter.forget(at(10, 2), at(10, 7))

        assertEquals("碰到这一段的三片音频都删了,10:09 那片没动", setOf(pathOf("d")), files)
        assertEquals(3, r.audioFiles)
        assertEquals(3_000L, r.audioBytes)
        // a、c 还有这一段外面的话:行留着,音频没了
        assertEquals("", db.recordingDao().getById("a")!!.filePath)
        assertEquals(0L, db.recordingDao().getById("c")!!.fileSizeBytes)
        // b 整个在这一段里:话和音频都没了,行也不留
        assertNull(db.recordingDao().getById("b"))
        assertEquals(pathOf("d"), db.recordingDao().getById("d")!!.filePath)
    }

    @Test
    fun a_sentence_counts_as_inside_when_it_starts_inside_or_runs_into_the_span() = runBlocking {
        slice("a", at(10, 0), lengthMs = 30 * min, audio = false)
        say("a", at(10, 9, 58), "开始得早、说进去了", lengthMs = 5_000)       // 10:09:58 – 10:10:03
        say("a", at(10, 9, 50), "正好在开始那一刻说完", lengthMs = 10_000)    // 10:09:50 – 10:10:00
        say("a", at(10, 10), "在开始那一刻、没有长度", lengthMs = 0)
        say("a", at(10, 19, 59), "结束前一秒开始", lengthMs = 30_000)
        say("a", at(10, 20), "正好在结束那一刻开始")

        forgetter.forget(at(10, 10), at(10, 20))

        assertEquals(listOf("正好在开始那一刻说完", "正好在结束那一刻开始"), texts())
    }

    @Test
    fun forgotten_text_can_no_longer_be_found_by_search() = runBlocking {
        nineMinutes()
        assertEquals("先建好索引", 9, store.search(SearchRequest("预算", limit = 50)).size)

        forgetter.forget(at(10, 2), at(10, 7))

        assertEquals(4, store.search(SearchRequest("预算", limit = 50)).size)
        assertEquals("索引里也没有留下没有主的条目", 4, db.searchDao().docCountOfKind(RecordKind.SEGMENT))
    }

    @Test
    fun text_that_was_never_indexed_is_not_indexed_afterwards_either() = runBlocking {
        nineMinutes()                                          // 从来没搜过:索引还是空的

        forgetter.forget(at(10, 2), at(10, 7))

        assertEquals(4, store.search(SearchRequest("预算", limit = 50)).size)
    }

    @Test
    fun a_file_that_cannot_be_deleted_leaves_the_span_unfinished_until_a_later_try_succeeds() = runBlocking {
        nineMinutes()
        undeletable += pathOf("b")

        val r = forgetter.forget(at(10, 2), at(10, 7))

        assertEquals(1, r.audioFailed)
        assertFalse(r.complete)
        assertEquals("文字不等音频:已经删了", 4, texts().size)
        assertNull("记号在,但标着还没清干净", spans().single().appliedAt)
        assertEquals("删不掉的那片,路径还记着,好再试", pathOf("b"), db.recordingDao().getById("b")!!.filePath)

        assertEquals("还是删不掉:什么都不变", 0, forgetter.finishPending())
        undeletable.clear()
        assertEquals(1, forgetter.finishPending())

        assertTrue(files.isEmpty())
        assertNull(db.recordingDao().getById("b"))
        assertNotNull(spans().single().appliedAt)
        assertEquals("没有要补的了", 0, forgetter.finishPending())
    }

    @Test
    fun text_only_captures_have_no_end_time_and_are_still_handled() = runBlocking {
        // 只留文字的模式:行的结束时间等于开始时间,没有音频
        slice("early", at(10, 0), lengthMs = 0, audio = false)
        say("early", at(10, 1), "早先的话")
        say("early", at(10, 11), "这一段里的话")
        slice("inside", at(10, 12), lengthMs = 0, audio = false)
        say("inside", at(10, 13), "也是这一段里的话")
        slice("straddle", at(10, 14), lengthMs = 0, audio = false)
        say("straddle", at(10, 15), "还是这一段里的话")
        say("straddle", at(10, 25), "后来的话")

        forgetter.forget(at(10, 10), at(10, 20))

        assertEquals(listOf("早先的话", "后来的话"), texts())
        assertNotNull(db.recordingDao().getById("early"))
        assertNull("话删光了的空行不留", db.recordingDao().getById("inside"))
        assertNotNull(db.recordingDao().getById("straddle"))
    }

    @Test
    fun the_capture_that_is_still_recording_keeps_its_row() = runBlocking {
        slice("live", at(11, 55), lengthMs = 0, audio = false)   // 正在录的那一片:占位行
        say("live", at(11, 56), "刚说的话")

        forgetter.forget(at(11, 50), at(12, 0), liveCaptureId = "live")

        assertTrue(texts().isEmpty())
        assertNotNull("后面的话还要挂在这一行上", db.recordingDao().getById("live"))
    }

    // ---------------------------------------------------------------- 笔记和页面

    @Test
    fun notes_that_overlap_the_span_are_removed_for_good_and_others_are_untouched() = runBlocking {
        val before = generatedNote(at(9, 0), at(9, 30), "之前的会")
        val overlapping = generatedNote(at(10, 0), at(10, 30), "碰到的会")
        val touching = generatedNote(at(10, 40), at(11, 0), "紧挨着的会")
        val edited = (store.saveUserNote(NoteInput(startMs = at(10, 31), endMs = at(10, 39), title = "我自己改过的", summary = "x")) as SaveResult.Saved).id
        store.saveGeneratedNote(
            NoteInput(id = overlapping, startMs = at(10, 0), endMs = at(10, 30), title = "碰到的会", summary = "s",
                items = listOf(NoteItemInput(NoteItemKind.ACTION, "把报价发给供应商")))
        )

        val r = forgetter.forget(at(10, 20), at(10, 40))

        assertEquals("碰到的两条(其中一条用户改过)都删", 2, r.notes)
        assertNull("不留墓碑:挡住重新生成的是忘掉的时间段", db.noteDao().getById(overlapping))
        assertNull(db.noteDao().getById(edited))
        assertTrue(db.noteDao().listItems(overlapping).isEmpty())
        assertNotNull(store.note(before))
        assertNotNull("结束时间正好等于忘掉的开始、或者开始正好等于忘掉的结束,不算碰到", store.note(touching))
        assertTrue(store.search(SearchRequest("供应商")).isEmpty())
        assertEquals(listOf("紧挨着的会"), store.search(SearchRequest("紧挨着")).map { it.title })
    }

    @Test
    fun a_note_the_user_deleted_earlier_keeps_its_tombstone() = runBlocking {
        val gone = generatedNote(at(10, 0), at(10, 30), "早就删了的")
        store.deleteNote(gone)

        val r = forgetter.forget(at(10, 0), at(11, 0))

        assertEquals(0, r.notes)
        assertNotNull(db.noteDao().getById(gone)!!.deletedAt)
    }

    @Test
    fun the_digest_that_drew_on_a_forgotten_note_is_taken_away_to_be_rewritten() = runBlocking {
        slice("a", at(10, 0), lengthMs = 30 * min, audio = false)
        say("a", at(10, 5), "这一天的话")
        val note = generatedNote(at(10, 0), at(10, 30), "要忘掉的会")
        val page = (store.saveGeneratedPage(PageInput(PageKind.DAY, day, day, "摘要里提到了要忘掉的会")) as SaveResult.Saved).id
        store.setLinks(RecordRef(RecordKind.PAGE, page), LinkRelation.CONTAINS, listOf(RecordRef(RecordKind.NOTE, note)))
        db.searchDao().putMeta(com.jetzhu.aac.data.StoreMetaEntity(MetaKeys.dayDigest(day), "abc@1"))
        // 另一天的摘要
        val other = (store.saveGeneratedPage(PageInput(PageKind.DAY, "2026-12-07", "2026-12-07", "前一天的摘要")) as SaveResult.Saved).id

        val r = forgetter.forget(at(10, 0), at(10, 10))

        assertEquals(1, r.pages)
        assertNull(store.page(PageKind.DAY, day))
        assertNull("不是墓碑:以后要照剩下的笔记重写", db.pageDao().getById(page))
        assertNull(db.searchDao().getMeta(MetaKeys.dayDigest(day)))
        assertTrue(store.search(SearchRequest("要忘掉的会")).isEmpty())
        assertTrue(store.linksFrom(RecordRef(RecordKind.PAGE, page)).isEmpty())
        assertNotNull("这一天记下了要重新看一遍", db.searchDao().getMeta(MetaKeys.dayRedo(day)))
        assertNotNull(store.pageById(other))
    }

    @Test
    fun a_digest_is_found_by_its_day_even_when_the_link_is_missing() = runBlocking {
        slice("a", at(10, 0), lengthMs = 30 * min, audio = false)
        generatedNote(at(10, 0), at(10, 30), "要忘掉的会")
        store.saveGeneratedPage(PageInput(PageKind.DAY, day, day, "摘要"))    // 没写链接

        forgetter.forget(at(10, 0), at(10, 10))

        assertNull(store.page(PageKind.DAY, day))
    }

    @Test
    fun the_digest_stays_when_no_note_was_forgotten() = runBlocking {
        slice("a", at(10, 0), lengthMs = 30 * min, audio = false)
        say("a", at(10, 25), "还没写成笔记的话")
        generatedNote(at(9, 0), at(9, 30), "别的会")
        store.saveGeneratedPage(PageInput(PageKind.DAY, day, day, "摘要"))

        val r = forgetter.forget(at(10, 20), at(10, 30))

        assertEquals(0, r.pages)
        assertNotNull(store.page(PageKind.DAY, day))
    }

    @Test
    fun the_note_bookkeeping_for_the_span_goes_too() = runBlocking {
        val dao = db.noteSectionDao()
        dao.upsert(NoteSectionEntity(at(10, 0), at(10, 20), NoteSectionEntity.OUTCOME_EMPTY, 0, "note-1", 0, clock))
        dao.upsert(NoteSectionEntity(at(11, 0), at(11, 20), NoteSectionEntity.OUTCOME_EMPTY, 0, "note-1", 0, clock))

        forgetter.forget(at(10, 10), at(10, 15))

        assertEquals(listOf(at(11, 0)), dao.listBetween(0, Long.MAX_VALUE).map { it.startMs })
    }

    // ---------------------------------------------------------------- 记号

    @Test
    fun a_marker_with_only_the_times_remains() = runBlocking {
        nineMinutes()

        val r = forgetter.forget(at(10, 2), at(10, 7))

        val span = spans().single()
        assertEquals(r.id, span.id)
        assertEquals(at(10, 2) to at(10, 7), span.startMs to span.endMs)
        assertEquals(clock, span.createdAt)
        assertEquals(clock, span.appliedAt)
        assertNull("电脑还没确认(现在电脑端不存东西)", span.syncedAt)
    }

    @Test
    fun the_generator_cannot_write_a_note_into_a_forgotten_span() = runBlocking {
        forgetter.forget(at(10, 0), at(10, 30))

        val refused = store.saveGeneratedNote(NoteInput(startMs = at(10, 20), endMs = at(10, 50), title = "照旧转写写的", summary = "s"))
        assertEquals(SaveResult.Reason.FORGOTTEN, (refused as SaveResult.Skipped).reason)
        assertEquals(0, db.noteDao().count())

        // 紧挨着的可以写;用户自己写的不拦
        assertTrue(store.saveGeneratedNote(NoteInput(startMs = at(10, 30), endMs = at(10, 50), title = "之后的会", summary = "s")) is SaveResult.Saved)
        assertTrue(store.saveGeneratedNote(NoteInput(startMs = at(9, 30), endMs = at(10, 0), title = "之前的会", summary = "s")) is SaveResult.Saved)
        assertTrue(store.saveUserNote(NoteInput(startMs = at(10, 5), endMs = at(10, 6), title = "我自己记的", summary = "s")) is SaveResult.Saved)
    }

    @Test
    fun a_span_cannot_reach_into_the_future() = runBlocking {
        slice("a", at(11, 50), lengthMs = 0, audio = false)
        say("a", at(11, 55), "刚说的话")

        val r = forgetter.forget(at(11, 50), at(13, 0))        // 现在是 12:00

        assertEquals("结束时间收到现在:不然以后的话会被悄悄丢掉", clock, r.endMs)
        assertFalse(db.forgetDao().overlaps(clock, clock + 1))

        try {
            forgetter.forget(at(12, 30), at(13, 0))
            fail("整个在将来的一段不能忘")
        } catch (e: IllegalArgumentException) {
            // 应该的
        }
        assertEquals(1, spans().size)
    }

    // ---------------------------------------------------------------- 预览

    @Test
    fun the_preview_counts_what_would_go_and_deletes_nothing() = runBlocking {
        nineMinutes()
        say("a", at(10, 0, 30), "", needsQwen = true)           // 这一段外面、还没转出字的一句
        say("b", at(10, 3, 30), "", needsQwen = true)           // 这一段里面的
        generatedNote(at(10, 0), at(10, 9), "这九分钟")
        store.saveGeneratedPage(PageInput(PageKind.DAY, day, day, "摘要"))

        val p = forgetter.preview(at(10, 2), at(10, 7))

        assertEquals(6, p.segments)
        assertEquals(1, p.notes)
        assertEquals(1, p.pages)
        assertEquals(3, p.audioFiles)
        assertEquals(3_000L, p.audioBytes)
        assertEquals("三片共 9 分钟,这一段占 5 分钟:多删 4 分钟的音频", 4 * min, p.extraAudioMs)
        assertEquals(1, p.untranscribedOutside)
        assertFalse(p.isEmpty)
        // 什么都没删
        assertEquals(11, db.transcriptDao().count())
        assertEquals(3, files.size)
        assertEquals(1, db.noteDao().count())
        assertTrue(spans().isEmpty())

        assertTrue(forgetter.preview(at(8, 0), at(8, 30)).isEmpty)
    }

    // ---------------------------------------------------------------- AAC 说的话(CONV-15)

    private suspend fun aac(
        id: String, startMs: Long, endMs: Long = startMs + 5_000, thread: String = "t1", seq: Int = 1,
        replyTo: Pair<Long, Long>? = null, sources: List<Pair<Long, Long>> = emptyList(),
    ) {
        db.assistantTurnDao().upsert(com.jetzhu.aac.data.AssistantTurnEntity(
            id = id, threadId = thread, seq = seq, startMs = startMs, endMs = endMs,
            replyToStartMs = replyTo?.first, replyToEndMs = replyTo?.second, text = "AAC 说的 $id", language = "zh",
            spoken = true, interrupted = false, lookedUp = sources.isNotEmpty(), sources = RecordStore.assistantSpansJson(sources),
            generator = "LOCAL/m", fallbackFrom = null, promptVersion = "conv-1", createdAt = clock, updatedAt = clock))
    }

    private suspend fun aacIds() = db.assistantTurnDao().listAll().map { it.id }.toSet()

    @Test
    fun aac_replies_said_in_the_span_or_answering_it_go_and_later_turns_of_that_thread_follow() = runBlocking {
        slice("a", at(10, 0), lengthMs = 30 * min, audio = false)
        aac("said-inside", at(10, 12))                                                   // 1:说话的时间在里面
        aac("answers-inside", at(10, 25), thread = "t2", replyTo = at(10, 19) to at(10, 20, 30))  // 2:回答的那句话说进了这一段
        aac("after-it", at(10, 26), thread = "t2", seq = 2)                               // 4:同一条线后面的
        aac("before-it", at(10, 5), thread = "t2", seq = 0)                               // 同一条线、前面的:留着
        aac("ends-at-start", at(10, 9, 55), at(10, 10))                                   // 正好在开始那一刻说完:留着
        aac("unrelated", at(10, 40), thread = "t3")

        val preview = forgetter.preview(at(10, 10), at(10, 20))
        assertEquals(3, preview.aacTurns)
        val r = forgetter.forget(at(10, 10), at(10, 20))

        assertEquals(3, r.aacTurns)
        assertEquals(setOf("before-it", "ends-at-start", "unrelated"), aacIds())
    }

    @Test
    fun an_aac_reply_drawing_on_the_span_goes_and_so_does_one_drawing_on_that_reply() = runBlocking {
        slice("a", at(10, 0), lengthMs = 30 * min, audio = false)
        // 昨天的回答复述了这一段(3);今天的回答引用了昨天那一条说话的时间(5)
        aac("yesterday", at(9, 0, dayOffset = 1), thread = "y", sources = listOf(at(10, 11) to at(10, 12)))
        aac("today", at(9, 0, dayOffset = 2), thread = "z", sources = listOf(at(9, 0, 2, dayOffset = 1) to at(9, 0, 3, dayOffset = 1)))
        aac("elsewhere", at(9, 30, dayOffset = 2), thread = "w", sources = listOf(at(11, 0) to at(11, 5)))

        forgetter.forget(at(10, 10), at(10, 20))

        assertEquals(setOf("elsewhere"), aacIds())
    }

    @Test
    fun notes_overlapping_a_forgotten_aac_reply_are_removed_too() = runBlocking {
        slice("a", at(10, 0), lengthMs = 30 * min, audio = false)
        aac("recap", at(15, 0), thread = "r", sources = listOf(at(10, 11) to at(10, 12)))
        generatedNote(at(14, 58), at(15, 2), "下午问 AAC 预算")
        generatedNote(at(16, 0), at(16, 5), "无关")

        val r = forgetter.forget(at(10, 10), at(10, 20))

        assertEquals(1, r.notes)
        assertEquals(listOf("无关"), store.notesBetween(0, Long.MAX_VALUE).map { it.note.title })
    }

    @Test
    fun an_aac_reply_arriving_after_the_span_was_forgotten_is_not_written() = runBlocking {
        slice("a", at(10, 0), lengthMs = 30 * min, audio = false)
        forgetter.forget(at(10, 10), at(10, 20))
        fun turn(id: String, start: Long, sources: List<Pair<Long, Long>> = emptyList()) = com.jetzhu.aac.data.AssistantTurnEntity(
            id = id, threadId = "t", seq = 1, startMs = start, endMs = start + 1_000, replyToStartMs = null, replyToEndMs = null,
            text = "x", language = "zh", spoken = true, interrupted = false, lookedUp = false,
            sources = RecordStore.assistantSpansJson(sources), generator = null, fallbackFrom = null, promptVersion = null,
            createdAt = clock, updatedAt = clock)

        assertFalse(store.saveAssistantTurn(turn("late", at(10, 15))))
        assertFalse(store.saveAssistantTurn(turn("late-source", at(11, 0), listOf(at(10, 12) to at(10, 13)))))
        assertTrue(store.saveAssistantTurn(turn("fine", at(11, 0))))
        assertEquals(setOf("fine"), aacIds())
    }
}
