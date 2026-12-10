package com.jetzhu.aac.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 网页访问的凭据:和电脑端 webauth.py 算出来的一样(期望值是电脑端算的)。 */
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
}
