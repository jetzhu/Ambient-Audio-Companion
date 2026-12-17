package com.jetzhu.aac.stt.download

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 解压(设计 8.3):只取列了的、写成 .part、不碰最终文件名、子目录按最后一段取。 */
class ExtractorTest {
    private val one = "first file".toByteArray()
    private val two = DlTestUtil.bytes(5000, seed = 2)
    private val extra = "not wanted".toByteArray()
    private val files = listOf(DlTestUtil.mf("one.txt", one), DlTestUtil.mf("two.bin", two))

    private fun zip(dest: File) = ZipOutputStream(dest.outputStream()).use { z ->
        for ((name, data) in listOf("pack/one.txt" to one, "pack/sub/two.bin" to two, "pack/extra.txt" to extra)) {
            z.putNextEntry(ZipEntry(name)); z.write(data); z.closeEntry()
        }
    }

    private fun tarBz2(dest: File) = TarArchiveOutputStream(BZip2CompressorOutputStream(dest.outputStream())).use { t ->
        for ((name, data) in listOf("pack/one.txt" to one, "pack/sub/two.bin" to two, "pack/extra.txt" to extra)) {
            val e = TarArchiveEntry(name).apply { size = data.size.toLong() }
            t.putArchiveEntry(e); t.write(data); t.closeArchiveEntry()
        }
    }

    private fun check(format: ArchiveFormat, make: (File) -> Unit) {
        val dir = DlTestUtil.tempDir()
        val pack = File(dir, "pack.bin").also(make)
        val out = File(dir, "out").apply { mkdirs() }
        val got = Extractor.extract(
            format, pack, members = mapOf("one.txt" to "one.txt", "two.bin" to "two.bin"),
            want = files, destDir = out,
        )
        assertEquals(setOf("one.txt", "two.bin"), got)
        assertArrayEquals(one, File(out, "one.txt.part").readBytes())
        assertArrayEquals(two, File(out, "two.bin.part").readBytes())
        assertFalse(File(out, "one.txt").exists())
        assertFalse(File(out, "two.bin").exists())
        assertFalse(File(out, "extra.txt.part").exists())
        assertEquals(files[1].sha256 to files[1].size, PartMeta.read(File(out, "two.bin.part.json")))
        dir.deleteRecursively()
    }

    @Test fun zip_takes_only_listed_members_as_parts() = check(ArchiveFormat.ZIP, ::zip)

    @Test fun tar_bz2_takes_only_listed_members_as_parts() = check(ArchiveFormat.TAR_BZ2, ::tarBz2)

    @Test
    fun only_wanted_files_are_written() {
        val dir = DlTestUtil.tempDir()
        val pack = File(dir, "pack.zip").also(::zip)
        val out = File(dir, "out").apply { mkdirs() }
        val got = Extractor.extract(ArchiveFormat.ZIP, pack, mapOf("one.txt" to "one.txt", "two.bin" to "two.bin"), listOf(files[1]), out)
        assertEquals(setOf("two.bin"), got)
        assertFalse(File(out, "one.txt.part").exists())
        dir.deleteRecursively()
    }

    @Test
    fun a_member_missing_from_the_pack_is_simply_not_returned() {
        val dir = DlTestUtil.tempDir()
        val pack = File(dir, "pack.zip").also(::zip)
        val out = File(dir, "out").apply { mkdirs() }
        val three = ModelFile("three.txt", "3".repeat(64), 3)
        val got = Extractor.extract(
            ArchiveFormat.ZIP, pack, mapOf("one.txt" to "one.txt", "three.txt" to "three.txt"), listOf(files[0], three), out,
        )
        assertEquals(setOf("one.txt"), got)
        assertTrue(File(out, "one.txt.part").exists())
        dir.deleteRecursively()
    }
}
