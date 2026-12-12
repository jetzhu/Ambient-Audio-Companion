package com.jetzhu.aac.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.ForgottenSpanEntity
import com.jetzhu.aac.data.RecordingEntity
import com.jetzhu.aac.data.TranscriptSegmentEntity
import com.jetzhu.aac.records.LinkRelation
import com.jetzhu.aac.records.NoteInput
import com.jetzhu.aac.records.NoteItemInput
import com.jetzhu.aac.records.NoteItemKind
import com.jetzhu.aac.records.PageInput
import com.jetzhu.aac.records.PageKind
import com.jetzhu.aac.records.RecordKind
import com.jetzhu.aac.records.RecordRef
import com.jetzhu.aac.records.RecordStore
import com.jetzhu.aac.records.SaveResult
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest

/**
 * 同步的步骤(protocol/sync-protocol.md §4a)对着一个照协议做的假电脑跑:交了什么、回执以后手机记了什么、
 * 断了以后从哪里接着传、走中继时不传音频、电脑丢了采集时重交。电脑那一侧的真实现由 companion/tests/archive_test.py 测。
 */
@RunWith(AndroidJUnit4::class)
class SyncerTest {
    private lateinit var db: AacDatabase
    private lateinit var store: RecordStore
    private var clock = 1_800_000_000_000L
    private var idSeq = 0
    private val pc = FakePc()
    private val audioFiles = HashMap<String, ByteArray>()

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AacDatabase::class.java).build()
        store = RecordStore(db, now = { clock }, newId = { "id-${++idSeq}" })
    }

    @After
    fun tearDown() = db.close()

    private fun syncer(
        current: String? = null, budget: Long = Long.MAX_VALUE, allowance: () -> SyncAllowance = { SyncAllowance.ALL },
        level: String = ArchiveLevel.FULL, householdOk: (Int) -> Boolean = { true },
    ) = Syncer(db, pc, readAudio = { audioFiles[it.filePath] }, now = { clock }, currentCaptureId = { current },
        audioBudgetBytes = budget, allowance = allowance, level = { level }, householdOk = householdOk)

    private suspend fun capture(id: String, start: Long, audio: ByteArray?, vararg texts: String) {
        val path = if (audio != null) "recordings/$id.opus.enc" else ""
        db.recordingDao().insert(RecordingEntity(id = id, startTime = start, endTime = start + 180_000, durationMs = 180_000,
            filePath = path, fileSizeBytes = audio?.size?.toLong() ?: 0, sampleRate = 16_000, bitrateBps = 24_000, timeZone = "Asia/Shanghai"))
        if (audio != null) audioFiles[path] = audio
        texts.forEachIndexed { i, t ->
            db.transcriptDao().insert(TranscriptSegmentEntity(recordingId = id, text = t, startMs = i * 10_000L, endMs = i * 10_000L + 8_000))
        }
    }

    private suspend fun runSync(s: Syncer = syncer()): SyncReport = s.run(s.hello().getOrThrow())

    @Test
    fun handsOverEverything_andRecordsTheReceipts() = runBlocking {
        val audio = ByteArray(2_500_000) { (it % 251).toByte() }
        capture("c1", clock - 3_600_000, audio, "预算三十万", "交给李工")
        capture("c2", clock - 1_800_000, null, "没有音频的一段")
        val note = (store.saveGeneratedNote(NoteInput(startMs = clock - 3_600_000, endMs = clock - 3_500_000, title = "预算",
            summary = "s", items = listOf(NoteItemInput(NoteItemKind.ACTION, "发报价")))) as SaveResult.Saved).id
        val page = (store.saveGeneratedPage(PageInput(PageKind.DAY, "2027-01-15", "2027-01-15", "摘要")) as SaveResult.Saved).id
        store.setLinks(RecordRef(RecordKind.PAGE, page), LinkRelation.CONTAINS, listOf(RecordRef(RecordKind.NOTE, note)))
        db.forgetDao().insert(ForgottenSpanEntity("f1", clock - 7_200_000, clock - 7_100_000, clock - 100))

        val r = runSync()
        assertNull(r.stoppedBy)
        assertEquals(listOf("f1"), pc.forgotten)
        assertEquals("先交忘掉的时间段,再交采集", "forget", pc.calls.first { it != "hello" })
        assertEquals(setOf("c1", "c2"), pc.captures.keys)
        assertEquals(listOf("预算三十万", "交给李工"), pc.captures["c1"]!!.texts)
        assertTrue(pc.audioDone["c1"]!!.contentEquals(audio))
        assertEquals("1 MB 一块,传了三块", 3, pc.calls.count { it == "audio" })
        assertEquals(1, r.audio)
        assertEquals(setOf(note), pc.notes.keys)
        assertEquals("发报价", pc.notes[note]!!.getJSONArray("items").getJSONObject(0).getString("text"))
        assertEquals(setOf(page), pc.pages.keys)
        assertEquals(1, pc.links.size)

        // 手机记下的回执
        val m1 = db.retentionDao().getMark("c1")!!
        assertNotNull(m1.textConfirmedAt)
        assertNotNull(m1.audioConfirmedAt)
        assertNull("没有音频的那段:不算音频收到了", db.retentionDao().getMark("c2")!!.audioConfirmedAt)
        assertNotNull(db.forgetDao().getById("f1")!!.syncedAt)
        assertEquals(0, db.syncDao().countNotesPending())
        assertTrue(db.syncDao().unsyncedPages(10).isEmpty())

        // 再同步一次:没有要交的,只问一下电脑有没有新写的
        pc.calls.clear()
        runSync()
        assertEquals(listOf("hello", "pull"), pc.calls)
    }

    @Test
    fun retranscribedCapture_isHandedOverAgain_andDeletedNoteGoesAsTombstone() = runBlocking {
        capture("c1", clock - 3_600_000, null, "听错的话")
        val note = (store.saveGeneratedNote(NoteInput(startMs = clock - 3_600_000, endMs = clock - 3_500_000, title = "t",
            summary = "s", items = emptyList())) as SaveResult.Saved).id
        runSync()
        clock += 60_000
        val seg = db.syncDao().segmentsOf("c1").single()
        db.transcriptDao().updateQwenText(seg.id, "重转后的话", clock)
        clock += 1_000
        store.deleteNote(note)
        pc.calls.clear()
        runSync()
        assertTrue(pc.calls.contains("captures"))
        assertEquals("重转后的话", pc.captures["c1"]!!.qwen.single())
        assertTrue("墓碑:只有时间,没有内容", pc.notes[note]!!.has("deletedAt") && !pc.notes[note]!!.has("title"))
    }

    @Test
    fun aacReplies_goToThePc_andAnOldPcThatIgnoresThemIsNotAnError() = runBlocking {
        capture("c1", clock - 3_600_000, null, "问了 AAC 一句")
        val turn = com.jetzhu.aac.data.AssistantTurnEntity(
            id = "t1", threadId = "th", seq = 1, startMs = clock - 3_500_000, endMs = clock - 3_495_000,
            replyToStartMs = clock - 3_510_000, replyToEndMs = clock - 3_505_000, text = "一千米。", language = "zh",
            spoken = true, interrupted = false, lookedUp = true,
            sources = com.jetzhu.aac.records.RecordStore.assistantSpansJson(listOf((clock - 7_000_000) to (clock - 6_900_000))),
            generator = "LOCAL/m", fallbackFrom = null, promptVersion = "conv-1", createdAt = clock, updatedAt = clock)
        assertTrue(store.saveAssistantTurn(turn))

        // 老版本的前门:没回执,不算出错,下次再交
        val old = runSync()
        assertNull(old.stoppedBy)
        assertEquals(0, old.aacTurns)
        assertEquals(1, db.assistantTurnDao().countUnsynced())

        pc.knowsTurns = true
        val r = runSync()
        assertNull(r.stoppedBy)
        assertEquals(1, r.aacTurns)
        assertEquals(0, db.assistantTurnDao().countUnsynced())
        val sent = pc.turns.getValue("t1")
        assertEquals("一千米。", sent.getString("text"))
        assertEquals(clock - 7_000_000, sent.getJSONArray("sources").getJSONArray(0).getLong(0))
    }

    @Test
    fun interruptedAudio_resumesWhereThePcSays() = runBlocking {
        val audio = ByteArray(2_200_000) { (it % 7).toByte() }
        capture("c1", clock - 3_600_000, audio, "话")
        pc.failAudioAfter = 1                      // 第一块收下以后"断了"
        val r1 = runSync()
        assertEquals("unreachable", r1.stoppedBy)
        assertEquals("电脑收下了第一块", 1024 * 1024, pc.parts["c1"]!!.size())
        assertNull(db.retentionDao().getMark("c1")!!.audioConfirmedAt)
        pc.failAudioAfter = -1
        pc.calls.clear()
        runSync()
        assertEquals("从电脑说的位置接着传:1 块(被拒的重发)+ 后面两块", 3, pc.calls.count { it == "audio" })
        assertTrue(pc.audioDone["c1"]!!.contentEquals(audio))
        assertNotNull(db.retentionDao().getMark("c1")!!.audioConfirmedAt)
    }

    @Test
    fun overTheRelay_textGoesButAudioWaits() = runBlocking {
        capture("c1", clock - 3_600_000, ByteArray(10_000), "话")
        pc.relayed = true
        val r = runSync()
        assertTrue(r.audioSkippedRelay)
        assertTrue(r.relayed)
        assertNotNull(db.retentionDao().getMark("c1")!!.textConfirmedAt)
        assertNull(db.retentionDao().getMark("c1")!!.audioConfirmedAt)
        assertTrue(pc.audioDone.isEmpty())
        assertEquals("连第一块都不从中继过", 0, pc.calls.count { it == "audio" })
    }

    @Test
    fun meteredNetwork_textOffByDefault_nothingButHelloGoes() = runBlocking {
        capture("c1", clock - 3_600_000, ByteArray(10_000), "话")
        val r = runSync(syncer(allowance = { SyncAllowance(text = false, audio = false) }))
        assertTrue(r.textHeld)
        assertTrue(pc.captures.isEmpty())
        assertEquals(listOf("hello"), pc.calls)
        assertNull(db.retentionDao().getMark("c1")?.textConfirmedAt)
    }

    @Test
    fun meteredNetwork_withTextAllowed_textGoesAudioWaits() = runBlocking {
        capture("c1", clock - 3_600_000, ByteArray(10_000), "话")
        val r = runSync(syncer(allowance = { SyncAllowance(text = true, audio = false) }))
        assertFalse(r.textHeld)
        assertTrue(r.audioHeld)
        assertEquals(setOf("c1"), pc.captures.keys)
        assertEquals(0, pc.calls.count { it == "audio" })
    }

    @Test
    fun leavingWifiMidUpload_stopsAfterThatPiece_andResumesLater() = runBlocking {
        val audio = ByteArray(2_200_000) { (it % 5).toByte() }
        capture("c1", clock - 3_600_000, audio, "话")
        // 传完第一块就"离开了 Wi-Fi"
        val r = runSync(syncer(allowance = { SyncAllowance(text = true, audio = pc.calls.count { it == "audio" } < 1) }))
        assertTrue(r.audioHeld)
        assertNull(r.stoppedBy)
        assertEquals(1, pc.calls.count { it == "audio" })
        assertNull(db.retentionDao().getMark("c1")!!.audioConfirmedAt)
        // 回到 Wi-Fi:从电脑说的位置接着传
        runSync()
        assertTrue(pc.audioDone["c1"]!!.contentEquals(audio))
        assertNotNull(db.retentionDao().getMark("c1")!!.audioConfirmedAt)
    }

    @Test
    fun liveAndJustFinishedCaptures_wait() = runBlocking {
        capture("live", clock - 60_000, null, "正在录")
        capture("recent", clock - 180_000, null, "刚结束")     // 刚刚结束(2 分钟之内的先不交)
        capture("old", clock - 3_600_000, null, "早就结束")
        runSync(syncer(current = "live"))
        assertEquals(setOf("old"), pc.captures.keys)
    }

    @Test
    fun pcLostTheCapture_textIsHandedOverAgain() = runBlocking {
        capture("c1", clock - 3_600_000, ByteArray(5_000), "话")
        pc.relayed = true
        runSync()                                   // 文字交了,音频没传
        pc.relayed = false
        pc.captures.clear()                         // 电脑那边的归档重建了
        runSync()
        assertTrue("先发现电脑没有这条采集,下一轮重交文字", pc.captures.isEmpty())
        runSync()
        assertEquals(setOf("c1"), pc.captures.keys)
        runSync()
        assertNotNull(pc.audioDone["c1"])
    }

    @Test
    fun pcWithoutArchive_isReportedAsSuch() = runBlocking {
        pc.hasArchive = false
        assertEquals("no_archive", (syncer().hello().exceptionOrNull() as SyncError).code)
    }

    // ---- 电脑写的笔记回到手机(§4c,NOTE-12) ----

    private fun pcNote(id: String, start: Long, end: Long, title: String, updated: Long = clock + 1_000) = JSONObject()
        .put("id", id).put("startMs", start).put("endMs", end).put("title", title).put("summary", "电脑写的摘要")
        .put("language", "zh").put("sourceStamp", 0).put("generator", "pc/ornith").put("promptVersion", "note-2")
        .put("provisional", false).put("userEdited", false).put("createdAt", updated).put("updatedAt", updated)
        .put("items", JSONArray().put(JSONObject().put("id", "it-1").put("kind", NoteItemKind.ACTION).put("position", 0)
            .put("text", "发方案").put("atMs", start).put("owner", "Bob").put("due", JSONObject.NULL).put("done", false)
            .put("itemKey", "action@$start").put("userEdited", false).put("dismissed", false)))

    @Test
    fun pcNotes_comeBack_replaceTheProvisionalOne_andAreNotSentBack() = runBlocking {
        val start = clock - 3_600_000
        val end = clock - 3_500_000
        val mine = (store.saveGeneratedNote(NoteInput(startMs = start, endMs = end, title = "临时稿", summary = "s",
            provisional = true)) as SaveResult.Saved).id
        pc.pullNotes += 1L to pcNote("pc-n1", start, end, "电脑写的")
        pc.pullPages += 2L to JSONObject().put("id", "pc-p1").put("kind", PageKind.DAY).put("pageKey", "2027-01-15")
            .put("title", "2027-01-15").put("body", "这一天……").put("startMs", start).put("endMs", end).put("generator", "pc/ornith")
            .put("provisional", false).put("userEdited", false).put("createdAt", clock).put("updatedAt", clock + 1_000)
        pc.pullLinks += JSONObject().put("fromKind", "page").put("fromId", "pc-p1").put("relation", LinkRelation.CONTAINS)
            .put("toKind", "note").put("toId", "pc-n1")
        val r = runSync()
        assertEquals(1, r.pulledNotes)
        assertEquals(1, r.pulledPages)
        assertNull("手机的临时稿被换掉了", store.note(mine))
        val got = store.note("pc-n1")!!
        assertEquals("电脑写的", got.note.title)
        assertEquals("Bob", got.items.single().owner)
        assertEquals("收下的记为已同步", got.note.updatedAt, got.note.syncedAt)
        assertEquals(listOf("pc-n1"), store.linksFrom(RecordRef(RecordKind.PAGE, "pc-p1")).map { it.toId })
        val again = runSync()
        assertEquals("不交回电脑", 0, again.notes + again.pages)
        assertEquals("从上次的序号接着取:没有新的", 0, again.pulledNotes + again.pulledPages)
    }

    @Test
    fun pcNote_doesNotReplaceWhatTheUserEdited() = runBlocking {
        val start = clock - 3_600_000
        val mine = (store.saveUserNote(NoteInput(startMs = start, endMs = start + 100_000, title = "我改的", summary = "s"))
            as SaveResult.Saved).id
        pc.pullNotes += 1L to pcNote("pc-n1", start, start + 100_000, "电脑写的")
        assertEquals(0, runSync().pulledNotes)
        assertEquals("我改的", store.note(mine)!!.note.title)
        assertNull(store.note("pc-n1"))
    }

    @Test
    fun helloCarriesThePersonsSetting_andTellsWhetherThePcWritesNotes() = runBlocking {
        pc.pcWrites = true
        val s = Syncer(db, pc, readAudio = { null }, now = { clock },
            settings = { JSONObject().put("notesRemoteAllowed", false) })
        assertTrue(s.hello().getOrThrow().pcWritesNotes)
        assertEquals(false, JSONObject(pc.helloBodies.last()).getJSONObject("settings").getBoolean("notesRemoteAllowed"))
    }

    @Test
    fun olderPcWithoutPull_isNotAnError() = runBlocking {
        pc.hasPull = false
        capture("c1", clock - 3_600_000, null, "一句话")
        assertNull(runSync().stoppedBy)
    }

    // ---- HH-12:给电脑多少、抹掉电脑上的归档;家里共用的电脑 ----

    @Test
    fun processingOnly_sendsOnlyForgetMarkers() = runBlocking {
        capture("c1", clock - 3_600_000, ByteArray(1000), "一句话")
        store.saveGeneratedNote(NoteInput(startMs = clock - 3_600_000, endMs = clock - 3_500_000, title = "t", summary = "s", items = emptyList()))
        db.forgetDao().insert(ForgottenSpanEntity("f1", clock - 7_200_000, clock - 7_100_000, clock - 100))
        val r = runSync(syncer(level = ArchiveLevel.PROCESSING))
        assertNull(r.stoppedBy)
        assertTrue(r.notArchiving)
        assertEquals("只交忘掉的记号:电脑上以前存着的那部分也要删", listOf("hello", "forget"), pc.calls)
        assertTrue(pc.captures.isEmpty() && pc.notes.isEmpty() && pc.audioDone.isEmpty())
        assertNull(db.retentionDao().getMark("c1")?.textConfirmedAt)
    }

    @Test
    fun sharedComputer_waitsForTheHouseholdNotice() = runBlocking {
        pc.members = 3
        capture("c1", clock - 3_600_000, null, "一句话")
        db.forgetDao().insert(ForgottenSpanEntity("f1", clock - 7_200_000, clock - 7_100_000, clock - 100))
        val r = runSync(syncer(householdOk = { it <= 1 }))
        assertEquals("household_consent", r.stoppedBy)
        assertEquals("没看过说明:只交忘掉的记号", listOf("hello", "forget"), pc.calls)
        pc.calls.clear()
        assertNull(runSync(syncer(householdOk = { true })).stoppedBy)
        assertTrue(pc.captures.containsKey("c1"))
    }

    @Test
    fun helloSaysHowMuchThePcKeeps() = runBlocking {
        pc.stats = JSONObject().put("captures", 7).put("segments", 70).put("notes", 2).put("audio", 5).put("audioBytes", 1234)
            .put("firstMs", 1L).put("lastMs", 2L)
        val h = syncer().hello().getOrThrow()
        assertTrue(h.kept)
        assertEquals(PcArchiveStats(7, 70, 2, 5, 1234, 1L, 2L), h.stats)
        assertEquals("老版本的电脑不说有几个成员:算 1", 1, h.members)
    }

    @Test
    fun erasingThePcArchive_thenResetMakesEverythingPendingAgain() = runBlocking {
        capture("c1", clock - 3_600_000, ByteArray(1000), "一句话")
        val note = (store.saveGeneratedNote(NoteInput(startMs = clock - 3_600_000, endMs = clock - 3_500_000, title = "t",
            summary = "s", items = emptyList())) as SaveResult.Saved).id
        pc.pullNotes += 5L to pcNote("pc-n", clock - 1_000_000, clock - 900_000, "电脑写的")
        runSync()
        assertNotNull(db.retentionDao().getMark("c1")!!.audioConfirmedAt)
        assertEquals(0, db.syncDao().countNotesPending())
        assertNotNull(db.searchDao().getMeta(com.jetzhu.aac.records.MetaKeys.pullCursor("pc-1")))

        val s = syncer()
        val res = s.erasePcArchive().getOrThrow()
        assertTrue(res.existed)
        assertEquals("确认带着", "erase-my-archive", JSONObject(pc.eraseBodies.single()).getString("confirm"))
        s.resetAfterPcErase("pc-1")
        val m = db.retentionDao().getMark("c1")!!
        assertNull("电脑上那份没了:文字和音频都不算交过", m.textConfirmedAt)
        assertNull(m.audioConfirmedAt)
        assertTrue(db.syncDao().countNotesPending() >= 1)
        assertTrue(db.syncDao().unsyncedNotes(10).any { it.id == note })
        assertNull("新的归档序号从头编:取回的位置也从头来", db.searchDao().getMeta(com.jetzhu.aac.records.MetaKeys.pullCursor("pc-1")))
    }

    @Test
    fun erasingThePcArchive_failsWhenUnreachable_andChangesNothing() = runBlocking {
        capture("c1", clock - 3_600_000, null, "一句话")
        runSync()
        pc.down = true
        val r = syncer().erasePcArchive()
        assertEquals("unreachable", (r.exceptionOrNull() as SyncError).code)
        assertNotNull(db.retentionDao().getMark("c1")!!.textConfirmedAt)
    }

    /** 照 protocol/sync-protocol.md §4a 做的假电脑(只做手机这边要看到的那部分)。 */
    private class FakePc : SyncTransport {
        override val label = "fake"
        class Cap(val texts: List<String>, val qwen: List<String?>)
        val calls = ArrayList<String>()
        val captures = HashMap<String, Cap>()
        val forgotten = ArrayList<String>()
        val notes = HashMap<String, JSONObject>()
        /** 新版前门认识 assistantTurns;false = 老版本(应答里没有这一组) */
        var knowsTurns = false
        val turns = HashMap<String, JSONObject>()
        val pages = HashMap<String, JSONObject>()
        val links = HashSet<String>()
        val parts = HashMap<String, java.io.ByteArrayOutputStream>()
        val audioDone = HashMap<String, ByteArray>()
        var relayed = false
        var hasArchive = true
        var failAudioAfter = -1
        /** 电脑写的笔记 / 页面(带序号),手机来取(§4c) */
        val pullNotes = ArrayList<Pair<Long, JSONObject>>()
        val pullPages = ArrayList<Pair<Long, JSONObject>>()
        val pullLinks = ArrayList<JSONObject>()
        var hasPull = true
        var pcWrites = false
        val helloBodies = ArrayList<String>()
        /** 不为 null 时 hello 带上(新版电脑);有几个成员(新版电脑才说) */
        var stats: JSONObject? = null
        var members: Int? = null
        val eraseBodies = ArrayList<String>()
        var down = false

        override suspend fun post(pathAndQuery: String, contentType: String, body: ByteArray, timeoutMs: Long): SyncReply {
            val path = pathAndQuery.substringBefore('?')
            val q = pathAndQuery.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
                .associate { it.substringBefore('=') to it.substringAfter('=') }
            if (down) throw java.io.IOException("连不上")
            calls += path.removePrefix("/v1/sync/")
            if (!hasArchive) return SyncReply(404, """{"error":"not_found"}""".toByteArray())
            fun ok(o: JSONObject) = SyncReply(200, o.toString().toByteArray(), relayed)
            return when (path) {
                "/v1/sync/hello" -> {
                    helloBodies += String(body)
                    ok(JSONObject().put("archive", 1).put("id", "pc-1").put("computer", "家里的电脑")
                        .put("person", "妈妈").put("max_chunk", 1024 * 1024).put("batch", 200)
                        .put("notes", JSONObject().put("pc", pcWrites))
                        .apply { stats?.let { put("stats", it).put("kept", true) } }
                        .apply { members?.let { put("members", it) } })
                }
                "/v1/archive/erase" -> {
                    eraseBodies += String(body)
                    ok(JSONObject().put("erased", true).put("existed", true)
                        .put("stats", JSONObject().put("captures", captures.size).put("segments", 1).put("notes", notes.size)
                            .put("audio", audioDone.size).put("audioBytes", 0).put("firstMs", 1).put("lastMs", 2)))
                }
                "/v1/sync/pull" -> {
                    if (!hasPull) return SyncReply(404, """{"error":"not_found"}""".toByteArray())
                    val since = JSONObject(String(body)).getLong("since")
                    val n = pullNotes.filter { it.first > since }
                    val pg = pullPages.filter { it.first > since }
                    val next = (n.map { it.first } + pg.map { it.first }).maxOrNull() ?: since
                    ok(JSONObject().put("notes", JSONArray(n.map { it.second })).put("pages", JSONArray(pg.map { it.second }))
                        .put("links", JSONArray(pullLinks)).put("next", next).put("more", false))
                }
                "/v1/sync/forget" -> {
                    val a = JSONObject(String(body)).getJSONArray("spans")
                    val ids = List(a.length()) { a.getJSONObject(it).getString("id") }
                    forgotten += ids
                    ok(JSONObject().put("applied", JSONArray(ids)))
                }
                "/v1/sync/captures" -> {
                    val a = JSONObject(String(body)).getJSONArray("captures")
                    val res = JSONArray()
                    for (i in 0 until a.length()) {
                        val c = a.getJSONObject(i)
                        val segs = c.getJSONArray("segments")
                        captures[c.getString("id")] = Cap(List(segs.length()) { segs.getJSONObject(it).getString("text") },
                            List(segs.length()) { segs.getJSONObject(it).optString("qwenText").takeIf { s -> s.isNotEmpty() && s != "null" } })
                        val audio = when {
                            c.getString("id") in audioDone -> "have"
                            c.getBoolean("hasAudio") -> "need"
                            else -> "none"
                        }
                        res.put(JSONObject().put("id", c.getString("id")).put("text", "ok").put("audio", audio))
                    }
                    ok(JSONObject().put("results", res))
                }
                "/v1/sync/records" -> {
                    val o = JSONObject(String(body))
                    val rn = JSONArray(); val rp = JSONArray()
                    o.getJSONArray("notes").let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { n ->
                        notes[n.getString("id")] = n; rn.put(JSONObject().put("id", n.getString("id")).put("result", "ok").put("updatedAt", n.getLong("updatedAt"))) } }
                    o.getJSONArray("pages").let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { p ->
                        pages[p.getString("id")] = p; rp.put(JSONObject().put("id", p.getString("id")).put("result", "ok").put("updatedAt", p.getLong("updatedAt"))) } }
                    o.getJSONArray("links").let { a -> for (i in 0 until a.length()) links += a.getJSONObject(i).toString() }
                    val out = JSONObject().put("notes", rn).put("pages", rp)
                    if (knowsTurns) {
                        val rt = JSONArray()
                        o.optJSONArray("assistantTurns")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { t ->
                            turns[t.getString("id")] = t; rt.put(JSONObject().put("id", t.getString("id")).put("result", "ok").put("updatedAt", t.getLong("updatedAt"))) } }
                        out.put("assistantTurns", rt)
                    }
                    ok(out)
                }
                "/v1/sync/audio" -> {
                    if (relayed) return ok(JSONObject().put("received", 0).put("done", false))
                    val id = q.getValue("capture")
                    if (id !in captures) return SyncReply(404, """{"error":"unknown_capture"}""".toByteArray())
                    val part = parts.getOrPut(id) { java.io.ByteArrayOutputStream() }
                    val offset = q.getValue("offset").toInt()
                    if (offset != part.size()) return SyncReply(409, JSONObject().put("error", "offset").put("received", part.size()).toString().toByteArray())
                    if (failAudioAfter >= 0 && calls.count { it == "audio" } > failAudioAfter) throw java.io.IOException("断了")
                    part.write(body)
                    val total = q.getValue("total").toInt()
                    if (part.size() < total) return ok(JSONObject().put("received", part.size()).put("done", false))
                    val data = part.toByteArray()
                    val sha = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
                    if (sha != q.getValue("sha256")) error("checksum")
                    audioDone[id] = data
                    parts.remove(id)
                    ok(JSONObject().put("received", total).put("done", true))
                }
                else -> SyncReply(404, ByteArray(0))
            }
        }
    }

    @Test
    fun audioBudget_stopsTheRound_andSaysMoreIsWaiting_untilAllIsSent() = runBlocking {
        val piece = ByteArray(300_000) { (it % 7).toByte() }
        capture("a1", clock - 3 * 3_600_000, piece, "一")
        capture("a2", clock - 2 * 3_600_000, piece, "二")
        capture("a3", clock - 3_600_000, piece, "三")
        // 一轮最多 400 KB:每轮传到超过上限为止(至少一段),剩下的说一声
        val r1 = runSync(syncer(budget = 400_000))
        assertEquals(2, r1.audio)
        assertTrue("还有一段没传:要接着排一轮", r1.audioMore)
        val r2 = runSync(syncer(budget = 400_000))
        assertEquals(1, r2.audio)
        assertFalse("都传完了:不用再排", r2.audioMore)
        assertEquals(3, pc.audioDone.size)
        val r3 = runSync(syncer(budget = 400_000))
        assertEquals(0, r3.audio)
        assertFalse(r3.audioMore)
    }
}
