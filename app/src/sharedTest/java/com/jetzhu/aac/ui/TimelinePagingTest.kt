package com.jetzhu.aac.ui

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.RecordingEntity
import com.jetzhu.aac.data.TranscriptSegmentEntity
import com.jetzhu.aac.ui.screen.TimelinePager
import com.jetzhu.aac.ui.screen.TimelinePaging
import com.jetzhu.aac.ui.screen.TimelineRange
import com.jetzhu.aac.ui.screen.TimelineSlice
import com.jetzhu.aac.ui.screen.TimelineWindow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 时间线往回翻(2026-12-14):翻页定界的纯计算,和在真 SQLite 上一页页往回翻 ——
 * 同一时刻好几句、录音片互相重叠时也不漏一句、不重一句;窗口有上限;窗口里的段被改、被删时跟着变。
 */
@RunWith(AndroidJUnit4::class)
class TimelinePagingTest {

    // ---------------------------------------------------------------- 纯计算

    @Test
    fun older_page_moves_low_to_its_oldest_or_to_the_start_when_short() {
        assertEquals(70L, TimelinePaging.lowAfterOlder(listOf(90, 80, 70), page = 3))
        assertEquals(TimelinePaging.START, TimelinePaging.lowAfterOlder(listOf(90, 80), page = 3))
        assertEquals(TimelinePaging.START, TimelinePaging.lowAfterOlder(emptyList(), page = 3))
        assertEquals(30L, TimelinePaging.highAfterNewer(listOf(10, 20, 30), page = 3))
        assertEquals(TimelinePaging.LIVE, TimelinePaging.highAfterNewer(listOf(10), page = 3))
    }

    @Test
    fun cap_drops_from_the_far_end_and_keeps_ties_together() {
        val loaded = listOf(100L, 90, 90, 80, 70, 60)   // 新的在前
        assertNull(TimelinePaging.highAfterCap(loaded, added = 2, cap = 10))
        // 6 + 3 - 7 = 丢 2 句最新的:新 high = 第 3 新的那句(90);和它同一时刻的那句(也是 90)留着
        assertEquals(90L, TimelinePaging.highAfterCap(loaded, added = 3, cap = 7))
        assertNull(TimelinePaging.lowAfterCap(loaded, added = 1, cap = 7))
        // 往后装 3 句,丢 2 句最老的:新 low = 第 3 老的(80)
        assertEquals(80L, TimelinePaging.lowAfterCap(loaded, added = 3, cap = 7))
    }

    @Test
    fun page_search_widens_until_it_has_enough_or_reaches_the_earliest() = runBlocking {
        val h = 3_600_000L
        val all = listOf(100 * h, 99 * h, 70 * h, 10 * h, 1 * h)   // 新的在前
        val spans = mutableListOf<Long>()
        val q: suspend (Long, Long, Int) -> List<Long> = { from, before, limit ->
            spans += before - from
            all.filter { it >= from && it < before }.take(limit)
        }
        // 前 6 小时有两句,够了
        assertEquals(listOf(100 * h, 99 * h), TimelinePaging.pageBefore(101 * h, 2, 1 * h, 100 * h, q))
        assertEquals(1, spans.size)
        // 要 4 句:6 小时 → 24 小时 → 96 小时(扩到最早之前就查全部)
        spans.clear()
        assertEquals(listOf(100 * h, 99 * h, 70 * h, 10 * h), TimelinePaging.pageBefore(101 * h, 4, 1 * h, 100 * h, q))
        // 要的比有的多:查到全部为止
        assertEquals(all, TimelinePaging.pageBefore(101 * h, 10, 1 * h, 100 * h, q))
        // 从 LIVE 往前找:按最后一句的时间算,不会空转几十次
        spans.clear()
        assertEquals(listOf(100 * h), TimelinePaging.pageBefore(TimelinePaging.LIVE, 1, 1 * h, 100 * h, q))
        assertEquals(1, spans.size)
    }

    @Test
    fun page_search_after_mirrors_before() = runBlocking {
        val h = 3_600_000L
        val all = listOf(1 * h, 10 * h, 70 * h, 99 * h, 100 * h)   // 老的在前
        val q: suspend (Long, Long, Int) -> List<Long> = { after, to, limit -> all.filter { it > after && it <= to }.take(limit) }
        assertEquals(listOf(10 * h, 70 * h), TimelinePaging.pageAfter(1 * h, 2, 1 * h, 100 * h, q))
        assertEquals(listOf(10 * h, 70 * h, 99 * h, 100 * h), TimelinePaging.pageAfter(1 * h, 9, 1 * h, 100 * h, q))
    }

    private val la = java.time.ZoneId.of("America/Los_Angeles")

    /** 按 [olderLowSteps] 的估法数一下每步新加多少行,检查不超过上限 */
    private fun rowsPerStep(steps: List<Long>, curLow: Long, timesDesc: List<Long>): List<Int> {
        var hi = curLow
        return steps.map { low ->
            val inStep = timesDesc.filter { it >= low && it < hi }
            hi = low
            // 最坏:每句都带一个日期条和一个时间条
            inStep.size + inStep.zipWithNext().count { (a, b) -> a - b > 5 * 60_000L } +
                inStep.zipWithNext().count { (a, b) -> java.time.Instant.ofEpochMilli(a).atZone(la).toLocalDate() != java.time.Instant.ofEpochMilli(b).atZone(la).toLocalDate() } * 2 + 2
        }
    }

    @Test
    fun a_page_is_put_in_above_the_reader_in_steps_of_at_most_80_rows() {
        val curLow = t0
        // 200 句,每分钟一句:一句一行
        val dense = (1..200).map { curLow - it * 60_000L }
        val steps = TimelinePaging.olderLowSteps(dense, emptyList(), dense.last(), la)
        assertEquals(dense.last(), steps.last())
        assertTrue("至少分 3 步: ${steps.size}", steps.size >= 3)
        assertEquals(steps.sortedDescending(), steps)
        assertEquals(steps.size, steps.toSet().size)
        rowsPerStep(steps, curLow, dense).forEach { assertTrue("一步 $it 行", it <= 80) }
        // 每句隔 10 分钟:一句带一个时间条,两行
        val sparse = (1..200).map { curLow - it * 600_000L }
        val s2 = TimelinePaging.olderLowSteps(sparse, emptyList(), TimelinePaging.START, la)
        assertEquals(TimelinePaging.START, s2.last())
        rowsPerStep(s2.dropLast(1), curLow, sparse).forEach { assertTrue("一步 $it 行", it <= 80) }
        // AAC 的话也算行:一问一答,步数大约翻倍
        val aac = dense.map { it + 30_000L }
        val s3 = TimelinePaging.olderLowSteps(dense, aac, dense.last(), la)
        assertTrue(s3.size >= 2 * steps.size - 1)
        // 一页不到 80 行:一步
        assertEquals(listOf(dense[29]), TimelinePaging.olderLowSteps(dense.take(30), emptyList(), dense[29], la))
    }

    @Test
    fun removing_from_the_top_also_goes_in_steps() {
        val asc = (0 until 300).map { t0 + it * 60_000L }
        val finalLow = asc[250]
        val steps = TimelinePaging.removalLowSteps(asc, emptyList(), finalLow, la)
        assertEquals(finalLow, steps.last())
        assertEquals(steps.sorted(), steps)
        var lo = asc.first()
        for (st in steps) {
            assertTrue("一步去掉 ${asc.count { it in lo until st }} 句", asc.count { it in lo until st } <= 80)
            lo = st
        }
    }

    // ---------------------------------------------------------------- 真 SQLite

    private lateinit var db: AacDatabase
    private val t0 = 1_765_000_000_000L
    private var nextId = 1L

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), AacDatabase::class.java).build()
    }

    @After
    fun tearDown() = db.close()

    /** 一片录音,里面每个 startMs 一句 */
    private suspend fun recording(id: String, start: Long, vararg startMs: Long) {
        db.recordingDao().insert(
            RecordingEntity(id = id, startTime = start, endTime = start + 900_000, durationMs = 900_000, filePath = "",
                fileSizeBytes = 0, sampleRate = 16_000, bitrateBps = 32_000)
        )
        for (s in startMs) {
            db.transcriptDao().insert(TranscriptSegmentEntity(id = nextId++, recordingId = id, text = "t", startMs = s, endMs = s + 500))
        }
    }

    /** 一堆有并列的数据:同一时刻好几句(同一片里、也跨两片重叠的录音),几天前的,一片 15 分钟里很靠后的 */
    private suspend fun seedTricky() {
        val day = 86_400_000L
        recording("a", t0 - 3 * day, 0, 1_000, 1_000, 1_000, 2_000)
        recording("b", t0 - 3 * day + 1_000, 0, 0, 500)            // 和 a 的 1_000 同一时刻,又两句
        recording("c", t0 - day, *LongArray(30) { it * 10_000L })
        recording("d", t0, *LongArray(12) { 5_000L })               // 12 句同一时刻
        recording("e", t0 + 60_000, 899_000, 0, 100)                // 一句在片尾
    }

    private suspend fun allIds(): Set<Long> = db.transcriptDao().listRange(TimelinePaging.START, TimelinePaging.LIVE).map { it.id }.toSet()

    @Test
    fun walking_back_page_by_page_reaches_every_sentence_once() = runBlocking {
        seedTricky()
        val total = db.transcriptDao().count()
        val pager = TimelinePager(db.transcriptDao(), page = 4, cap = 1_000)
        var r = pager.newest()
        assertTrue(r.live)
        assertFalse(r.fromStart)
        var loaded = db.transcriptDao().listRange(r.lowMs, r.highMs)
        assertTrue("最新一页至少 4 句(并列的全带上)", loaded.size >= 4)
        var pages = 0
        while (!r.fromStart) {
            val before = loaded.map { it.id }.toSet()
            val move = pager.older(r, loaded.map { it.absoluteStartMs })!!
            val next = move.steps.last()
            val added = move.added
            assertTrue(next.lowMs < r.lowMs)
            // 每一步的 low 都比上一步早,每步都是真的窗口(查得出来),步与步之间不丢不重
            var stepLow = r.lowMs
            for (st in move.steps) {
                assertTrue(st.lowMs < stepLow)
                stepLow = st.lowMs
                val inStep = db.transcriptDao().listRange(st.lowMs, st.highMs)
                assertTrue(inStep.map { it.id }.toSet().containsAll(before))
            }
            r = next
            loaded = db.transcriptDao().listRange(r.lowMs, r.highMs)
            assertEquals("窗口里没有重复的", loaded.size, loaded.map { it.id }.toSet().size)
            assertTrue("原来装着的一句都没丢", loaded.map { it.id }.toSet().containsAll(before))
            assertTrue(added in 0..4)
            pages++
            assertTrue(pages < 100)
        }
        assertEquals(total, loaded.size)
        assertEquals(allIds(), loaded.map { it.id }.toSet())
        assertNull("到头了就不再翻", pager.older(r, loaded.map { it.absoluteStartMs }))
        // 顺序:新的在前,同一时刻 id 大的在前
        val keys = loaded.map { it.absoluteStartMs to it.id }
        assertEquals(keys.sortedWith(compareByDescending<Pair<Long, Long>> { it.first }.thenByDescending { it.second }), keys)
    }

    @Test
    fun the_window_is_capped_and_walking_forward_comes_back_to_live() = runBlocking {
        // 300 句,每 10 秒一句,10 片录音
        for (k in 0 until 10) recording("r$k", t0 + k * 300_000L, *LongArray(30) { it * 10_000L })
        val dao = db.transcriptDao()
        val pager = TimelinePager(dao, page = 20, cap = 60)
        var r = pager.newest()
        var loaded = dao.listRange(r.lowMs, r.highMs)
        val seen = mutableSetOf<Long>()
        while (!r.fromStart) {
            seen += loaded.map { it.id }
            r = pager.older(r, loaded.map { it.absoluteStartMs })!!.steps.last()
            loaded = dao.listRange(r.lowMs, r.highMs)
            assertTrue("窗口不超过上限太多: ${loaded.size}", loaded.size <= 60)
        }
        seen += loaded.map { it.id }
        assertEquals(300, seen.size)
        assertFalse("从最新那头丢过,不再跟着实时", r.live)
        // 往后翻回到最新
        while (!r.live) {
            val prev = loaded.map { it.id }.toSet()
            r = pager.newer(r, loaded.map { it.absoluteStartMs })!!.steps.last()
            loaded = dao.listRange(r.lowMs, r.highMs)
            assertTrue(loaded.size <= 60)
            // 往后翻时,窗口里最新的一句之前的那些(还在窗口里的)都还在 —— 只从老的那头丢
            assertTrue(loaded.map { it.id }.toSet().containsAll(prev.filter { id -> loaded.any { it.id == id } }))
        }
        assertEquals(dao.listRange(TimelinePaging.START, TimelinePaging.LIVE).first().id, loaded.first().id)
        assertNull(pager.newer(r, emptyList()))
    }

    @Test
    fun refill_only_when_the_current_window_is_empty_and_not_from_the_start() {
        val r = TimelineRange(t0, TimelinePaging.LIVE)
        assertTrue(TimelinePaging.needsRefill(TimelineSlice(r, emptyList()), r))
        // 换窗口的途中(老窗口的数据)不算
        assertFalse(TimelinePaging.needsRefill(TimelineSlice(r, emptyList()), TimelineRange(t0 - 1, TimelinePaging.LIVE)))
        // 从第一句起就是空的 = 库里真没有
        assertFalse(TimelinePaging.needsRefill(TimelineSlice(TimelineRange.ALL, emptyList()), TimelineRange.ALL))
        // 往回翻着的窗口空了也要重新装
        val old = TimelineRange(t0, t0 + 1_000)
        assertTrue(TimelinePaging.needsRefill(TimelineSlice(old, emptyList()), old))
    }

    @Test
    fun a_window_grown_while_following_live_is_trimmed_back_in_steps() = runBlocking {
        // 900 句,每 10 秒一句,10 片录音;窗口从第一句一直跟到最新
        for (k in 0 until 10) recording("r$k", t0 + k * 900_000L, *LongArray(90) { it * 10_000L })
        val dao = db.transcriptDao()
        val pager = TimelinePager(dao, page = 200, cap = 3_000)
        val loaded = dao.listRange(TimelinePaging.START, TimelinePaging.LIVE)
        val move = pager.trimmedToNewest(TimelineRange.ALL, loaded.map { it.absoluteStartMs })!!
        val newest = pager.newest()
        assertEquals(newest, move.steps.last())
        assertTrue("700 句分好几步去掉: ${move.steps.size}", move.steps.size >= 9)
        var prev = loaded.map { it.id }.toSet()
        for (st in move.steps) {
            assertTrue(st.live)
            val inStep = dao.listRange(st.lowMs, st.highMs).map { it.id }.toSet()
            assertTrue("一步去掉 ${prev.size - inStep.size} 句", prev.size - inStep.size <= 80)
            assertTrue("只从老的那头去掉", prev.containsAll(inStep))
            prev = inStep
        }
        assertEquals(200, prev.size)
        // 已经是最新的一页 / 不是跟着实时的:不用去
        assertNull(pager.trimmedToNewest(newest, dao.listRange(newest.lowMs, newest.highMs).map { it.absoluteStartMs }))
        assertNull(pager.trimmedToNewest(TimelineRange(TimelinePaging.START, t0), loaded.map { it.absoluteStartMs }))
    }

    @Test
    fun empty_database_is_one_window_from_start_to_live() = runBlocking {
        val r = TimelinePager(db.transcriptDao()).newest()
        assertEquals(TimelineRange.ALL, r)
        assertTrue(r.fromStart && r.live)
    }

    @Test
    fun the_window_follows_new_sentences_rewrites_and_forgetting() = runBlocking {
        for (k in 0 until 3) recording("r$k", t0 + k * 900_000L, *LongArray(100) { it * 9_000L })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val w = TimelineWindow(db.transcriptDao(), scope, TimelinePager(db.transcriptDao(), page = 50, cap = 1_000, aacStarts = db.assistantTurnDao()::startsBetween))
            w.start()
            val first = w.slice.value!!
            assertEquals(50, first.newestFirst.size)
            w.loadOlder()
            val second = w.slice.value!!
            assertEquals(100, second.newestFirst.size)
            assertTrue(second.range.live)
            // 重转出了新的字:窗口里的那句跟着变
            val target = second.newestFirst[70]
            db.transcriptDao().updateQwenText(target.id, "重转", 1L)
            withTimeout(5_000) { w.slice.first { s -> s!!.newestFirst.any { it.id == target.id && it.qwenText == "重转" } } }
            // 删掉(忘掉一段):窗口里少了
            db.transcriptDao().deleteByRecording("r2")
            val afterDelete = withTimeout(5_000) { w.slice.first { s -> s!!.newestFirst.none { it.recordingId == "r2" } } }!!
            // 窗口(最新 100 句)正好全是 r2 的:删光了窗口就空了。窗口按时间定,不会自己去拿外面的来补;
            // 前面还有(r0、r1),要重新装 —— 界面没有行可滑,不会触发往前装(评审发现:以前会一直停在空白上)
            assertTrue(afterDelete.newestFirst.isEmpty())
            assertFalse(afterDelete.range.fromStart)
            assertTrue(TimelinePaging.needsRefill(afterDelete, afterDelete.range))
            val keeper = scope.launch { w.keepFilled() }
            val refilled = withTimeout(5_000) { w.slice.first { s -> s!!.newestFirst.isNotEmpty() } }!!
            assertEquals("重新装上 r1 里最新的 50 句", 50, refilled.newestFirst.size)
            assertTrue(refilled.newestFirst.all { it.recordingId == "r1" })
            assertTrue(refilled.range.live)
            assertFalse(TimelinePaging.needsRefill(refilled, refilled.range))
            // 新来一句:跟着实时的窗口里有它
            recording("new", t0 + 10 * 900_000L, 0)
            withTimeout(5_000) { w.slice.first { s -> s!!.newestFirst.any { it.recordingId == "new" } } }
            // 回到最新的一页
            w.resetToNewest()
            assertTrue(w.slice.value!!.range.live)
            assertEquals(50, w.slice.value!!.newestFirst.size)
            assertNull(w.loading.value)
            // 全库删光:窗口从第一句到最新、是空的,不再重新装(不会转圈)
            for (id in listOf("r0", "r1", "new")) db.transcriptDao().deleteByRecording(id)
            val gone = withTimeout(5_000) { w.slice.first { s -> s!!.range.fromStart && s.newestFirst.isEmpty() } }!!
            assertTrue(gone.range.live)
            assertFalse(TimelinePaging.needsRefill(gone, gone.range))
            keeper.cancel()
        } finally {
            scope.cancel()
        }
    }
}
