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
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * Google 端侧 SODA 流式实时转写(GMS + API33+ 的 bootstrap/fallback)。
 *
 * 把 live PCM 经 ParcelFileDescriptor pipe 实时喂给系统 [SpeechRecognizer](分段会话),
 * 段结果异步回调 → [onSegment]。仅在 sherpa 模型还没下好时顶上(GMS 设备)。
 *
 * ⚠️ SpeechRecognizer 本是前台单句 API,后台 FGS 连续跑非其设计点 —— 实测若不稳就只当
 * 短时 bootstrap,sherpa 下好即切回(选择逻辑在 RecordingService)。
 *
 * 2026-12-17 奶奶的 Pixel 6a(Android 16):跑了 3 小时 43 分后识别器不再读 pipe,阻塞的 write 卡死了转写协程,
 * 暂停 / 停录一直等它。现在 pipe 写端设成非阻塞,写不进去先攒一点、攒满了丢([PcmPipeFeeder]),
 * [feed] 永远不等;会话死没死由 [deadReason] 报(pipe 没人读 / 会话结束 / 致命错误 / 很久没回调),录音服务另起一路。
 */
class GoogleLiveTranscriber(
    private val context: Context,
    private val locale: String,
    private val onSegment: (LiveTranscriber.Seg) -> Unit,
    private val onInterim: (String) -> Unit = {},
) : LiveTranscriber {

    private val handler = Handler(Looper.getMainLooper())
    private val pipe = ParcelFileDescriptor.createPipe()
    private val readFd = pipe[0]
    private val writeFd = pipe[1]
    /** 往 pipe 写的那一头(非阻塞);设不成非阻塞时为 null:宁可不转也不能让 write 卡住 */
    private val feeder: PcmPipeFeeder? = try {
        val fd = writeFd.fileDescriptor
        val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
        Os.fcntlInt(fd, OsConstants.F_SETFL, flags or OsConstants.O_NONBLOCK)
        PcmPipeFeeder(FdSink(writeFd))
    } catch (e: Throwable) {
        Logger.e(TAG, "pipe 写端设不成非阻塞,这一路不转", e)
        try { writeFd.close() } catch (_: Throwable) {}
        null
    }

    @Volatile private var recognizer: SpeechRecognizer? = null
    @Volatile private var fedSamples = 0L
    @Volatile private var segStartMs = 0L
    private var currentSeg = StringBuilder()
    private val ended = CompletableDeferred<Unit>()
    @Volatile private var writeClosed = false

    // ---- 会话健康(给 deadReason):只记时刻和计数 ----
    private val startedAtMs = System.currentTimeMillis()
    @Volatile private var lastCallbackAtMs = 0L
    /** 第一次收到正常回调(不是 onError)的时刻;0 = 识别器还没真正起来 */
    @Volatile private var readyAtMs = 0L
    /** 刚起时撞上上一路、原地重开过几次(只在主线程上动) */
    private var earlyRetries = 0
    @Volatile private var sessionEnded = false
    @Volatile private var fatalError: Int? = null
    @Volatile private var startFailed = false
    @Volatile private var dropLogged = false
    @Volatile private var deadLogged = false

    private val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, SAMPLE_RATE)
        putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
        putExtra(RecognizerIntent.EXTRA_SEGMENTED_SESSION, RecognizerIntent.EXTRA_AUDIO_SOURCE)
    }

    /** 刚起时撞上上一路(见 [GoogleSessionHealth.isRetryableAtStart]):等一下原地重开 */
    private val retryStart = Runnable { startRecognizer() }

    init {
        handler.post { startRecognizer() }
    }

    /** 主线程上:(重新)建识别器、开始听同一个 pipe。重开时先销毁上一个 */
    private fun startRecognizer() {
        if (writeClosed) return
        try {
            recognizer?.let { old -> try { old.destroy() } catch (_: Throwable) {} }
            recognizer = null
            val sr = SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            recognizer = sr
            sr.setRecognitionListener(listener)
            sr.startListening(intent)
            Logger.i(TAG, "Google 流式会话启动 ($locale)${if (earlyRetries > 0) ",重开第 $earlyRetries 次" else ""}")
        } catch (e: Throwable) {
            Logger.e(TAG, "Google 流式启动失败", e)
            startFailed = true
            if (!ended.isCompleted) ended.complete(Unit)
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

    /** 收到任何回调 = 识别器还活着 */
    private fun alive() { lastCallbackAtMs = System.currentTimeMillis() }

    /** 正常回调(不是 onError)= 识别器真起来了:从这一刻起才算"pipe 没人读"(见 [GoogleSessionHealth.START_GRACE_MS]) */
    private fun ready() {
        val now = System.currentTimeMillis()
        lastCallbackAtMs = now
        if (readyAtMs == 0L) readyAtMs = now
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { ready() }
        override fun onBeginningOfSpeech() { ready() }
        override fun onRmsChanged(rmsdB: Float) { ready() }
        override fun onBufferReceived(buffer: ByteArray?) { ready() }
        override fun onEndOfSpeech() { ready() }
        override fun onEvent(eventType: Int, params: Bundle?) { ready() }
        override fun onPartialResults(partialResults: Bundle?) {
            ready()
            val t = textOf(partialResults)
            if (!t.isNullOrBlank()) { currentSeg = StringBuilder(t.trim()); onInterim(t.trim()) }
        }
        override fun onResults(results: Bundle?) {
            ready()
            val t = textOf(results)
            if (!t.isNullOrBlank() && t.trim().length >= currentSeg.length) currentSeg = StringBuilder(t.trim())
            commit()
        }
        override fun onSegmentResults(segmentResults: Bundle) {
            ready()
            val t = textOf(segmentResults)
            if (!t.isNullOrBlank() && t.trim().length >= currentSeg.length) currentSeg = StringBuilder(t.trim())
            commit()
        }
        override fun onEndOfSegmentedSession() {
            alive()
            commit()
            sessionEnded = true
            if (!writeClosed) Logger.w(TAG, "Google 分段会话自己结束了(活了 ${aliveSec()}s)")
            if (!ended.isCompleted) ended.complete(Unit)
        }
        override fun onError(error: Int) {
            alive()
            // 分段流里静音段常报错;有文本先收。若是致命错(音频已关)结束会话。
            commit()
            if (writeClosed && !ended.isCompleted) ended.complete(Unit)
            val since = System.currentTimeMillis() - startedAtMs
            if (!writeClosed && earlyRetries < MAX_EARLY_RETRIES && GoogleSessionHealth.isRetryableAtStart(error, since, readyAtMs != 0L)) {
                earlyRetries++
                Logger.w(TAG, "Google 刚起 ${since}ms 就报 code=$error(多半是上一路还没在识别服务里收拾完),${EARLY_RETRY_DELAY_MS}ms 后原地重开,不算死")
                handler.removeCallbacks(retryStart)
                handler.postDelayed(retryStart, EARLY_RETRY_DELAY_MS)
                return
            }
            if (GoogleSessionHealth.isFatalError(error) && fatalError == null) {
                fatalError = error
                if (!writeClosed) Logger.w(TAG, "Google 致命错误 code=$error(活了 ${aliveSec()}s)")
            } else {
                Logger.d(TAG, "Google onError code=$error")
            }
        }
    }

    private fun aliveSec(): Long = (System.currentTimeMillis() - startedAtMs) / 1000

    /** 不等:写不进去的先攒着,攒满了丢(见 [PcmPipeFeeder])。识别器不读了也不会卡在这里 */
    override fun feed(pcm: FloatArray) {
        val f = feeder
        if (!writeClosed && f != null) {
            val ok = f.offer(PcmPipeFeeder.pcm16le(pcm), System.currentTimeMillis())
            if (!ok && !dropLogged) {
                dropLogged = true
                Logger.w(TAG, if (f.isBroken) "Google pipe 写端断了(会话可能已止),已写 ${f.writtenBytes}B"
                    else "Google 识别器读得跟不上 / 不读了,开始丢音频(已写 ${f.writtenBytes}B,攒着 ${f.pendingBytes}B)")
            }
        }
        fedSamples += pcm.size
    }

    override fun deadReason(nowMs: Long): String? {
        if (writeClosed) return null   // 在收尾,不算
        val reason = judge(nowMs)
        if (reason != null && !deadLogged) {
            deadLogged = true
            val f = feeder
            Logger.w(TAG, "Google 会话判死: $reason(活了 ${aliveSec()}s,已写 ${f?.writtenBytes ?: 0}B,丢 ${f?.droppedBytes ?: 0}B)")
        }
        return reason
    }

    private fun judge(nowMs: Long): String? {
        val f = feeder
        return GoogleSessionHealth.deadReason(
            nowMs = nowMs,
            startedAtMs = startedAtMs,
            lastCallbackAtMs = lastCallbackAtMs,
            pipeStalledMs = f?.stalledMs(nowMs) ?: 0L,
            ended = sessionEnded,
            fatalError = fatalError,
            pipeBroken = f == null || f.isBroken,
            startFailed = startFailed,
            readyAtMs = readyAtMs,
        )
    }

    override suspend fun finish() {
        // 已经知道它死了(不读 pipe / 报了致命错):不会再有 onEndOfSegmentedSession,不白等那 3 秒
        // (另起一路时新的那一路在等这里,等的这会儿积下的音频要一下子灌进新的 pipe)
        val deadAlready = !writeClosed && judge(System.currentTimeMillis()) != null
        writeClosed = true
        handler.removeCallbacks(retryStart)
        feeder?.close()   // 音频结束信号;非阻塞,不会卡
        if (!deadAlready) withTimeoutOrNull(FINISH_WAIT_MS) { ended.await() }  // 等分段会话收尾,最多等一会儿
        logSummary(if (deadAlready) "finish,已死不等" else "finish")
    }

    /** 自己只等 [FINISH_WAIT_MS],再留一点余量 */
    override val finishTimeoutMs: Long get() = FINISH_WAIT_MS + 1_000L

    /** 马上返回:关两头的 fd(写端关了,对方读到结尾),识别器在主线程上销毁 */
    override fun release() {
        writeClosed = true
        handler.removeCallbacks(retryStart)
        feeder?.close()
        handler.post { try { recognizer?.destroy() } catch (_: Throwable) {}; recognizer = null }
        try { readFd.close() } catch (_: Throwable) {}
    }

    private fun logSummary(why: String) {
        val f = feeder ?: return
        Logger.i(TAG, "Google 会话收尾($why): 活了 ${aliveSec()}s,已写 ${f.writtenBytes}B,丢 ${f.droppedBytes}B(${f.droppedChunks} 块)")
    }

    /** O_NONBLOCK 的 pipe 写端:写不进去(EAGAIN)返回 0,对方关了(EPIPE)等抛 IOException */
    private class FdSink(private val pfd: ParcelFileDescriptor) : NonBlockingSink {
        override fun write(buf: ByteArray, off: Int, len: Int): Int = try {
            Os.write(pfd.fileDescriptor, buf, off, len)
        } catch (e: ErrnoException) {
            if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) 0
            else throw IOException("pipe write errno=${e.errno}")
        } catch (e: java.io.InterruptedIOException) {
            0
        }

        override fun close() { try { pfd.close() } catch (_: Throwable) {} }
    }

    companion object {
        private const val TAG = "GoogleLiveTranscriber"
        private const val SAMPLE_RATE = 16_000
        /** 收尾时等分段会话结束最多多久(录音服务那边还有总的时限) */
        private const val FINISH_WAIT_MS = 3_000L
        /** 刚起时撞上上一路,原地重开前等多久、最多重开几次 */
        private const val EARLY_RETRY_DELAY_MS = 1_000L
        private const val MAX_EARLY_RETRIES = 2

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
