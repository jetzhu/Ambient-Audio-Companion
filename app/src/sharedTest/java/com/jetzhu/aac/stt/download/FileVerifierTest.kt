package com.jetzhu.aac.stt.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class FileVerifierTest {
    @Test
    fun sha256_of_known_content() {
        val dir = DlTestUtil.tempDir()
        val f = File(dir, "abc").apply { writeText("abc") }
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", FileVerifier.sha256Hex(f))
        assertTrue(FileVerifier.matches(f, ModelFile("abc", "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", 3)))
        dir.deleteRecursively()
    }

    @Test
    fun wrong_size_is_rejected_without_hashing() {
        val dir = DlTestUtil.tempDir()
        val f = File(dir, "abc").apply { writeText("abc") }
        var hashed = false
        assertFalse(FileVerifier.matches(f, ModelFile("abc", "x".repeat(64), 4)) { hashed = true })
        assertFalse(hashed)
        assertFalse(FileVerifier.matches(File(dir, "missing"), ModelFile("m", "x".repeat(64), 4)))
        dir.deleteRecursively()
    }

    @Test
    fun verified_log_round_trips_and_mtime_change_voids_it() {
        val dir = DlTestUtil.tempDir()
        val content = "hello".toByteArray()
        val mf = DlTestUtil.mf("h.txt", content)
        val f = File(dir, "h.txt").apply { writeBytes(content) }
        val log = VerifiedLog(dir)
        assertFalse(log.isVerified(f, mf))
        log.put(mf, f)
        val again = VerifiedLog(dir)
        assertTrue(again.isVerified(f, mf))
        assertEquals(mf.sha256, again.read().getValue("h.txt").sha256)
        f.setLastModified(f.lastModified() + 5_000)
        assertFalse(VerifiedLog(dir).isVerified(f, mf))
        dir.deleteRecursively()
    }

    @Test
    fun part_meta_round_trips() {
        val dir = DlTestUtil.tempDir()
        val meta = File(dir, "x.part.json")
        assertNull(PartMeta.read(meta))
        PartMeta.write(meta, "a".repeat(64), 123)
        assertEquals("a".repeat(64) to 123L, PartMeta.read(meta))
        meta.writeText("{not json")
        assertNull(PartMeta.read(meta))
        dir.deleteRecursively()
    }
}
