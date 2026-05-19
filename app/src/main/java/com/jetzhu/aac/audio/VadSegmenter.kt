package com.jetzhu.aac.audio

import com.jetzhu.aac.core.Logger
import com.konovalov.vad.webrtc.Vad
import com.konovalov.vad.webrtc.VadWebRTC
import com.konovalov.vad.webrtc.config.FrameSize
import com.konovalov.vad.webrtc.config.Mode
import com.konovalov.vad.webrtc.config.SampleRate

/**
 * Step 6 — VAD 切句。
 *
 * 接 float32 PCM(16kHz mono,范围 [-1,1])帧流,内部按 30ms 一帧喂 WebRTC VAD,
 * 状态机自动出 [SpeechSegment](起讫时间 + 段 PCM)。
 *
 * 用法:
 * ```
 * VadSegmenter(...).use { seg ->
 *     pcmFlow.collect { chunk ->
 *         seg.feed(chunk).forEach { onSpeechSegment(it) }
 *     }
 *     seg.flush()?.let { onSpeechSegment(it) }
 * }
 * ```
 *
 * @param mode VadAggressive/Aggressive/Normal/VeryAggressive — 越激进越严格,真实人声漏检风险更大
 *             玩具版默认 NORMAL,实际环境噪声多时升 AGGRESSIVE
 * @param silenceDurationMs 句尾静音持续多久才结束当前句。800ms 让句中短停不被误切。
 * @param speechDurationMs 句首要连续多久 speech 才认为有效开始。200ms 防误触发。
 * @param maxSegmentMs 单段最长。Whisper context 上限 30s,我们设 28s 留余量。
 */
class VadSegmenter(
    private val mode: Mode = Mode.NORMAL,
    /**
     * 句尾静音持续阈值。会议默认 500ms(中等连续度);朗读场景调小到 300ms;
     * 自然对话用 800ms。Whisper 喜欢自然句子边界,过松会得到 20+s 长段触发
     * repetition hallucination。
     */
    private val silenceDurationMs: Int = 500,
    private val speechDurationMs: Int = 200,
    /**
     * 单段最长上限。15s 是 Whisper sweet spot — 比 28s 稳得多,避免 decoder 进入
     * repetition 循环。
     */
    private val maxSegmentMs: Long = 15_000L,
) : AutoCloseable {

    private val vad: VadWebRTC = Vad.builder()
        .setSampleRate(SampleRate.SAMPLE_RATE_16K)
        .setFrameSize(FrameSize.FRAME_SIZE_480)  // 30ms @ 16kHz
        .setMode(mode)
        .setSilenceDurationMs(silenceDurationMs)
        .setSpeechDurationMs(speechDurationMs)
        .build()

    /** 当前正在累积的 segment 的 PCM 缓冲 */
    private val accum = ArrayList<FloatArray>(64)
    /** 上一帧的判断,用于 detect transitions */
    private var inSpeech = false
    /** 当前段的开始时间(相对 segmenter 启动) */
    private var segmentStartMs = 0L
    /** 已经喂入的总时长 */
    private var elapsedMs = 0L

    /**
     * 喂入任意大小的 PCM(自动按 480 sample 重切)。
     * @return 这次 feed 结束(因 silence 或 maxSegment)出来的完成段;不完整段留到下次 feed/flush
     */
    fun feed(pcm: FloatArray): List<SpeechSegment> {
        val out = ArrayList<SpeechSegment>(2)
        var offset = 0
        while (offset + FRAME_SAMPLES <= pcm.size) {
            val frame = pcm.copyOfRange(offset, offset + FRAME_SAMPLES)
            offset += FRAME_SAMPLES

            // float → 16-bit PCM short(VAD API 要 short)
            val shorts = ShortArray(FRAME_SAMPLES) {
                (frame[it].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
            }
            val isSpeech = vad.isSpeech(shorts)
            val frameStartMs = elapsedMs
            elapsedMs += FRAME_MS

            when {
                // 句首
                isSpeech && !inSpeech -> {
                    inSpeech = true
                    segmentStartMs = frameStartMs
                    accum.clear()
                    accum.add(frame)
                }
                // 句中
                isSpeech && inSpeech -> {
                    accum.add(frame)
                    // 单段超长强制切
                    if (elapsedMs - segmentStartMs >= maxSegmentMs) {
                        out.add(buildSegment())
                        inSpeech = false
                    }
                }
                // 句尾(VAD 已经过了 hangover)
                !isSpeech && inSpeech -> {
                    accum.add(frame)
                    out.add(buildSegment())
                    inSpeech = false
                }
                // 静音中 — 忽略
                else -> Unit
            }
        }
        return out
    }

    /** 当 RecordingService 停止时调,把未完成 segment 强出来 */
    fun flush(): SpeechSegment? {
        if (inSpeech && accum.isNotEmpty()) {
            return buildSegment().also { inSpeech = false }
        }
        return null
    }

    private fun buildSegment(): SpeechSegment {
        val total = accum.sumOf { it.size }
        val merged = FloatArray(total)
        var off = 0
        for (c in accum) {
            System.arraycopy(c, 0, merged, off, c.size)
            off += c.size
        }
        val seg = SpeechSegment(
            startMs = segmentStartMs,
            endMs = elapsedMs,
            pcm = merged,
        )
        Logger.d(
            TAG,
            "出段: ${seg.startMs}→${seg.endMs}ms (${seg.endMs - seg.startMs}ms, ${seg.pcm.size} samples)"
        )
        accum.clear()
        return seg
    }

    override fun close() {
        vad.close()
    }

    companion object {
        private const val TAG = "VadSegmenter"
        private const val FRAME_SAMPLES = 480
        private const val FRAME_MS = 30L
    }
}

/**
 * VAD 切出的语音段。
 * @param startMs 相对 segmenter 启动的开始时间(ms)
 * @param endMs 相对 segmenter 启动的结束时间(ms)
 * @param pcm 16kHz mono float32 PCM,直接喂 Whisper
 */
data class SpeechSegment(
    val startMs: Long,
    val endMs: Long,
    val pcm: FloatArray,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as SpeechSegment
        if (startMs != other.startMs) return false
        if (endMs != other.endMs) return false
        if (!pcm.contentEquals(other.pcm)) return false
        return true
    }
    override fun hashCode(): Int {
        var r = startMs.hashCode()
        r = 31 * r + endMs.hashCode()
        r = 31 * r + pcm.contentHashCode()
        return r
    }
}
