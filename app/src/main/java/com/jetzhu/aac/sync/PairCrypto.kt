package com.jetzhu.aac.sync

import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 网页上加手机(方式二)手机这头的算法,和电脑上 companion/aac_companion/phone_pairing.py 一一对应:
 * - 承诺 `SHA-256("aac-pair-v1/commit" ‖ 公钥 ‖ n_p)`,先交承诺、拿到电脑的 n_c 以后才亮出 n_p;
 * - 两边显示的 6 位数字 `SHA-256("aac-pair-v1/number" ‖ 公钥 ‖ n_p ‖ n_c)` 前 4 字节 mod 10⁶;
 * - 电脑批准后把设备码封给这部手机:X25519(临时钥匙, 手机公钥) → HKDF-SHA256 → AES-256-GCM。
 *
 * X25519 用 RFC 7748 的蒙哥马利阶梯自己算(BigInteger,一次加手机只算两次):Android 12 上系统不一定带 XDH,
 * 不为这一下加库。
 */
object PairCrypto {
    private val COMMIT = "aac-pair-v1/commit".toByteArray()
    private val NUMBER = "aac-pair-v1/number".toByteArray()
    private val SEAL = "aac-pair-v1/seal".toByteArray()
    private val random = SecureRandom()

    class KeyPair(val private: ByteArray, val public: ByteArray)

    fun newKeyPair(): KeyPair {
        val priv = ByteArray(32).also { random.nextBytes(it) }
        return KeyPair(priv, X25519.publicKey(priv))
    }

    fun nonce(): ByteArray = ByteArray(16).also { random.nextBytes(it) }

    fun commitment(pub: ByteArray, np: ByteArray): ByteArray = sha256(COMMIT + pub + np)

    fun number(pub: ByteArray, np: ByteArray, nc: ByteArray): String {
        val h = sha256(NUMBER + pub + np + nc)
        val v = ((h[0].toLong() and 0xff) shl 24) or ((h[1].toLong() and 0xff) shl 16) or
            ((h[2].toLong() and 0xff) shl 8) or (h[3].toLong() and 0xff)
        return "%06d".format(v % 1_000_000)
    }

    /** 拆开电脑封过来的设备码;不是给这把钥匙的、被改过的都抛异常。 */
    fun openSealed(epk: ByteArray, nonce: ByteArray, ct: ByteArray, keys: KeyPair): String {
        val shared = X25519.sharedSecret(keys.private, epk)
        require(shared.any { it.toInt() != 0 }) { "bad ephemeral key" }
        val key = hkdf(shared, SEAL + keys.public + epk)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        c.updateAAD(SEAL)
        return String(c.doFinal(ct))
    }

    private fun sha256(b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(b)

    /** HKDF-SHA256,salt 为空(= 32 个 0),只要 32 字节:和 Python cryptography 的 HKDF(salt=None) 一样。 */
    private fun hkdf(ikm: ByteArray, info: ByteArray): ByteArray {
        fun hmac(k: ByteArray, d: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(k, "HmacSHA256")); doFinal(d) }
        val prk = hmac(ByteArray(32), ikm)
        return hmac(prk, info + byteArrayOf(1))
    }
}

/** RFC 7748 X25519(小端字节;私钥按规范夹住)。 */
internal object X25519 {
    private val P = BigInteger.valueOf(2).pow(255) - BigInteger.valueOf(19)
    private val A24 = BigInteger.valueOf(121665)
    private val BASE = ByteArray(32).also { it[0] = 9 }

    fun publicKey(priv: ByteArray): ByteArray = scalarMult(priv, BASE)

    fun sharedSecret(priv: ByteArray, pub: ByteArray): ByteArray = scalarMult(priv, pub)

    private fun decodeLE(b: ByteArray): BigInteger = BigInteger(1, b.reversedArray())

    private fun encodeLE(x: BigInteger): ByteArray {
        val be = x.mod(P).toByteArray().let { if (it.size > 32) it.copyOfRange(it.size - 32, it.size) else it }
        val out = ByteArray(32)
        for (i in be.indices) out[i] = be[be.size - 1 - i]
        return out
    }

    private fun scalarMult(k: ByteArray, u: ByteArray): ByteArray {
        require(k.size == 32 && u.size == 32)
        val kc = k.copyOf().also { it[0] = (it[0].toInt() and 248).toByte(); it[31] = ((it[31].toInt() and 127) or 64).toByte() }
        val scalar = decodeLE(kc)
        val x1 = decodeLE(u.copyOf().also { it[31] = (it[31].toInt() and 127).toByte() })
        var x2 = BigInteger.ONE; var z2 = BigInteger.ZERO
        var x3 = x1; var z3 = BigInteger.ONE
        var swap = 0
        for (t in 254 downTo 0) {
            val kt = if (scalar.testBit(t)) 1 else 0
            swap = swap xor kt
            if (swap == 1) { val tx = x2; x2 = x3; x3 = tx; val tz = z2; z2 = z3; z3 = tz }
            swap = kt
            val a = (x2 + z2).mod(P); val aa = a.multiply(a).mod(P)
            val b = (x2 - z2).mod(P); val bb = b.multiply(b).mod(P)
            val e = (aa - bb).mod(P)
            val c = (x3 + z3).mod(P); val d = (x3 - z3).mod(P)
            val da = d.multiply(a).mod(P); val cb = c.multiply(b).mod(P)
            x3 = (da + cb).mod(P).let { it.multiply(it).mod(P) }
            z3 = x1.multiply((da - cb).mod(P).let { it.multiply(it).mod(P) }).mod(P)
            x2 = aa.multiply(bb).mod(P)
            z2 = e.multiply((aa + A24.multiply(e)).mod(P)).mod(P)
        }
        if (swap == 1) { val tx = x2; x2 = x3; x3 = tx; val tz = z2; z2 = z3; z3 = tz }
        return encodeLE(x2.multiply(z2.modPow(P - BigInteger.valueOf(2), P)))
    }
}
