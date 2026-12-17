package com.jetzhu.aac.stt.download

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * [RangeHttp] 的 OkHttp 实现。[base] 由调用方给(App 里是 `HybridTls.on(OkHttpClient.Builder())`),
 * 每次按要的超时 `newBuilder()` 一个(共用连接池)。跟随跳转(HF、ModelScope、GitHub 都要跳一次)。
 */
class OkRangeHttp(private val base: OkHttpClient) : RangeHttp {
    override fun get(url: String, from: Long, until: Long?, connectMs: Long, readMs: Long): HttpReply {
        val client = base.newBuilder()
            .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
            .readTimeout(readMs, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        // 网址不成立(主机名带空格、端口超范围)时 OkHttp 抛 IllegalArgumentException:
        // 转成 IOException,调用方当"连不上"处理(不能让它在测速线程 / 下载协程里一路抛上去把进程弄崩)
        val req = try {
            Request.Builder().url(url).apply {
                if (from > 0 || until != null) header("Range", "bytes=$from-${until ?: ""}")
                // 不要 gzip:要按字节续传,压缩了 Content-Range 就对不上
                header("Accept-Encoding", "identity")
            }.build()
        } catch (e: IllegalArgumentException) {
            throw IOException("网址不成立")
        }
        val call = client.newCall(req)
        val resp = call.execute()
        val body = resp.body
        if (body == null) {
            resp.close()
            throw IOException("没有正文")
        }
        return HttpReply(
            code = resp.code,
            contentRange = ContentRange.parse(resp.header("Content-Range")),
            contentLength = body.contentLength(),
            finalHost = resp.request.url.host,
            body = body.byteStream(),
            cancelFn = { call.cancel() },
        )
    }
}
