package com.jetzhu.aac.link

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 用配对密钥把交给碰头点的连接信息封起来。碰头点看到的只有这里产出的东西。
 * 和电脑端的 `sealing.py` 是同一套(改这里必须同时改那边;单元测试里有电脑端生成的样本):
 *
 * ```
 * 密钥      HKDF-SHA256(ikm = 配对密钥, salt = "p2plink-proto/v1", info = 标签, 32 字节)
 *           标签:"seal/offer"、"seal/answer"、"topic/offer"、"topic/answer",
 *                 以及中继那条路用的 "topic/tunnel"、"tunnel/psk"(见 [RelayCipher])
 * 信箱名    offer 的  = hex(key("topic/offer"))[:40]                          (每个配对固定)
 *           answer 的 = hex(HMAC-SHA256(key("topic/answer"), sid))[:40]       (每次连接一个)
 * 封好的    0x01 || nonce(12) || AES-256-GCM(key, nonce, 明文, aad)
 *           aad  = "p2plink-proto/v1|" + kind + "|" + 信箱名
 *           明文 = JSON {"kind": "offer"|"answer", "ts": 毫秒时间戳, "sid": hex, "sdp": "…"}
 * ```
 *
 * 防重放:时间戳偏差超过 [WINDOW_MS] 的不收;这段时间里收过的 nonce 不再收;answer 必须带着它所回答的那个 offer 的 sid。
 * SDP 里有 DTLS 证书的指纹,所以打不开、伪造不了这封信的人,也插不进后面的 DTLS 握手。
 *
 * 这套东西还没有请懂密码学的人审过。
 */
class Sealing(
    secretText: String,
    private val now: () -> Long = System::currentTimeMillis,
) {
    class Opened(val sid: String, val sdp: String, val skewMs: Long)

    private val kOffer: ByteArray
    private val kAnswer: ByteArray
    private val kAnswerTopic: ByteArray

    /** offer 放进哪个信箱 */
    val offerTopic: String

    /** 中继上用的信箱名:电脑端在这个名字下等着,手机拨这个名字 */
    val relayTopic: String

    /** 中继通道密钥协商里的预共享密钥(证明两边都有配对密钥) */
    internal val relayPsk: ByteArray

    private val random = SecureRandom()
    private val seenNonces = HashMap<String, Long>()

    init {
        val secret = LinkCode.decodeBase64Url(secretText)
        require(secret.size >= 32) { "配对密钥至少 32 字节" }
        kOffer = hkdf(secret, "seal/offer")
        kAnswer = hkdf(secret, "seal/answer")
        kAnswerTopic = hkdf(secret, "topic/answer")
        offerTopic = hex(hkdf(secret, "topic/offer")).substring(0, 40)
        relayTopic = hex(hkdf(secret, "topic/tunnel")).substring(0, 40)
        relayPsk = hkdf(secret, "tunnel/psk")
    }

    fun newSid(): String = hex(ByteArray(16).also { random.nextBytes(it) })

    /** 这次连接的 answer 会出现在哪个信箱 */
    fun answerTopic(sid: String): String = hex(hmac(kAnswerTopic, unhex(sid))).substring(0, 40)

    fun seal(kind: String, topic: String, sid: String, sdp: String): ByteArray {
        val body = JSON.encodeToString(Body(kind, now(), sid, sdp)).toByteArray()
        val nonce = ByteArray(NONCE_LEN).also { random.nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key(kind), "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(aad(kind, topic))
        return byteArrayOf(VERSION) + nonce + c.doFinal(body)
    }

    /**
     * 打开一封信;任何一条不满足就抛 [SecurityException]。
     * @param expectSid 不为 null 时,信里的 sid 必须是它
     */
    fun open(kind: String, topic: String, blob: ByteArray, expectSid: String? = null): Opened {
        if (blob.size < 1 + NONCE_LEN + 16 || blob[0] != VERSION) throw SecurityException("信封格式不对")
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key(kind), "AES"), GCMParameterSpec(128, blob, 1, NONCE_LEN))
        c.updateAAD(aad(kind, topic))
        val plain = try {
            c.doFinal(blob, 1 + NONCE_LEN, blob.size - 1 - NONCE_LEN)
        } catch (e: Exception) {
            throw SecurityException("验证失败(密钥不对、信箱不对,或者被改过)")
        }
        val msg = JSON.decodeFromString<Body>(String(plain))
        val t = now()
        if (msg.kind != kind) throw SecurityException("种类对不上")
        val skew = t - msg.ts
        if (skew > WINDOW_MS || skew < -WINDOW_MS) throw SecurityException("时间戳超出范围(差 $skew ms)")
        val nonceHex = hex(blob.copyOfRange(1, 1 + NONCE_LEN))
        synchronized(seenNonces) {
            seenNonces.entries.removeAll { t - it.value > 2 * WINDOW_MS }
            if (nonceHex in seenNonces) throw SecurityException("重放(这封信已经收过)")
            if (expectSid != null && expectSid != msg.sid) throw SecurityException("这是给另一次连接的回信")
            seenNonces[nonceHex] = t
        }
        return Opened(msg.sid, msg.sdp, skew)
    }

    private fun key(kind: String): ByteArray = if (kind == KIND_OFFER) kOffer else kAnswer

    @Serializable
    private class Body(val kind: String = "", val ts: Long = 0, val sid: String = "", val sdp: String = "")

    companion object {
        const val KIND_OFFER = "offer"
        const val KIND_ANSWER = "answer"

        /** 时间戳允许偏差多少(手机和电脑的钟不会完全一致) */
        const val WINDOW_MS = 120_000L
        private const val VERSION: Byte = 1
        private const val NONCE_LEN = 12
        private val SALT = "p2plink-proto/v1".toByteArray()
        private val JSON = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        private fun aad(kind: String, topic: String): ByteArray = "p2plink-proto/v1|$kind|$topic".toByteArray()

        /** HKDF-SHA256(RFC 5869),只取一个输出块(32 字节)。 */
        private fun hkdf(ikm: ByteArray, label: String): ByteArray = hkdf(ikm, SALT, label.toByteArray())

        internal fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray = hmac(hmac(salt, ikm), info + 1)

        private fun hmac(key: ByteArray, data: ByteArray): ByteArray =
            Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }.doFinal(data)

        internal fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

        internal fun unhex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }
}
