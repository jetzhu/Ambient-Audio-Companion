package com.jetzhu.aac.records

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.RecordingEntity
import com.jetzhu.aac.data.TranscriptSegmentEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 保留与清理的规则。这里删的是用户的数据,所以每条"不该删"的规则都有一个用例守着。
 * 音频文件用一个内存里的集合冒充;数据库是真的 SQLite。
 */
@RunWith(AndroidJUnit4::class)
class RetentionManagerTest {

    private lateinit var db: AacDatabase
    private lateinit var store: RecordStore
    private lateinit var retention: RetentionManager

    private var clock = 1_800_000_000_000L
    private var idSeq = 0

    /** 手机上"存在"的音频文件 */
    private val files = mutableSetOf<String>()

    /** 删不掉的文件(模拟 I/O 错误) */
    private val undeletable = mutableSetOf<String>()

    private val day = RetentionManager.DAY_MS
    private val gb = 1L shl 30

    private val phoneOnly = RetentionPolicy(
        audioMinDays = 30, audioMaxDays = 60, textBudgetBytes = gb, hasPc = false, waitForBestTranscript = false,
    )
    private val withPc = phoneOnly.copy(audioMinDays = 7, hasPc = true)

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AacDatabase::class.java).build()
        store = RecordStore(db, now = { clock }, newId = { "id-${++idSeq}" })
        retention = RetentionManager(
            db = db,
            deleteFile = { path -> if (path in undeletable) false else { files.remove(path); true } },
            now = { clock },
            batchSize = 10,
        )
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ---------------------------------------------------------------- helpers

    private fun pathOf(id: String) = "recordings/$id.opus.enc"

    private suspend fun addRecording(id: String, ageDays: Int, withAudio: Boolean = true, size: Long = 1_000) {
        val start = clock - ageDays * day
        db.recordingDao().insert(
            RecordingEntity(
                id = id,
                startTime = start,
                endTime = start + 180_000,
                durationMs = 180_000,
                filePath = if (withAudio) pathOf(id) else "",
                fileSizeBytes = if (withAudio) size else 0,
                sampleRate = 16_000,
                bitrateBps = 64_000,
            )
        )
        if (withAudio) files += pathOf(id)
    }

    private suspend fun addSegment(
        recordingId: String,
        text: String,
        offsetMs: Long = 0,
        needsQwen: Boolean? = null,
        audioRms: Float? = 0.1f,
    ): Long = db.transcriptDao().insert(
        TranscriptSegmentEntity(
            recordingId = recordingId, text = text, startMs = offsetMs, endMs = offsetMs + 2_000,
            needsQwen = needsQwen, audioRms = audioRms,
        )
    )

    private suspend fun rec(id: String) = db.recordingDao().getById(id)

    private suspend fun searchIds(q: String) = store.search(SearchRequest(q, limit = 500)).map { it.kind + ":" + it.refId }

    private fun markSynced(table: String, id: String) {
        db.openHelper.writableDatabase.execSQL("UPDATE $table SET syncedAt = updatedAt WHERE id = ?", arrayOf(id))
    }

    // ---------------------------------------------------------------- 音频

    @Test
    fun audio_past_retention_is_deleted_and_its_transcript_is_kept() = runBlocking {
        addRecording("old", ageDays = 40)
        addRecording("new", ageDays = 5)
        val seg = addSegment("old", "四十天前讨论的预算", audioRms = 0.1f)
        db.transcriptDao().updateQwenText(seg, "四十天前讨论的预算", at = clock - 39 * day)

        val r = retention.pruneAudio(phoneOnly)

        assertEquals(AudioPruneResult(deleted = 1, freedBytes = 1_000), r)
        assertEquals("", rec("old")!!.filePath)
        assertEquals(0L, rec("old")!!.fileSizeBytes)
        assertFalse(pathOf("old") in files)
        assertEquals("没过保留期的不动", pathOf("new"), rec("new")!!.filePath)
        assertTrue(pathOf("new") in files)
        assertEquals("转写还在,还能搜到", listOf("segment:$seg"), searchIds("预算"))
        assertEquals("再跑一次没有东西可删", AudioPruneResult(), retention.pruneAudio(phoneOnly))
    }

    @Test
    fun keep_forever_deletes_nothing() = runBlocking {
        addRecording("old", ageDays = 400)
        val r = retention.pruneAudio(phoneOnly.copy(audioMinDays = null))
        assertEquals(AudioPruneResult(), r)
        assertTrue(pathOf("old") in files)
    }

    @Test
    fun dry_run_reports_what_would_go_but_deletes_nothing() = runBlocking {
        addRecording("a", ageDays = 40, size = 700)
        addRecording("b", ageDays = 50, size = 300)
        val r = retention.pruneAudio(phoneOnly, dryRun = true)
        assertEquals(2, r.deleted)
        assertEquals(1_000L, r.freedBytes)
        assertTrue(r.dryRun)
        assertEquals(setOf(pathOf("a"), pathOf("b")), files)
        assertEquals(pathOf("a"), rec("a")!!.filePath)
    }

    @Test
    fun with_a_pc_nothing_is_deleted_until_the_pc_confirms_it_has_the_audio() = runBlocking {
        addRecording("old", ageDays = 20)
        addRecording("older", ageDays = 30)

        val before = retention.pruneAudio(withPc)
        assertEquals(0, before.deleted)
        assertEquals(2, before.waitingForPc)
        assertEquals(2, files.size)

        db.retentionDao().markAudioConfirmed("older", at = clock)
        val after = retention.pruneAudio(withPc)
        assertEquals(1, after.deleted)
        assertEquals(1, after.waitingForPc)
        assertEquals(setOf(pathOf("old")), files)

        // 确认过、但还在保留期内的不删(留最近几天回放用)
        addRecording("recent", ageDays = 2)
        db.retentionDao().markAudioConfirmed("recent", at = clock)
        assertEquals(0, retention.pruneAudio(withPc).deleted)
        assertTrue(pathOf("recent") in files)
    }

    @Test
    fun past_the_maximum_audio_goes_even_though_the_pc_never_confirmed_it() = runBlocking {
        addRecording("waiting", ageDays = 50)   // 过了最短(7)没到最长(60):等 PC
        addRecording("expired", ageDays = 70)   // 到了最长:不等了
        addRecording("copied", ageDays = 70)
        db.retentionDao().markAudioConfirmed("copied", at = clock)

        val preview = retention.pruneAudio(withPc, dryRun = true)
        assertEquals(2, preview.deleted)
        assertEquals("预演要说清其中有几段 PC 没存", 1, preview.deletedWithoutPcCopy)
        assertEquals(3, files.size)

        val r = retention.pruneAudio(withPc)
        assertEquals(2, r.deleted)
        assertEquals(1, r.deletedWithoutPcCopy)
        assertEquals(1, r.waitingForPc)
        assertEquals(setOf(pathOf("waiting")), files)
        assertEquals("", rec("expired")!!.filePath)
    }

    @Test
    fun without_a_maximum_audio_waits_for_the_pc_however_long() = runBlocking {
        addRecording("ancient", ageDays = 900)
        val r = retention.pruneAudio(withPc.copy(audioMaxDays = null))
        assertEquals(0, r.deleted)
        assertEquals(1, r.waitingForPc)
        assertTrue(pathOf("ancient") in files)
    }

    @Test
    fun nothing_goes_before_the_minimum_even_when_the_maximum_is_set_lower() = runBlocking {
        // 最长(10)比最短(30)还短:按最短算,30 天内的谁都不删
        val odd = phoneOnly.copy(audioMinDays = 30, audioMaxDays = 10, hasPc = true)
        addRecording("young", ageDays = 20)
        addRecording("old", ageDays = 35)
        db.retentionDao().markAudioConfirmed("young", at = clock)

        val r = retention.pruneAudio(odd)
        assertEquals(1, r.deleted)
        assertEquals(1, r.deletedWithoutPcCopy)
        assertEquals(setOf(pathOf("young")), files)
    }

    @Test
    fun the_maximum_ends_every_wait_and_reports_speech_that_was_left_without_any_text() = runBlocking {
        val policy = phoneOnly.copy(waitForBestTranscript = true)
        addRecording("improvable40", ageDays = 40)
        addSegment("improvable40", "a segment that could still be improved", audioRms = 0.2f)
        addRecording("improvable70", ageDays = 70)
        addSegment("improvable70", "another segment that could be improved", audioRms = 0.2f)
        addRecording("noText40", ageDays = 40)
        addSegment("noText40", "", needsQwen = true)
        addRecording("noText70", ageDays = 70)
        addSegment("noText70", "  ", needsQwen = true)

        val preview = retention.pruneAudio(policy, dryRun = true)
        assertEquals(2, preview.deleted)
        assertEquals("预演要说清其中有几段的内容没有任何文字", 1, preview.deletedWithoutText)
        assertEquals(4, files.size)

        val r = retention.pruneAudio(policy)
        assertEquals(2, r.deleted)
        assertEquals(1, r.deletedWithoutText)
        assertEquals(2, r.waitingForTranscript)
        assertEquals(0, r.deletedWithoutPcCopy)
        assertEquals("没到最长保留期的照旧等", setOf(pathOf("improvable40"), pathOf("noText40")), files)
    }

    @Test
    fun a_placeholder_that_kept_the_phones_own_text_is_not_speech_without_text() = runBlocking {
        // 熄屏延后的占位段里带着手机(sherpa)自己的转写:它是"等更好的重转",不是"没有文字"
        addRecording("deferred", ageDays = 40)
        val seg = addSegment("deferred", "电话里说的预算", needsQwen = true)
        assertEquals("云端补转之前就能搜到", listOf("segment:$seg"), searchIds("预算"))

        val waiting = retention.pruneAudio(phoneOnly.copy(waitForBestTranscript = true))
        assertEquals(0, waiting.deleted)
        assertEquals(1, waiting.waitingForTranscript)

        // 没配置重转:手机上的转写就是记录,到最短保留期就可以删
        val r = retention.pruneAudio(phoneOnly)
        assertEquals(1, r.deleted)
        assertEquals(0, r.deletedWithoutText)
        assertEquals("音频删了,文字还在", listOf("segment:$seg"), searchIds("预算"))
    }

    @Test
    fun a_retranscription_that_found_nothing_counts_as_transcribed() = runBlocking {
        // 重转成功但输出为空(静音、噪声)时写回空串:这段不再算"没转写",也不再排队重转
        addRecording("noise", ageDays = 40)
        val placeholder = addSegment("noise", "", needsQwen = true)
        val live = addSegment("noise", "a hallucinated line over noise", offsetMs = 5_000, audioRms = 0.2f)
        val policy = phoneOnly.copy(waitForBestTranscript = true)
        assertEquals(1, retention.pruneAudio(policy, dryRun = true).waitingForTranscript)

        db.transcriptDao().updateQwenText(placeholder, "", at = clock)
        db.transcriptDao().updateQwenText(live, "", at = clock)

        assertTrue(db.transcriptDao().listPendingQwenReprocess().isEmpty())
        assertEquals(1, retention.pruneAudio(policy).deleted)
        assertEquals("空的重转结果不盖掉原来的文字", listOf("segment:$live"), searchIds("hallucinated"))
    }

    @Test
    fun a_text_confirmation_alone_does_not_release_the_audio() = runBlocking {
        addRecording("old", ageDays = 20)
        db.retentionDao().markTextConfirmed("old", at = clock)
        assertEquals(0, retention.pruneAudio(withPc).deleted)
        assertNull(db.retentionDao().getMark("old")!!.audioConfirmedAt)
        assertEquals(clock, db.retentionDao().getMark("old")!!.textConfirmedAt)
    }

    @Test
    fun audio_is_kept_while_part_of_it_has_no_text_at_all() = runBlocking {
        // 占位段:没有任何文字,音频是这段内容的唯一副本 —— 不管有没有配置重转都不能删
        addRecording("old", ageDays = 40)
        val placeholder = addSegment("old", "", needsQwen = true)

        val r = retention.pruneAudio(phoneOnly)
        assertEquals(0, r.deleted)
        assertEquals(1, r.waitingForTranscript)
        assertTrue(pathOf("old") in files)

        db.transcriptDao().updateQwenText(placeholder, "补转出来的内容", at = clock)
        assertEquals(1, retention.pruneAudio(phoneOnly).deleted)
    }

    @Test
    fun audio_waits_for_retranscription_only_when_an_engine_is_configured() = runBlocking {
        addRecording("old", ageDays = 40)
        addSegment("old", "a segment that could still be improved", audioRms = 0.2f)
        addSegment("old", "嗯", audioRms = 0.2f)      // 太短,不会去重转
        addSegment("old", "near silence here", audioRms = 0.001f) // 近静音,不会去重转

        val waiting = retention.pruneAudio(phoneOnly.copy(waitForBestTranscript = true))
        assertEquals(0, waiting.deleted)
        assertEquals(1, waiting.waitingForTranscript)

        // 没配置重转:现有的转写就是"配置下能得到的最好的"
        assertEquals(1, retention.pruneAudio(phoneOnly).deleted)
    }

    @Test
    fun the_grace_period_holds_back_automatic_runs_but_not_a_manual_one() = runBlocking {
        addRecording("old", ageDays = 40)
        val inGrace = phoneOnly.copy(audioGraceUntilMs = clock + 3_600_000)

        val auto = retention.pruneAudio(inGrace)
        assertTrue(auto.inGrace)
        assertEquals(0, auto.deleted)
        assertTrue(pathOf("old") in files)

        assertEquals("预演不受缓冲期影响", 1, retention.pruneAudio(inGrace, dryRun = true).deleted)
        assertEquals(1, retention.pruneAudio(inGrace, manual = true).deleted)
        assertFalse(pathOf("old") in files)
    }

    @Test
    fun a_file_that_cannot_be_deleted_keeps_its_record_and_a_missing_file_is_cleaned_up() = runBlocking {
        addRecording("stuck", ageDays = 40)
        addRecording("gone", ageDays = 40)
        undeletable += pathOf("stuck")
        files -= pathOf("gone") // 文件已经不在了(比如上次删到一半崩了)

        val r = retention.pruneAudio(phoneOnly)
        assertEquals(1, r.deleted)
        assertEquals(1, r.failed)
        assertEquals("删不掉的:记录不动,下次再试", pathOf("stuck"), rec("stuck")!!.filePath)
        assertEquals("", rec("gone")!!.filePath)
    }

    @Test
    fun text_only_recordings_and_unfinished_slices_are_left_alone() = runBlocking {
        addRecording("textOnly", ageDays = 40, withAudio = false)
        // 正在录的切片:占位行,filePath 还是空的
        db.recordingDao().insert(
            RecordingEntity("live", clock - 60_000, clock - 60_000, 0, "", 0, 16_000, 64_000)
        )
        assertEquals(AudioPruneResult(), retention.pruneAudio(phoneOnly))
        assertNotNull(rec("live"))
    }

    @Test
    fun every_expired_recording_is_considered_even_when_many_are_held_back() = runBlocking {
        // 比一批(10)多得多,而且每三条有一条被挡住:翻页不能漏、不能死循环。
        // 不设最长保留期,这样被挡住的一直被挡住。
        repeat(45) { i ->
            addRecording("r%02d".format(i), ageDays = 40 + i)
            if (i % 3 == 0) addSegment("r%02d".format(i), "", needsQwen = true)
        }
        val r = retention.pruneAudio(phoneOnly.copy(audioMaxDays = null))
        assertEquals(30, r.deleted)
        assertEquals(15, r.waitingForTranscript)
        assertEquals(15, files.size)
        assertEquals(15, db.retentionDao().audioTotals().count)
        assertEquals(15_000L, db.retentionDao().audioTotals().bytes)
    }

    // ---------------------------------------------------------------- 文字

    /**
     * 建一批只有文字的旧采集:第 i 条在 (400 - i) 天前,所以 c00 最旧。
     * 文字要足够多,让数据库明显大于空库。
     */
    private suspend fun seedOldText(count: Int = 60, confirm: Boolean = true) {
        repeat(count) { i ->
            val id = "c%02d".format(i)
            addRecording(id, ageDays = 400 - i, withAudio = false)
            db.transcriptDao().insertAll(
                List(20) { j ->
                    TranscriptSegmentEntity(
                        recordingId = id,
                        text = "第${i}天第${j}段:我们讨论了项目进度、预算安排和下周的出差计划,还提到了 item$i-$j 的交付时间。",
                        startMs = j * 3_000L,
                        endMs = j * 3_000L + 2_500,
                    )
                }
            )
            if (confirm) db.retentionDao().markTextConfirmed(id, at = clock)
        }
        store.indexer.catchUp() // 索引也算在占用里
    }

    private suspend fun captureIds() = db.recordingDao().listAll().map { it.id }.sorted()

    @Test
    fun text_within_budget_is_never_touched() = runBlocking {
        seedOldText(10)
        val usage = retention.textUsageBytes()
        assertTrue(usage > 0)
        val r = retention.pruneText(withPc.copy(textBudgetBytes = usage * 2))
        assertEquals(TextPruneResult.State.WITHIN_BUDGET, r.state)
        assertEquals(10, captureIds().size)
    }

    @Test
    fun without_a_pc_text_over_budget_is_reported_but_never_deleted() = runBlocking {
        seedOldText(10)
        val usage = retention.textUsageBytes()
        val policy = phoneOnly.copy(textBudgetBytes = usage / 2)

        val r = retention.pruneText(policy)
        assertEquals(TextPruneResult.State.OVER_BUDGET, r.state)
        assertEquals(TextPruneResult.Blocker.PHONE_ONLY, r.blocker)
        assertEquals(10, captureIds().size)
        assertEquals(200, db.transcriptDao().count())
        assertEquals(r, retention.textStatus(policy))
        assertNull(retention.textPrunedThroughMs())
    }

    @Test
    fun over_budget_with_a_pc_the_oldest_confirmed_text_goes_until_it_fits() = runBlocking {
        seedOldText(60)
        val before = retention.textUsageBytes()
        val budget = before * 6 / 10
        assertEquals(1_200, store.stats().indexedSegments)

        val r = retention.pruneText(withPc.copy(textBudgetBytes = budget))

        assertEquals(TextPruneResult.State.PRUNED, r.state)
        assertEquals(before, r.usageBefore)
        assertTrue("清完应在预算内: ${r.usageAfter} / $budget", r.usageAfter <= budget)
        assertEquals(r.usageAfter, retention.textUsageBytes())
        assertTrue("清了一部分而不是全部: ${r.capturesRemoved}", r.capturesRemoved in 1..59)
        assertNull(r.blocker)

        // 清掉的正好是最旧的那几条,留下的是连续的较新的
        val left = captureIds()
        assertEquals(60 - r.capturesRemoved, left.size)
        assertEquals((r.capturesRemoved until 60).map { "c%02d".format(it) }, left)
        assertEquals(left.size * 20, db.transcriptDao().count())

        // 索引跟着清了,留下的还搜得到
        assertEquals(left.size * 20, store.stats().indexedSegments)
        assertEquals(emptyList<String>(), searchIds("item0-0"))
        assertEquals(1, searchIds("item59-19").size)

        // 记下清到了哪里;确认账本也清了
        val newestRemoved = "c%02d".format(r.capturesRemoved - 1)
        val expectedThrough = clock - (400 - (r.capturesRemoved - 1)) * day + 180_000
        assertEquals(expectedThrough, retention.textPrunedThroughMs())
        assertNull(db.retentionDao().getMark(newestRemoved))
        assertNotNull(db.retentionDao().getMark(left.first()))

        // 已经在预算内:再跑不会继续清
        assertEquals(TextPruneResult.State.WITHIN_BUDGET, retention.pruneText(withPc.copy(textBudgetBytes = budget)).state)
        assertEquals(left, captureIds())
    }

    @Test
    fun pruning_stops_at_the_first_capture_the_pc_has_not_confirmed() = runBlocking {
        seedOldText(30, confirm = false)
        repeat(5) { db.retentionDao().markTextConfirmed("c%02d".format(it), at = clock) }
        // c05 没确认;c06 确认了也不能越过 c05 去清它
        db.retentionDao().markTextConfirmed("c06", at = clock)
        val budget = retention.textUsageBytes() / 4

        val r = retention.pruneText(withPc.copy(textBudgetBytes = budget))

        assertEquals(TextPruneResult.State.PRUNED, r.state)
        assertEquals(5, r.capturesRemoved)
        assertEquals(TextPruneResult.Blocker.NOT_CONFIRMED_BY_PC, r.blocker)
        assertEquals((5 until 30).map { "c%02d".format(it) }, captureIds())

        // 现在最旧的一条就没确认:一条都不清
        val again = retention.pruneText(withPc.copy(textBudgetBytes = budget))
        assertEquals(TextPruneResult.State.OVER_BUDGET, again.state)
        assertEquals(TextPruneResult.Blocker.NOT_CONFIRMED_BY_PC, again.blocker)
        assertEquals(25, captureIds().size)
    }

    @Test
    fun text_retranscribed_after_the_pc_confirmed_it_must_be_confirmed_again() = runBlocking {
        seedOldText(10)
        val seg = db.transcriptDao().listByRecording("c00").first()
        db.transcriptDao().updateQwenText(seg.id, "确认之后又重转出来的新文本", at = clock + 1_000)
        val policy = withPc.copy(textBudgetBytes = retention.textUsageBytes() / 4)

        val r = retention.pruneText(policy)
        assertEquals(TextPruneResult.State.OVER_BUDGET, r.state)
        assertEquals(TextPruneResult.Blocker.CHANGED_SINCE_CONFIRMED, r.blocker)
        assertEquals(10, captureIds().size)

        db.retentionDao().markTextConfirmed("c00", at = clock + 2_000)
        assertEquals(TextPruneResult.State.PRUNED, retention.pruneText(policy).state)
    }

    @Test
    fun text_is_not_pruned_while_its_audio_is_still_on_the_phone() = runBlocking {
        seedOldText(10)
        addRecording("withAudio", ageDays = 500) // 比所有文字采集都旧,音频还在
        db.retentionDao().markTextConfirmed("withAudio", at = clock)

        val r = retention.pruneText(withPc.copy(textBudgetBytes = retention.textUsageBytes() / 4))
        assertEquals(TextPruneResult.State.OVER_BUDGET, r.state)
        assertEquals(TextPruneResult.Blocker.AUDIO_STILL_ON_PHONE, r.blocker)
        assertEquals(11, captureIds().size)
    }

    @Test
    fun recent_text_is_never_pruned_however_tight_the_budget() = runBlocking {
        repeat(10) { i ->
            val id = "n%02d".format(i)
            addRecording(id, ageDays = 20 - i, withAudio = false)
            addSegment(id, "最近的记录 $i,内容不少".repeat(40))
            db.retentionDao().markTextConfirmed(id, at = clock)
        }
        val r = retention.pruneText(withPc.copy(textBudgetBytes = 1_024))
        assertEquals(TextPruneResult.State.OVER_BUDGET, r.state)
        assertEquals(TextPruneResult.Blocker.TOO_RECENT, r.blocker)
        assertEquals(10, captureIds().size)
    }

    @Test
    fun notes_and_day_pages_go_with_their_period_only_if_the_pc_has_them() = runBlocking {
        seedOldText(20)
        val oldStart = clock - 400 * day
        fun note(title: String, startMs: Long) = NoteInput(
            startMs = startMs, endMs = startMs + 60_000, title = title, summary = "$title 的摘要,关键词 keyword$title",
        )
        val synced = (store.saveGeneratedNote(note("A", oldStart)) as SaveResult.Saved).id
        val unsynced = (store.saveGeneratedNote(note("B", oldStart + 100_000)) as SaveResult.Saved).id
        val recent = (store.saveGeneratedNote(note("C", clock - day)) as SaveResult.Saved).id
        val editedAfterSync = (store.saveGeneratedNote(note("D", oldStart + 200_000)) as SaveResult.Saved).id
        val dayPage = (store.saveGeneratedPage(
            PageInput(PageKind.DAY, "2025-12-11", "那一天", "那天的摘要", startMs = oldStart, endMs = oldStart + day - 1)
        ) as SaveResult.Saved).id
        val person = (store.saveGeneratedPage(
            PageInput(PageKind.PERSON, "alice", "Alice", "人物页不按时间清", startMs = oldStart, endMs = oldStart + 1)
        ) as SaveResult.Saved).id
        store.link(RecordRef(RecordKind.PAGE, dayPage), LinkRelation.CONTAINS, RecordRef(RecordKind.NOTE, synced))
        store.link(RecordRef(RecordKind.NOTE, synced), LinkRelation.MENTIONS, RecordRef(RecordKind.PAGE, person))

        for (id in listOf(synced, recent, editedAfterSync)) markSynced("notes", id)
        for (id in listOf(dayPage, person)) markSynced("pages", id)
        clock += 1_000
        store.saveUserNote(note("D", oldStart + 200_000).copy(id = editedAfterSync, title = "D 用户改过")) // 同步之后又改了

        // 预算压到只剩很少:旧采集全部清掉
        val r = retention.pruneText(withPc.copy(textBudgetBytes = 1_024))
        assertEquals(TextPruneResult.State.PRUNED, r.state)
        assertEquals(20, r.capturesRemoved)
        assertEquals(1, r.notesRemoved)
        assertEquals(1, r.pagesRemoved)

        assertNull("PC 有的旧笔记:整行删掉(不是墓碑)", db.noteDao().getById(synced))
        assertEquals(emptyList<String>(), searchIds("keywordA"))
        assertEquals(emptyList<Any>(), store.linksFrom(RecordRef(RecordKind.PAGE, dayPage)))
        assertEquals(emptyList<Any>(), store.linksTo(RecordRef(RecordKind.PAGE, person)))
        assertNull(db.pageDao().getById(dayPage))

        assertNotNull("PC 还没有的:留着", store.note(unsynced))
        assertNotNull("同步之后又改过的:留着", store.note(editedAfterSync))
        assertNotNull("最近的:留着", store.note(recent))
        assertNotNull("人物页:留着", store.pageById(person))
        assertEquals(listOf("note:$unsynced"), searchIds("keywordB"))
    }

    @Test
    fun text_status_reports_without_deleting() = runBlocking {
        seedOldText(10)
        val usage = retention.textUsageBytes()

        val canPrune = retention.textStatus(withPc.copy(textBudgetBytes = usage / 2))
        assertEquals(TextPruneResult.State.OVER_BUDGET, canPrune.state)
        assertNull("能清:没有卡点", canPrune.blocker)
        assertEquals(usage, canPrune.usageBefore)
        assertEquals(10, captureIds().size)

        assertEquals(TextPruneResult.State.WITHIN_BUDGET, retention.textStatus(withPc).state)
    }
}
