package com.jetzhu.aac.stt.download

import java.io.Closeable
import java.io.IOException
import java.io.InputStream

/** `Content-Range: bytes <start>-<end>/<total>`;总长未知(`*`)的不认。 */
data class ContentRange(val start: Long, val end: Long, val total: Long) {
    companion object {
        private val RE = Regex("""^bytes\s+(\d+)\s*-\s*(\d+)\s*/\s*(\d+)$""", RegexOption.IGNORE_CASE)

        fun parse(v: String?): ContentRange? {
            val m = RE.matchEntire(v?.trim() ?: return null) ?: return null
            val (s, e, t) = m.destructured
            val start = s.toLongOrNull() ?: return null
            val end = e.toLongOrNull() ?: return null
            val total = t.toLongOrNull() ?: return null
            if (end < start || end >= total) return null
            return ContentRange(start, end, total)
        }
    }
}

/**
 * 一次请求的回复。[finalHost] 是跳转以后的主机名(日志只写主机名,不写完整网址:CDN 网址里带签名)。
 * [cancel] 可以从别的线程调,让正卡在读上的 [body] 马上抛错(取消、测速到点时用)。
 */
class HttpReply(
    val code: Int,
    val contentRange: ContentRange?,
    /** -1 = 没给 */
    val contentLength: Long,
    val finalHost: String,
    val body: InputStream,
    private val cancelFn: () -> Unit = {},
) : Closeable {
    /**
     * 按"给的是哪一段"算的状态码:回 200 却带着成立的 Content-Range,当 206 看。
     * ModelScope 上小的非 LFS 文件就这样(2026-12-16 核过 tokens.txt:`Range: bytes=56000-` 回 200、
     * `Content-Length: 317`、`Content-Range: bytes 56000-56316/56317`),正文是那一段,不是整个文件。
     */
    val rangeCode: Int get() = if (code == 200 && contentRange != null) 206 else code

    fun cancel() {
        runCatching { cancelFn() }
    }
    override fun close() {
        runCatching { body.close() }
    }
}

/** 分段 GET。连不上、TLS 错直接抛 [IOException];HTTP 错误码照常返回。 */
interface RangeHttp {
    /** [until] = 最后一个字节(含),null = 到文件尾;[from] = 0 且 [until] = null 时不带 Range 头 */
    @Throws(IOException::class)
    fun get(url: String, from: Long, until: Long?, connectMs: Long, readMs: Long): HttpReply
}

/** 单调时钟(毫秒),测试里能换成假的。 */
fun interface MonoClock {
    fun nowMs(): Long

    companion object {
        val SYSTEM = MonoClock { System.nanoTime() / 1_000_000 }
    }
}

/** 网址里的主机名;日志只写这个。 */
fun hostOf(url: String): String =
    Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://([^/?#:@]+@)?([^/?#:]+)").find(url)?.groupValues?.get(2) ?: "?"

/** 速度给人看:< 1 MB/s 用 KB/s 整数,否则 MB/s 一位小数(日志和界面共用) */
fun formatBps(bps: Long): String =
    if (bps < 1_000_000) "${bps / 1000}KB/s" else "%.1fMB/s".format(java.util.Locale.ROOT, bps / 1_000_000.0)
