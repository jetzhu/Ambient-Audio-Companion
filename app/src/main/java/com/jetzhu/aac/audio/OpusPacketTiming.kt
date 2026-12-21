package com.jetzhu.aac.audio

/**
 * 写进 Ogg 容器的 Opus 包时间戳(纯计算,好测)。
 *
 * 为什么要有它:RFC 7845 规定 Ogg 页的 granule position = 这一页最后一个包**结束**时的样本数(48 kHz)。
 * 真机上的 Android MediaMuxer(MUXER_OUTPUT_OGG)把我们给的 presentationTimeUs 直接换算成 granule,
 * 而编码器给出的时间戳是包的**开头**:第一页(一个 20 ms 包)granule = 0,比页里的 960 个样本还小,
 * 等于说流从 -20 ms 开始 —— 这是不合规的。Edge/Chrome 不在乎,Firefox 直接拒绝
 * (NS_ERROR_DOM_MEDIA_METADATA_ERR),网页「这一刻前后」就放不出来。
 *
 * 做法:写进 muxer 之前,把每个音频包的时间戳挪到它的结尾 = 开头 + 这个包的时长。
 * 时长从包自己的 TOC 字节读(RFC 6716 §3.1),不假定 20 ms,编码器换帧长也对得上。
 *
 * 如果某台设备的 muxer 本来就按结尾写 granule:挪完以后第一页 granule = 2 × 960,比页里的样本多 960,
 * 等于流从 +20 ms 开始。RFC 7845 §4.5 允许正的起点偏移(播放器把它当开始时间,最多晚 20 ms),
 * 只有负的才不合规 —— 所以两种设备上结果都合规。
 */
internal object OpusPacketTiming {

    /** 48 kHz 下各帧长的样本数:2.5 / 5 / 10 / 20 / 40 / 60 ms */
    private val CELT_SAMPLES = intArrayOf(120, 240, 480, 960)
    private val SILK_SAMPLES = intArrayOf(480, 960, 1920, 2880)
    private val HYBRID_SAMPLES = intArrayOf(480, 960)

    /**
     * 一个 Opus 包在 48 kHz 下有多少样本;包是空的或坏的返回 null。
     * [packet] 从 [offset] 起至少要有 TOC 字节;code 3 还要第二个字节(帧数)。
     */
    fun samplesAt48k(packet: ByteArray, offset: Int = 0, size: Int = packet.size - offset): Int? {
        if (size < 1 || offset < 0 || offset + size > packet.size) return null
        val toc = packet[offset].toInt() and 0xFF
        val config = toc ushr 3
        val perFrame = when {
            config < 12 -> SILK_SAMPLES[config and 3]
            config < 16 -> HYBRID_SAMPLES[config and 1]
            else -> CELT_SAMPLES[config and 3]
        }
        val frames = when (toc and 3) {
            0 -> 1
            1, 2 -> 2
            else -> {
                if (size < 2) return null
                val m = packet[offset + 1].toInt() and 0x3F
                if (m == 0) return null
                m
            }
        }
        val total = perFrame * frames
        // RFC 6716:一个包最多 120 ms
        return if (total > 5760) null else total
    }

    /** 48 kHz 样本数 → 微秒(各帧长都是整数微秒:120 样本 = 2500 µs) */
    fun samplesToUs(samples48k: Int): Long = samples48k * 1_000_000L / 48_000L

    /**
     * 交给 muxer 的时间戳:编码器给的包开头 [startUs] + 这个包的时长。
     * 读不出时长(不该发生)就按 [fallbackUs](我们喂编码器的帧长)算,宁可略偏也不要负起点。
     */
    fun endUs(startUs: Long, packet: ByteArray, offset: Int = 0, size: Int = packet.size - offset, fallbackUs: Long): Long {
        val samples = samplesAt48k(packet, offset, size)
        return startUs + (if (samples != null) samplesToUs(samples) else fallbackUs)
    }
}
