package com.jetzhu.aac.converse

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.stt.LangText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * 把回答说出来(CONV-13、第 11 节):手机自己的语音引擎合成到文件,合成时一块一块交出声音,App 自己用 AudioTrack 播。
 *
 * - 只用装在手机上的离线语音;某种语言没有离线语音时,那一句不念(屏幕上照样有字)。
 * - 一句一个语言:按汉字比例定用中文还是英文的语音。
 * - 播放时申请短暂的音频焦点(别的声音压低);焦点被拿走就停。
 * - **AAC 出声时识别那一份换成静音**([gate],第 8.2 节):从第一块声音交给 AudioTrack 起,到最后一个样本播完再过 0.3 秒。
 *   起止时刻是 App 自己播放的时刻,不用猜。
 * - 合成出来的声音不存、不同步:临时文件在私有缓存里,这一句播完就删。
 *
 * 日志里只有句数、用时、语言,没有文字。
 */
object SpeechOut {
    private const val TAG = "SpeechOut"
    /** 喇叭的尾音和房间的回响(要调) */
    private const val TAIL_MS = 300L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Item>(Channel.UNLIMITED)
    private var worker: Job? = null
    private val pending = AtomicInteger(0)
    private val generation = AtomicInteger(0)

    private val _speaking = MutableStateFlow(false)
    /** 有没有在念(或者还有排着的句子) */
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()

    /** [onPlayed]:这一句真的出声了(开始、结束时刻,念完了没有);没出声(没语音、被扔掉)不调 */
    private class Item(val text: String, val gen: Int, val done: CompletableDeferred<Boolean>?, val onPlayed: ((Long, Long, Boolean) -> Unit)? = null)

    // ---- 回声闸(HalfDuplexGate) ----
    @Volatile private var playingSince = 0L      // 正在播的那一句的开始时刻;0 = 没在播
    private val recent = ArrayDeque<LongArray>()  // 最近播过的 [开始, 结束]

    /** 回声消除开着(C7):AAC 出声时识别照常,吃消过回声的那一份;闸不关 */
    @Volatile var echoCancelling = false

    /** 这一帧(采集时刻 [atMs])是不是在 AAC 出声的时候(回声消除开着、或者声音进耳机时不关闸) */
    fun gated(atMs: Long): Boolean = !echoCancelling && !OutputRoute.private && playing(atMs)

    /** 正在念的这一句是什么时候开始出声的;没在念 = 0 */
    fun sentenceStartedAt(): Long = playingSince

    /** 这一刻 AAC 在不在出声(加尾音) */
    fun playing(atMs: Long): Boolean {
        val since = playingSince
        if (since != 0L && atMs >= since - 100) return true
        synchronized(recent) { for (r in recent) if (atMs >= r[0] - 100 && atMs <= r[1] + TAIL_MS) return true }
        return false
    }

    init { com.jetzhu.aac.audio.ConversationFeed.playbackGate = ::gated }

    private val recentText = ArrayDeque<Triple<Long, Long, String>>()

    private fun played(start: Long, end: Long, text: String) {
        synchronized(recent) {
            recent.addLast(longArrayOf(start, end))
            while (recent.size > 20) recent.removeFirst()
            recentText.addLast(Triple(start, end, text))
            while (recentText.size > 20) recentText.removeFirst()
        }
    }

    /** [from]..[to] 前后各放宽 1 秒内 AAC 念过的话(文字过滤用,第 8.4 节);正在念的那句也算 */
    fun spokenAround(from: Long, to: Long): List<String> = synchronized(recent) {
        val out = recentText.filter { it.first <= to + 1_000 && it.second >= from - 1_000 }.map { it.third }.toMutableList()
        nowSaying?.let { if (playingSince != 0L && playingSince <= to + 1_000) out += it }
        out
    }

    @Volatile private var nowSaying: String? = null

    /** 最后一句播完(加尾音)的时刻;没播过 = 0 */
    fun lastEndMs(): Long = synchronized(recent) { recent.lastOrNull()?.get(1)?.plus(TAIL_MS) ?: 0L }

    /** 排上一句;返回的结果在念完(true)或者没念(false)时给出 */
    fun say(context: Context, sentence: String, onPlayed: ((startMs: Long, endMs: Long, completed: Boolean) -> Unit)? = null): CompletableDeferred<Boolean> {
        val done = CompletableDeferred<Boolean>()
        if (sentence.isBlank()) { done.complete(false); return done }
        ensureWorker(context.applicationContext)
        pending.incrementAndGet()
        _speaking.value = true
        queue.trySend(Item(sentence, generation.get(), done, onPlayed))
        return done
    }

    /** 把一整段念出来(「念」按钮):切句、去掉出处编号 */
    fun sayAll(context: Context, text: String) {
        stop()
        val c = SentenceChunker()
        c.finish(text).forEach { say(context, it) }
    }

    /** 立刻安静:停掉正在播的、扔掉排着的 */
    fun stop() {
        generation.incrementAndGet()
        current?.let { try { it.pause(); it.flush() } catch (_: Exception) {} }
        try { tts?.stop() } catch (_: Exception) {}
    }

    /** 等到念完(排着的都念完或者被停掉) */
    suspend fun awaitIdle() { while (_speaking.value) delay(50) }

    // ---- 合成和播放 ----
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var current: AudioTrack? = null
    private var focus: AudioFocusRequest? = null

    private fun ensureWorker(app: Context) {
        // 拔耳机就停(「念」按钮念的也一样)
        try { OutputRoute.init(app) } catch (e: Exception) { Logger.w(TAG, "看出声设备出错: ${e.javaClass.simpleName}") }
        if (worker?.isActive == true) return
        worker = scope.launch {
            for (item in queue) {
                val ok = if (item.gen != generation.get()) false else try { speakOne(app, item) } catch (e: Exception) {
                    Logger.w(TAG, "念一句出错: ${e.javaClass.simpleName}"); false
                }
                item.done?.complete(ok)
                if (pending.decrementAndGet() == 0) {
                    releaseFocus(app)
                    _speaking.value = false
                }
            }
        }
    }

    private suspend fun engine(app: Context): TextToSpeech? {
        tts?.let { return it }
        val ready = CompletableDeferred<Boolean>()
        val t = TextToSpeech(app) { status -> ready.complete(status == TextToSpeech.SUCCESS) }
        val ok = withTimeoutOrNull(8_000) { ready.await() } ?: false
        if (!ok) { Logger.w(TAG, "语音引擎起不来"); try { t.shutdown() } catch (_: Exception) {}; return null }
        tts = t
        return t
    }

    /** 手机上有没有中文、英文的离线语音(设置页显示);引擎起不来时 null */
    suspend fun offlineVoices(context: Context): Pair<Boolean, Boolean>? {
        val t = engine(context.applicationContext) ?: return null
        synchronized(voiceCache) { voiceCache.clear() }
        return (offlineVoice(t, true) != null) to (offlineVoice(t, false) != null)
    }

    private val voiceCache = HashMap<Boolean, Voice?>()

    /** 对话开始时先把引擎起来、语音选好,第一句不用等这些 */
    fun warm(context: Context) {
        val app = context.applicationContext
        scope.launch { engine(app)?.let { t -> offlineVoice(t, true); offlineVoice(t, false) } }
    }

    /** 这种语言装在手机上的离线语音里最好的一个;没有返回 null(查一次就记住) */
    fun offlineVoice(t: TextToSpeech, chinese: Boolean): Voice? = synchronized(voiceCache) {
        voiceCache.getOrPut(chinese) { findVoice(t, chinese) }
    }

    private fun findVoice(t: TextToSpeech, chinese: Boolean): Voice? {
        val lang = if (chinese) "zh" else "en"
        val voices = try { t.voices } catch (_: Exception) { null } ?: return null
        return voices.filter {
            it.locale.language == lang && !it.isNetworkConnectionRequired &&
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in (it.features ?: emptySet())
        }.sortedWith(compareByDescending<Voice> { preferredCountry(it, chinese) }.thenByDescending { it.quality }).firstOrNull()
    }

    private fun preferredCountry(v: Voice, chinese: Boolean): Int =
        if (chinese) (if (v.locale.country == "CN") 1 else 0) else (if (v.locale.country == "US") 1 else 0)

    private suspend fun speakOne(app: Context, item: Item): Boolean {
        val t = engine(app) ?: return false
        val chinese = LangText.chineseCharRatio(item.text) >= 0.3f
        val voice = offlineVoice(t, chinese)
        if (voice == null) { Logger.w(TAG, "没有${if (chinese) "中文" else "英文"}的离线语音,这一句不念"); return false }
        if (t.voice != voice) t.voice = voice
        t.setSpeechRate(ApiKeyStore.getConvSpeechRate(app))

        val file = File(app.cacheDir, "tts-out.wav").also { it.delete() }
        val id = "aac-${System.nanoTime()}"
        val chunks = Channel<ByteArray>(Channel.UNLIMITED)
        val format = CompletableDeferred<Int>()   // 采样率
        var gotChunks = false
        val finished = CompletableDeferred<Boolean>()
        t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onBeginSynthesis(utteranceId: String?, sampleRateInHz: Int, audioFormat: Int, channelCount: Int) {
                if (utteranceId == id) format.complete(if (audioFormat == AudioFormat.ENCODING_PCM_16BIT && channelCount == 1) sampleRateInHz else -1)
            }
            override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) {
                if (utteranceId == id && audio != null) { gotChunks = true; chunks.trySend(audio) }
            }
            override fun onDone(utteranceId: String?) { if (utteranceId == id) { chunks.close(); finished.complete(true) } }
            @Deprecated("deprecated") override fun onError(utteranceId: String?) { if (utteranceId == id) { chunks.close(); finished.complete(false) } }
            override fun onError(utteranceId: String?, errorCode: Int) { if (utteranceId == id) { chunks.close(); finished.complete(false) } }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { if (utteranceId == id) { chunks.close(); finished.complete(false) } }
        })
        val submitted = System.currentTimeMillis()
        if (t.synthesizeToFile(item.text, Bundle(), file, id) != TextToSpeech.SUCCESS) { Logger.w(TAG, "合成提交失败"); return false }
        try {
            val sr = withTimeoutOrNull(10_000) { format.await() } ?: run { Logger.w(TAG, "合成没开始"); return false }
            val gen = item.gen
            var track: AudioTrack? = null
            var frames = 0L
            var start = 0L
            fun write(bytes: ByteArray, rate: Int) {
                if (generation.get() != gen) return
                val tr = track ?: newTrack(app, rate).also {
                    track = it; current = it; it.play(); start = System.currentTimeMillis(); playingSince = start
                    nowSaying = item.text
                    PlaybackTap.begin(it, start)
                }
                // 先记参考再写:写会阻塞到缓冲有空,那时前面的样本已经在出声
                PlaybackTap.append(tr, bytes)
                tr.write(bytes, 0, bytes.size)
                frames += bytes.size / 2
            }
            if (sr > 0) for (b in chunks) write(b, sr)
            val ok = finished.await()
            if (!gotChunks && ok && generation.get() == gen) {
                // 这个引擎合成到文件时不给块:等整句合成完,读文件播
                com.jetzhu.aac.stt.SttBenchmark.parseWavPcm16(file)?.let { (bytes, rate) -> write(bytes, rate) }
            }
            val tr = track ?: return false
            val rate = tr.sampleRate
            // 等到最后一个样本播完(或者被停掉)
            while (generation.get() == gen && tr.playbackHeadPosition < frames && System.currentTimeMillis() - start < frames * 1000 / rate + 2_000) {
                PlaybackTap.refresh(tr)
                delay(20)
            }
            val end = System.currentTimeMillis()
            PlaybackTap.end(tr)
            playingSince = 0L
            nowSaying = null
            played(start, end, item.text)
            try { tr.stop() } catch (_: Exception) {}
            tr.release()
            if (current === tr) current = null
            val stopped = generation.get() != gen
            try { item.onPlayed?.invoke(start, end, !stopped) } catch (_: Exception) {}
            Logger.d(TAG, "念了一句(${if (chinese) "中文" else "英文"},${end - start} ms,${if (gotChunks) "边合成边播" else "合成完再播"}," +
                "提交到出声 ${start - submitted} ms${if (stopped) ",被停了" else ""})")
            return !stopped
        } finally {
            playingSince = 0L
            nowSaying = null
            file.delete()
        }
    }

    private fun newTrack(app: Context, rate: Int): AudioTrack {
        requestFocus(app)
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        val fmt = AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(fmt)
            .setBufferSizeInBytes(maxOf(min, rate)).setTransferMode(AudioTrack.MODE_STREAM).build()
    }

    private fun requestFocus(app: Context) {
        if (focus != null) return
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    Logger.i(TAG, "音频焦点被拿走,停下")
                    stop()
                }
            }.build()
        am.requestAudioFocus(req)
        focus = req
    }

    private fun releaseFocus(app: Context) {
        val f = focus ?: return
        (app.getSystemService(Context.AUDIO_SERVICE) as AudioManager).abandonAudioFocusRequest(f)
        focus = null
    }
}
