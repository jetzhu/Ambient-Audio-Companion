package com.jetzhu.aac.stt.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 真发请求(本机的假服务器)、真写 .part:续传、服务器不理 Range、416、断了换源接着下、下坏了从 0 换源、卡住超时换源、跳转、取消。
 */
class FailoverDownloaderTest {
    private val data = DlTestUtil.bytes(20_000, seed = 11)
    private val mf = DlTestUtil.mf("model.bin", data)
    private val servers = mutableListOf<MockWebServer>()
    private val dir = DlTestUtil.tempDir("fdl")
    private val work = File(dir, ".dl")

    @After
    fun tearDown() {
        for (s in servers) runCatching { s.shutdown() }
        dir.deleteRecursively()
    }

    private enum class Mode { NORMAL, IGNORE_RANGE, CORRUPT, STALL, ALWAYS_416, PARTIAL_200 }

    /** 一个按 Range 给字节的假服务器;[breakAfter] > 0 时每次只给这么多就断开。 */
    private inner class RangeServer(
        val content: ByteArray,
        val mode: Mode = Mode.NORMAL,
        val breakAfter: Int = 0,
        val redirectTo: String? = null,
    ) : Dispatcher() {
        val ranges: MutableList<String?> = Collections.synchronizedList(mutableListOf())
        val server = MockWebServer().also { it.dispatcher = this; it.start(); servers += it }

        override fun dispatch(request: RecordedRequest): MockResponse {
            if (redirectTo != null) return MockResponse().setResponseCode(302).setHeader("Location", redirectTo)
            ranges += request.getHeader("Range")
            if (mode == Mode.ALWAYS_416) return MockResponse().setResponseCode(416)
            val body = if (mode == Mode.CORRUPT) content.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() } else content
            val range = request.getHeader("Range")
            val from = range?.removePrefix("bytes=")?.substringBefore('-')?.toInt() ?: 0
            val (code, slice) = if (range == null || mode == Mode.IGNORE_RANGE) 200 to body else 206 to body.copyOfRange(from, body.size)
            val sent = if (breakAfter > 0) slice.copyOf(minOf(breakAfter, slice.size)) else slice
            // PARTIAL_200:像 ModelScope 的小文件,给的是要的那一段,状态码却是 200
            val r = MockResponse().setResponseCode(if (code == 206 && mode == Mode.PARTIAL_200) 200 else code).setBody(Buffer().write(sent))
            if (code == 206) r.setHeader("Content-Range", "bytes $from-${body.size - 1}/${body.size}")
            if (breakAfter > 0 && sent.size < slice.size) {
                r.setHeader("Content-Length", slice.size).setSocketPolicy(SocketPolicy.DISCONNECT_AT_END)
            }
            if (mode == Mode.STALL) r.throttleBody(1, 5, TimeUnit.SECONDS)
            return r
        }

        fun url(path: String = "/model.bin") = server.url(path).toString()
    }

    private fun src(id: String, url: String) = Source.PerFile(id, id, id, setOf(Region.GLOBAL), mapOf("model.bin" to url))

    private class Recorder : FailoverDownloader.Listener {
        val ok = Collections.synchronizedList(mutableListOf<Triple<String, String, String>>())
        override fun onFileOk(source: Source, file: String, bps: Long, finalHost: String) { ok += Triple(source.id, file, finalHost) }
    }

    private fun downloader() = FailoverDownloader(
        OkRangeHttp(OkHttpClient()),
        cfg = FailoverDownloader.Config(connectMs = 2_000, readMs = 300),
        sleep = { },
    )

    private fun run(spec: ModelSpec, rec: Recorder = Recorder()): FailoverDownloader.Result = runBlocking {
        val plan = FailoverPlan(spec, spec.sources.map { Ranked(it, null, null, null) }, ReadyCheck.localState(spec, dir, work))
        downloader().run(spec, dir, work, plan, rec)
    }

    private fun spec(vararg sources: Source) = ModelSpec("t", null, listOf(mf), sources.toList())

    private fun writePart(bytes: ByteArray) {
        File(dir, "model.bin.part").writeBytes(bytes)
        PartMeta.write(File(dir, "model.bin.part.json"), mf.sha256, mf.size)
    }

    private fun assertFinalOk() {
        assertArrayEquals(data, File(dir, "model.bin").readBytes())
        assertFalse(File(dir, "model.bin.part").exists())
        assertTrue(VerifiedLog(dir).isVerified(File(dir, "model.bin"), mf))
    }

    @Test
    fun resumes_with_206_from_the_part() {
        val s = RangeServer(data)
        writePart(data.copyOf(1000))
        assertEquals(FailoverDownloader.Result.Done, run(spec(src("s", s.url()))))
        assertEquals(listOf<String?>("bytes=1000-"), s.ranges.toList())
        assertFinalOk()
    }

    @Test
    fun server_ignoring_range_restarts_the_part_from_zero() {
        val s = RangeServer(data, Mode.IGNORE_RANGE)
        writePart(data.copyOf(1000))
        assertEquals(FailoverDownloader.Result.Done, run(spec(src("s", s.url()))))
        assertFinalOk()
    }

    @Test
    fun full_part_is_just_verified() {
        val s = RangeServer(data, Mode.ALWAYS_416)
        writePart(data)
        assertEquals(FailoverDownloader.Result.Done, run(spec(src("s", s.url()))))
        assertFinalOk()
    }

    @Test
    fun broken_twice_switches_and_resumes_at_the_break() {
        val s1 = RangeServer(data, breakAfter = 3000)
        val s2 = RangeServer(data)
        assertEquals(FailoverDownloader.Result.Done, run(spec(src("s1", s1.url()), src("s2", s2.url()))))
        assertEquals(listOf(null, "bytes=3000-"), s1.ranges.toList())
        assertEquals(listOf<String?>("bytes=6000-"), s2.ranges.toList())
        assertFinalOk()
    }

    @Test
    fun corrupted_file_is_dropped_and_the_next_source_starts_from_zero() {
        val s1 = RangeServer(data, Mode.CORRUPT)
        val s2 = RangeServer(data)
        val rec = Recorder()
        assertEquals(FailoverDownloader.Result.Done, run(spec(src("s1", s1.url()), src("s2", s2.url())), rec))
        assertEquals(listOf<String?>(null), s2.ranges.toList())
        assertEquals("s2", rec.ok.single().first)
        assertFinalOk()
    }

    @Test
    fun stalled_source_times_out_and_switches() {
        val s1 = RangeServer(data, Mode.STALL)
        val s2 = RangeServer(data)
        assertEquals(FailoverDownloader.Result.Done, run(spec(src("s1", s1.url()), src("s2", s2.url()))))
        assertEquals(2, s1.ranges.size)
        assertEquals(1, s2.ranges.size)
        assertFinalOk()
    }

    @Test
    fun redirect_is_followed_and_the_final_host_is_recorded() {
        val target = RangeServer(data)
        val hop = RangeServer(data, redirectTo = "http://127.0.0.1:${target.server.port}/model.bin")
        val rec = Recorder()
        val url = "http://localhost:${hop.server.port}/model.bin"
        assertEquals(FailoverDownloader.Result.Done, run(spec(src("s", url)), rec))
        assertEquals("127.0.0.1", rec.ok.single().third)
        assertFinalOk()
    }

    @Test
    fun all_sources_failing_reports_each() {
        val s1 = RangeServer(data, Mode.CORRUPT)
        val r = run(spec(src("s1", s1.url()), src("s2", "http://127.0.0.1:1/nothing")))
        assertTrue(r is FailoverDownloader.Result.Failed)
        val tried = (r as FailoverDownloader.Result.Failed).tried
        assertEquals(listOf(TriedWhy.BAD_FILE, TriedWhy.CONNECT), tried.map { it.why })
        assertFalse(File(dir, "model.bin").exists())
    }

    @Test
    fun archive_source_is_downloaded_extracted_and_verified() {
        val other = DlTestUtil.bytes(3000, seed = 12)
        val mf2 = DlTestUtil.mf("other.txt", other)
        val zipFile = File(dir, "src.zip")
        ZipOutputStream(zipFile.outputStream()).use { z ->
            z.putNextEntry(ZipEntry("pack/model.bin")); z.write(data); z.closeEntry()
            z.putNextEntry(ZipEntry("pack/other.txt")); z.write(other); z.closeEntry()
        }
        val zipBytes = zipFile.readBytes().also { zipFile.delete() }
        val s = RangeServer(zipBytes)
        val arch = Source.Archive(
            "zip", "zip", "zip", setOf(Region.GLOBAL), s.url("/pack.zip"), ArchiveFormat.ZIP,
            sha256 = DlTestUtil.sha(zipBytes), size = zipBytes.size.toLong(),
            members = mapOf("model.bin" to "model.bin", "other.txt" to "other.txt"),
        )
        val spec = ModelSpec("t", null, listOf(mf, mf2), listOf(arch))
        assertEquals(FailoverDownloader.Result.Done, run(spec))
        assertFinalOk()
        assertArrayEquals(other, File(dir, "other.txt").readBytes())
        assertTrue(work.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }

    @Test
    fun cancelling_stops_and_keeps_the_part() {
        val big = DlTestUtil.bytes(400_000, seed = 13)
        val bigMf = DlTestUtil.mf("model.bin", big)
        val s = MockWebServer().also { servers += it }
        s.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) =
                MockResponse().setBody(Buffer().write(big)).throttleBody(8192, 100, TimeUnit.MILLISECONDS)
        }
        s.start()
        val spec = ModelSpec("t", null, listOf(bigMf), listOf(src("s", s.url("/model.bin").toString())))
        val part = File(dir, "model.bin.part")
        runBlocking {
            val plan = FailoverPlan(spec, spec.sources.map { Ranked(it, null, null, null) }, LocalState())
            val job = launch(Dispatchers.Default) {
                FailoverDownloader(OkRangeHttp(OkHttpClient()), cfg = FailoverDownloader.Config(readMs = 2_000), sleep = {})
                    .run(spec, dir, work, plan, Recorder())
            }
            val until = System.currentTimeMillis() + 5_000
            while (part.length() < 20_000 && System.currentTimeMillis() < until) Thread.sleep(20)
            job.cancelAndJoin()
        }
        assertTrue(part.exists())
        assertTrue(part.length() in 1 until big.size)
        assertEquals(bigMf.sha256 to bigMf.size, PartMeta.read(File(dir, "model.bin.part.json")))
        assertFalse(File(dir, "model.bin").exists())
    }

    @Test
    fun a_200_carrying_a_content_range_resumes_like_a_206() {
        // ModelScope:Range 请求回 200 + Content-Range(2026-12-16 核过 tokens.txt),不是"给的不是这个文件"
        val s = RangeServer(data, Mode.PARTIAL_200)
        writePart(data.copyOf(1000))
        val rec = Recorder()
        assertEquals(FailoverDownloader.Result.Done, run(spec(src("ms", s.url())), rec))
        assertEquals(listOf<String?>("bytes=1000-"), s.ranges.toList())
        assertEquals("ms", rec.ok.single().first)
        assertFinalOk()
    }

    @Test
    fun a_malformed_address_fails_that_source_instead_of_crashing() {
        // OkHttp 对主机名带空格的网址抛 IllegalArgumentException:只算这个来源连不上,换下一个
        val good = RangeServer(data)
        val rec = Recorder()
        assertEquals(FailoverDownloader.Result.Done, run(spec(src("custom", "https://my host/model.bin"), src("s", good.url())), rec))
        assertEquals("s", rec.ok.single().first)
        assertFinalOk()
    }

    @Test
    fun a_broken_archive_that_cannot_be_resumed_leaves_no_part_behind() {
        val zipFile = File(dir, "src.zip")
        ZipOutputStream(zipFile.outputStream()).use { z -> z.putNextEntry(ZipEntry("model.bin")); z.write(data); z.closeEntry() }
        val zipBytes = zipFile.readBytes().also { zipFile.delete() }
        val broken = RangeServer(zipBytes, breakAfter = 2000)
        // 不知道 sha256 的整包不能续传:半截留着只占地方
        val arch = Source.Archive(
            "k2", "k2", "k2", setOf(Region.GLOBAL), broken.url("/pack.tar.bz2"), ArchiveFormat.ZIP,
            sha256 = null, size = zipBytes.size.toLong(), members = mapOf("model.bin" to "model.bin"),
        )
        val good = RangeServer(data)
        assertEquals(FailoverDownloader.Result.Done, run(spec(arch, src("s", good.url()))))
        assertFinalOk()
        assertTrue(work.listFiles().orEmpty().none { it.name.endsWith(".part") })
    }
}
