package com.jetzhu.aac.stt.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 换源规则(设计 7.1、7.2、7.4):喂结果,看下一步。纯逻辑,不发请求。 */
class FailoverPlanTest {
    private val a = ModelFile("a", "0".repeat(64), 10)
    private val b = ModelFile("b", "1".repeat(64), 20)
    private val c = ModelFile("c", "2".repeat(64), 30)
    private val files = listOf(c, a, b)          // 故意乱序:计划自己按大小排

    private fun spec(vararg sources: Source) = ModelSpec("t", "t", files, sources.toList())
    private fun s(id: String, lastResort: Boolean = false) = DlTestUtil.perFile(id, "a", "b", "c", lastResort = lastResort)
    private fun ranked(vararg sources: Source, bps: Map<String, Long> = emptyMap()) =
        sources.map { Ranked(it, bps[it.id], null, null) }

    private fun plan(vararg sources: Source, local: LocalState = LocalState(), bps: Map<String, Long> = emptyMap()) =
        FailoverPlan(spec(*sources), ranked(*sources, bps = bps), local)

    private fun fetch(step: Step): Step.Fetch = step as? Step.Fetch ?: error("想要 Fetch,得到 $step")
    private fun fileOf(f: Step.Fetch) = (f.target as Target.One).file.name

    @Test
    fun files_go_smallest_first() {
        val p = plan(s("s1"))
        val f = fetch(p.next())
        assertEquals("a", fileOf(f))
        p.report(Outcome(OutcomeKind.DONE, partLen = 10, okFiles = setOf("a")))
        assertEquals("b", fileOf(fetch(p.next())))
        p.report(Outcome(OutcomeKind.DONE, okFiles = setOf("b")))
        assertEquals("c", fileOf(fetch(p.next())))
        p.report(Outcome(OutcomeKind.DONE, okFiles = setOf("c")))
        assertEquals(Step.Done, p.next())
    }

    @Test
    fun not_found_only_kills_that_file_for_that_source() {
        val p = plan(s("s1"), s("s2"))
        assertEquals("s1", fetch(p.next()).source.id)
        p.report(Outcome(OutcomeKind.HTTP_GONE, httpCode = 404))
        val f = fetch(p.next())
        assertEquals("s2", f.source.id)
        assertEquals("a", fileOf(f))
        p.report(Outcome(OutcomeKind.DONE, okFiles = setOf("a")))
        val g = fetch(p.next())
        assertEquals("b", fileOf(g))
        assertEquals("s1", g.source.id)
        assertEquals(1, p.switches)
        assertEquals(SwitchWhy.ERROR, p.lastSwitch)
    }

    @Test
    fun network_error_retries_once_from_the_part_then_switches_keeping_the_part() {
        val p = plan(s("s1"), s("s2"))
        fetch(p.next())
        p.report(Outcome(OutcomeKind.NET, partLen = 5))
        val again = fetch(p.next())
        assertEquals("s1", again.source.id)
        assertEquals(5L, again.from)
        p.report(Outcome(OutcomeKind.NET, partLen = 7))
        val next = fetch(p.next())
        assertEquals("s2", next.source.id)
        assertEquals(7L, next.from)
    }

    @Test
    fun server_busy_waits_then_retries_the_same_source() {
        val p = plan(s("s1"), s("s2"))
        fetch(p.next())
        p.report(Outcome(OutcomeKind.HTTP_RETRY, partLen = 3, httpCode = 503))
        assertEquals(Step.Wait(2000), p.next())
        val again = fetch(p.next())
        assertEquals("s1", again.source.id)
        assertEquals(3L, again.from)
        p.report(Outcome(OutcomeKind.HTTP_RETRY, partLen = 3, httpCode = 503))
        assertEquals("s2", fetch(p.next()).source.id)
    }

    @Test
    fun bad_hash_restarts_from_zero_and_drops_the_source_for_everything() {
        val p = plan(s("s1"), s("s2"), local = LocalState(partLen = mapOf("a" to 4L)))
        assertEquals(4L, fetch(p.next()).from)
        p.report(Outcome(OutcomeKind.BAD_HASH, partLen = 10))
        val f = fetch(p.next())
        assertEquals("s2", f.source.id)
        assertEquals(0L, f.from)
        p.report(Outcome(OutcomeKind.DONE, okFiles = setOf("a")))
        assertEquals("s2", fetch(p.next()).source.id)
        assertEquals(SwitchWhy.BAD_FILE, p.lastSwitch)
    }

    @Test
    fun wrong_file_drops_the_source_but_keeps_the_part() {
        val p = plan(s("s1"), s("s2"), local = LocalState(partLen = mapOf("a" to 4L)))
        fetch(p.next())
        p.report(Outcome(OutcomeKind.WRONG_FILE, partLen = 4))
        val f = fetch(p.next())
        assertEquals("s2", f.source.id)
        assertEquals(4L, f.from)
        p.report(Outcome(OutcomeKind.DONE, okFiles = setOf("a")))
        assertEquals("s2", fetch(p.next()).source.id)
    }

    @Test
    fun too_slow_switches_at_most_once_per_source_and_three_times_in_all() {
        val p = plan(s("s1"), s("s2"), s("s3"), s("s4"), s("s5"), local = LocalState(verified = setOf("a", "b")),
            bps = mapOf("s1" to 100, "s2" to 90, "s3" to 80, "s4" to 70, "s5" to 60))
        assertEquals("s1", fetch(p.next()).source.id)
        assertTrue(p.slowSwitchAllowed("s1"))
        assertEquals(90L, p.nextSpeedAfter("s1", "c"))
        p.report(Outcome(OutcomeKind.TOO_SLOW, partLen = 5, measuredBps = 10))
        val f2 = fetch(p.next())
        assertEquals("s2", f2.source.id)
        assertEquals(5L, f2.from)
        assertFalse(p.slowSwitchAllowed("s1"))
        assertEquals(SwitchWhy.SLOW, p.lastSwitch)
        p.report(Outcome(OutcomeKind.TOO_SLOW, partLen = 8, measuredBps = 10))
        assertEquals("s3", fetch(p.next()).source.id)
        assertTrue(p.slowSwitchAllowed("s3"))
        p.report(Outcome(OutcomeKind.TOO_SLOW, partLen = 9, measuredBps = 10))
        assertEquals("s4", fetch(p.next()).source.id)
        assertFalse("第 4 次太慢不再换", p.slowSwitchAllowed("s4"))
        assertEquals(3, p.switches)
    }

    @Test
    fun too_slow_source_is_re_ranked_by_its_measured_speed() {
        val p = plan(s("s1"), s("s2"), s("s3"), local = LocalState(verified = setOf("a", "b")),
            bps = mapOf("s1" to 100, "s2" to 90, "s3" to 10))
        fetch(p.next())
        p.report(Outcome(OutcomeKind.TOO_SLOW, partLen = 5, measuredBps = 50))
        assertEquals(listOf("s2", "s1", "s3"), p.currentOrder())
    }

    @Test
    fun three_rounds_then_fail_with_a_reason_per_source() {
        val p = plan(s("s1"), s("s2"))
        for (round in 1..3) {
            for (src in listOf("s1", "s2")) {
                assertEquals(src, fetch(p.next()).source.id)
                p.report(Outcome(OutcomeKind.NET))
                assertEquals(src, fetch(p.next()).source.id)
                p.report(Outcome(OutcomeKind.NET))
            }
            when (round) {
                1 -> assertEquals(Step.Wait(5000), p.next())
                2 -> assertEquals(Step.Wait(15000), p.next())
            }
        }
        val fail = p.next() as Step.Fail
        assertEquals(FailWhy.ALL_SOURCES, fail.why)
        assertEquals(listOf("s1", "s2"), fail.tried.map { it.label })
        assertTrue(fail.tried.all { it.why == TriedWhy.CONNECT })
    }

    @Test
    fun every_source_dead_fails_without_waiting() {
        val p = plan(s("s1"), s("s2"))
        fetch(p.next()); p.report(Outcome(OutcomeKind.BAD_HASH))
        fetch(p.next()); p.report(Outcome(OutcomeKind.WRONG_FILE))
        val fail = p.next() as Step.Fail
        assertEquals(listOf(TriedWhy.BAD_FILE, TriedWhy.BAD_FILE), fail.tried.map { it.why })
    }

    @Test
    fun no_space_stops_everything() {
        val p = plan(s("s1"), s("s2"))
        fetch(p.next())
        p.report(Outcome(OutcomeKind.NO_SPACE))
        assertEquals(FailWhy.NO_SPACE, (p.next() as Step.Fail).why)
    }

    @Test
    fun archive_first_fetches_the_whole_pack_once_missing_member_goes_elsewhere() {
        val arch = DlTestUtil.archive("zip", "a", "b", "c")
        val p = plan(arch, s("s1"))
        val f = fetch(p.next())
        val whole = f.target as Target.Whole
        assertEquals(listOf("a", "b", "c"), whole.files.map { it.name })
        p.report(Outcome(OutcomeKind.DONE, okFiles = setOf("a", "c"), missing = setOf("b")))
        val g = fetch(p.next())
        assertEquals("b", fileOf(g))
        assertEquals("s1", g.source.id)
        p.report(Outcome(OutcomeKind.DONE, okFiles = setOf("b")))
        assertEquals(Step.Done, p.next())
        assertEquals(mapOf("zip" to 2, "s1" to 1), p.filesBySource())
    }

    @Test
    fun archive_only_asks_for_files_still_missing() {
        val arch = DlTestUtil.archive("zip", "a", "b", "c")
        val p = plan(arch, local = LocalState(verified = setOf("a")))
        val whole = fetch(p.next()).target as Target.Whole
        assertEquals(listOf("b", "c"), whole.files.map { it.name })
    }

    @Test
    fun verified_files_are_skipped_and_all_verified_is_done() {
        val p = plan(s("s1"), local = LocalState(verified = setOf("a")))
        assertEquals("b", fileOf(fetch(p.next())))
        val q = plan(s("s1"), local = LocalState(verified = setOf("a", "b", "c")))
        assertEquals(Step.Done, q.next())
    }

    @Test
    fun last_resort_only_after_the_others_are_used_up() {
        val lr = s("lr", lastResort = true)
        val p = plan(lr, s("s1"), s("s2"))
        assertEquals("s1", fetch(p.next()).source.id)
        p.report(Outcome(OutcomeKind.NET)); fetch(p.next()); p.report(Outcome(OutcomeKind.NET))   // s1 降级
        assertEquals("s2", fetch(p.next()).source.id)
        p.report(Outcome(OutcomeKind.HTTP_GONE, httpCode = 404))
        assertEquals("lr", fetch(p.next()).source.id)
    }

    @Test
    fun demoted_source_goes_behind_the_others_but_before_last_resort() {
        val lr = s("lr", lastResort = true)
        val p = plan(s("s1"), s("s2"), s("s3"), lr)
        fetch(p.next()); p.report(Outcome(OutcomeKind.NET)); fetch(p.next()); p.report(Outcome(OutcomeKind.NET))
        assertEquals(listOf("s2", "s3", "s1", "lr"), p.currentOrder())
    }
}
