package com.jetzhu.aac.companion

import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 近端 PC 的 TLS 信任(slice 4,分层信任 §5.2 的 `LAN_SELFSIGNED` 档)。
 *
 * companion 是自签证书的局域网 IP 端点:无公共 CA、无稳定主机名 → 标准校验必失败。
 * 故按**证书 SHA-256 指纹 pin**:
 * - [trustAll]:配对(TOFU)用,信任任何证书(仍 HTTPS 加密),握手后由调用方读 peer 证书指纹存下。
 * - [pinned]:配对后所有调用用,**只信任指纹 == 存下的那个**的服务器 → 挡 MITM。
 *
 * 两者都关主机名校验(IP/自签,身份靠指纹 + token + 实例 id,不靠 CN/SAN)。
 */
object CompanionTls {

    fun trustAll(builder: OkHttpClient.Builder): OkHttpClient {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return apply(builder, tm)
    }

    fun pinned(builder: OkHttpClient.Builder, fpHex: String): OkHttpClient {
        val want = fpHex.lowercase()
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull() ?: throw CertificateException("无服务器证书")
                val got = sha256Hex(leaf.encoded)
                if (got != want) {
                    throw CertificateException("证书指纹不匹配:期望 ${want.take(12)}… 实得 ${got.take(12)}…")
                }
            }
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return apply(builder, tm)
    }

    private fun apply(builder: OkHttpClient.Builder, tm: X509TrustManager): OkHttpClient {
        val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tm), null) }
        return builder
            .sslSocketFactory(ctx.socketFactory, tm)
            .hostnameVerifier { _, _ -> true }   // 自签 IP:不校验主机名,靠指纹 pin
            .build()
    }

    fun sha256Hex(der: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(der).joinToString("") { "%02x".format(it) }
}
