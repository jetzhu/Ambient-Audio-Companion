package com.jetzhu.aac.stt.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 记住上次谁快(设计 6.3):按网络种类分开、JSON 一个字符串、坏数据当没有。 */
class WinnerMemoryTest {
    @Test
    fun codec_round_trips() {
        val m = mapOf(
            "ms" to MemoryEntry(bps = 8_600_000, okAt = 1000, failAt = 0, failReason = null),
            "aac-gh" to MemoryEntry(bps = 0, okAt = 0, failAt = 2000, failReason = "TOO_SLOW"),
        )
        assertEquals(m, MemoryCodec.decode(MemoryCodec.encode(m)))
    }

    @Test
    fun broken_json_is_empty() {
        assertEquals(emptyMap<String, MemoryEntry>(), MemoryCodec.decode("{oops"))
        assertEquals(emptyMap<String, MemoryEntry>(), MemoryCodec.decode(null))
    }

    @Test
    fun ok_and_fail_are_kept_per_network_kind() {
        val mem = InMemoryWinnerMemory()
        mem.recordOk("UNMETERED", "ms", 8_000_000, 1000)
        mem.recordFail("UNMETERED", "aac-gh", "CONNECT", 1100)
        mem.recordOk("METERED", "hfm", 3_000_000, 1200)
        val wifi = mem.load("UNMETERED")
        assertEquals(8_000_000L, wifi.getValue("ms").bps)
        assertEquals("CONNECT", wifi.getValue("aac-gh").failReason)
        assertNull(wifi["hfm"])
        assertEquals(setOf("hfm"), mem.load("METERED").keys)
    }

    @Test
    fun last_winner_is_the_most_recent_success() {
        val m = mapOf(
            "ms" to MemoryEntry(bps = 8_000_000, okAt = 1000),
            "hfm" to MemoryEntry(bps = 7_000_000, okAt = 2000),
            "aac-gh" to MemoryEntry(failAt = 3000, failReason = "CONNECT"),
        )
        assertEquals("hfm", SourceRanker.lastWinner(m))
        assertNull(SourceRanker.lastWinner(emptyMap()))
    }

    @Test
    fun a_later_failure_keeps_the_old_speed_but_records_the_reason() {
        val mem = InMemoryWinnerMemory()
        mem.recordOk("UNMETERED", "ms", 8_000_000, 1000)
        mem.recordFail("UNMETERED", "ms", "HTTP_503", 2000)
        val e = mem.load("UNMETERED").getValue("ms")
        assertEquals(8_000_000L, e.bps)
        assertEquals(1000L, e.okAt)
        assertEquals("HTTP_503", e.failReason)
        assertTrue(e.failAt > e.okAt)
    }
}
