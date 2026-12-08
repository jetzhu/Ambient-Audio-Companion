package com.jetzhu.aac.crypto

import android.os.Build
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.companion.CompanionTls
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * App 发出去的 TLS 握手([HybridTls])。两件事:
 *
 * 1. **握手里真的报了抗量子混合密钥交换。** 起一个只读第一条握手消息(ClientHello)就挂断的服务,
 *    让 App 的客户端连它,看里面的密钥交换组。这一条只在真的 Android 上有意义(JVM 上加载不了自带库的原生部分),
 *    所以在 JVM 上跳过,由设备上的那一遍来把关。库换了版本、或者哪天它不再默认报这个组,这里会红。
 * 2. **换了握手的库,证书该怎么验还怎么验。** 不认识的证书照样拒绝;只认指纹的连接(连电脑端 companion 的那种)
 *    指纹对才通、不对就断。这部分 JVM 和设备上都跑。
 */
@RunWith(AndroidJUnit4::class)
class HybridTlsTest {

    private val server = MockWebServer()

    /** 和电脑端 companion 一样:RSA-2048 的自签证书 */
    private val held = HeldCertificate.Builder().commonName("aac-companion").rsa2048().build()

    @After
    fun tearDown() {
        runCatching { server.shutdown() }
    }

    private fun startHttps() {
        server.useHttps(HandshakeCertificates.Builder().heldCertificate(held).build().sslSocketFactory(), false)
        server.enqueue(MockResponse().setBody("ok"))
        server.start()
    }

    private fun get(client: OkHttpClient): String =
        client.newCall(Request.Builder().url(server.url("/")).build()).execute().use { it.body!!.string() }

    private fun quick(builder: OkHttpClient.Builder) =
        builder.connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS)

    // ---------------------------------------------------------------- 握手里报了什么(只在设备上)

    @Test
    fun the_hello_offers_the_hybrid_key_exchange_first() {
        assumeTrue("JVM 上没有自带库的原生部分", onRealAndroid())
        assertTrue("自带的 TLS 库在这台设备上加载不了", HybridTls.available)
        val hello = helloOf(HybridTls.on(quick(OkHttpClient.Builder())).build())
        assertTrue("支持的组里没有 X25519MLKEM768: ${hello.groups.map(::name)}", X25519MLKEM768 in hello.groups)
        assertEquals("排在最前面的应该是混合的", X25519MLKEM768, hello.groups.first { !isGrease(it) })
        assertTrue("没有带上混合的那一份密钥: ${hello.keyShares.map(::name)}", X25519MLKEM768 in hello.keyShares)
        assertTrue("经典的 X25519 也得带着(对方不支持混合时退回它)", X25519 in hello.keyShares)
        assertTrue("握手要报 TLS 1.3(混合密钥交换只在 1.3 里)", TLS13 in hello.versions)
    }

    @Test
    fun a_fingerprint_pinned_client_offers_it_too() {
        assumeTrue("JVM 上没有自带库的原生部分", onRealAndroid())
        val hello = helloOf(CompanionTls.pinned(quick(OkHttpClient.Builder()), "00".repeat(32)))
        assertTrue("只认指纹的连接也该报混合的: ${hello.groups.map(::name)}", X25519MLKEM768 in hello.keyShares)
    }

    // ---------------------------------------------------------------- 证书照常验(JVM 和设备上都跑)

    @Test
    fun an_untrusted_certificate_is_still_refused() {
        startHttps()
        val client = HybridTls.on(quick(OkHttpClient.Builder())).build()
        assertThrows(IOException::class.java) { get(client) }
        assertEquals("握手没过,不该有请求到达服务", 0, server.requestCount)
    }

    @Test
    fun a_pinned_fingerprint_connects_and_a_wrong_one_does_not() {
        startHttps()
        val right = CompanionTls.sha256Hex(held.certificate.encoded)
        assertEquals("ok", get(CompanionTls.pinned(quick(OkHttpClient.Builder()), right)))
        val wrong = right.replaceRange(0, 2, if (right.startsWith("00")) "11" else "00")
        assertThrows(IOException::class.java) { get(CompanionTls.pinned(quick(OkHttpClient.Builder()), wrong)) }
    }

    @Test
    fun the_first_contact_client_connects_to_a_self_signed_server() {
        startHttps()
        assertEquals("ok", get(CompanionTls.trustAll(quick(OkHttpClient.Builder()))))
    }

    // ---------------------------------------------------------------- 读 ClientHello

    private class Hello(val versions: List<Int>, val groups: List<Int>, val keyShares: List<Int>)

    /** 让 [client] 连一个只读 ClientHello 就挂断的服务,返回它报的版本、组、带了密钥的组。 */
    private fun helloOf(client: OkHttpClient): Hello {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
            var body: ByteArray? = null
            val reader = thread {
                runCatching {
                    listener.accept().use { socket ->
                        socket.soTimeout = 5_000
                        val input = DataInputStream(socket.getInputStream())
                        val record = ByteArray(5).also(input::readFully)       // 类型 22 = 握手,版本 2 字节,长度 2 字节
                        check(record[0].toInt() == 22) { "不是握手记录" }
                        val payload = ByteArray(u16(record, 3)).also(input::readFully)
                        check(payload[0].toInt() == 1) { "不是 ClientHello" }
                        body = payload.copyOfRange(4, payload.size)            // 去掉消息类型 1 字节 + 长度 3 字节
                    }
                }
            }
            runCatching {
                client.newCall(Request.Builder().url("https://127.0.0.1:${listener.localPort}/").build()).execute().close()
            }
            reader.join(6_000)
            return parse(checkNotNull(body) { "没读到 ClientHello" })
        }
    }

    private fun parse(b: ByteArray): Hello {
        var i = 2 + 32                           // 旧版本号 + 随机数
        i += 1 + u8(b, i)                        // session id
        i += 2 + u16(b, i)                       // 加密套件
        i += 1 + u8(b, i)                        // 压缩方法
        val end = i + 2 + u16(b, i)
        i += 2
        var versions = emptyList<Int>()
        var groups = emptyList<Int>()
        val shares = mutableListOf<Int>()
        while (i + 4 <= end) {
            val type = u16(b, i)
            val len = u16(b, i + 2)
            val at = i + 4
            when (type) {
                43 -> versions = (0 until u8(b, at) / 2).map { u16(b, at + 1 + 2 * it) }      // supported_versions
                10 -> groups = (0 until u16(b, at) / 2).map { u16(b, at + 2 + 2 * it) }       // supported_groups
                51 -> {                                                                        // key_share
                    var k = at + 2
                    while (k + 4 <= at + 2 + u16(b, at)) {
                        shares += u16(b, k)
                        k += 4 + u16(b, k + 2)
                    }
                }
            }
            i = at + len
        }
        return Hello(versions, groups, shares)
    }

    private fun u8(b: ByteArray, i: Int) = b[i].toInt() and 0xff
    private fun u16(b: ByteArray, i: Int) = (u8(b, i) shl 8) or u8(b, i + 1)
    private fun isGrease(v: Int) = (v and 0x0f0f) == 0x0a0a
    private fun name(v: Int) = when {
        v == X25519MLKEM768 -> "X25519MLKEM768"
        v == X25519 -> "x25519"
        isGrease(v) -> "GREASE"
        else -> "0x%04x".format(v)
    }

    private fun onRealAndroid() = Build.FINGERPRINT != "robolectric"

    private companion object {
        const val X25519MLKEM768 = 0x11ec
        const val X25519 = 0x001d
        const val TLS13 = 0x0304
    }
}
