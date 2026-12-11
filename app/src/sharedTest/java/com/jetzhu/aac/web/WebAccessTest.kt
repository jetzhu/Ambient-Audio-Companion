package com.jetzhu.aac.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/** 网页访问的凭据:和电脑端 webauth.py 算出来的一样(期望值是电脑端算的)。 */
// 在 JVM 上用 Robolectric 跑:状态解析要真的 org.json
@RunWith(AndroidJUnit4::class)
class WebAccessTest {
    @Test fun checkCharAndHash_matchThePc() {
        val body = "0123456789ABCDEFGHJ"
        assertEquals('8', WebAccess.checkChar(body))
        assertEquals("a311bea6085a33a91b7e2ca47e0eee8e68e4c8bab602a28598ff5ecf738c492f", WebAccess.codeHash(body + '8'))
    }

    @Test fun verifier_matchesThePc() {
        val salt = ByteArray(16) { it.toByte() }
        assertEquals("eb55e24893e8dbe12edd96b1b65122d72674e74f78f8cb3a031027f965032050", WebAccess.verifier("口令 abc", salt))
    }

    @Test fun newCodes_areValid_distinct_andForgivingWhenCopied() {
        val codes = WebAccess.newCodes()
        assertEquals(10, codes.toSet().size)
        for (c in codes) {
            assertEquals(24, c.length)
            assertNotNull(WebAccess.normalize(c))
            assertEquals(WebAccess.normalize(c), WebAccess.normalize(c.lowercase().replace("-", " ").replace('0', 'o').replace('1', 'l')))
        }
        val c = codes[0]
        val wrong = c.dropLast(1) + (if (c.last() == '0') '1' else '0')
        assertNull("抄错一个字符要看得出来", WebAccess.normalize(wrong))
    }

    @Test fun weakPasswords_areRefused_longOnesAccepted() {
        assertEquals("short", WebAccess.weakness("abc12345", null))
        assertEquals("repeated", WebAccess.weakness("aaaaaaaaaaaaaa", null))
        assertEquals("digits", WebAccess.weakness("2026-12-10 1990", null))
        assertEquals("common", WebAccess.weakness("mypassword12", null))
        assertEquals("name", WebAccess.weakness("eavision2026!", "eavision"))
        assertNull(WebAccess.weakness("correct horse battery staple", null))
        assertNull(WebAccess.weakness("周末去山里看日出然后吃早饭", null))
        assertTrue(WebAccess.MIN_PASSWORD >= 12)
    }

    @Test fun status_readsPasskeys_andOldComputersWithoutThem() {
        val st = WebStatus.from(org.json.JSONObject("""{"enabled":true,"password":true,"codesLeft":9,"totp":false,
            "browsers":[],"log":[],"passkeyEnrolUntil":1765400000000,
            "passkeys":[{"id":"a1b2c3","name":"Chrome · Linux","rpId":"localhost","created":1765300000000,"lastUsed":null,"synced":true,"prf":true},
                        {"id":"d4e5f6","name":"Safari · macOS","rpId":"aac.example.ts.net","created":1765300000001,"lastUsed":1765390000000,"synced":false}]}"""))
        assertEquals(2, st.passkeys.size)
        assertEquals("localhost", st.passkeys[0].rpId)
        assertNull(st.passkeys[0].lastUsed)
        assertTrue(st.passkeys[0].synced)
        assertEquals(1765390000000L, st.passkeys[1].lastUsed)
        assertEquals(1765400000000L, st.passkeyEnrolUntil)
        val old = WebStatus.from(org.json.JSONObject("""{"enabled":false,"password":false,"codesLeft":0,"totp":false,"browsers":[],"log":[],"passkeyEnrolUntil":null}"""))
        assertTrue(old.passkeys.isEmpty())
        assertNull(old.passkeyEnrolUntil)
        assertTrue(old.addresses.isEmpty())
    }

    @Test fun status_readsPageAddresses() {
        val st = WebStatus.from(org.json.JSONObject("""{"enabled":true,"password":true,"codesLeft":9,"totp":false,"browsers":[],"log":[],
            "addresses":["http://localhost:8770","https://pc.example.ts.net:8770",""]}"""))
        assertEquals(listOf("http://localhost:8770", "https://pc.example.ts.net:8770"), st.addresses)
    }
}
