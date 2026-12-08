package com.jetzhu.aac.link

import com.jetzhu.aac.crypto.HybridTls
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 碰头点("信箱")的客户端:往一个信箱名下放一封封好的信,或者去取一封(可以等一会儿)。
 * 碰头点只存短时间、只在内存里;信箱名是从配对密钥算出来的,猜不到。
 * 碰头点要邀请码时,每个请求都带上直连码里的那个(见 [LinkCode.invite])。
 */
class Mailbox(private val base: String, private val invite: String? = null) {

    /** 放一封信;碰头点不收就抛 [IOException]。 */
    fun post(topic: String, blob: ByteArray, timeoutMs: Long) {
        val req = request("$base/m/$topic").post(blob.toRequestBody(OCTETS)).build()
        client(timeoutMs).newCall(req).execute().use { resp ->
            if (resp.code != 204) throw IOException(refusal(resp.code))
        }
    }

    /**
     * 取一封信,没有就让碰头点最多等 waitSeconds 秒。
     * @param timeoutMs 整个调用的时限(应当比 waitSeconds 略长,给网络来回留余量)
     * @return 信的内容;等到头也没有返回 null
     */
    fun get(topic: String, waitSeconds: Int, timeoutMs: Long): ByteArray? {
        val req = request("$base/m/$topic?wait=$waitSeconds").get().build()
        client(timeoutMs).newCall(req).execute().use { resp ->
            return when (resp.code) {
                200 -> resp.body?.source()?.let { src ->
                    src.request(MAX_BLOB + 1L)
                    if (src.buffer.size > MAX_BLOB) throw IOException("碰头点给的信太大")
                    src.buffer.readByteArray()
                }
                204 -> null
                else -> throw IOException(refusal(resp.code))
            }
        }
    }

    private fun request(url: String): Request.Builder =
        Request.Builder().url(url).apply { invite?.let { header("Authorization", "Bearer $it") } }

    private fun refusal(status: Int): String = when (status) {
        401 -> if (invite == null) "碰头点要邀请码,这个直连码里没有" else "碰头点不认这个邀请码(可能已经被作废)"
        429 -> "碰头点说请求太频繁(429)"
        else -> "碰头点不收($status)"
    }

    private fun client(timeoutMs: Long): OkHttpClient =
        HTTP.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).readTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()

    private companion object {
        val OCTETS = "application/octet-stream".toMediaType()

        /** 一封信最多多大(一份 SDP 也就几 KB) */
        const val MAX_BLOB = 64 * 1024

        /** 共用连接池;每次调用再按自己的时限派生一个 */
        val HTTP: OkHttpClient by lazy { HybridTls.on(OkHttpClient.Builder()).connectTimeout(5, TimeUnit.SECONDS).build() }
    }
}
