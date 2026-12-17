package com.jetzhu.aac.stt

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * 给 Google 识别器喂音频的那根管子(2026-12-17 奶奶的 Pixel 6a:识别器不再读管子,写的那一下卡了 10 小时)。
 * 写进去永远不等:对方不读就先攒一点,攒满了丢,丢多少记多少。
 */
class PcmPipeFeederTest {

    /** 假的写端:每次最多收 [perCall] 字节,总共收满 [capacity] 后就"对方不读了"(返回 0) */
    private class FakeSink(var capacity: Int = Int.MAX_VALUE, var perCall: Int = Int.MAX_VALUE) : NonBlockingSink {
        val got = ByteArrayOutputStream()
        var failWith: IOException? = null
        var closed = false
        var calls = 0
        override fun write(buf: ByteArray, off: Int, len: Int): Int {
            calls++
            failWith?.let { throw it }
            val room = capacity - got.size()
            val n = minOf(len, perCall, room)
            if (n <= 0) return 0
            got.write(buf, off, n)
            return n
        }
        override fun close() { closed = true }
    }

    private fun chunk(n: Int, v: Int) = ByteArray(n) { v.toByte() }

    @Test
    fun a_reader_that_keeps_up_gets_every_byte_in_order() {
        val sink = FakeSink(perCall = 1000)
        val f = PcmPipeFeeder(sink, maxPendingBytes = 10_000)
        repeat(5) { i -> assertTrue(f.offer(chunk(3200, i), nowMs = i * 100L)) }
        assertEquals(16_000, sink.got.size())
        assertEquals(16_000L, f.writtenBytes)
        assertEquals(0L, f.droppedBytes)
        assertEquals(0, f.pendingBytes)
        assertEquals(0L, f.stalledMs(1_000))
        val all = sink.got.toByteArray()
        assertEquals(0.toByte(), all[0]); assertEquals(4.toByte(), all[15_999])
    }

    @Test
    fun a_reader_that_stopped_never_blocks_the_writer_and_audio_is_dropped_and_counted() {
        val sink = FakeSink(capacity = 5_000)       // 像内核里那 64 KB:满了以后对方再也不读
        val f = PcmPipeFeeder(sink, maxPendingBytes = 8_000)
        val t0 = System.nanoTime()
        var accepted = 0
        repeat(36_000) { i ->                        // 一小时的 100 ms 帧
            if (f.offer(chunk(3200, 1), nowMs = i * 100L)) accepted++
        }
        val tookMs = (System.nanoTime() - t0) / 1_000_000
        assertTrue("一小时的帧应当很快喂完(没有一次在等),实际 ${tookMs}ms", tookMs < 5_000)
        assertEquals(5_000, sink.got.size())
        assertTrue("攒着的不超过上限", f.pendingBytes <= 8_000)
        assertEquals("没进去的都记成丢了", 36_000L * 3200, f.writtenBytes + f.pendingBytes + f.droppedBytes)
        assertTrue(f.droppedChunks > 30_000)
        assertTrue("被拒的块和丢的块一样多", 36_000 - accepted == f.droppedChunks.toInt())
    }

    @Test
    fun stall_time_counts_from_when_the_reader_stopped_and_resets_when_it_reads_again() {
        val sink = FakeSink(capacity = 4_000)
        val f = PcmPipeFeeder(sink, maxPendingBytes = 100_000)
        f.offer(chunk(3200, 1), nowMs = 0)      // 全进去了
        assertEquals(0L, f.stalledMs(0))
        f.offer(chunk(3200, 1), nowMs = 100)    // 进去 800,剩 2400:对方读了一点 → 从这一刻算
        assertEquals(0L, f.stalledMs(100))
        f.offer(chunk(3200, 1), nowMs = 200)    // 一点没进
        f.offer(chunk(3200, 1), nowMs = 300)
        assertEquals(15_000L, f.stalledMs(15_100))
        sink.capacity = Int.MAX_VALUE           // 对方又开始读了
        f.offer(chunk(3200, 1), nowMs = 15_200)
        assertEquals(0, f.pendingBytes)
        assertEquals(0L, f.stalledMs(15_300))
    }

    @Test
    fun partial_writes_keep_the_byte_stream_intact_so_16_bit_samples_stay_aligned() {
        val sink = FakeSink(perCall = 3)            // 每次只收 3 个字节(奇数)
        val f = PcmPipeFeeder(sink, maxPendingBytes = 100_000)
        val a = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
        val b = byteArrayOf(9, 10, 11, 12)
        f.offer(a, 0); f.offer(b, 1)
        assertArrayEquals(a + b, sink.got.toByteArray())
    }

    @Test
    fun when_full_the_new_chunk_is_dropped_whole_never_half_of_it() {
        val sink = FakeSink(capacity = 0)
        val f = PcmPipeFeeder(sink, maxPendingBytes = 5_000)
        assertTrue(f.offer(chunk(3200, 1), 0))
        assertFalse("放不下整块就整块丢", f.offer(chunk(3200, 2), 100))
        assertEquals(3200, f.pendingBytes)
        assertEquals(3200L, f.droppedBytes)
        sink.capacity = Int.MAX_VALUE
        assertTrue(f.offer(chunk(1600, 3), 200))
        val got = sink.got.toByteArray()
        assertEquals(4800, got.size)
        assertTrue(got.take(3200).all { it == 1.toByte() })
        assertTrue(got.drop(3200).all { it == 3.toByte() })
    }

    @Test
    fun a_broken_pipe_marks_the_feeder_broken_and_later_offers_do_nothing() {
        val sink = FakeSink()
        val f = PcmPipeFeeder(sink, maxPendingBytes = 10_000)
        sink.failWith = IOException("EPIPE")
        assertFalse(f.offer(chunk(100, 1), 0))
        assertTrue(f.isBroken)
        val calls = sink.calls
        assertFalse(f.offer(chunk(100, 1), 100))
        assertEquals("断了以后不再去写", calls, sink.calls)
        assertEquals(0, f.pendingBytes)
    }

    @Test
    fun close_closes_the_sink_once_and_offers_after_close_are_ignored() {
        val sink = FakeSink()
        val f = PcmPipeFeeder(sink, maxPendingBytes = 10_000)
        f.close(); f.close()
        assertTrue(sink.closed)
        assertFalse(f.offer(chunk(100, 1), 0))
        assertEquals(0, sink.got.size())
    }

    @Test
    fun pcm16le_converts_and_clips() {
        val b = PcmPipeFeeder.pcm16le(floatArrayOf(0f, 1f, -1f, 2f))
        assertEquals(8, b.size)
        assertEquals(0, b[0].toInt()); assertEquals(0, b[1].toInt())
        assertEquals(0xFF.toByte(), b[2]); assertEquals(0x7F.toByte(), b[3])       // 32767
        assertEquals(0x01.toByte(), b[4]); assertEquals(0x80.toByte(), b[5])       // -32767
        assertEquals(0xFF.toByte(), b[6]); assertEquals(0x7F.toByte(), b[7])       // 截到 32767
    }
}
