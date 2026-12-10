package com.jetzhu.aac.records

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.NoteSectionEntity
import com.jetzhu.aac.data.RecordingEntity
import com.jetzhu.aac.data.StoreMetaEntity
import com.jetzhu.aac.data.TranscriptSegmentEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 抹掉这部手机上的记录(HH-12):内容一样不剩;以前留下的删除记号(忘掉的时间段、墓碑)留着,
 * 因为它们没有内容,以后要靠它们把那些删除传给电脑。
 */
@RunWith(AndroidJUnit4::class)
class PhoneEraserTest {
    private lateinit var db: AacDatabase
    private lateinit var store: RecordStore
    private lateinit var eraser: PhoneEraser

    private var clock = 1_800_000_000_000L
    private var idSeq = 0
    private val files = mutableSetOf<String>()
    private val undeletable = mutableSetOf<String>()

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AacDatabase::class.java).build()
        store = RecordStore(db, now = { clock }, newId = { "id-${++idSeq}" })
        eraser = PhoneEraser(db, store, deleteFile = { p -> if (p in undeletable) false else { files.remove(p); true } })
    }

    @After
    fun tearDown() {
        db.close()
    }

    private suspend fun fill() {
        for (i in 1..3) {
            val id = "rec-$i"
            val path = if (i < 3) "recordings/$id.opus.enc" else ""
            db.recordingDao().insert(
                RecordingEntity(
                    id = id, startTime = clock - i * 600_000L, endTime = clock - i * 600_000L + 180_000, durationMs = 180_000,
                    filePath = path, fileSizeBytes = if (path.isEmpty()) 0 else 2_000, sampleRate = 16_000, bitrateBps = 64_000,
                )
            )
            if (path.isNotEmpty()) files += path
            db.transcriptDao().insert(TranscriptSegmentEntity(recordingId = id, text = "第 $i 片里关于预算的话", startMs = 0, endMs = 5_000))
        }
        val note = (store.saveGeneratedNote(NoteInput(startMs = clock - 600_000, endMs = clock - 500_000, title = "预算会", summary = "s",
            items = listOf(NoteItemInput(NoteItemKind.ACTION, "发报价")))) as SaveResult.Saved).id
        val page = (store.saveGeneratedPage(PageInput(PageKind.DAY, "2026-12-08", "2026-12-08", "摘要:预算会")) as SaveResult.Saved).id
        store.setLinks(RecordRef(RecordKind.PAGE, page), LinkRelation.CONTAINS, listOf(RecordRef(RecordKind.NOTE, note)))
        db.noteSectionDao().upsert(NoteSectionEntity(1, 2, NoteSectionEntity.OUTCOME_EMPTY, 0, "note-1", 0, clock))
        db.retentionDao().markAudioConfirmed("rec-1", clock)
        db.searchDao().putMeta(StoreMetaEntity(MetaKeys.dayDigest("2026-12-08"), "abc@1"))
        store.search(SearchRequest("预算"))                     // 建好索引
    }

    @Test
    fun everything_recorded_on_the_phone_is_gone() = runBlocking {
        fill()
        db.modelCallDao().insert(com.jetzhu.aac.data.ModelCallEntity(atMs = 5, task = "ask", provider = "LOCAL", model = "m", sentChars = 10, replyChars = 2, dataFromMs = 1, dataToMs = 2, ok = true, elapsedMs = 3))
        val before = eraser.counts()
        assertEquals(EraseCounts(captures = 3, audioFiles = 2, audioBytes = 4_000, segments = 3, notes = 1, pages = 1), before)

        val r = eraser.eraseAll()

        assertEquals(before, r.counts)
        assertEquals(0, r.audioFailed)
        assertTrue(files.isEmpty())
        assertTrue(eraser.counts().isEmpty)
        assertEquals(0, db.searchDao().docCount())
        assertTrue(store.search(SearchRequest("预算")).isEmpty())
        assertTrue(db.noteSectionDao().listBetween(0, Long.MAX_VALUE).isEmpty())
        assertEquals(null, db.retentionDao().getMark("rec-1"))
        assertEquals(null, db.searchDao().getMeta(MetaKeys.dayDigest("2026-12-08")))
        assertTrue(store.linksTo(RecordRef(RecordKind.NOTE, "id-1")).isEmpty())
        assertEquals("发给模型的记账也删了", 0, db.modelCallDao().count())
    }

    @Test
    fun deletion_markers_stay_because_they_still_have_to_reach_the_pc() = runBlocking {
        fill()
        val deleted = (store.saveGeneratedNote(NoteInput(startMs = 10, endMs = 20, title = "早就删了的", summary = "s")) as SaveResult.Saved).id
        store.deleteNote(deleted)
        val forgetter = Forgetter(db, store, deleteFile = { true }, now = { clock })
        forgetter.forget(clock - 100_000, clock - 50_000)

        eraser.eraseAll()

        assertEquals("忘掉的时间段还在(只有时间)", 1, db.forgetDao().count())
        val tomb = db.noteDao().getById(deleted)
        assertNotNull("墓碑还在", tomb)
        assertEquals("墓碑里没有内容", "", tomb!!.title + tomb.summary)
    }

    @Test
    fun a_file_that_cannot_be_deleted_is_reported() = runBlocking {
        fill()
        undeletable += "recordings/rec-1.opus.enc"

        val r = eraser.eraseAll()

        assertEquals(1, r.audioFailed)
        assertEquals(setOf("recordings/rec-1.opus.enc"), files)
        assertEquals("库里的东西照样删了", 0, db.recordingDao().count())
    }

    @Test
    fun the_store_works_normally_after_an_erase() = runBlocking {
        fill()
        eraser.eraseAll()

        db.recordingDao().insert(
            RecordingEntity(id = "new", startTime = clock, endTime = clock + 1, durationMs = 1, filePath = "", fileSizeBytes = 0,
                sampleRate = 16_000, bitrateBps = 64_000)
        )
        db.transcriptDao().insert(TranscriptSegmentEntity(recordingId = "new", text = "抹掉之后新说的预算", startMs = 0, endMs = 1))

        assertEquals(listOf("抹掉之后新说的预算"), store.search(SearchRequest("预算")).map { it.text })
    }
}
