package com.jetzhu.aac.audio

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 把 OGG/Opus 文件解码为 16kHz mono float32 PCM(Whisper 输入格式)。
 *
 * 实现:Android 原生 [MediaExtractor] + [MediaCodec] 同步模式,
 * 输出 16-bit PCM 后转 float32 并按需 decimate 到 16kHz。
 *
 * 我们录音时 [RecorderConfig.SAMPLE_RATE] = 16000,但 Opus 内部规范是 48kHz,
 * 不同设备的 OGG/Opus container 可能 mark 48000(Pixel 6a 实测就是)。
 * 所以解码出来要做 integer decimation(48k → 16k 简单的 3:1 nearest-pick)。
 */
object OpusDecoder {
    private const val TAG = "OpusDecoder"
    private const val TARGET_RATE = 16_000
    private const val TIMEOUT_US = 10_000L

    /**
     * 解码一个明文 OGG/Opus 文件。
     * @return 16kHz mono float32 PCM(范围 [-1, 1]),失败返回 Failure
     */
    fun decode(oggFile: File): AacResult<FloatArray> {
        if (!oggFile.exists() || oggFile.length() == 0L) {
            return AacResult.Failure(AacError.AudioError("文件不存在或为空: ${oggFile.path}"))
        }

        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(oggFile.absolutePath)

            var trackIdx = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME)
                if (mime != null && mime.startsWith("audio/")) {
                    trackIdx = i
                    inputFormat = f
                    break
                }
            }
            if (trackIdx < 0 || inputFormat == null) {
                return AacResult.Failure(AacError.AudioError("找不到音频 track"))
            }
            extractor.selectTrack(trackIdx)

            val mime = inputFormat.getString(MediaFormat.KEY_MIME)!!
            val inputSampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val inputChannels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            Logger.i(
                TAG,
                "音频 track: mime=$mime, sr=$inputSampleRate, ch=$inputChannels"
            )

            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(inputFormat, null, null, 0)
            codec.start()

            val rawPcm = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var outputSampleRate = inputSampleRate

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(buf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(
                                inIdx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM
                            )
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(
                                inIdx, 0, sampleSize,
                                extractor.sampleTime, 0
                            )
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    outIdx >= 0 -> {
                        if (info.size > 0) {
                            val outBuf = codec.getOutputBuffer(outIdx)!!
                            outBuf.position(info.offset)
                            val bytes = ByteArray(info.size)
                            outBuf.get(bytes, 0, info.size)
                            rawPcm.write(bytes)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val fmt = codec.outputFormat
                        outputSampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        Logger.i(TAG, "decoder output 格式: $fmt")
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        // 暂时没输出,继续轮询
                    }
                }
            }

            val pcm16Bytes = rawPcm.toByteArray()
            val nSamples = pcm16Bytes.size / 2 / inputChannels.coerceAtLeast(1)
            Logger.i(
                TAG,
                "原始 PCM: ${pcm16Bytes.size}B, ${nSamples} samples @ ${outputSampleRate}Hz, ${inputChannels}ch"
            )

            // 16-bit LE PCM → float32(若 stereo 取均值降为 mono)
            val floats = pcm16ToFloatMono(pcm16Bytes, inputChannels)

            // 按需 decimate 到 16kHz(整数倍降采样,nearest-pick)
            val finalPcm = if (outputSampleRate == TARGET_RATE) {
                floats
            } else if (outputSampleRate % TARGET_RATE == 0) {
                decimateInt(floats, outputSampleRate / TARGET_RATE)
            } else {
                Logger.w(
                    TAG,
                    "非整数倍 sample rate ($outputSampleRate → $TARGET_RATE),用近似比例 decimate"
                )
                resampleNearest(floats, outputSampleRate, TARGET_RATE)
            }
            Logger.i(
                TAG,
                "目标 PCM: ${finalPcm.size} samples @ ${TARGET_RATE}Hz " +
                    "(${finalPcm.size * 1000L / TARGET_RATE}ms)"
            )

            return AacResult.Success(finalPcm)
        } catch (e: Exception) {
            Logger.e(TAG, "Opus 解码异常", e)
            return AacResult.Failure(AacError.AudioError("Opus 解码失败: ${e.message}", e))
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun pcm16ToFloatMono(bytes: ByteArray, channels: Int): FloatArray {
        val sb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        return when (channels) {
            1 -> {
                val n = bytes.size / 2
                FloatArray(n) { sb.short.toFloat() / 32768f }
            }
            2 -> {
                val n = bytes.size / 4
                FloatArray(n) {
                    val l = sb.short.toFloat() / 32768f
                    val r = sb.short.toFloat() / 32768f
                    (l + r) * 0.5f
                }
            }
            else -> {
                Logger.w(TAG, "$channels 声道,只取第 1 个")
                val frame = channels * 2
                val n = bytes.size / frame
                FloatArray(n) {
                    val v = sb.short.toFloat() / 32768f
                    // skip 其余声道
                    repeat(channels - 1) { sb.short }
                    v
                }
            }
        }
    }

    /**
     * 整数倍 decimation,先做 box filter 抗混叠(N-tap moving average),再降采样。
     * 比 nearest-pick 慢一倍但避免 >Nyquist 成分混叠到低频。
     * 对 Whisper 输入质量足够,真要更好请上 sinc resampler。
     */
    private fun decimateInt(input: FloatArray, factor: Int): FloatArray {
        val n = input.size / factor
        val out = FloatArray(n)
        val inv = 1f / factor
        for (i in 0 until n) {
            var sum = 0f
            val base = i * factor
            for (k in 0 until factor) sum += input[base + k]
            out[i] = sum * inv
        }
        return out
    }

    /** 任意比例 nearest resample(质量较差,只在非整数倍 fallback 用) */
    private fun resampleNearest(input: FloatArray, srcRate: Int, dstRate: Int): FloatArray {
        val ratio = srcRate.toDouble() / dstRate
        val n = (input.size / ratio).toInt()
        val out = FloatArray(n)
        for (i in 0 until n) {
            val srcIdx = (i * ratio).toInt().coerceAtMost(input.size - 1)
            out[i] = input[srcIdx]
        }
        return out
    }
}
