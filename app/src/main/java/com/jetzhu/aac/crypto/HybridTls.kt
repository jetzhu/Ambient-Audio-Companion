package com.jetzhu.aac.crypto

import com.jetzhu.aac.core.Logger
import okhttp3.OkHttpClient
import org.conscrypt.Conscrypt
import java.security.KeyStore
import java.security.Provider
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * 让 App 发出去的 TLS 握手带上**抗量子混合密钥交换**(X25519MLKEM768 = 经典的 X25519 + ML-KEM-768,两个都破了才算破)。
 *
 * 为什么要自带一个库:系统自带的 TLS 握手里只报经典的密钥交换(实测:Android 13,系统组件更新到 2026-10,
 * 报的是 x25519、secp256r1、secp384r1)。经典的密钥交换现在破不了,但流量可以先被录下来,等以后有了量子计算机再解开;
 * 这个 App 发出去的是转写文字和录音,多年以后仍然敏感。自带的 Conscrypt 2.7 握手里默认先报 X25519MLKEM768,
 * 对方支持就用它,不支持照常退回 X25519 —— 不会因此连不上。
 *
 * 范围:只换 OkHttp 的握手这一层。
 * - 证书信任不变:还是系统的那一套(包括 network security config)。
 * - **不**把它装成全局的安全提供者:录音文件加密、密钥库、别的库的加解密都不经过它。
 * - 加载不了(JVM 上的单元测试;或者某台手机上它的原生库出问题)就原样用系统自带的,只记一条日志。
 *
 * 新建 OkHttpClient 的地方都要过一下 [on];指纹 pin 的那两个走 [context]。
 * 握手里到底有没有报,由 HybridTlsTest 在设备上读 ClientHello 来确认。
 */
object HybridTls {
    private const val TAG = "HybridTls"

    private val provider: Provider? by lazy {
        try {
            Conscrypt.newProvider().also {
                val v = Conscrypt.version()
                Logger.i(TAG, "自带的 TLS 库已加载(Conscrypt ${v.major()}.${v.minor()}.${v.patch()}):握手带抗量子混合密钥交换")
            }
        } catch (t: Throwable) {   // 原生库加载失败是 Error,不是 Exception
            Logger.w(TAG, "自带的 TLS 库加载不了,用系统自带的(握手里只有经典的密钥交换): ${t.javaClass.simpleName}")
            null
        }
    }

    /** 自带的库能不能用。false 时 [on] 和 [context] 给出的都是系统自带的 TLS。 */
    val available: Boolean get() = provider != null

    /** 给一个 OkHttp builder 换上自带库的握手;证书仍按系统的规则验。换不了就原样返回。 */
    fun on(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        val p = provider ?: return builder
        return try {
            val trust = systemTrustManager()
            builder.sslSocketFactory(contextWith(p, trust).socketFactory, trust)
        } catch (e: Exception) {
            Logger.w(TAG, "换不上自带的 TLS 库,这个连接用系统自带的: ${e.javaClass.simpleName}")
            builder
        }
    }

    /** 自己定信任规则的连接(只认某个证书指纹的那种)用这个建 SSLContext。 */
    fun context(trustManager: X509TrustManager): SSLContext {
        val p = provider
        if (p != null) {
            try {
                return contextWith(p, trustManager)
            } catch (e: Exception) {
                Logger.w(TAG, "自带的 TLS 库建不了连接上下文,用系统自带的: ${e.javaClass.simpleName}")
            }
        }
        return SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(trustManager), null) }
    }

    private fun contextWith(p: Provider, trustManager: X509TrustManager): SSLContext =
        SSLContext.getInstance("TLS", p).apply { init(null, arrayOf<TrustManager>(trustManager), null) }

    /** 系统默认的证书信任(Android 上它同时管着 network security config)。 */
    private fun systemTrustManager(): X509TrustManager {
        val factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        factory.init(null as KeyStore?)
        return factory.trustManagers.filterIsInstance<X509TrustManager>().first()
    }
}
