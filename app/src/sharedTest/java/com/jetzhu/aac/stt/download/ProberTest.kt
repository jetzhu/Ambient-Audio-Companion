package com.jetzhu.aac.stt.download

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 测速(设计 6.1):所有地址同时测、每个有时限、整个阶段有硬上限、顺带核文件身份、同组只测一个、第一名的字节交出来。
 * 时间按比例缩小(4 秒 → 400 毫秒,5 秒 → 600 毫秒),用真时钟。
 */
class ProberTest {
    private val content = DlTestUtil.bytes(50_000, seed = 7)
    private val small = DlTestUtil.bytes(1000, seed = 8)
    private val big = DlTestUtil.mf("big.bin", content)
    private val little = DlTestUtil.mf("little.txt", small)
    private val spec = ModelSpec("t", "t", listOf(little, big), emptyList())

    /** 一个假地址:先等 [ttfbMs](相当于建连接 + 跳转),然后每 [tickMs] 给 [perTick] 字节。 */
    private class Endpoint(
        val data: ByteArray,
        val code: Int = 206,
        val ttfbMs: Long = 0,
        val perTick: Int = Int.MAX_VALUE,
        val tickMs: Long = 0,
        val total: Long? = null,
        val ignoreRange: Boolean = false,
        val throwOnConnect: Exception? = null,
        /** 像 ModelScope 的小文件:给的是要的那一段,状态码却是 200(带 Content-Range) */
        val partial200: Boolean = false,
    )

    private class FakeHttp(val endpoints: Map<String, Endpoint>) : RangeHttp {
        val calls = ConcurrentHashMap<String, AtomicInteger>()
        override fun get(url: String, from: Long, until: Long?, connectMs: Long, readMs: Long): HttpReply {
            calls.computeIfAbsent(url) { AtomicInteger() }.incrementAndGet()
            val e = endpoints[url] ?: throw IOException("unknown host")
            e.throwOnConnect?.let { throw it }
            if (e.ttfbMs > 0) Thread.sleep(e.ttfbMs)
            if (e.code !in listOf(200, 206)) return HttpReply(e.code, null, -1, "fake", java.io.ByteArrayInputStream(ByteArray(0)))
            val total = e.total ?: e.data.size.toLong()
            val start = if (e.ignoreRange || e.code == 200) 0 else from.toInt()
            val end = if (e.ignoreRange || e.code == 200 || until == null) e.data.size else minOf(e.data.size, until.toInt() + 1)
            val slice = e.data.copyOfRange(start, end)
            val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
            val body = object : InputStream() {
                var pos = 0
                override fun read(): Int = throw UnsupportedOperationException()
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (cancelled.get()) throw IOException("cancelled")
                    if (pos >= slice.size) return -1
                    if (e.tickMs > 0) {
                        Thread.sleep(e.tickMs)
                        if (cancelled.get()) throw IOException("cancelled")
                    }
                    val n = minOf(len, e.perTick, slice.size - pos)
                    System.arraycopy(slice, pos, b, off, n)
                    pos += n
                    return n
                }
            }
            val code = if (e.ignoreRange) 200 else e.code
            val cr = if (code == 206) ContentRange(start.toLong(), start.toLong() + slice.size - 1, total) else null
            if (e.partial200) return HttpReply(200, cr, slice.size.toLong(), "fake", body) { cancelled.set(true) }
            return HttpReply(code, cr, if (code == 200) total else slice.size.toLong(), "fake", body) { cancelled.set(true) }
        }
    }

    private fun src(id: String, group: String = id) = Source.PerFile(
        id, id, group, setOf(Region.GLOBAL), mapOf("big.bin" to "https://$id/big.bin", "little.txt" to "https://$id/little.txt"),
    )

    private val cfg = Prober.Config(connectMs = 300, perSourceMs = 400, totalMs = 600)

    @Test
    fun all_sources_are_probed_at_the_same_time() {
        val http = FakeHttp(mapOf(
            "https://a/big.bin" to Endpoint(content, ttfbMs = 300),
            "https://b/big.bin" to Endpoint(content, ttfbMs = 300),
            "https://c/big.bin" to Endpoint(content, ttfbMs = 300),
        ))
        val t0 = System.nanoTime()
        val out = Prober(http, cfg = cfg).probe(spec, listOf(src("a"), src("b"), src("c")), LocalState(), chunkBytes = 4096)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("用时 $ms", ms < 600)
        assertTrue(out.results.values.all { it.ok })
        assertTrue(out.results.values.all { it.ttfbMs >= 300 })
    }

    @Test
    fun a_slow_body_counts_what_arrived_by_the_per_source_limit() {
        val http = FakeHttp(mapOf("https://a/big.bin" to Endpoint(content, perTick = 1000, tickMs = 50)))
        val out = Prober(http, cfg = cfg).probe(spec, listOf(src("a")), LocalState(), chunkBytes = 40_000)
        val r = out.results.getValue("a")
        assertTrue(r.ok)
        assertTrue("收到 ${r.bytes}", r.bytes in 1000..12_000)
        assertTrue(r.bps > 0)
        assertFalse(r.veryFast)
    }

    @Test
    fun a_source_that_never_answers_is_cut_at_the_hard_limit() {
        val http = FakeHttp(mapOf(
            "https://a/big.bin" to Endpoint(content),
            "https://slow/big.bin" to Endpoint(content, ttfbMs = 3000),
        ))
        val t0 = System.nanoTime()
        val out = Prober(http, cfg = cfg).probe(spec, listOf(src("a"), src("slow")), LocalState(), chunkBytes = 4096)
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("用时 $ms", ms < 1500)
        assertTrue(out.results.getValue("a").ok)
        val s = out.results.getValue("slow")
        assertFalse(s.ok)
        assertEquals("TIMEOUT", s.failReason)
    }

    @Test
    fun wrong_total_size_is_wrong_file() {
        val http = FakeHttp(mapOf(
            "https://a/big.bin" to Endpoint(content, total = 999_999),
            "https://b/big.bin" to Endpoint(content, code = 200),
            "https://c/big.bin" to Endpoint(content.copyOf(40_000), code = 200),
        ))
        val out = Prober(http, cfg = cfg).probe(spec, listOf(src("a"), src("b"), src("c")), LocalState(), chunkBytes = 4096)
        assertEquals("WRONG_FILE", out.results.getValue("a").failReason)
        assertTrue(out.results.getValue("b").ok)
        assertEquals("WRONG_FILE", out.results.getValue("c").failReason)
    }

    @Test
    fun http_errors_and_connect_errors_are_classified() {
        val http = FakeHttp(mapOf(
            "https://a/big.bin" to Endpoint(content, code = 404),
            "https://b/big.bin" to Endpoint(content, throwOnConnect = java.net.ConnectException("refused")),
            "https://c/big.bin" to Endpoint(content, throwOnConnect = javax.net.ssl.SSLHandshakeException("bad")),
        ))
        val out = Prober(http, cfg = cfg).probe(spec, listOf(src("a"), src("b"), src("c")), LocalState(), chunkBytes = 4096)
        assertEquals("HTTP_404", out.results.getValue("a").failReason)
        assertEquals("CONNECT", out.results.getValue("b").failReason)
        assertEquals("TLS", out.results.getValue("c").failReason)
    }

    @Test
    fun one_request_per_probe_group() {
        val http = FakeHttp(mapOf("https://h1/big.bin" to Endpoint(content)))
        val out = Prober(http, cfg = cfg).probe(spec, listOf(src("h1", "hf"), src("h2", "hf"), src("h3", "hf")), LocalState(), chunkBytes = 4096)
        assertEquals(1, http.calls.size)
        assertEquals(setOf("h1", "h2", "h3"), out.results.keys)
        assertTrue(out.results.getValue("h2").ok)
        assertTrue(out.results.getValue("h2").inherited)
        assertEquals(out.results.getValue("h1").bps, out.results.getValue("h3").bps)
    }

    @Test
    fun the_probed_bytes_are_handed_over_as_they_are() {
        val http = FakeHttp(mapOf("https://a/big.bin" to Endpoint(content)))
        val out = Prober(http, cfg = cfg).probe(spec, listOf(src("a")), LocalState(), chunkBytes = 4096)
        val chunk = out.chunkOf("a")
        assertNotNull(chunk)
        assertEquals("big.bin", chunk!!.fileName)
        assertEquals(0L, chunk.offset)
        assertArrayEquals(content.copyOfRange(0, 4096), chunk.bytes)
        assertTrue(out.results.getValue("a").veryFast)
    }

    @Test
    fun probe_starts_at_the_end_of_an_existing_part() {
        val http = FakeHttp(mapOf("https://a/big.bin" to Endpoint(content)))
        val local = LocalState(partLen = mapOf("big.bin" to 10_000L))
        val out = Prober(http, cfg = cfg).probe(spec, listOf(src("a")), local, chunkBytes = 4096)
        val chunk = out.chunkOf("a")!!
        assertEquals(10_000L, chunk.offset)
        assertArrayEquals(content.copyOfRange(10_000, 14_096), chunk.bytes)
    }

    @Test
    fun verified_files_are_not_probed_the_largest_missing_one_is() {
        val http = FakeHttp(mapOf("https://a/little.txt" to Endpoint(small)))
        val out = Prober(http, cfg = cfg).probe(spec, listOf(src("a")), LocalState(verified = setOf("big.bin")), chunkBytes = 512)
        assertEquals("little.txt", out.chunkOf("a")!!.fileName)
        assertNull(http.calls["https://a/big.bin"])
    }

    @Test
    fun last_resort_sources_are_not_probed() {
        val http = FakeHttp(mapOf("https://a/big.bin" to Endpoint(content)))
        val lr = Source.PerFile("lr", "lr", "lr", setOf(Region.GLOBAL), mapOf("big.bin" to "https://lr/big.bin"), lastResort = true)
        val out = Prober(http, cfg = cfg).probe(spec, listOf(src("a"), lr), LocalState(), chunkBytes = 4096)
        assertNull(out.results["lr"])
        assertNull(http.calls["https://lr/big.bin"])
    }

    @Test
    fun a_missing_file_in_the_group_leader_is_not_inherited_by_the_backup_repos() {
        // 组长的仓没了(404):同组的备用仓不能跟着被判"没有这个文件",要留在排名里让下载时自己试
        val http = FakeHttp(mapOf("https://h1/big.bin" to Endpoint(content, code = 404)))
        val sources = listOf(src("h1", "hf"), src("h2", "hf"), src("h3", "hf"))
        val out = Prober(http, cfg = cfg).probe(spec, sources, LocalState(), chunkBytes = 4096)
        assertEquals("HTTP_404", out.results.getValue("h1").failReason)
        assertNull(out.results["h2"])
        assertNull(out.results["h3"])
        val ranking = SourceRanker.rank(spec, sources, LocalState(), out.results, emptyMap(), Region.GLOBAL)
        assertEquals(listOf("h2", "h3"), ranking.order.map { it.source.id })
        assertEquals(setOf("h1"), ranking.excluded.keys)
    }

    @Test
    fun a_host_level_failure_of_the_group_leader_is_inherited() {
        val http = FakeHttp(mapOf("https://h1/big.bin" to Endpoint(content, throwOnConnect = java.net.ConnectException("refused"))))
        val out = Prober(http, cfg = cfg).probe(spec, listOf(src("h1", "hf"), src("h2", "hf")), LocalState(), chunkBytes = 4096)
        assertEquals("CONNECT", out.results.getValue("h2").failReason)
        assertTrue(out.results.getValue("h2").inherited)
    }

    @Test
    fun a_non_io_exception_from_the_request_is_a_failed_probe_not_a_crash() {
        // OkHttp 对不成立的网址(主机名带空格、端口超范围)抛 IllegalArgumentException;测速线程漏出去进程就崩了
        val http = FakeHttp(mapOf(
            "https://a/big.bin" to Endpoint(content, throwOnConnect = IllegalArgumentException("bad url")),
            "https://b/big.bin" to Endpoint(content),
        ))
        val out = Prober(http, cfg = cfg).probe(spec, listOf(src("a"), src("b")), LocalState(), chunkBytes = 4096)
        assertFalse(out.results.getValue("a").ok)
        assertEquals("CONNECT", out.results.getValue("a").failReason)
        assertTrue(out.results.getValue("b").ok)
    }

    @Test
    fun a_200_with_a_content_range_is_the_asked_part_not_a_wrong_file() {
        // ModelScope 的小文件:Range 请求回 200 + Content-Range(2026-12-16 核过)
        val http = FakeHttp(mapOf("https://a/big.bin" to Endpoint(content, partial200 = true)))
        val local = LocalState(partLen = mapOf("big.bin" to 10_000L))
        val out = Prober(http, cfg = cfg).probe(spec, listOf(src("a")), local, chunkBytes = 4096)
        assertTrue(out.results.getValue("a").ok)
        val chunk = out.chunkOf("a")!!
        assertEquals(10_000L, chunk.offset)
        assertArrayEquals(content.copyOfRange(10_000, 14_096), chunk.bytes)
    }
}
