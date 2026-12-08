package com.jetzhu.aac.link

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger

/**
 * 中继通道的密钥协商和加解密。样本是**电脑端(Python,`relay.py`)生成的**:同一个测试密钥,
 * 两边的临时私钥固定为 0x11…11(手机)和 0x22…22(电脑),nonce 固定。两边只要有一处算得不一样,
 * 手机和电脑在中继上就握不上手。`companion/tests/link_test.py` 里是同一组数。
 */
class RelayCipherTest {

    private val psk = Sealing(SECRET).relayPsk

    private fun client(psk: ByteArray = this.psk) = RelayCipher.fixed(psk, true, PRIV_C, HELLO_C.copyOfRange(17, 82), NONCE_C)
    private fun server(psk: ByteArray = this.psk) = RelayCipher.fixed(psk, false, PRIV_S, HELLO_S.copyOfRange(17, 82), NONCE_S)

    private fun pair(pskC: ByteArray = psk, pskS: ByteArray = psk): Pair<RelayCipher, RelayCipher> {
        val c = client(pskC)
        val s = server(pskS)
        c.complete(s.hello)
        s.complete(c.hello)
        return c to s
    }

    @Test
    fun topic_and_psk_match_the_computer_side() {
        assertEquals(RELAY_TOPIC, Sealing(SECRET).relayTopic)
        assertEquals(RELAY_PSK, Sealing.hex(psk))
    }

    @Test
    fun both_sides_derive_the_sample_keys() {
        val (c, s) = pair()
        assertArrayEquals(HELLO_C, c.hello)
        assertArrayEquals(HELLO_S, s.hello)
        assertEquals(K_C2S, Sealing.hex(c.keys!!.first))
        assertEquals(K_S2C, Sealing.hex(c.keys!!.second))
        assertEquals(K_C2S, Sealing.hex(s.keys!!.first))
        assertEquals(K_S2C, Sealing.hex(s.keys!!.second))
    }

    @Test
    fun sealed_messages_match_the_samples_and_open_on_the_other_side() {
        val (c, s) = pair()
        assertArrayEquals(OK_S, s.seal(RelayCipher.OK))
        assertArrayEquals(OK_C, c.seal(RelayCipher.OK))
        assertArrayEquals(C_MSG1, c.seal("frame-2".toByteArray()))
        assertArrayEquals(RelayCipher.OK, c.open(OK_S))
        assertArrayEquals(RelayCipher.OK, s.open(OK_C))
        assertEquals("frame-2", String(s.open(C_MSG1)))
    }

    @Test
    fun a_message_cannot_be_reflected_skipped_repeated_or_altered() {
        pair().let { (c, _) -> assertThrows(SecurityException::class.java) { c.open(c.seal(RelayCipher.OK)) } }
        pair().let { (_, s) -> assertThrows("跳过了第 0 条", SecurityException::class.java) { s.open(C_MSG1) } }
        pair().let { (_, s) ->
            s.open(OK_C)
            assertThrows("同一条再来一次", SecurityException::class.java) { s.open(OK_C) }
        }
        pair().let { (_, s) ->
            val bent = OK_C.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
            assertThrows(SecurityException::class.java) { s.open(bent) }
        }
    }

    @Test
    fun a_failed_open_does_not_advance_the_counter() {
        val (_, s) = pair()
        assertThrows(SecurityException::class.java) { s.open(C_MSG1) }
        assertArrayEquals("失败的那次不算数,正确的第 0 条仍然打得开", RelayCipher.OK, s.open(OK_C))
    }

    @Test
    fun a_different_pairing_secret_gives_different_keys() {
        val (c, s) = pair(pskS = ByteArray(32))
        assertFalse(c.keys!!.first.contentEquals(s.keys!!.first))
        assertThrows(SecurityException::class.java) { c.open(s.seal(RelayCipher.OK)) }
    }

    @Test
    fun bad_hellos_are_refused() {
        assertThrows("短了一个字节", SecurityException::class.java) { client().complete(HELLO_S.copyOf(HELLO_S.size - 1)) }
        val wrongVersion = HELLO_S.copyOf().also { it[0] = 2 }
        assertThrows(SecurityException::class.java) { client().complete(wrongVersion) }
        val offCurve = HELLO_S.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertThrows("点不在曲线上", SecurityException::class.java) { client().complete(offCurve) }
        val compressed = HELLO_S.copyOf().also { it[17] = 2 }
        assertThrows("不是不压缩的点", SecurityException::class.java) { client().complete(compressed) }
        val zero = HELLO_S.copyOf().also { java.util.Arrays.fill(it, 18, 82, 0) }
        assertThrows("(0, 0) 不在曲线上", SecurityException::class.java) { client().complete(zero) }
    }

    @Test
    fun nothing_can_be_sealed_before_the_keys_are_agreed() {
        assertThrows(SecurityException::class.java) { client().seal(RelayCipher.OK) }
        assertThrows(SecurityException::class.java) { client().open(OK_S) }
    }

    @Test
    fun every_connection_uses_a_fresh_key_pair_and_nonce() {
        val a = RelayCipher.create(psk, true)
        val b = RelayCipher.create(psk, true)
        assertEquals(RelayCipher.HELLO_LEN, a.hello.size)
        assertEquals(4, a.hello[17].toInt())
        assertFalse(a.hello.copyOfRange(1, 17).contentEquals(b.hello.copyOfRange(1, 17)))
        assertFalse(a.hello.copyOfRange(17, 82).contentEquals(b.hello.copyOfRange(17, 82)))
    }

    @Test
    fun two_fresh_ciphers_talk_to_each_other() {
        val c = RelayCipher.create(psk, true)
        val s = RelayCipher.create(psk, false)
        c.complete(s.hello)
        s.complete(c.hello)
        for (i in 0 until 300) {      // 计数器走过一个字节的范围
            val text = "消息 $i".toByteArray()
            assertArrayEquals(text, s.open(c.seal(text)))
            assertArrayEquals(text, c.open(s.seal(text)))
        }
        val big = ByteArray(DcHttp.CHUNK + DcHttp.HEADER) { it.toByte() }
        val sealed = c.seal(big)
        assertEquals("密文比明文多 16 字节的校验", big.size + 16, sealed.size)
        assertTrue(big.contentEquals(s.open(sealed)))
    }

    companion object {
        /** 固定的测试密钥(字节 0..31),不是任何真实配对的密钥 */
        const val SECRET = "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8"
        const val RELAY_TOPIC = "ba54ee78e1c0948368df5d2a1ec17cd0c4cdd598"
        const val RELAY_PSK = "b6c76c1304463a1a3710682b848f070501933b7c067ea2a999741d60693fd4ff"
        val PRIV_C = BigInteger("11".repeat(32), 16)
        val PRIV_S = BigInteger("22".repeat(32), 16)
        val NONCE_C = ByteArray(16) { (0xC0 + it).toByte() }
        val NONCE_S = ByteArray(16) { (0xD0 + it).toByte() }
        val HELLO_C = Sealing.unhex(
            "01c0c1c2c3c4c5c6c7c8c9cacbcccdcecf040217e617f0b6443928278f96999e69a23a4f2c152bdf6d6cdf66e5b80282d4ed" +
                "194a7debcb97712d2dda3ca85aa8765a56f45fc758599652f2897c65306e5794",
        )
        val HELLO_S = Sealing.unhex(
            "01d0d1d2d3d4d5d6d7d8d9dadbdcdddedf04d65a93977caa3d1b081852ff57a79e465f1660577304baead505dd3a48589cf3" +
                "50185e895372df6221ea3a137557e473fddb6755f05bd507c3c533fce9c91285",
        )
        const val K_C2S = "bb2915b2814478e948a708df2769c498ef4ee78edd6d93d86299775fcc82c6e8"
        const val K_S2C = "91c5494cbaf73aed1951b92fce147765de3d74430938451e8465f49237d7ff52"
        val OK_S = Sealing.unhex("8a437384a67e766da52242077decc296d86b")
        val OK_C = Sealing.unhex("127d40094b4d1a8ef41e50f68d32c9d3e734")
        val C_MSG1 = Sealing.unhex("0267ea7fa979be5d28a5c50156fb1db9ea14db96f2e433")
    }
}
