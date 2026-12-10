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

    private fun syncer(current: String? = null, budget: Long = Long.MAX_VALUE, allowance: () -> SyncAllowance = { SyncAllowance.ALL }) =
        Syncer(db, pc, readAudio = { audioFiles[it.filePath] }, now = { clock }, currentCaptureId = { current },
            audioBudgetBytes = budget, allowance = allowance)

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

        // 再同步一次:没有要交的
        pc.calls.clear()
        runSync()
        assertEquals(listOf("hello"), pc.calls)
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

    /** 照 protocol/sync-protocol.md §4a 做的假电脑(只做手机这边要看到的那部分)。 */
    private class FakePc : SyncTransport {
        override val label = "fake"
        class Cap(val texts: List<String>, val qwen: List<String?>)
        val calls = ArrayList<String>()
        val captures = HashMap<String, Cap>()
        val forgotten = ArrayList<String>()
        val notes = HashMap<String, JSONObject>()
        val pages = HashMap<String, JSONObject>()
        val links = HashSet<String>()
        val parts = HashMap<String, java.io.ByteArrayOutputStream>()
        val audioDone = HashMap<String, ByteArray>()
        var relayed = false
        var hasArchive = true
        var failAudioAfter = -1

        override suspend fun post(pathAndQuery: String, contentType: String, body: ByteArray, timeoutMs: Long): SyncReply {
            val path = pathAndQuery.substringBefore('?')
            val q = pathAndQuery.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
                .associate { it.substringBefore('=') to it.substringAfter('=') }
            calls += path.removePrefix("/v1/sync/")
            if (!hasArchive) return SyncReply(404, """{"error":"not_found"}""".toByteArray())
            fun ok(o: JSONObject) = SyncReply(200, o.toString().toByteArray(), relayed)
            return when (path) {
                "/v1/sync/hello" -> ok(JSONObject().put("archive", 1).put("id", "pc-1").put("computer", "家里的电脑")
                    .put("person", "妈妈").put("max_chunk", 1024 * 1024).put("batch", 200))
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
                    ok(JSONObject().put("notes", rn).put("pages", rp))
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
}
