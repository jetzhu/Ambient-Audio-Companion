package com.jetzhu.aac.audio

/**
 * 录音参数。
 *
 * 16kHz mono Opus 64kbps:
 * - 16kHz 是 Whisper 的原生采样率(Step 3),省得做重采样
 * - mono 对人声足够
 * - 64kbps 在 Opus 下接近"透明",1 小时 ~28MB
 */
object RecorderConfig {
    const val SAMPLE_RATE = 16_000
    const val BITRATE_BPS = 64_000
    const val CHANNELS = 1

    /** 切片时长。生产 15 分钟;调试时可临时调小(如 60_000)验证切片逻辑。 */
    const val SLICE_DURATION_MS: Long = 15 * 60 * 1000L

    /** 协程内"等切片结束"的轮询周期,顺便刷通知。 */
    const val TICK_MS: Long = 5_000L
}
