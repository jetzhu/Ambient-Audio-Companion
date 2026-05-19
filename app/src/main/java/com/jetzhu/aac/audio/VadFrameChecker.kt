package com.jetzhu.aac.audio

import com.konovalov.vad.webrtc.Vad
import com.konovalov.vad.webrtc.VadWebRTC
import com.konovalov.vad.webrtc.config.FrameSize
import com.konovalov.vad.webrtc.config.Mode
import com.konovalov.vad.webrtc.config.SampleRate

/**
 * Step 6 — per-frame VAD 判断,轻量(不带状态机)。
 *
 * 跟 [VadSegmenter] 区别:
 * - VadSegmenter:出 [SpeechSegment](Scheduler 后处理切句用)
 * - VadFrameChecker:`isSpeech(frame): Boolean`(RecordingService 实时切片决策用)
 *
 * 帧约束:固定 480 samples @ 16kHz(30ms)。调用方负责把 AudioRecord 的
 * 100ms 帧拆成 30ms 子帧喂入。
 *
 * 完全离线,WebRTC GMM 分类器,无模型文件。
 */
class VadFrameChecker(mode: Mode = Mode.NORMAL) : AutoCloseable {

    private val vad: VadWebRTC = Vad.builder()
        .setSampleRate(SampleRate.SAMPLE_RATE_16K)
        .setFrameSize(FrameSize.FRAME_SIZE_480)
        .setMode(mode)
        // 我们不靠这个库内置的 silence/speech duration 状态机
        // RecordingService 自己实现切片状态机,所以这两个设小
        .setSilenceDurationMs(0)
        .setSpeechDurationMs(0)
        .build()

    /**
     * @param frame16k16bit 必须是 480 samples 的 16-bit PCM(short[])
     */
    fun isSpeech(frame16k16bit: ShortArray): Boolean = vad.isSpeech(frame16k16bit)

    /**
     * 接受 float32 PCM,内部转 16-bit short 后调 [isSpeech]。
     * @param frame 480 samples,范围 [-1, 1]
     */
    fun isSpeechF(frame: FloatArray): Boolean {
        require(frame.size == FRAME_SAMPLES) { "frame size must be $FRAME_SAMPLES, got ${frame.size}" }
        val shorts = ShortArray(FRAME_SAMPLES) {
            (frame[it].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
        return vad.isSpeech(shorts)
    }

    override fun close() {
        vad.close()
    }

    companion object {
        const val FRAME_SAMPLES = 480
        const val FRAME_MS = 30L
    }
}
