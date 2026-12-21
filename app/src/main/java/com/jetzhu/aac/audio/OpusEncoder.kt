package com.jetzhu.aac.audio

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import com.jetzhu.aac.core.Logger
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Step 6 — float32 PCM → Opus → OGG 容器,写明文 .opus 文件。
 *
 * MediaCodec(OPUS encoder)+ MediaMuxer(OGG 容器)同步模式。
 * 输出文件与现有 [OpusDecoder] 兼容 — 都是 OGG/Opus 标准格式,跟
 * MediaRecorder 在同一台设备上的输出字节兼容(底层都用同一对 codec+muxer)。
 *
 * Opus 帧约束:Android encoder 要求 input 长度是 2.5/5/10/20/40/60ms 的
 * 整数倍。我们 [AudioRecorderEngine] 出 100ms 一帧,这里内部 re-buffer
 * 到 20ms(320 samples @ 16kHz)再喂 codec。
 *
 * 时间戳:喂编码器的还是每帧开头(0、20 ms、40 ms…);写进 muxer 时挪到包结尾,
 * 让 Ogg 页的 granule 合 RFC 7845(否则 Firefox 不肯放)。细节见 [OpusPacketTiming]。
 *
 * 用法:
 * ```
 * OpusEncoder(outputFile).use { enc ->
 *     enc.start()
 *     audioFlow.collect { pcm -> enc.encode(pcm) }
 *     enc.finish()
 * }
 * ```
 */
class OpusEncoder(
    private val outputFile: File,
    private val sampleRate: Int = 16_000,
    private val bitrateBps: Int = 64_000,
) : AutoCloseable {

    companion object {
        private const val TAG = "OpusEncoder"
        private const val MIME = "audio/opus"
        private const val OPUS_FRAME_MS = 20 // 16kHz × 20ms = 320 samples
        private const val DEQUEUE_TIMEOUT_US = 10_000L
    }

    private val opusFrameSamples = sampleRate * OPUS_FRAME_MS / 1000 // 320
    private val opusFrameBytes = opusFrameSamples * 2 // 640 bytes (16-bit PCM)

    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var trackIdx: Int = -1
    private var muxerStarted = false
    private var presentationTimeUs: Long = 0L
    private var totalSamplesIn: Long = 0L

    // 临时 buffer 攒够 20ms 喂一次
    private val pcm16Buffer = ByteBuffer.allocate(opusFrameBytes * 8).order(ByteOrder.LITTLE_ENDIAN)

    fun start() {
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()

        val format = MediaFormat.createAudioFormat(MIME, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, opusFrameBytes * 2)
        }
        val enc = MediaCodec.createEncoderByType(MIME)
        enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        enc.start()
        codec = enc

        muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG)
        Logger.i(TAG, "OpusEncoder 启动: ${outputFile.absolutePath}")
    }

    /** 喂一段 float32 PCM(任意长度)。内部 re-buffer 到 20ms 帧。 */
    fun encode(pcm: FloatArray) {
        // float → 16-bit LE PCM,塞 pcm16Buffer
        for (v in pcm) {
            // 容量不够时先 drain 出一个 frame 给 codec
            if (pcm16Buffer.remaining() < 2) {
                feedFramesFromBuffer()
            }
            pcm16Buffer.putShort((v.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        }
        totalSamplesIn += pcm.size
        feedFramesFromBuffer()
        drainOutputs(eos = false)
    }

    /** 输入 buffer 内有 ≥20ms 时,把整数个 frame 喂 codec */
    private fun feedFramesFromBuffer() {
        val codec = this.codec ?: return
        pcm16Buffer.flip()
        try {
            while (pcm16Buffer.remaining() >= opusFrameBytes) {
                val inIdx = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
                if (inIdx < 0) {
                    Logger.d(TAG, "dequeueInputBuffer = $inIdx,暂停喂帧")
                    break
                }
                val inBuf = codec.getInputBuffer(inIdx)!!
                inBuf.clear()
                val tmp = ByteArray(opusFrameBytes)
                pcm16Buffer.get(tmp)
                inBuf.put(tmp)
                codec.queueInputBuffer(inIdx, 0, opusFrameBytes, presentationTimeUs, 0)
                presentationTimeUs += OPUS_FRAME_MS * 1000L
            }
        } finally {
            pcm16Buffer.compact()
        }
    }

    private fun drainOutputs(eos: Boolean) {
        val codec = this.codec ?: return
        val muxer = this.muxer ?: return
        val info = MediaCodec.BufferInfo()
        while (true) {
            val outIdx = codec.dequeueOutputBuffer(info, if (eos) DEQUEUE_TIMEOUT_US else 0)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    check(!muxerStarted) { "Output format changed twice" }
                    trackIdx = muxer.addTrack(codec.outputFormat)
                    muxer.start()
                    muxerStarted = true
                    Logger.i(TAG, "MediaMuxer start, track=$trackIdx, format=${codec.outputFormat}")
                }
                outIdx >= 0 -> {
                    val outBuf = codec.getOutputBuffer(outIdx)!!
                    if (info.size > 0 && muxerStarted) {
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            // 编码器给的是包开头;Ogg granule 要的是包结尾(见 OpusPacketTiming)。
                            // 只读 TOC(+ code 3 的帧数字节),不动 outBuf 的 position。
                            val head = ByteArray(minOf(info.size, 2)) { outBuf.get(info.offset + it) }
                            info.presentationTimeUs = OpusPacketTiming.endUs(
                                info.presentationTimeUs, head, fallbackUs = OPUS_FRAME_MS * 1000L,
                            )
                        }
                        outBuf.position(info.offset)
                        outBuf.limit(info.offset + info.size)
                        muxer.writeSampleData(trackIdx, outBuf, info)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    /** 录音停止时调:flush 残余 + 写 EOS + muxer.stop */
    fun finish() {
        // 残余不足 20ms 的 PCM 丢弃(信息少,不影响)
        if (pcm16Buffer.position() > 0) {
            Logger.d(TAG, "finish: 丢弃 ${pcm16Buffer.position()} 字节残余 PCM")
            pcm16Buffer.clear()
        }
        // 发 EOS 给 encoder
        val codec = this.codec
        if (codec != null) {
            val inIdx = codec.dequeueInputBuffer(DEQUEUE_TIMEOUT_US)
            if (inIdx >= 0) {
                codec.queueInputBuffer(
                    inIdx, 0, 0, presentationTimeUs,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                )
            } else {
                Logger.w(TAG, "finish: 拿不到 input buffer 发 EOS,inIdx=$inIdx")
            }
            drainOutputs(eos = true)
        }
        Logger.i(TAG, "OpusEncoder finish: ${totalSamplesIn} samples → ${outputFile.length()} bytes")
    }

    override fun close() {
        try {
            if (muxerStarted) muxer?.stop()
        } catch (e: Exception) {
            Logger.w(TAG, "muxer.stop 异常", e)
        }
        try { muxer?.release() } catch (_: Exception) {}
        muxer = null
        try { codec?.stop() } catch (_: Exception) {}
        try { codec?.release() } catch (_: Exception) {}
        codec = null
    }
}
