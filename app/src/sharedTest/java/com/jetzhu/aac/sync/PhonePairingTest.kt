package com.jetzhu.aac.sync

import androidx.test.ext.junit.runners.AndroidJUnit4
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** 假的电脑:照 phone_pairing.py 的规矩回话(承诺对不上就拒、批准后把设备码封给手机)。在 JVM 上用 Robolectric 跑:要真的 org.json。 */
@RunWith(AndroidJUnit4::class)
class PhonePairingTest {
    private fun b64(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    private fun unb64(s: String) = Base64.getUrlDecoder().decode(s)

    private inner class FakePc(val lieAboutNumber: Boolean = false) : SyncTransport {
        override val label = "fake"
        var commit: ByteArray? = null
        val nc = ByteArray(16) { (it * 3).toByte() }
        var pub: ByteArray? = null
        var approved = false
        val paths = mutableListOf<String>()

        override suspend fun post(pathAndQuery: String, contentType: String, body: ByteArray, timeoutMs: Long): SyncReply {
            paths += pathAndQuery
            val o = JSONObject(String(body))
            val out = when (pathAndQuery) {
                "/v1/pair/commit" -> { commit = unb64(o.getString("commit")); JSONObject().put("requestId", "r1").put("nc", b64(nc)) }
                "/v1/pair/reveal" -> {
                    val p = unb64(o.getString("pub")); val np = unb64(o.getString("np"))
                    if (!PairCrypto.commitment(p, np).contentEquals(commit)) return SyncReply(400, "{}".toByteArray())
                    pub = p
                    val n = PairCrypto.number(p, np, nc)
                    JSONObject().put("number", if (lieAboutNumber) "000000" else n).put("computer", "家里电脑").put("person", "妈妈")
                }
                "/v1/pair/result" -> if (!approved) JSONObject().put("state", "waiting") else JSONObject().put("state", "approved").put("sealed", seal("aaclink2.new", pub!!))
                else -> return SyncReply(404, "{}".toByteArray())
            }
            return SyncReply(200, out.toString().toByteArray())
        }

        private fun seal(code: String, to: ByteArray): JSONObject {
            val e = ByteArray(32) { 42 }
            val epub = X25519.publicKey(e)
            val shared = X25519.sharedSecret(e, to)
            fun hmac(k: ByteArray, d: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(k, "HmacSHA256")); doFinal(d) }
            val label = "aac-pair-v1/seal".toByteArray()
            val key = hmac(hmac(ByteArray(32), shared), label + to + epub + byteArrayOf(1))
            val nonce = MessageDigest.getInstance("SHA-256").digest(epub).copyOf(12)
            val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)); updateAAD(label) }
            return JSONObject().put("epk", b64(epub)).put("nonce", b64(nonce)).put("ct", b64(c.doFinal(code.toByteArray())))
        }
    }

    @Test fun asks_showsTheSameNumber_thenGetsTheSealedCode() = runBlocking {
        val pc = FakePc()
        val p = PhonePairing(pc)
        val asked = p.ask("Pixel 8", "Pixel 8")
        assertEquals(6, asked.number.length)
        assertEquals("妈妈", asked.person)
        assertTrue(p.result(asked.requestId) is PhonePairing.Outcome.Waiting)
        pc.approved = true
        val done = p.result(asked.requestId)
        assertEquals("aaclink2.new", (done as PhonePairing.Outcome.Approved).deviceCode)
        assertEquals(listOf("/v1/pair/commit", "/v1/pair/reveal", "/v1/pair/result", "/v1/pair/result"), pc.paths)
    }

    @Test fun aNumberThatDoesNotMatch_stopsThePairing() = runBlocking {
        try {
            PhonePairing(FakePc(lieAboutNumber = true)).ask("x", "y")
            fail("should stop")
        } catch (e: SyncError) {
            assertEquals("pair_number_mismatch", e.code)
        }
    }
}
