package com.jetzhu.aac.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Step 6 — 实时 PCM 流引擎。
 *
 * 替代 MediaRecorder(黑盒,拿不到 raw PCM)。用 AudioRecord 直接拿
 * float32 mono PCM,broadcast 给多个 consumer:
 * - OpusEncoder:转 16-bit PCM → Opus 编码 → 加密落盘
 * - VadFrameChecker:逐帧 VAD,驱动切片决策
 * - 可能的实时转写 consumer(暂未上)
 *
 * 必需权限:RECORD_AUDIO(在 Service 层早已申请)。
 *
 * @param sampleRate 16kHz(跟 Whisper 一致,无需 resample)
 * @param frameMs 一帧多少毫秒;100 = 1600 samples,合理 IO 节奏
 */
class AudioRecorderEngine(
    private val sampleRate: Int = 16_000,
    private val frameMs: Int = 100,
) : FrameSource {

    private val samplesPerFrame: Int = sampleRate * frameMs / 1000

    private val _frames = MutableSharedFlow<CapturedFrame>(
        replay = 0,
        extraBufferCapacity = 64, // ~6.4s 缓冲;慢 consumer 不会丢正常 case
    )
    override val frames: SharedFlow<CapturedFrame> = _frames.asSharedFlow()

    private var producerJob: Job? = null
    @Volatile private var running = false

    override val isRunning: Boolean get() = running

    override fun start(scope: CoroutineScope) {
        if (producerJob?.isActive == true) {
            Logger.w(TAG, "已经在录,忽略 start")
            return
        }
        running = true
        producerJob = scope.launch(Dispatchers.IO) {
            val minBytes = AudioRecord.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_FLOAT,
            )
            if (minBytes <= 0) {
                Logger.e(TAG, "getMinBufferSize 返回 $minBytes")
                running = false
                return@launch
            }
            val bytesPerFrame = samplesPerFrame * 4
            val bufferSizeBytes = maxOf(minBytes * 2, bytesPerFrame * 4)

            @SuppressLint("MissingPermission") // 权限在 UI 层申请
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_FLOAT,
                bufferSizeBytes,
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                Logger.e(TAG, "AudioRecord init 失败,state=${rec.state}")
                try { rec.release() } catch (_: Exception) {}
                running = false
                return@launch
            }
            try {
                rec.startRecording()
                Logger.i(
                    TAG,
                    "AudioRecord 启动 sr=$sampleRate frame=${frameMs}ms minBytes=$minBytes bufBytes=$bufferSizeBytes"
                )
                val buf = FloatArray(samplesPerFrame)
                var framesEmitted = 0L
                while (isActive) {
                    val n = rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                    when {
                        n == AudioRecord.ERROR_INVALID_OPERATION ||
                            n == AudioRecord.ERROR_BAD_VALUE ||
                            n == AudioRecord.ERROR_DEAD_OBJECT -> {
                            Logger.w(TAG, "AudioRecord.read error=$n,退出")
                            break
                        }
                        n > 0 -> {
                            // 这一帧第一个样本的时刻:读完的这一刻往前推这一帧的长度
                            val at = System.currentTimeMillis() - n * 1000L / sampleRate
                            // 模拟器测试插进来的声音顶替这一帧(真机上没有)
                            val injected = InjectedAudio.take(n)
                            val emit = injected ?: if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                            CaptureStats.captured.incrementAndGet()
                            // tryEmit 在 buffer 满时丢弃(consumer 慢);正常不应发生
                            if (!_frames.tryEmit(CapturedFrame(emit, at))) {
                                if (injected != null) InjectedAudio.putBack(injected)
                                CaptureStats.sourceDropped.incrementAndGet()
                                Logger.w(TAG, "Frame buffer 满,丢一帧")
                            }
                            framesEmitted++
                            if (framesEmitted % 600 == 0L) {
                                // 每分钟一次心跳
                                Logger.d(TAG, "已 emit ${framesEmitted} 帧 (${framesEmitted * frameMs / 1000}s)")
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                Logger.e(TAG, "AudioRecord 循环异常", e)
            } finally {
                try { rec.stop() } catch (_: Exception) {}
                try { rec.release() } catch (_: Exception) {}
                running = false
                Logger.i(TAG, "AudioRecord 停止")
            }
        }
    }

    override fun stop() {
        producerJob?.cancel()
        producerJob = null
        running = false
    }

    companion object {
        private const val TAG = "AudioRecorderEngine"
    }
}
