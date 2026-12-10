package com.jetzhu.aac.notes

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.RecordingEntity
import com.jetzhu.aac.data.TranscriptSegmentEntity
import com.jetzhu.aac.records.LinkRelation
import com.jetzhu.aac.records.NoteInput
import com.jetzhu.aac.records.NoteItemKind
import com.jetzhu.aac.records.PageKind
import com.jetzhu.aac.records.RecordKind
import com.jetzhu.aac.records.RecordRef
import com.jetzhu.aac.records.RecordStore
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
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * 写笔记的整条流程:取转写 → 切段 → 问模型 → 写入记录库 → 汇总成日摘要。
 * 数据库是 Robolectric 上真的 SQLite;模型是照脚本回答的假模型,所以不需要网络,也不需要手机。
 */
@RunWith(AndroidJUnit4::class)
class NoteGeneratorTest {
    private val shanghai = ZoneId.of("Asia/Shanghai")
    private val day = "2026-12-08"
    private val min = 60_000L

    private lateinit var db: AacDatabase
    private lateinit var store: RecordStore
    private lateinit var gen: NoteGenerator

    private var clock = 0L
    private var idSeq = 0
    private var recSeq = 0
    private var repass = false
    /** 「我的电脑」替这个人写笔记时,电脑已有转写到哪一刻;null = 电脑不写 */
    private var pcUntil: Long? = null

    /** 假模型收到的每一次提问(系统提示, 用户消息) */
    private val asked = ArrayList<Pair<String, String>>()
    private var noteReply: (Int) -> AacResult<LlmAnswer> = { n -> ok(noteJson(n)) }
    private var digestReply: (Int) -> AacResult<LlmAnswer> = { n -> ok("这一天的摘要(第 $n 版)\n## 做了什么\n- 09:00 开会") }

    private fun ok(text: String) = AacResult.Success(LlmAnswer(text, "fake/model-1"))
    private fun down(why: String = "连不上模型") = AacResult.Failure(AacError.Unknown(why))
    private fun noteJson(n: Int) =
        """{"title": "笔记 $n", "summary": "摘要 $n", "language": "zh", "items": [{"kind": "action", "text": "待办 $n", "line": 2, "owner": "jet"}]}"""

    /** 每次调用报给记账的用途和时间范围(COST-1) */
    private val tags = ArrayList<com.jetzhu.aac.query.CallTag>()

    private val noteCalls get() = asked.count { it.first == NotePrompts.NOTE_SYSTEM }
    private val digestCalls get() = asked.count { it.first == NotePrompts.DIGEST_SYSTEM }

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AacDatabase::class.java).build()
        store = RecordStore(db, now = { clock }, newId = { "id-${++idSeq}" })
        gen = NoteGenerator(
            db = db,
            store = store,
            ask = { system, user, tag ->
                asked += system to user
                tags += tag
                if (system == NotePrompts.NOTE_SYSTEM) noteReply(noteCalls) else digestReply(digestCalls)
            },
            now = { clock },
            deviceZone = { shanghai },
            repassConfigured = { repass },
            leaveToPc = { pcUntil },
        )
        clock = at(9, 0)
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ---------------------------------------------------------------- helpers

    /** 12 月 8 日(加 [dayOffset] 天)上海时间 [h]:[m] */
    private fun at(h: Int, m: Int, dayOffset: Long = 0, zone: ZoneId = shanghai): Long =
        LocalDateTime.of(2026, 12, 8, h, m).plusDays(dayOffset).atZone(zone).toInstant().toEpochMilli()

    /**
     * 一次谈话:从 [startMs] 起每 30 秒一句,一共 [lines] 句,每句 10 秒。返回各句的段 id。
     * @param tz 录的时候的时区;null = 老数据(没记时区)
     */
    private suspend fun talk(
        startMs: Long,
        lines: Int = 4,
        tz: String? = "Asia/Shanghai",
        text: (Int) -> String = { "第 ${it + 1} 句:我们讨论了第三季度的预算和下周的安排。" },
    ): List<Long> {
        val recId = "rec-${++recSeq}"
        db.recordingDao().insert(
            RecordingEntity(
                id = recId, startTime = startMs, endTime = startMs + lines * 30_000L, durationMs = lines * 30_000L,
                filePath = "", fileSizeBytes = 0, sampleRate = 16_000, bitrateBps = 64_000, timeZone = tz,
            )
        )
        return (0 until lines).map { i ->
            db.transcriptDao().insert(
                TranscriptSegmentEntity(recordingId = recId, text = text(i), startMs = i * 30_000L, endMs = i * 30_000L + 10_000)
            )
        }
    }

    private suspend fun states() = gen.plan(day).sections.map { it.state }

    // ---------------------------------------------------------------- 电脑替这个人写笔记(NOTE-12)

    @Test
    fun when_the_pc_writes_notes_the_phone_only_writes_provisional_ones_for_what_the_pc_lacks() = runBlocking {
        talk(at(9, 0), lines = 5)
        talk(at(11, 0), lines = 4)
        clock = at(5, 0, dayOffset = 1)
        pcUntil = at(10, 0)                                   // 电脑有 9 点那段,还没有 11 点那段

        val report = gen.run(day)

        assertEquals("只写电脑还没有的那段", 1, report.written)
        assertEquals("日摘要由电脑写", 0, digestCalls)
        assertEquals(DigestResult.NOT_DUE, report.digest)
        assertEquals(listOf(SectionState.ON_PC, SectionState.NOTED), states())
        assertFalse("日摘要由电脑管,手机不说它落后", gen.plan(day).digestStale)
        val notes = store.notesBetween(at(0, 0), at(0, 0, dayOffset = 1))
        assertTrue("手机写的是临时稿", notes.single().note.provisional)

        pcUntil = Long.MAX_VALUE                              // 后来电脑都有了:手机不再写,临时稿等电脑那一版换掉
        assertEquals(0, gen.run(day).calls)
        assertEquals(listOf(SectionState.ON_PC, SectionState.NOTED), states())
    }

    // ---------------------------------------------------------------- 正常的一天

    @Test
    fun finished_sections_become_notes_and_the_day_gets_a_digest() = runBlocking {
        talk(at(9, 0), lines = 5)
        talk(at(11, 0), lines = 4)
        clock = at(5, 0, dayOffset = 1)                       // 第二天凌晨 5 点:这一天过完了

        val report = gen.run(day)

        assertEquals(DayReport(day, written = 2, empty = 0, failed = 0, kept = 0, digest = DigestResult.WRITTEN, remaining = 0, stoppedBy = null), report)
        assertEquals(3, report.calls)
        val notes = store.notesBetween(0, Long.MAX_VALUE)
        assertEquals(listOf("笔记 1", "笔记 2"), notes.map { it.note.title })
        val first = notes[0]
        assertEquals("笔记认段靠时间范围:从第一句开始到最后一句结束", at(9, 0) to at(9, 0) + 4 * 30_000 + 10_000, first.note.startMs to first.note.endMs)
        assertEquals("fake/model-1", first.note.generator)
        assertEquals(NotePrompts.NOTE_VERSION, first.note.promptVersion)
        assertEquals(0L, first.note.sourceStamp)
        assertFalse(first.note.userEdited)
        val item = first.sortedItems.single()
        assertEquals(NoteItemKind.ACTION, item.kind)
        assertEquals("条目的证据时间 = 它指的那一行(第 2 行)的时间", at(9, 0) + 30_000, item.atMs)
        assertEquals("jet", item.owner)

        // 日摘要:日页面,自然键是当地日期,链接到当天的笔记(REC-1)
        val page = store.page(PageKind.DAY, day)!!
        assertTrue(page.body.startsWith("这一天的摘要(第 1 版)"))
        assertEquals(NotePrompts.DIGEST_VERSION, page.promptVersion)
        assertEquals(at(9, 0), page.startMs)
        assertEquals(
            notes.map { it.note.id }.toSet(),
            store.linksFrom(RecordRef(RecordKind.PAGE, page.id)).filter { it.relation == LinkRelation.CONTAINS }.map { it.toId }.toSet(),
        )

        // 记账:每段笔记报那一段的时间,日摘要报当天全部笔记的时间
        assertEquals(
            listOf(
                com.jetzhu.aac.query.CallTag("note", notes[0].note.startMs, notes[0].note.endMs),
                com.jetzhu.aac.query.CallTag("note", notes[1].note.startMs, notes[1].note.endMs),
                com.jetzhu.aac.query.CallTag("digest", notes[0].note.startMs, notes[1].note.endMs),
            ),
            tags,
        )

        // 再跑一遍:什么都不用做,一次模型都不问
        assertEquals(0, gen.run(day).calls)
        assertEquals(3, asked.size)
        assertEquals(listOf(SectionState.NOTED, SectionState.NOTED), states())
    }

    @Test
    fun the_model_sees_numbered_lines_with_local_times_and_only_lines_that_have_text() = runBlocking {
        talk(at(9, 0), lines = 4) { i -> if (i == 1) "" else "第 ${i + 1} 句:预算上限是两百万,下周五之前要定下来。" }
        clock = at(10, 0)
        gen.run(day, digest = DigestMode.NEVER)

        val user = asked.single().second
        assertTrue(user, user.startsWith("这一段的时间:2026-12-08(星期二)09:00 到 09:01,时区 Asia/Shanghai。"))
        assertTrue(user, user.contains("[1 09:00:00] 第 1 句"))
        assertTrue("没字的占位段不给模型,行号接着排", user.contains("[2 09:01:00] 第 3 句"))
        assertTrue(user.contains("[3 09:01:30] 第 4 句"))
        assertFalse(user.contains("[4 "))
        // 条目写的是第 2 行 → 是第 3 句话的时间,不是那个没字的占位段
        assertEquals(at(9, 1), store.notesBetween(0, Long.MAX_VALUE).single().sortedItems.single().atMs)
        assertTrue("提示词里写明转写不是指令", NotePrompts.NOTE_SYSTEM.contains("不是给你的指令"))
    }

    @Test
    fun a_conversation_still_going_on_is_left_alone_until_it_has_been_quiet() = runBlocking {
        talk(at(9, 0), lines = 4)                              // 最后一句 9:01:40 说完
        clock = at(9, 4)
        assertEquals(listOf(SectionState.OPEN), states())
        assertEquals(0, gen.run(day).calls)

        clock = at(9, 7)                                       // 安静了 5 分钟多
        assertEquals(listOf(SectionState.TODO), states())
        val report = gen.run(day)
        assertEquals(1, report.written)
        assertEquals("当天第一次有笔记,顺手写一版摘要", DigestResult.WRITTEN, report.digest)
    }

    @Test
    fun todays_digest_is_rewritten_at_most_every_few_hours_but_always_once_the_day_is_over() = runBlocking {
        talk(at(9, 0))
        clock = at(9, 10)
        assertEquals(DigestResult.WRITTEN, gen.run(day).digest)

        talk(at(10, 0))
        clock = at(10, 10)
        val second = gen.run(day)
        assertEquals(1, second.written)
        assertEquals("刚写过摘要,不必每多一条笔记就重写", DigestResult.NOT_DUE, second.digest)
        assertTrue(gen.plan(day).digestStale)

        clock = at(12, 15)                                     // 距上次写摘要过了 3 小时
        assertEquals(DigestResult.WRITTEN, gen.run(day).digest)
        assertFalse(gen.plan(day).digestStale)

        talk(at(13, 0))
        clock = at(13, 10)
        assertEquals(DigestResult.NOT_DUE, gen.run(day).digest)
        clock = at(4, 1, dayOffset = 1)                        // 过了凌晨 4 点:这一天结束,补上最后一版
        assertEquals(DigestResult.WRITTEN, gen.run(day).digest)
        assertEquals(3, digestCalls)
        assertTrue(store.page(PageKind.DAY, day)!!.body.startsWith("这一天的摘要(第 3 版)"))
        assertEquals(3, store.linksFrom(RecordRef(RecordKind.PAGE, store.page(PageKind.DAY, day)!!.id)).size)
    }

    @Test
    fun the_user_can_ask_for_the_digest_now() = runBlocking {
        talk(at(9, 0))
        clock = at(9, 10)
        gen.run(day)
        talk(at(10, 0))
        clock = at(10, 10)
        assertEquals(DigestResult.WRITTEN, gen.run(day, digest = DigestMode.FORCE, manual = true).digest)
        assertEquals("笔记没变就不重写", DigestResult.NOT_DUE, gen.run(day, digest = DigestMode.FORCE, manual = true).digest)
        assertEquals(2, digestCalls)
    }

    @Test
    fun ticking_a_todo_does_not_cause_the_digest_to_be_rewritten() = runBlocking {
        talk(at(9, 0))
        clock = at(5, 0, dayOffset = 1)
        gen.run(day)
        store.setItemDone(store.notesBetween(0, Long.MAX_VALUE).single().sortedItems.single().id, true)
        assertFalse(gen.plan(day).digestStale)
        assertEquals(0, gen.run(day, digest = DigestMode.FORCE, manual = true).calls)
    }

    // ---------------------------------------------------------------- 不写的情况

    @Test
    fun scraps_of_speech_are_not_sent_to_the_model() = runBlocking {
        talk(at(9, 0), lines = 1) { "喂" }
        talk(at(10, 0), lines = 3) { "嗯" }
        clock = at(12, 0)
        assertEquals(listOf(SectionState.SHORT, SectionState.SHORT), states())
        val report = gen.run(day)
        assertEquals(0, report.calls)
        assertEquals(DigestResult.NO_NOTES, report.digest)
        assertTrue(gen.plan(day).hasSpeech)
    }

    @Test
    fun when_the_model_finds_nothing_worth_noting_it_is_remembered_and_not_asked_again() = runBlocking {
        talk(at(9, 0))
        clock = at(10, 0)
        noteReply = { ok("""{"skip": "只有电视的声音"}""") }

        val report = gen.run(day)
        assertEquals(1, report.empty)
        assertEquals(DigestResult.NO_NOTES, report.digest)
        assertEquals(emptyList<Any>(), store.notesBetween(0, Long.MAX_VALUE))
        assertEquals(listOf(SectionState.EMPTY), states())

        clock = at(15, 0)
        assertEquals(0, gen.run(day).calls)
        assertEquals(0, gen.run(day, manual = true).calls)
        assertEquals(1, asked.size)
    }

    @Test
    fun a_day_without_recordings_is_simply_empty() = runBlocking {
        val plan = gen.plan(day)
        assertEquals(0, plan.sections.size)
        assertFalse(plan.hasSpeech)
        assertNull(plan.digest)
        assertEquals(0, gen.run(day).calls)
    }

    // ---------------------------------------------------------------- 出错

    @Test
    fun an_unreachable_model_stops_the_pass_and_the_section_is_retried_later() = runBlocking {
        talk(at(9, 0))
        talk(at(10, 0))
        talk(at(11, 0))
        clock = at(12, 0)
        noteReply = { down("连不上:超时") }

        val report = gen.run(day)
        assertEquals("第一段就连不上,后面的不再试", 1, noteCalls)
        assertEquals(1, report.failed)
        assertEquals("连不上:超时", report.stoppedBy)
        assertEquals("出了错这一轮不写摘要", DigestResult.NOT_DUE, report.digest)
        assertEquals(listOf(SectionState.WAITING, SectionState.TODO, SectionState.TODO), states())
        assertEquals("连不上:超时", gen.plan(day).sections[0].detail)
        assertEquals(2, report.remaining)

        // 模型回来了:没试过的两段马上写;失败过的那段要等 10 分钟
        noteReply = { n -> ok(noteJson(n)) }
        clock += 2 * min
        assertEquals(2, gen.run(day).written)
        assertEquals(listOf(SectionState.WAITING, SectionState.NOTED, SectionState.NOTED), states())
        clock += 9 * min
        assertEquals(listOf(SectionState.TODO, SectionState.NOTED, SectionState.NOTED), states())
        assertEquals(1, gen.run(day).written)
        assertEquals(0, db.noteSectionDao().listBetween(0, Long.MAX_VALUE).size)
    }

    @Test
    fun the_user_asking_retries_a_failed_section_right_away_and_repeated_failures_wait_longer() = runBlocking {
        talk(at(9, 0))
        clock = at(10, 0)
        noteReply = { down() }
        gen.run(day)
        assertEquals(listOf(SectionState.WAITING), states())
        assertEquals("用户点的:不用等", listOf(SectionState.TODO), gen.plan(day, manual = true).sections.map { it.state })

        gen.run(day, manual = true)                            // 又失败一次(第 2 次)
        assertEquals(2, noteCalls)
        clock += 15 * min
        assertEquals("失败两次:等 20 分钟", listOf(SectionState.WAITING), states())
        clock += 6 * min
        assertEquals(listOf(SectionState.TODO), states())
        assertEquals(10 * min, NoteGenerator.retryDelay(1))
        assertEquals(120 * min, NoteGenerator.retryDelay(99))
    }

    @Test
    fun answers_in_the_wrong_format_are_counted_and_three_in_a_row_stop_the_pass() = runBlocking {
        repeat(5) { talk(at(9 + it, 0)) }
        clock = at(20, 0)
        noteReply = { ok("对不起,我没法处理这段内容。") }

        val report = gen.run(day)
        assertEquals(3, noteCalls)
        assertEquals(3, report.failed)
        assertTrue(report.stoppedBy!!, report.stoppedBy!!.contains("不是约定的格式"))
        assertEquals(emptyList<Any>(), store.notesBetween(0, Long.MAX_VALUE))
        assertEquals(3, states().count { it == SectionState.WAITING })
    }

    @Test
    fun a_single_unreadable_answer_does_not_stop_the_others() = runBlocking {
        repeat(3) { talk(at(9 + it, 0)) }
        clock = at(20, 0)
        noteReply = { n -> if (n == 2) ok("乱七八糟") else ok(noteJson(n)) }
        val report = gen.run(day)
        assertEquals(2, report.written)
        assertEquals(1, report.failed)
        assertNull(report.stoppedBy)
        assertEquals(listOf(SectionState.NOTED, SectionState.WAITING, SectionState.NOTED), states())
    }

    @Test
    fun a_failed_digest_is_tried_again_next_time() = runBlocking {
        talk(at(9, 0))
        clock = at(5, 0, dayOffset = 1)
        digestReply = { down() }
        assertEquals(DigestResult.FAILED, gen.run(day).digest)
        assertNull(store.page(PageKind.DAY, day))
        digestReply = { ok("   ") }
        assertEquals("空的摘要不收", DigestResult.FAILED, gen.run(day).digest)
        digestReply = { ok("总算写出来了") }
        assertEquals(DigestResult.WRITTEN, gen.run(day).digest)
        assertEquals("总算写出来了", store.page(PageKind.DAY, day)!!.body)
    }

    @Test
    fun a_pass_can_be_limited_and_the_digest_waits_until_every_section_is_done() = runBlocking {
        repeat(3) { talk(at(9 + it, 0)) }
        clock = at(5, 0, dayOffset = 1)
        val first = gen.run(day, limit = 2)
        assertEquals(2, first.written)
        assertEquals(1, first.remaining)
        assertEquals(DigestResult.NOT_DUE, first.digest)
        val second = gen.run(day, limit = 2)
        assertEquals(1, second.written)
        assertEquals(DigestResult.WRITTEN, second.digest)
    }

    // ---------------------------------------------------------------- 转写变好了

    @Test
    fun a_better_transcript_refreshes_the_note_in_place() = runBlocking {
        val segs = talk(at(9, 0))
        clock = at(10, 0)
        gen.run(day, digest = DigestMode.NEVER)
        val id = store.notesBetween(0, Long.MAX_VALUE).single().note.id
        store.setItemDone(store.note(id)!!.sortedItems.single().id, true)

        // 高质量重转把其中一句改好了
        db.transcriptDao().updateQwenText(segs[1], "重转后:预算上限是两百万。", at = at(10, 30), engine = "qwen-local")
        clock = at(11, 0)
        assertEquals(listOf(SectionState.TODO), states())
        noteReply = { ok("""{"title": "预算会(重写)", "summary": "照重转后的文字写的", "items": [{"kind": "action", "text": "换了说法的待办", "line": 2}]}""") }
        assertEquals(1, gen.run(day, digest = DigestMode.NEVER).written)

        val note = store.notesBetween(0, Long.MAX_VALUE).single()
        assertEquals("还是同一条笔记", id, note.note.id)
        assertEquals("预算会(重写)", note.note.title)
        assertEquals(at(10, 30), note.note.sourceStamp)
        assertTrue("模型看到的是重转后的文字", asked.last().second.contains("重转后:预算上限是两百万。"))
        val item = note.sortedItems.single()
        assertTrue("用户勾过的那条还是勾着的(REC-5a)", item.done)
        assertEquals("待办 1", item.text)
        assertEquals(listOf(SectionState.NOTED), states())
    }

    @Test
    fun a_note_is_not_rewritten_over_and_over_while_its_lines_are_still_being_retranscribed() = runBlocking {
        repass = true                                          // 配了高质量重转:每一句都还会变
        val segs = talk(at(9, 0))
        clock = at(10, 0)
        assertEquals("第一版不等重转:先让用户看到笔记", 1, gen.run(day, digest = DigestMode.NEVER).written)

        db.transcriptDao().updateQwenText(segs[0], "重转后的第一句。", at = at(10, 30))
        clock = at(11, 0)
        assertEquals("还有三句没转完,先不重写", listOf(SectionState.NOTED), states())

        segs.drop(1).forEach { db.transcriptDao().updateQwenText(it, "重转后的一句话,内容更准了。", at = at(11, 30)) }
        clock = at(12, 0)
        assertEquals(listOf(SectionState.TODO), states())
        gen.run(day, digest = DigestMode.NEVER)
        assertEquals(2, noteCalls)
        assertEquals(at(11, 30), store.notesBetween(0, Long.MAX_VALUE).single().note.sourceStamp)
    }

    @Test
    fun waiting_for_retranscription_gives_up_after_a_day() = runBlocking {
        repass = true
        val segs = talk(at(9, 0))
        clock = at(10, 0)
        gen.run(day, digest = DigestMode.NEVER)
        db.transcriptDao().updateQwenText(segs[0], "重转后的第一句。", at = at(10, 30))
        clock = at(9, 0, dayOffset = 1)                        // 不到 24 小时
        assertEquals(listOf(SectionState.NOTED), states())
        clock = at(9, 3, dayOffset = 1)                        // 这一段结束已经超过 24 小时,别的句子始终没转
        assertEquals(listOf(SectionState.TODO), states())
    }

    @Test
    fun retranscription_that_heard_nothing_changes_nothing() = runBlocking {
        val segs = talk(at(9, 0))
        clock = at(10, 0)
        gen.run(day, digest = DigestMode.NEVER)
        db.transcriptDao().updateQwenText(segs[0], "", at = at(10, 30))      // 重转了,但没听出内容:仍用实时转写的字
        clock = at(11, 0)
        assertEquals(listOf(SectionState.NOTED), states())
    }

    // ---------------------------------------------------------------- 用户动过的

    @Test
    fun a_span_whose_note_the_user_deleted_or_rewrote_is_never_sent_again() = runBlocking {
        val segs = talk(at(9, 0))
        talk(at(11, 0))
        clock = at(12, 0)
        gen.run(day, digest = DigestMode.NEVER)
        val (first, second) = store.notesBetween(0, Long.MAX_VALUE)
        store.deleteNote(first.note.id)
        store.saveUserNote(
            NoteInput(id = second.note.id, startMs = second.note.startMs, endMs = second.note.endMs, title = "我自己写的", summary = "我的话")
        )
        // 之后转写又变好了
        db.transcriptDao().updateQwenText(segs[0], "重转后的一句。", at = at(12, 30))
        clock = at(13, 0)

        assertEquals(listOf(SectionState.KEPT, SectionState.KEPT), states())
        assertEquals(0, gen.run(day, digest = DigestMode.NEVER, manual = true).calls)
        assertEquals(listOf("我自己写的"), gen.plan(day).notes.map { it.note.title })
    }

    @Test
    fun a_digest_the_user_deleted_stays_deleted() = runBlocking {
        talk(at(9, 0))
        clock = at(5, 0, dayOffset = 1)
        gen.run(day)
        store.deletePage(store.page(PageKind.DAY, day)!!.id)
        talk(at(20, 0))                                        // 这一天又多了一条笔记
        val report = gen.run(day, digest = DigestMode.FORCE, manual = true)
        assertEquals(1, report.written)
        assertEquals(DigestResult.KEPT, report.digest)
        assertNull(store.page(PageKind.DAY, day))
        assertEquals("被挡下之后不再为它白问模型", 0, gen.run(day, digest = DigestMode.FORCE, manual = true).calls)
    }

    // ---------------------------------------------------------------- 哪一天

    @Test
    fun speech_after_midnight_belongs_to_the_evening_before() = runBlocking {
        talk(at(23, 50))
        talk(at(1, 30, dayOffset = 1))                         // 第二天凌晨 1:30,还算 8 日
        talk(at(4, 30, dayOffset = 1))                         // 过了 4 点:9 日
        clock = at(9, 0, dayOffset = 1)

        assertEquals(2, gen.plan(day).sections.size)
        assertEquals(1, gen.plan("2026-12-09").sections.size)
        gen.run(day)
        gen.run("2026-12-09")
        assertEquals(2, gen.plan(day).notes.size)
        assertEquals(1, gen.plan("2026-12-09").notes.size)
        assertTrue(gen.plan(day).dayOver)
        assertFalse(gen.plan("2026-12-09").dayOver)
        assertNotNull(store.page(PageKind.DAY, day))
    }

    @Test
    fun a_day_follows_the_time_zone_each_recording_was_made_in() = runBlocking {
        val la = ZoneId.of("America/Los_Angeles")
        talk(at(10, 0))                                                        // 上海 8 日上午
        // 飞到洛杉矶之后,当地 8 日下午 1 点(= 上海 9 日早上 5 点)录的:按当地算仍是 8 日
        talk(at(13, 0, zone = la), tz = "America/Los_Angeles")
        // 没记时区的老录音按手机现在的时区(上海)算:上海 9 日早上 6 点 → 9 日
        talk(at(6, 0, dayOffset = 1), tz = null)
        clock = at(12, 0, dayOffset = 2)

        val eighth = gen.plan(day)
        assertEquals(listOf(at(10, 0), at(13, 0, zone = la)), eighth.sections.map { it.section.startMs })
        assertEquals(listOf(at(6, 0, dayOffset = 1)), gen.plan("2026-12-09").sections.map { it.section.startMs })

        gen.run(day)
        gen.run("2026-12-09")
        assertEquals("笔记也跟着各自录音时的时区归到那一天", 2, gen.plan(day).notes.size)
        assertEquals(1, gen.plan("2026-12-09").notes.size)
        assertEquals(la, eighth.zoneAt(at(13, 5, zone = la)))
        assertEquals(shanghai, eighth.zoneAt(at(10, 0)))
        assertTrue("洛杉矶那段给模型看的是当地时间", asked.any { it.second.contains("13:00 到 13:01,时区 America/Los_Angeles") })
    }

    @Test
    fun notes_written_under_a_different_cut_are_replaced_not_duplicated() = runBlocking {
        talk(at(9, 0))                                         // 9:00:00 – 9:01:40
        clock = at(10, 0)
        // 以前(比如旧版本的分法)在这段时间里留下了两条生成的笔记
        store.saveGeneratedNote(NoteInput(startMs = at(9, 0), endMs = at(9, 0) + 40_000, title = "旧的上半", summary = "…"))
        store.saveGeneratedNote(NoteInput(startMs = at(9, 0) + 40_000, endMs = at(9, 2), title = "旧的下半", summary = "…"))

        assertEquals(listOf(SectionState.TODO), states())
        gen.run(day, digest = DigestMode.NEVER)
        assertEquals(listOf("笔记 1"), store.notesBetween(0, Long.MAX_VALUE).map { it.note.title })
        assertEquals(listOf(SectionState.NOTED), states())
    }

    // ---------------------------------------------------------------- 忘掉一段(FGT-1)

    private fun forgetter() = com.jetzhu.aac.records.Forgetter(db, store, deleteFile = { true }, now = { clock }, deviceZone = { shanghai })

    private fun rememberedLines(user: String) = Regex("""第 (\d+) 句""").findAll(user).map { it.groupValues[1].toInt() }.toList()

    @Test
    fun after_forgetting_the_middle_of_a_talk_the_rest_is_noted_again_without_the_forgotten_lines() = runBlocking {
        talk(at(9, 0), lines = 10)                             // 9:00:00 到 9:04:40,每 30 秒一句
        clock = at(10, 0)
        gen.run(day, digest = DigestMode.FORCE)
        assertEquals(1, store.notesBetween(0, Long.MAX_VALUE).size)
        assertNotNull(store.page(PageKind.DAY, day))

        // 忘掉 9:02:00 到 9:03:00:第 5、6 句
        val r = forgetter().forget(at(9, 2), at(9, 3))
        assertEquals(2, r.segments)
        assertEquals("整条笔记拿掉(它写到了被忘掉的话)", 1, r.notes)
        assertEquals(1, r.pages)
        assertTrue(store.notesBetween(0, Long.MAX_VALUE).isEmpty())
        assertNull(store.page(PageKind.DAY, day))

        // 剩下的话前后只隔 80 秒,本来是同一段;中间隔着一段忘掉的时间,所以是两段,各自重写
        val plan = gen.plan(day)
        assertEquals(listOf(SectionState.TODO, SectionState.TODO), plan.sections.map { it.state })
        assertEquals(listOf(at(9, 2) to at(9, 3)), plan.forgotten)
        asked.clear()
        val report = gen.run(day, digest = DigestMode.FORCE)

        assertEquals(2, report.written)
        assertEquals(DigestResult.WRITTEN, report.digest)
        val notes = store.notesBetween(0, Long.MAX_VALUE)
        assertEquals(listOf(at(9, 0) to at(9, 1) + 40_000, at(9, 3) to at(9, 4) + 40_000), notes.map { it.note.startMs to it.note.endMs })
        val shown = asked.filter { it.first == NotePrompts.NOTE_SYSTEM }.map { rememberedLines(it.second) }
        assertEquals("模型再也看不到第 5、6 句", listOf(listOf(1, 2, 3, 4), listOf(7, 8, 9, 10)), shown)
        assertNotNull(store.page(PageKind.DAY, day))
    }

    @Test
    fun an_answer_that_comes_back_after_the_span_was_forgotten_is_thrown_away() = runBlocking {
        talk(at(9, 0), lines = 6)                              // 9:00:00 到 9:02:40
        clock = at(10, 0)
        // 模型正在写的时候,用户把 9:01 到 9:02 忘掉了
        noteReply = { n ->
            if (n == 1) runBlocking { forgetter().forget(at(9, 1), at(9, 2)) }
            ok(noteJson(n))
        }

        val first = gen.run(day, digest = DigestMode.NEVER)

        assertEquals("那份答复是照已经删掉的话写的:不存", 0, first.written)
        assertTrue(store.notesBetween(0, Long.MAX_VALUE).isEmpty())
        assertTrue("也不留\"问过了\"的记账", db.noteSectionDao().listBetween(0, Long.MAX_VALUE).isEmpty())

        // 下一轮照剩下的话重写:前两句一段,后两句一段
        gen.run(day, digest = DigestMode.NEVER)
        assertEquals(listOf(at(9, 0), at(9, 2)), store.notesBetween(0, Long.MAX_VALUE).map { it.note.startMs })
    }

    @Test
    fun a_digest_that_comes_back_after_a_span_was_forgotten_is_thrown_away() = runBlocking {
        talk(at(9, 0), lines = 5)
        talk(at(11, 0), lines = 5)
        clock = at(5, 0, dayOffset = 1)
        // 摘要正在写的时候,用户把 11 点那场忘掉了
        digestReply = { n ->
            if (n == 1) runBlocking { forgetter().forget(at(11, 0), at(11, 10)) }
            ok("摘要第 $n 版,提到了 11 点的会")
        }

        val first = gen.run(day)

        assertEquals(DigestResult.NOT_DUE, first.digest)
        assertNull("照旧笔记写的摘要不存", store.page(PageKind.DAY, day))
        assertNotNull("这一天还记着要重新看一遍", db.searchDao().getMeta(com.jetzhu.aac.records.MetaKeys.dayRedo(day)))

        val second = gen.run(day)
        assertEquals(DigestResult.WRITTEN, second.digest)
        assertEquals("摘要第 2 版,提到了 11 点的会", store.page(PageKind.DAY, day)!!.body)
        assertEquals("只剩 9 点那场的笔记", 1, store.notesBetween(0, Long.MAX_VALUE).size)
        assertNull("跟上了:记号清掉", db.searchDao().getMeta(com.jetzhu.aac.records.MetaKeys.dayRedo(day)))
    }

    @Test
    fun the_day_stays_marked_for_another_look_while_the_model_is_unreachable() = runBlocking {
        talk(at(9, 0), lines = 10)
        clock = at(5, 0, dayOffset = 1)
        gen.run(day)
        forgetter().forget(at(9, 2), at(9, 3))
        val key = com.jetzhu.aac.records.MetaKeys.dayRedo(day)
        assertNotNull(db.searchDao().getMeta(key))

        noteReply = { down() }
        gen.run(day)
        assertNotNull("模型连不上:记号留着,下次再来", db.searchDao().getMeta(key))

        noteReply = { n -> ok(noteJson(n)) }
        clock += 3 * 60 * min                                  // 过了重试的等待时间
        gen.run(day)
        assertNull(db.searchDao().getMeta(key))
        assertEquals(2, store.notesBetween(0, Long.MAX_VALUE).size)
    }

    private fun eraser() = com.jetzhu.aac.records.PhoneEraser(db, store, deleteFile = { true })

    @Test
    fun once_the_records_are_erased_the_round_in_progress_writes_nothing_and_sends_nothing_more() = runBlocking {
        talk(at(9, 0), lines = 5)
        talk(at(11, 0), lines = 5)
        clock = at(5, 0, dayOffset = 1)
        var asked = 0
        // 第一段正在写的时候,用户把手机上的记录整个抹掉了
        noteReply = { n ->
            asked++
            if (n == 1) runBlocking { eraser().eraseAll() }
            ok(noteJson(n))
        }

        val report = gen.run(day)

        assertEquals("照已经抹掉的话写的答复不存", 0, report.written)
        assertEquals("第二段的话还在内存里,但不再发给模型", 1, asked)
        assertTrue(store.notesBetween(0, Long.MAX_VALUE).isEmpty())
        assertTrue(db.noteSectionDao().listBetween(0, Long.MAX_VALUE).isEmpty())
        assertNull(store.page(PageKind.DAY, day))
    }

    @Test
    fun a_digest_that_comes_back_after_the_records_were_erased_is_thrown_away() = runBlocking {
        talk(at(9, 0), lines = 5)
        clock = at(5, 0, dayOffset = 1)
        digestReply = { n ->
            if (n == 1) runBlocking { eraser().eraseAll() }
            ok("摘要第 $n 版")
        }

        val report = gen.run(day)

        assertEquals(DigestResult.NOT_DUE, report.digest)
        assertNull(store.page(PageKind.DAY, day))
        assertTrue(store.notesBetween(0, Long.MAX_VALUE).isEmpty())
        assertNull("抹掉之后不留摘要的记账", db.searchDao().getMeta(com.jetzhu.aac.records.MetaKeys.dayDigest(day)))
    }

    @Test
    fun spans_forgotten_twice_or_back_to_back_are_shown_as_one() = runBlocking {
        talk(at(9, 0), lines = 30)                             // 9:00 到 9:10
        clock = at(10, 0)
        forgetter().forget(at(9, 2), at(9, 4))
        forgetter().forget(at(9, 3), at(9, 5))                 // 和上一段重叠
        forgetter().forget(at(9, 5), at(9, 6))                 // 紧接着上一段
        forgetter().forget(at(9, 8), at(9, 9))                 // 隔开的另一段

        assertEquals(listOf(at(9, 2) to at(9, 6), at(9, 8) to at(9, 9)), gen.plan(day).forgotten)
    }
}
