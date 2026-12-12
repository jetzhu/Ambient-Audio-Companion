package com.jetzhu.aac.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.util.Base64

/** 样本和电脑那头 companion/tests/web_test.py 的 test_phones 一样。 */
class PairCryptoTest {
    private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    private fun hexOf(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
    private fun b64(s: String) = Base64.getUrlDecoder().decode(s)

    @Test fun x25519_rfc7748Vectors() {
        assertEquals("c3da55379de9c6908e94ea4df28d084f32eccf03491c71f754b4075577a28552",
            hexOf(X25519.sharedSecret(hex("a546e36bf0527c9d3b16154b82465edd62144c0ac1fc5a18506a2244ba449ac4"),
                hex("e6db6867583030db3594c1a424b15f7c726624ec26b3353b10a903a6d0ab1c4c"))))
        val alice = hex("77076d0a7318a57d3c16c17251b26645df4c2f87ebc0992ab177fba51db92c2a")
        val bob = hex("5dab087e624a8a4b79e17f8b83800ee66f3bb1292618b6fd1c2f8b27ff88e0eb")
        assertEquals("8520f0098930a754748b7ddcb43ef75a0dbf3a0d26381af4eba4a98eaa9b4e6a", hexOf(X25519.publicKey(alice)))
        assertEquals("4a5d9d5ba4ce2de1728e3bf480350f25e07e21c947d19e3376f09b3c1e161742",
            hexOf(X25519.sharedSecret(alice, X25519.publicKey(bob))))
    }

    @Test fun commitmentAndNumber_matchThePc() {
        val pub = ByteArray(32) { it.toByte() }
        val np = ByteArray(16) { (100 + it).toByte() }
        val nc = ByteArray(16) { (200 + it).toByte() }
        assertEquals("db28044a818f6898d4a2ac217b6557892bd89578641a79b1f42d14ccbe602064", hexOf(PairCrypto.commitment(pub, np)))
        assertEquals("508995", PairCrypto.number(pub, np, nc))
    }

    @Test fun opensWhatThePcSealed_andRefusesTampering() {
        val priv = ByteArray(32) { 7 }
        val keys = PairCrypto.KeyPair(priv, X25519.publicKey(priv))
        assertEquals("E75P6uryBMf9M1j8nAByGIHRdCeBKCJ-xnTzf3_pe20", Base64.getUrlEncoder().withoutPadding().encodeToString(keys.public))
        val epk = b64("2pTaa98Yoc3M_4wwtb0f-wz56bS6V9TYXLk3aLCtUxM")
        val nonce = b64("ZL17XDqKTnCbmEn5")
        val ct = b64("ppfGjt3hKlu8V5kJoiPL6g8Gi38q6PNCLsI5irCTfvrNMA")
        assertEquals("aaclink2.test-code", PairCrypto.openSealed(epk, nonce, ct, keys))
        val other = PairCrypto.newKeyPair()
        assertThrows(Exception::class.java) { PairCrypto.openSealed(epk, nonce, ct, other) }
        val bent = ct.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertThrows(Exception::class.java) { PairCrypto.openSealed(epk, nonce, bent, keys) }
    }
}
