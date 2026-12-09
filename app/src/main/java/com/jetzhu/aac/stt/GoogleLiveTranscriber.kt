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
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Google 端侧 SODA 流式实时转写(GMS + API33+ 的 bootstrap/fallback)。
 *
 * 把 live PCM 经 ParcelFileDescriptor pipe 实时喂给系统 [SpeechRecognizer](分段会话),
 * 段结果异步回调 → [onSegment]。仅在 sherpa 模型还没下好时顶上(GMS 设备)。
 *
 * ⚠️ SpeechRecognizer 本是前台单句 API,后台 FGS 连续跑非其设计点 —— 实测若不稳就只当
 * 短时 bootstrap,sherpa 下好即切回(选择逻辑在 RecordingService)。
 */
class GoogleLiveTranscriber(
    context: Context,
    locale: String,
    private val onSegment: (LiveTranscriber.Seg) -> Unit,
    private val onInterim: (String) -> Unit = {},
) : LiveTranscriber {

    private val handler = Handler(Looper.getMainLooper())
    private val pipe = ParcelFileDescriptor.createPipe()
    private val readFd = pipe[0]
    private val writeOut = ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])

    @Volatile private var recognizer: SpeechRecognizer? = null
    @Volatile private var fedSamples = 0L
    @Volatile private var segStartMs = 0L
    private var currentSeg = StringBuilder()
    private val ended = CompletableDeferred<Unit>()
    @Volatile private var writeClosed = false

    init {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
            putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
        }
        handler.post {
            try {
                val sr = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                recognizer = sr
                sr.setRecognitionListener(listener)
                sr.startListening(intent)
                Logger.i(TAG, "Google 流式会话启动 ($locale)")
            } catch (e: Throwable) {
                Logger.e(TAG, "Google 流式启动失败", e)
                if (!ended.isCompleted) ended.complete(Unit)
            }
        }
    }

    private fun curMs(): Long = fedSamples * 1000L / SAMPLE_RATE

    private fun commit() {
        val seg = currentSeg.toString().trim()
        if (seg.isNotEmpty()) {
            onSegment(LiveTranscriber.Seg(seg, segStartMs, curMs(), engine = LiveTranscriber.ENGINE_GOOGLE))
        }
        segStartMs = curMs()
        currentSeg = StringBuilder()
        onInterim("")  // 段定稿 → 清实时行
    }

    private fun textOf(b: Bundle?): String? =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}
        override fun onPartialResults(partialResults: Bundle?) {
            val t = textOf(partialResults)
            if (!t.isNullOrBlank()) { currentSeg = StringBuilder(t.trim()); onInterim(t.trim()) }
        }
        override fun onResults(results: Bundle?) {
            val t = textOf(results)
            if (!t.isNullOrBlank() && t.trim().length >= currentSeg.length) currentSeg = StringBuilder(t.trim())
            commit()
        }
        override fun onSegmentResults(segmentResults: Bundle) {
            val t = textOf(segmentResults)
            if (!t.isNullOrBlank() && t.trim().length >= currentSeg.length) currentSeg = StringBuilder(t.trim())
            commit()
        }
        override fun onEndOfSegmentedSession() {
            commit()
            if (!ended.isCompleted) ended.complete(Unit)
        }
        override fun onError(error: Int) {
            // 分段流里静音段常报错;有文本先收。若是致命错(音频已关)结束会话。
            commit()
            if (writeClosed && !ended.isCompleted) ended.complete(Unit)
            Logger.d(TAG, "Google onError code=$error")
        }
    }

    override fun feed(pcm: FloatArray) {
        if (writeClosed) return
        val bytes = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            for (v in pcm) putShort((v.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
        }.array()
        try {
            writeOut.write(bytes)
        } catch (e: Throwable) {
            Logger.w(TAG, "Google pipe 写入失败(会话可能已止): ${e.message}")
            writeClosed = true
        }
        fedSamples += pcm.size
    }

    override suspend fun finish() {
        writeClosed = true
        try { writeOut.flush(); writeOut.close() } catch (_: Throwable) {}  // 音频结束信号
        withTimeoutOrNull(5_000) { ended.await() }  // 等分段会话收尾
    }

    override fun release() {
        writeClosed = true
        handler.post { try { recognizer?.destroy() } catch (_: Throwable) {}; recognizer = null }
        try { readFd.close() } catch (_: Throwable) {}
    }

    companion object {
        private const val TAG = "GoogleLiveTranscriber"
        private const val SAMPLE_RATE = 16_000

        /** GMS + API33+ 且系统装了端侧识别引擎才可用。 */
        fun isAvailable(context: Context): Boolean =
            Build.VERSION.SDK_INT >= 33 && try {
                SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            } catch (_: Throwable) { false }

        /**
         * 尽力确保某语言的端侧模型已装(没装就请系统下)。异步、不阻塞、不保证成功。
         * 用于把 zh-CN 语音包拉下来(实测 Pixel 默认没装)。
         */
        fun ensureLanguageModel(context: Context, locale: String) {
            if (Build.VERSION.SDK_INT < 33) return
            Handler(Looper.getMainLooper()).post {
                try {
                    val sr = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
                    }
                    sr.triggerModelDownload(intent)
                    Logger.i(TAG, "已请求系统下载端侧语言模型: $locale")
                    // 不立即 destroy,给系统点时间处理请求;5s 后回收
                    Handler(Looper.getMainLooper()).postDelayed({
                        try { sr.destroy() } catch (_: Throwable) {}
                    }, 5_000)
                } catch (e: Throwable) {
                    Logger.w(TAG, "triggerModelDownload($locale) 失败: ${e.message}")
                }
            }
        }
    }
}
