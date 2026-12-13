package com.jetzhu.aac.converse

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 引擎给的 8 位、浮点、24 / 32 位、双声道的声音换成 16 位单声道(第 11.4 节:别的牌子的引擎) */
class PcmToMono16Test {
    private fun s16(vararg v: Int): ByteArray {
        val b = ByteBuffer.allocate(v.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        v.forEach { b.putShort(it.toShort()) }
        return b.array()
    }

    private fun shorts(b: ByteArray): List<Int> {
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        return List(b.size / 2) { bb.short.toInt() }
    }

    @Test fun sixteenBitMonoPassesThrough() {
        val c = PcmToMono16(PcmToMono16.PCM_16BIT, 1)
        assertTrue(c.passthrough)
        val x = s16(1, -2, 300)
        assertArrayEquals(x, c.convert(x))
    }

    @Test fun oddByteSplitIsCarriedOver() {
        val c = PcmToMono16(PcmToMono16.PCM_16BIT, 1)
        val x = s16(1000, -1000)
        assertEquals(listOf<Int>(), shorts(c.convert(x.copyOfRange(0, 1))))
        assertEquals(listOf(1000, -1000), shorts(c.convert(x.copyOfRange(1, 4))))
    }

    @Test fun stereoIsAveragedAndFramesSplitAcrossChunks() {
        val c = PcmToMono16(PcmToMono16.PCM_16BIT, 2)
        val x = s16(1000, 3000, -2000, -4000)
        assertEquals(listOf(2000), shorts(c.convert(x.copyOfRange(0, 6))))
        assertEquals(listOf(-3000), shorts(c.convert(x.copyOfRange(6, 8))))
    }

    @Test fun floatEightBitAndWideFormats() {
        val f = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.5f).putFloat(-1f).putFloat(2f).array()
        assertEquals(listOf(16384, -32768, 32767), shorts(PcmToMono16(PcmToMono16.PCM_FLOAT, 1).convert(f)))
        // 8 位是无符号的,128 是静音
        assertEquals(listOf(0, -32768, 16384), shorts(PcmToMono16(PcmToMono16.PCM_8BIT, 1).convert(byteArrayOf(128.toByte(), 0, 192.toByte()))))
        // 24 位:0x400000 = 0.5
        assertEquals(listOf(16384), shorts(PcmToMono16(PcmToMono16.PCM_24BIT_PACKED, 1).convert(byteArrayOf(0, 0, 0x40))))
        val i32 = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(Int.MIN_VALUE).array()
        assertEquals(listOf(-32768), shorts(PcmToMono16(PcmToMono16.PCM_32BIT, 1).convert(i32)))
    }

    @Test fun unknownEncodingIsNotSupported() {
        val c = PcmToMono16(99, 1)
        assertTrue(!c.supported)
        assertEquals(0, c.convert(byteArrayOf(1, 2, 3, 4)).size)
    }

    private fun wav(fmtTag: Int, ch: Int, rate: Int, bits: Int, data: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(44 + data.size).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + data.size).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(fmtTag.toShort()).putShort(ch.toShort()).putInt(rate)
            .putInt(rate * ch * bits / 8).putShort((ch * bits / 8).toShort()).putShort(bits.toShort())
        b.put("data".toByteArray()).putInt(data.size).put(data)
        return b.array()
    }

    @Test fun wavFilesOfOtherFormatsAreRead() {
        val (pcm, sr) = PcmToMono16.fromWav(wav(1, 2, 22050, 16, s16(100, 300, -100, -300)))!!
        assertEquals(22050, sr)
        assertEquals(listOf(200, -200), shorts(pcm))
        val f = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.25f).array()
        val (pf, _) = PcmToMono16.fromWav(wav(3, 1, 16000, 32, f))!!
        assertEquals(listOf(8192), shorts(pf))
        assertNotNull(PcmToMono16.fromWav(wav(1, 1, 8000, 8, byteArrayOf(128.toByte()))))
        assertNull(PcmToMono16.fromWav(ByteArray(10)))
        // 认不得的格式(比如压缩的)
        assertNull(PcmToMono16.fromWav(wav(2, 1, 8000, 4, ByteArray(4))))
    }
}
