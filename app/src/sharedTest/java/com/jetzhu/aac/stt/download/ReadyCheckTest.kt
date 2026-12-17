package com.jetzhu.aac.stt.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** "就位"只看字节数(设计第 9 节):半截文件不算好。 */
class ReadyCheckTest {
    private val c1 = DlTestUtil.bytes(100, seed = 1)
    private val c2 = DlTestUtil.bytes(200, seed = 2)
    private val files = listOf(DlTestUtil.mf("x.onnx", c1), DlTestUtil.mf("y.txt", c2))

    @Test
    fun one_byte_short_is_not_ready() {
        val dir = DlTestUtil.tempDir()
        File(dir, "x.onnx").writeBytes(c1)
        File(dir, "y.txt").writeBytes(c2.copyOf(199))
        assertFalse(ReadyCheck.isReady(dir, files))
        dir.deleteRecursively()
    }

    @Test
    fun all_sizes_right_is_ready() {
        val dir = DlTestUtil.tempDir()
        File(dir, "x.onnx").writeBytes(c1)
        File(dir, "y.txt").writeBytes(c2)
        assertTrue(ReadyCheck.isReady(dir, files))
        dir.deleteRecursively()
    }

    @Test
    fun missing_file_is_not_ready() {
        val dir = DlTestUtil.tempDir()
        File(dir, "x.onnx").writeBytes(c1)
        assertFalse(ReadyCheck.isReady(dir, files))
        dir.deleteRecursively()
    }

    @Test
    fun local_state_reads_verified_files_and_matching_parts() {
        val dir = DlTestUtil.tempDir()
        val work = File(dir, ".dl")
        val x = File(dir, "x.onnx").apply { writeBytes(c1) }
        VerifiedLog(dir).put(files[0], x)
        File(dir, "y.txt.part").writeBytes(c2.copyOf(50))
        PartMeta.write(File(dir, "y.txt.part.json"), files[1].sha256, files[1].size)
        val spec = ModelSpec("t", "t", files, emptyList())
        val st = ReadyCheck.localState(spec, dir, work)
        assertEquals(setOf("x.onnx"), st.verified)
        assertEquals(mapOf("y.txt" to 50L), st.partLen)
        // .part 是别的文件的(记录对不上)→ 不算
        PartMeta.write(File(dir, "y.txt.part.json"), "f".repeat(64), files[1].size)
        assertEquals(emptyMap<String, Long>(), ReadyCheck.localState(spec, dir, work).partLen)
        dir.deleteRecursively()
    }

    @Test
    fun correct_old_files_without_a_record_are_adopted_before_planning() {
        // 老安装缺一个文件:字节数对的那个算一次 sha256 收下,下载只补缺的(设计第 9 节)
        val dir = DlTestUtil.tempDir()
        val work = File(dir, ".dl")
        File(dir, "x.onnx").writeBytes(c1)
        val spec = ModelSpec("t", null, files, emptyList())
        assertEquals(emptySet<String>(), ReadyCheck.localState(spec, dir, work).verified)
        assertEquals(listOf("x.onnx"), ReadyCheck.adoptUnverified(spec, dir))
        assertEquals(setOf("x.onnx"), ReadyCheck.localState(spec, dir, work).verified)
        assertEquals(emptyList<String>(), ReadyCheck.adoptUnverified(spec, dir))
        dir.deleteRecursively()
    }

    @Test
    fun a_right_sized_file_with_wrong_content_is_not_adopted() {
        val dir = DlTestUtil.tempDir()
        File(dir, "x.onnx").writeBytes(c1.copyOf().also { it[0] = (it[0] + 1).toByte() })
        val spec = ModelSpec("t", null, files, emptyList())
        assertEquals(emptyList<String>(), ReadyCheck.adoptUnverified(spec, dir))
        assertFalse(VerifiedLog(dir).isVerified(File(dir, "x.onnx"), files[0]))
        dir.deleteRecursively()
    }

    @Test
    fun leftover_archive_parts_are_dropped() {
        val work = DlTestUtil.tempDir()
        val a = DlTestUtil.archive("zip", "x.onnx", sha256 = "ab".repeat(32))
        val b = DlTestUtil.archive("k2", "x.onnx")
        ReadyCheck.archivePart(work, a).writeBytes(ByteArray(10))
        PartMeta.write(ReadyCheck.archiveMeta(work, a), "ab".repeat(32), 100)
        val keep = File(work, "other.part").apply { writeBytes(ByteArray(1)) }
        assertEquals(1, ReadyCheck.dropArchiveParts(work, listOf(a, b, DlTestUtil.perFile("hf", "x.onnx"))))
        assertFalse(ReadyCheck.archivePart(work, a).exists())
        assertFalse(ReadyCheck.archiveMeta(work, a).exists())
        assertTrue("别的模型的不碰", keep.exists())
        work.deleteRecursively()
    }
}
