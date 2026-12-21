package com.jetzhu.aac.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Ogg granule 要是包结尾(RFC 7845)。真机 muxer 把时间戳直接换成 granule,编码器给的是包开头,
 * 所以 [OpusEncoder] 写 muxer 前用 [OpusPacketTiming] 挪到结尾。
 */
class OpusPacketTimingTest {
    /** 真机录音里的包:TOC 0xb8 = CELT 宽带 20 ms、一帧 */
    private val phonePacket = byteArrayOf(0xb8.toByte(), 0x11, 0x22)

    /** 真机 OggWriter 的换算:granule = 时间戳 × 48000 / 1e6 */
    private fun granule(us: Long) = us * 48_000L / 1_000_000L

    @Test
    fun phone_packets_get_end_times_so_every_page_granule_is_its_end() {
        // 编码器给的:0、20 ms、40 ms…(包开头)
        val starts = (0 until 5).map { it * 20_000L }
        val muxed = starts.map { OpusPacketTiming.endUs(it, phonePacket, fallbackUs = 20_000L) }
        assertEquals(listOf(20_000L, 40_000L, 60_000L, 80_000L, 100_000L), muxed)
        // 每页一个包:granule = 到这页结尾为止的样本数;第一页 960 ≥ 页里的 960 → 起点 0,不是 -20 ms
        assertEquals(listOf(960L, 1920L, 2880L, 3840L, 4800L), muxed.map(::granule))
        assertEquals(0L, granule(muxed.first()) - 960L)
        // 最后一页 granule = 全部样本,不是少一个包
        assertEquals(5 * 960L, granule(muxed.last()))
    }

    @Test
    fun a_muxer_that_already_writes_end_times_ends_up_with_a_positive_start_which_is_valid() {
        // 假如某台设备的 OggWriter 自己再加一个包长:第一页 granule = 1920,页里 960 样本 → 起点 +960(+20 ms)
        val firstGranule = granule(OpusPacketTiming.endUs(0L, phonePacket, fallbackUs = 20_000L)) + 960L
        val startOffset = firstGranule - 960L
        assertTrue("RFC 7845 只禁止负起点", startOffset >= 0)
        assertEquals(960L, startOffset)
    }

    @Test
    fun packet_length_comes_from_the_toc_byte() {
        fun samples(vararg b: Int) = OpusPacketTiming.samplesAt48k(ByteArray(b.size) { b[it].toByte() })
        assertEquals(960, samples(0xb8))           // CELT 20 ms
        assertEquals(120, samples(16 shl 3))       // CELT 2.5 ms
        assertEquals(480, samples(18 shl 3))       // CELT 10 ms
        assertEquals(960, samples(1 shl 3))        // SILK 20 ms
        assertEquals(2880, samples(3 shl 3))       // SILK 60 ms
        assertEquals(480, samples(12 shl 3))       // Hybrid 10 ms
        assertEquals(1920, samples(0xb8 or 1))     // code 1:两帧
        assertEquals(1920, samples(0xb8 or 2))     // code 2:两帧(大小不同)
        assertEquals(2880, samples(0xb8 or 3, 3))  // code 3:帧数在第二字节
        assertEquals(5760, samples(3 shl 3 or 3, 2)) // 2 × 60 ms = 120 ms,上限
        assertEquals(2500L, OpusPacketTiming.samplesToUs(120))
        assertEquals(20_000L, OpusPacketTiming.samplesToUs(960))
    }

    @Test
    fun broken_packets_fall_back_to_the_frame_length_we_feed() {
        assertNull(OpusPacketTiming.samplesAt48k(ByteArray(0)))
        assertNull("code 3 缺帧数", OpusPacketTiming.samplesAt48k(byteArrayOf((0xb8 or 3).toByte())))
        assertNull("code 3 帧数 0", OpusPacketTiming.samplesAt48k(byteArrayOf((0xb8 or 3).toByte(), 0)))
        assertNull("超过 120 ms", OpusPacketTiming.samplesAt48k(byteArrayOf((3 shl 3 or 3).toByte(), 3)))
        assertEquals(60_000L, OpusPacketTiming.endUs(40_000L, ByteArray(0), fallbackUs = 20_000L))
    }

    @Test
    fun offset_and_size_select_the_packet_inside_a_larger_buffer() {
        val buf = byteArrayOf(0, 0, 0xb8.toByte(), 0x01)
        assertEquals(960, OpusPacketTiming.samplesAt48k(buf, offset = 2, size = 2))
        assertNull("越界", OpusPacketTiming.samplesAt48k(buf, offset = 3, size = 2))
    }
}
