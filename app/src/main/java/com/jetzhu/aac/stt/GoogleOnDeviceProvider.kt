package com.jetzhu.aac.stt

import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.concurrent.thread

/**
 * Google 端侧 STT 实现(SODA / RNN-T,通过平台 [SpeechRecognizer])。
 *
 * 探针(SttTester.runGoogleOnDeviceProbe)实测 Pixel 6a:可用 + 支持 EXTRA_AUDIO_SOURCE
 * 喂存好的 PCM + 质量远高于 Whisper base。本类把它包进 [SttProvider],可当主模型。
 *
 * **可用性约束(由 device-capability 选主时把关,见 ADR-011):**
 * - 仅 API 33+;且 [SpeechRecognizer.isOnDeviceRecognitionAvailable] = true(需 GMS + 语言包)。
 * - 华为(无 GMS)/ 低配 / 旧系统上不可用 → fallback 到 sherpa-onnx。
 *
 * **实现要点:**
 * - SpeechRecognizer 必须在带 Looper 的线程(主线程)创建 + 调度,回调也在主线程。
 * - 用 **segmented session**(API 33):喂整段 PCM,识别器自动按句切,逐段回 onSegmentResults,
 *   全部处理完回 onEndOfSegmentedSession → 我们据此 complete。比经典单句模式适合转长切片。
 * - 喂音频走 ParcelFileDescriptor pipe:写端后台线程写 16-bit PCM,写完关闭 = 音频结束。
 *
 * 时间戳:平台 API 不给词级时间,整段输出合成一个 [SttSegment](startMs=0..音频时长),
 * 跟 Qwen 一样是切片级粒度,Scheduler 再加 batch.startMs 偏移。
 */
class GoogleOnDeviceProvider(
    private val appContext: Context,
) : SttProvider {

    override val name: String = "google-ondevice"
    override val isOffline: Boolean = true
    override val supportedLanguages: List<String> = listOf("en", "zh", "auto")
    /** 端侧识别器按所给 locale 工作;我们当它自带语言处理(AUTO 传设备/主语言)。 */
    override val handlesAutoLanguage: Boolean = true

    override suspend fun initialize(): AacResult<Unit> {
        if (Build.VERSION.SDK_INT < 33) {
            return AacResult.Failure(AacError.SttError("Google 端侧 STT 需 API 33+,当前 ${Build.VERSION.SDK_INT}"))
        }
        val available = withContext(Dispatchers.Main) {
            SpeechRecognizer.isOnDeviceRecognitionAvailable(appContext)
        }
        return if (available) {
            Logger.i(TAG, "Google 端侧识别器可用")
            AacResult.Success(Unit)
        } else {
            AacResult.Failure(AacError.SttError("本机无 Google 端侧识别引擎(无 GMS / 未装语言包)"))
        }
    }

    override suspend fun transcribePcm(
        samples: FloatArray,
        languageHint: String,
    ): AacResult<List<SttSegment>> {
        if (samples.isEmpty()) return AacResult.Success(emptyList())
        val locale = when (languageHint.lowercase()) {
            "zh" -> "zh-CN"
            "en" -> "en-US"
            "auto", "" -> "en-US" // 主语言英文;真多语言由 sherpa/Qwen 兜
            else -> languageHint
        }
        val durationMs = samples.size * 1000L / SAMPLE_RATE

        // PCM float → 16-bit LE 字节
        val pcmBytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (v in samples) putShort((v.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        }.array()

        val result = CompletableDeferred<AacResult<List<SttSegment>>>()
        val segments = StringBuilder()
        val t0 = System.currentTimeMillis()

        withContext(Dispatchers.Main) {
            val recognizer = try {
                SpeechRecognizer.createOnDeviceSpeechRecognizer(appContext)
            } catch (e: Throwable) {
                result.complete(AacResult.Failure(AacError.SttError("createOnDeviceSpeechRecognizer 失败: ${e.message}", e)))
                return@withContext
            }

            val pipe = ParcelFileDescriptor.createPipe()
            val readFd = pipe[0]
            val writeFd = pipe[1]

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
                putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
                putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                // 分段会话:喂整段音频,逐句回 onSegmentResults,结束回 onEndOfSegmentedSession
                putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
            }

            fun finish(res: AacResult<List<SttSegment>>) {
                if (!result.isCompleted) result.complete(res)
                try { recognizer.destroy() } catch (_: Throwable) {}
            }

            recognizer.setRecognitionListener(object : RecognitionListener {
                // 每段先靠 partial 累积出完整文本(段 final 常被截短,partial 才全),
                // 段边界(onSegmentResults / 下一次 onBeginningOfSpeech)把当前段 partial 提交。
                var currentSegment = StringBuilder()

                // 每段结束(onSegmentResults)提交其 final;final 与该段最后 partial 取更长者。
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onEvent(eventType: Int, params: Bundle?) {}

                override fun onPartialResults(partialResults: Bundle?) {
                    val txt = textOf(partialResults)
                    if (!txt.isNullOrBlank()) currentSegment = StringBuilder(txt.trim())
                }
                override fun onResults(results: Bundle?) {
                    val txt = textOf(results)
                    if (!txt.isNullOrBlank() && txt.trim().length >= currentSegment.length) {
                        currentSegment = StringBuilder(txt.trim())
                    }
                    commitSegment()
                }
                override fun onSegmentResults(segmentResults: Bundle) {
                    val txt = textOf(segmentResults)
                    if (!txt.isNullOrBlank() && txt.trim().length >= currentSegment.length) {
                        currentSegment = StringBuilder(txt.trim())
                    }
                    commitSegment()
                }
                override fun onEndOfSegmentedSession() {
                    commitSegment()
                    val text = segments.toString().trim()
                    val rtf = (System.currentTimeMillis() - t0).toFloat() / durationMs.coerceAtLeast(1)
                    Logger.i(TAG, "分段会话结束: \"${text.take(100)}\" (${durationMs}ms 音频, RTF=${"%.2f".format(rtf)})")
                    finish(AacResult.Success(
                        if (text.isEmpty()) emptyList()
                        else listOf(SttSegment(text = text, startMs = 0L, endMs = durationMs, language = locale.substringBefore('-')))
                    ))
                }
                override fun onError(error: Int) {
                    commitSegment()
                    val text = segments.toString().trim()
                    Logger.w(TAG, "onError code=$error,已累积文本=${text.length}字 → ${if (text.isEmpty()) "空结果" else "按成功收尾"}")
                    finish(AacResult.Success(
                        if (text.isEmpty()) emptyList()
                        else listOf(SttSegment(text = text, startMs = 0L, endMs = durationMs, language = locale.substringBefore('-')))
                    ))
                }

                private fun commitSegment() {
                    val seg = currentSegment.toString().trim()
                    if (seg.isNotEmpty()) {
                        if (segments.isNotEmpty()) segments.append(' ')
                        segments.append(seg)
                    }
                    currentSegment = StringBuilder()
                }
                private fun textOf(b: Bundle?): String? =
                    b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            })

            // 后台线程写 PCM,**按 ~实时速率喂**(关键):端侧识别器消费实时流,
            // 一次性灌满 pipe 会丢帧(实测整段灌入只转出零碎片段)。按 100ms 一块、
            // 略快于实时(80ms 间隔留点余量)分块写,识别器才能完整跟上。写完关闭 = 音频结束。
            thread(name = "google-stt-feed") {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { os ->
                        val chunk = SAMPLE_RATE / 10 * 2  // 100ms @ 16k 16-bit mono = 3200B
                        var off = 0
                        while (off < pcmBytes.size) {
                            val n = minOf(chunk, pcmBytes.size - off)
                            os.write(pcmBytes, off, n)
                            os.flush()
                            off += n
                            Thread.sleep(FEED_CHUNK_PACING_MS)
                        }
                    }
                } catch (e: Throwable) {
                    Logger.w(TAG, "写 PCM 到 pipe 失败", e)
                }
            }

            recognizer.startListening(intent)
        }

        return result.await()
    }

    override suspend fun release() {
        // 每次 transcribePcm 自建 + destroy 识别器,这里无常驻资源。
    }

    companion object {
        private const val TAG = "GoogleOnDeviceProvider"
        private const val SAMPLE_RATE = 16_000
        /** 每 100ms 音频块之间的间隔。略 < 100ms = 略快于实时,既不丢帧也不过慢。 */
        private const val FEED_CHUNK_PACING_MS = 80L
    }
}
