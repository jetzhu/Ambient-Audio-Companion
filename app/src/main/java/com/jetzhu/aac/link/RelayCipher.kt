package com.jetzhu.aac.link

import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPrivateKeySpec
import java.security.spec.ECPublicKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 中继通道的密钥协商和消息加解密。碰头点的中继只搬运字节;这里保证它搬的是它看不懂、也改不了的密文。
 * 和电脑端的 `relay.py` 是同一套(改这里必须同时改那边;单元测试里有电脑端生成的样本):
 *
 * ```
 * 手机 -> 电脑   HELLO   0x01 | nonce_c (16) | eph_c (65 字节,P-256 的点,不压缩)
 * 电脑 -> 手机   HELLO   0x01 | nonce_s (16) | eph_s (65)
 * 两边           shared = ECDH(eph_c, eph_s)                    两边每次都用新的密钥对
 *                psk    = HKDF(配对密钥, info "tunnel/psk")     ([Sealing.relayPsk])
 *                k_c2s, k_s2c = HKDF(ikm = shared || psk, salt = SHA-256(hello_c || hello_s),
 *                                    info = "tunnel/c2s" | "tunnel/s2c")
 * 电脑 -> 手机   seal("ok")     证明电脑端有配对密钥
 * 手机 -> 电脑   seal("ok")     证明手机有
 * 之后           每条 WebSocket 消息 = seal(一帧 dc-http/1)
 *
 * seal(p) = AES-256-GCM(这个方向的密钥, nonce = 00 00 00 00 | 计数器(8 字节,大端), p, aad "p2plink-tunnel/v1")
 *           计数器从 0 开始,不在线上传。
 * ```
 *
 * 没有配对密钥的人(包括碰头点)算不出密钥;两个方向各用各的密钥;丢一条、重复一条、换个顺序都会让计数器对不上。
 * 密钥对是临时的:配对密钥日后泄露,也解不开以前录下来的流量。
 *
 * 这套东西还没有请懂密码学的人审过。
 */
class RelayCipher private constructor(
    private val psk: ByteArray,
    private val isClient: Boolean,
    private var privateKey: PrivateKey?,
    publicPoint: ByteArray,
    nonce: ByteArray,
) {
    /** 自己这一边的 HELLO,原样发给对方 */
    val hello: ByteArray = byteArrayOf(VERSION) + nonce + publicPoint

    private var outKey: SecretKeySpec? = null
    private var inKey: SecretKeySpec? = null
    private var outCount = 0L
    private var inCount = 0L

    /** (k_c2s, k_s2c),只给测试对样本用 */
    internal var keys: Pair<ByteArray, ByteArray>? = null
        private set

    /** 收到对方的 HELLO 之后算出密钥。格式不对、点不在曲线上抛 [SecurityException]。 */
    fun complete(peerHello: ByteArray) {
        if (peerHello.size != HELLO_LEN || peerHello[0] != VERSION) throw SecurityException("HELLO 格式不对")
        val peer = decodePoint(peerHello.copyOfRange(1 + NONCE_LEN, HELLO_LEN))
        val mine = privateKey ?: throw SecurityException("密钥已经协商过了")
        val shared = try {
            KeyAgreement.getInstance("ECDH").run {
                init(mine)
                doPhase(KeyFactory.getInstance("EC").generatePublic(ECPublicKeySpec(peer, PARAMS)), true)
                generateSecret()
            }
        } catch (e: Exception) {
            throw SecurityException("密钥协商失败:${e.message}")
        }
        privateKey = null
        val (helloC, helloS) = if (isClient) hello to peerHello else peerHello to hello
        val salt = MessageDigest.getInstance("SHA-256").digest(helloC + helloS)
        val c2s = Sealing.hkdf(shared + psk, salt, "tunnel/c2s".toByteArray())
        val s2c = Sealing.hkdf(shared + psk, salt, "tunnel/s2c".toByteArray())
        keys = c2s to s2c
        outKey = SecretKeySpec(if (isClient) c2s else s2c, "AES")
        inKey = SecretKeySpec(if (isClient) s2c else c2s, "AES")
    }

    /** 封一条要发出去的消息。发出去的顺序必须和调用这里的顺序一致。 */
    @Synchronized
    fun seal(plain: ByteArray): ByteArray {
        val key = outKey ?: throw SecurityException("密钥还没有协商好")
        return gcm(Cipher.ENCRYPT_MODE, key, outCount, plain).also { outCount++ }
    }

    /** 打开一条收到的消息(必须按收到的顺序)。密钥不对、被改过、顺序乱了抛 [SecurityException]。 */
    fun open(message: ByteArray): ByteArray {
        val key = inKey ?: throw SecurityException("密钥还没有协商好")
        val plain = try {
            gcm(Cipher.DECRYPT_MODE, key, inCount, message)
        } catch (e: Exception) {
            throw SecurityException("中继消息验证失败(密钥不对、被改过,或者顺序乱了)")
        }
        inCount++
        return plain
    }

    private fun gcm(mode: Int, key: SecretKeySpec, counter: Long, data: ByteArray): ByteArray {
        val nonce = ByteArray(12)
        for (i in 0 until 8) nonce[11 - i] = (counter ushr (8 * i)).toByte()
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(mode, key, GCMParameterSpec(128, nonce))
            updateAAD(AAD)
            doFinal(data)
        }
    }

    companion object {
        const val VERSION: Byte = 1
        const val NONCE_LEN = 16
        const val POINT_LEN = 65
        const val HELLO_LEN = 1 + NONCE_LEN + POINT_LEN
        val OK = "ok".toByteArray()
        private val AAD = "p2plink-tunnel/v1".toByteArray()

        private val PARAMS: ECParameterSpec by lazy {
            AlgorithmParameters.getInstance("EC").run {
                init(ECGenParameterSpec("secp256r1"))
                getParameterSpec(ECParameterSpec::class.java)
            }
        }

        /** 新的一次连接:临时密钥对和 nonce 都是新生成的。 */
        fun create(psk: ByteArray, isClient: Boolean): RelayCipher {
            val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val nonce = ByteArray(NONCE_LEN).also { SecureRandom().nextBytes(it) }
            return RelayCipher(psk, isClient, pair.private, encodePoint((pair.public as ECPublicKey).w), nonce)
        }

        /** 只给测试用:固定的私钥(和它对应的公钥点)、固定的 nonce,才能和电脑端对同一组样本。 */
        internal fun fixed(psk: ByteArray, isClient: Boolean, privateValue: BigInteger, publicPoint: ByteArray, nonce: ByteArray): RelayCipher {
            val key = KeyFactory.getInstance("EC").generatePrivate(ECPrivateKeySpec(privateValue, PARAMS))
            return RelayCipher(psk, isClient, key, publicPoint, nonce)
        }

        /** 不压缩的点:0x04 | X(32) | Y(32) */
        private fun encodePoint(p: ECPoint): ByteArray = byteArrayOf(4) + fixed32(p.affineX) + fixed32(p.affineY)

        private fun fixed32(v: BigInteger): ByteArray {
            val raw = v.toByteArray()          // 可能多一个符号字节,也可能不足 32 字节
            val out = ByteArray(32)
            val n = minOf(raw.size, 32)
            System.arraycopy(raw, raw.size - n, out, 32 - n, n)
            return out
        }

        /** 解出对方的点,并确认它真的在 P-256 这条曲线上(不依赖各家实现替我们检查)。 */
        private fun decodePoint(bytes: ByteArray): ECPoint {
            if (bytes.size != POINT_LEN || bytes[0] != 4.toByte()) throw SecurityException("HELLO 里的点格式不对")
            val x = BigInteger(1, bytes.copyOfRange(1, 33))
            val y = BigInteger(1, bytes.copyOfRange(33, 65))
            val curve = PARAMS.curve
            val p = (curve.field as ECFieldFp).p
            val onCurve = x < p && y < p &&
                y.multiply(y).mod(p) == x.multiply(x).multiply(x).add(curve.a.multiply(x)).add(curve.b).mod(p)
            if (!onCurve) throw SecurityException("HELLO 里的点不在曲线上")
            return ECPoint(x, y)
        }
    }
}
