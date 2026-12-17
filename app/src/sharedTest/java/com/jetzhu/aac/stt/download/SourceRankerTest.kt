package com.jetzhu.aac.stt.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 测速以后怎么排(设计 6.2–6.4)。 */
class SourceRankerTest {
    private val sherpa = ModelCatalog.SHERPA
    private val MB = 1_000_000L

    private fun ok(id: String, bps: Long, ttfb: Long = 400, veryFast: Boolean = false) =
        id to ProbeResult(id, ok = true, ttfbMs = ttfb, bytes = 262_144, bps = bps, failReason = null, veryFast = veryFast)

    private fun fail(id: String, why: String) =
        id to ProbeResult(id, ok = false, ttfbMs = 0, bytes = 0, bps = 0, failReason = why)

    private fun ids(r: Ranking) = r.order.map { it.source.id }

    @Test
    fun china_sample() {
        val probes = mapOf(ok("ms", 8 * MB), ok("hfm", 7 * MB, ttfb = 380), ok("aac-gh", 26_000, ttfb = 1900), fail("hf", "CONNECT"))
        val r = SourceRanker.rank(sherpa, sherpa.sources, LocalState(), probes, emptyMap(), Region.CN)
        assertEquals(listOf("ms", "hfm", "aac-gh", "hf", "k2-gh"), ids(r))
    }

    @Test
    fun abroad_sample_zip_beats_per_file_at_the_same_speed() {
        val probes = mapOf(ok("aac-gh", 10 * MB), ok("hf", 10 * MB), ok("hfm", 10 * MB), ok("ms", 2 * MB, ttfb = 1800))
        val r = SourceRanker.rank(sherpa, sherpa.sources, LocalState(), probes, emptyMap(), Region.GLOBAL)
        assertEquals("aac-gh", ids(r).first())
        assertEquals("k2-gh", ids(r).last())
        // zip 比按文件少要下的字节
        val zip = sherpa.sources.first { it.id == "aac-gh" }
        val hf = sherpa.sources.first { it.id == "hf" }
        assertTrue(SourceRanker.remainingBytes(sherpa, zip, LocalState()) < SourceRanker.remainingBytes(sherpa, hf, LocalState()))
    }

    @Test
    fun within_15_percent_memory_decides() {
        val probes = mapOf(ok("ms", 8 * MB), ok("hfm", 7_500_000))
        val mem = mapOf("hfm" to MemoryEntry(bps = 9 * MB, okAt = 1000))
        val r = SourceRanker.rank(sherpa, sherpa.sources, LocalState(), probes, mem, Region.CN)
        assertEquals(listOf("hfm", "ms"), ids(r).take(2))
    }

    @Test
    fun within_15_percent_and_no_memory_default_order_decides() {
        val probes = mapOf(ok("ms", 7_500_000), ok("hfm", 8 * MB))
        val cn = SourceRanker.rank(sherpa, sherpa.sources, LocalState(), probes, emptyMap(), Region.CN)
        assertEquals(listOf("ms", "hfm"), ids(cn).take(2))
        val probes2 = mapOf(ok("hf", 7_500_000), ok("hfm", 8 * MB))
        val gl = SourceRanker.rank(sherpa, sherpa.sources, LocalState(), probes2, emptyMap(), Region.GLOBAL)
        assertEquals(listOf("hf", "hfm"), ids(gl).take(2))
    }

    @Test
    fun clearly_faster_wins_over_memory_and_default() {
        val probes = mapOf(ok("ms", 1 * MB), ok("hfm", 8 * MB))
        val mem = mapOf("ms" to MemoryEntry(bps = 9 * MB, okAt = 1000))
        val r = SourceRanker.rank(sherpa, sherpa.sources, LocalState(), probes, mem, Region.CN)
        assertEquals(listOf("hfm", "ms"), ids(r).take(2))
    }

    @Test
    fun two_very_fast_count_as_equal() {
        val probes = mapOf(ok("ms", 20 * MB, veryFast = true), ok("hfm", 9 * MB, veryFast = true))
        val mem = mapOf("hfm" to MemoryEntry(bps = 9 * MB, okAt = 1000))
        val r = SourceRanker.rank(sherpa, sherpa.sources, LocalState(), probes, mem, Region.CN)
        assertEquals(listOf("hfm", "ms"), ids(r).take(2))
    }

    @Test
    fun cn_and_global_default_orders_differ() {
        val cn = SourceRanker.defaultOrder(sherpa, sherpa.sources, Region.CN).map { it.id }
        val gl = SourceRanker.defaultOrder(sherpa, sherpa.sources, Region.GLOBAL).map { it.id }
        assertEquals(listOf("ms", "hfm", "aac-gh", "hf", "k2-gh"), cn)
        assertEquals(listOf("aac-gh", "hf", "hfm", "ms", "k2-gh"), gl)
    }

    @Test
    fun wrong_file_and_404_are_left_out_unmeasured_go_after_measured() {
        val probes = mapOf(fail("ms", "WRONG_FILE"), fail("hfm", "HTTP_404"), fail("hf", "TIMEOUT"), ok("aac-gh", 26_000))
        val r = SourceRanker.rank(sherpa, sherpa.sources, LocalState(), probes, emptyMap(), Region.CN)
        assertEquals(listOf("aac-gh", "hf", "k2-gh"), ids(r))
        assertEquals(setOf("ms", "hfm"), r.excluded.keys)
    }

    @Test
    fun last_resort_is_always_last_even_when_fast() {
        val probes = mapOf(ok("k2-gh", 50 * MB), ok("aac-gh", 1 * MB))
        val r = SourceRanker.rank(sherpa, sherpa.sources, LocalState(), probes, emptyMap(), Region.GLOBAL)
        assertEquals("k2-gh", ids(r).last())
    }

    @Test
    fun partial_download_changes_what_is_left_and_the_ranking() {
        val probes = mapOf(ok("aac-gh", 10 * MB), ok("hf", 10 * MB))
        val local = LocalState(partLen = mapOf("encoder-epoch-99-avg-1.int8.onnx" to 150_000_000L))
        val hf = sherpa.sources.first { it.id == "hf" }
        assertEquals(199_056_205L - 150_000_000L, SourceRanker.remainingBytes(sherpa, hf, local))
        val r = SourceRanker.rank(sherpa, sherpa.sources, local, probes, emptyMap(), Region.GLOBAL)
        assertEquals("hf", ids(r).first())
    }

    @Test
    fun verified_files_do_not_count() {
        val hf = sherpa.sources.first { it.id == "hf" }
        val local = LocalState(verified = setOf("encoder-epoch-99-avg-1.int8.onnx"))
        assertEquals(199_056_205L - 181_895_032L, SourceRanker.remainingBytes(sherpa, hf, local))
    }

    @Test
    fun without_probes_memory_then_default_order() {
        val mem = mapOf("hfm" to MemoryEntry(bps = 5 * MB, okAt = 1000))
        val r = SourceRanker.rank(sherpa, sherpa.sources, LocalState(), null, mem, Region.CN)
        assertEquals(listOf("hfm", "ms", "aac-gh", "hf", "k2-gh"), ids(r))
        assertEquals(5 * MB, r.order.first().bps)
    }

    @Test
    fun metered_network_probe_skipping() {
        val now = 10L * 24 * 3600_000
        val fresh = mapOf("ms" to MemoryEntry(bps = 2 * MB, okAt = now - 3600_000))
        val stale = mapOf("ms" to MemoryEntry(bps = 2 * MB, okAt = now - 8L * 24 * 3600_000))
        val slow = mapOf("ms" to MemoryEntry(bps = 500_000, okAt = now - 3600_000))
        assertFalse(SourceRanker.needProbe(metered = true, memory = fresh, nowMs = now))
        assertTrue(SourceRanker.needProbe(metered = true, memory = stale, nowMs = now))
        assertTrue(SourceRanker.needProbe(metered = true, memory = slow, nowMs = now))
        assertTrue(SourceRanker.needProbe(metered = false, memory = fresh, nowMs = now))
    }

    @Test
    fun custom_source_that_works_goes_first_even_if_slowest() {
        val custom = (ModelCatalog.customSource(sherpa, "https://lan.example/m/") as ModelCatalog.Custom.Ok).source
        val all = listOf(custom) + sherpa.sources
        val probes = mapOf(ok("ms", 8 * MB), ok(SourceRanker.CUSTOM_ID, 10_000))
        val r = SourceRanker.rank(sherpa, all, LocalState(), probes, emptyMap(), Region.CN)
        assertEquals(SourceRanker.CUSTOM_ID, ids(r).first())
    }

    @Test
    fun custom_source_that_fails_is_left_out() {
        val custom = (ModelCatalog.customSource(sherpa, "https://lan.example/m/") as ModelCatalog.Custom.Ok).source
        val all = listOf(custom) + sherpa.sources
        val probes = mapOf(ok("ms", 8 * MB), fail(SourceRanker.CUSTOM_ID, "CONNECT"))
        val r = SourceRanker.rank(sherpa, all, LocalState(), probes, emptyMap(), Region.CN)
        assertFalse(SourceRanker.CUSTOM_ID in ids(r))
        assertEquals("CONNECT", r.excluded[SourceRanker.CUSTOM_ID])
    }

    @Test
    fun probe_group_members_follow_their_leader() {
        val qwen = ModelCatalog.QWEN
        // 组里只测了第一个,其余沿用(Prober 会抄过去;这里直接给同样的数)
        val probes = mapOf(
            ok("aac-gh", 26_000), ok("hfm", 9 * MB), ok("hfm-2", 9 * MB), ok("hfm-3", 9 * MB),
            fail("hf", "CONNECT"), fail("hf-2", "CONNECT"), fail("hf-3", "CONNECT"),
        )
        val r = SourceRanker.rank(qwen, qwen.sources, LocalState(), probes, emptyMap(), Region.CN)
        assertEquals(listOf("hfm", "hfm-2", "hfm-3", "aac-gh", "hf", "hf-2", "hf-3"), ids(r))
    }
}
