package com.jetzhu.aac.stt.download

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/**
 * 一个来源的测速结果。[failReason] 只放类别:CONNECT、TIMEOUT、HTTP_<code>、WRONG_FILE、TLS。
 * [veryFast]:300 毫秒内收完了要的那段(太小,量不出真带宽,只能说"很快")。[inherited]:同组沿用组长的结果。
 */
data class ProbeResult(
    val sourceId: String,
    val ok: Boolean,
    val ttfbMs: Long,
    val bytes: Long,
    val bps: Long,
    val failReason: String?,
    val veryFast: Boolean = false,
    val inherited: Boolean = false,
)

/** 测速时收到的字节:属于哪个文件([fileName] = null 是整包)、从第几个字节开始。第一名的直接写进它的 .part。 */
class ProbeChunk(val sourceId: String, val fileName: String?, val offset: Long, val bytes: ByteArray)

class ProbeOutcome(val results: Map<String, ProbeResult>, private val chunks: Map<String, ProbeChunk>, val totalMs: Long) {
    fun chunkOf(sourceId: String): ProbeChunk? = chunks[sourceId]
}

/**
 * 开始下之前测一次速(设计 6.1):每个测速组测组里第一个来源,所有组**同时**测;
 * 每个来源连接最多等 [Config.connectMs]、整个测速最多 [Config.perSourceMs](到点关连接,有多少算多少),
 * 整个阶段硬上限 [Config.totalMs](到点没回的算没测出来)。lastResort 的不测(反正排最后)。
 *
 * 顺带核身份(不花额外流量):206 时 Content-Range 的总长、200 时 Content-Length 必须等于这个文件(或整包)的字节数,
 * 对不上 = 这个来源给的不是这个文件(WRONG_FILE)。
 */
class Prober(
    private val http: RangeHttp,
    private val clock: MonoClock = MonoClock.SYSTEM,
    private val cfg: Config = Config(),
) {
    data class Config(
        val connectMs: Long = 3_000,
        val perSourceMs: Long = 4_000,
        val totalMs: Long = 5_000,
        /** 收完这段的用时在这以内算"很快" */
        val veryFastMs: Long = 300,
        /** 正文用时最小按这个算,防止一下子到、除出无穷大 */
        val minBodyMs: Long = 50,
    )

    /** 测哪个文件、从哪开始:按文件的测"还没下好的里最大的那个",整包测整包本身;from = 本地已有 .part 的长度。 */
    data class Target(val fileName: String?, val url: String, val from: Long, val expectedSize: Long?)

    fun targetFor(spec: ModelSpec, source: Source, local: LocalState): Target? = when (source) {
        is Source.PerFile -> spec.files
            .filter { it.name !in local.verified && source.has(it.name) && (local.partLen[it.name] ?: 0L) < it.size }
            .maxByOrNull { it.size }
            ?.let { Target(it.name, source.urls.getValue(it.name), local.partLen[it.name] ?: 0L, it.size) }
        is Source.Archive -> if (spec.files.none { it.name !in local.verified && source.has(it.name) }) null
            else Target(null, source.url, local.archivePartLen[source.id] ?: 0L, source.size)
    }

    fun probe(spec: ModelSpec, sources: List<Source>, local: LocalState, chunkBytes: Int): ProbeOutcome {
        val t0 = clock.nowMs()
        val leaders = sources.filter { !it.lastResort }.groupBy { it.probeGroup }.mapValues { it.value.first() }
        val results = ConcurrentHashMap<String, ProbeResult>()
        val chunks = ConcurrentHashMap<String, ProbeChunk>()
        val replies = ConcurrentHashMap<String, HttpReply>()
        val targets = leaders.values.mapNotNull { s -> targetFor(spec, s, local)?.let { s to it } }
        val done = CountDownLatch(targets.size)
        for ((s, target) in targets) {
            Thread({
                try {
                    val (r, c) = probeOne(s, target, chunkBytes, t0, replies)
                    results[s.id] = r
                    if (c != null) chunks[s.id] = c
                } catch (e: Throwable) {
                    // 这是一条裸线程:漏出去的异常会把整个进程弄崩。算这个来源连不上
                    results[s.id] = ProbeResult(s.id, false, clock.nowMs() - t0, 0, 0, classify(e))
                } finally {
                    done.countDown()
                }
            }, "probe-${s.id}").apply { isDaemon = true }.start()
        }
        // 每个来源的时限由 probeOne 自己看;这里管整个阶段的硬上限
        done.await(cfg.totalMs, TimeUnit.MILLISECONDS)
        for ((s, _) in targets) {
            if (!results.containsKey(s.id)) {
                results[s.id] = ProbeResult(s.id, false, 0, 0, 0, "TIMEOUT")
                replies.remove(s.id)?.let { it.cancel(); it.close() }
            }
        }
        val leaderResults = results.toMap()
        val all = linkedMapOf<String, ProbeResult>()
        for (s in sources) {
            if (s.lastResort) continue
            val leader = leaders.getValue(s.probeGroup)
            val r = leaderResults[leader.id] ?: continue
            if (leader.id == s.id) { all[s.id] = r; continue }
            // 同组沿用的只能是"这台主机怎么样"(速度、连不连得上);这个网址有没有这个文件(404/410/403、WRONG_FILE)
            // 是每个网址自己的事:组长的仓没了,后面的备用仓照样要试。这种情况组员不给结果 = 没测出来,排在测通的后面,下载时自己试
            if (r.ok || r.failReason !in PER_URL_FAILURES) all[s.id] = r.copy(sourceId = s.id, inherited = true)
        }
        return ProbeOutcome(all, chunks.toMap(), clock.nowMs() - t0)
    }

    private fun probeOne(
        s: Source,
        target: Target,
        chunkBytes: Int,
        t0: Long,
        replies: MutableMap<String, HttpReply>,
    ): Pair<ProbeResult, ProbeChunk?> {
        fun fail(why: String) = ProbeResult(s.id, false, clock.nowMs() - t0, 0, 0, why) to null
        val deadline = t0 + cfg.perSourceMs
        val reply = try {
            http.get(target.url, target.from, target.from + chunkBytes - 1, cfg.connectMs, cfg.perSourceMs)
        } catch (e: Exception) {
            // 不只 IOException:网址不成立时 OkHttp 抛 IllegalArgumentException
            return fail(classify(e))
        }
        replies[s.id] = reply
        try {
            if (clock.nowMs() > deadline) return fail("TIMEOUT")
            val offset: Long
            when (reply.rangeCode) {
                206 -> {
                    val cr = reply.contentRange
                    if (cr == null || cr.start != target.from || (target.expectedSize != null && cr.total != target.expectedSize)) {
                        return fail("WRONG_FILE")
                    }
                    offset = target.from
                }
                200 -> {
                    if (target.expectedSize != null && reply.contentLength >= 0 && reply.contentLength != target.expectedSize) {
                        return fail("WRONG_FILE")
                    }
                    offset = 0
                }
                else -> return fail("HTTP_${reply.code}")
            }
            // 到点就把连接关掉(读卡住时也能马上出来)
            val watchdog = Thread({
                try {
                    val wait = deadline - clock.nowMs()
                    if (wait > 0) Thread.sleep(wait)
                    reply.cancel()
                } catch (_: InterruptedException) {
                }
            }, "probe-wd-${s.id}").apply { isDaemon = true; start() }
            val out = ByteArrayOutputStream(minOf(chunkBytes, 256 * 1024))
            val buf = ByteArray(16 * 1024)
            var first = -1L
            var last = -1L
            try {
                while (out.size() < chunkBytes && clock.nowMs() < deadline) {
                    val n = reply.body.read(buf, 0, minOf(buf.size, chunkBytes - out.size()))
                    if (n < 0) break
                    if (n == 0) continue
                    val now = clock.nowMs()
                    if (first < 0) first = now
                    last = now
                    out.write(buf, 0, n)
                }
            } catch (_: IOException) {
                // 到点被关掉,或者中途断了:有多少算多少
            } finally {
                watchdog.interrupt()
            }
            if (out.size() == 0) return fail("TIMEOUT")
            val ttfb = first - t0
            val bodyMs = maxOf(cfg.minBodyMs, last - first)
            val bytes = out.size().toLong()
            val bps = bytes * 1000 / bodyMs
            val full = bytes >= chunkBytes || (target.expectedSize != null && offset + bytes >= target.expectedSize)
            val r = ProbeResult(s.id, true, ttfb, bytes, bps, null, veryFast = full && last - first <= cfg.veryFastMs)
            return r to ProbeChunk(s.id, target.fileName, offset, out.toByteArray())
        } finally {
            replies.remove(s.id)
            reply.close()
        }
    }

    companion object {
        /** 只说明"这个网址"不行、不说明主机不行的测速结果:同组的别的来源不沿用 */
        val PER_URL_FAILURES = setOf("WRONG_FILE", "HTTP_404", "HTTP_410", "HTTP_403")

        fun classify(e: Throwable): String = when (e) {
            is SSLException -> "TLS"
            is SocketTimeoutException -> "TIMEOUT"
            is ConnectException, is UnknownHostException -> "CONNECT"
            else -> if (e.cause is SSLException) "TLS" else "CONNECT"
        }
    }
}
