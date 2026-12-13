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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * 把回答说出来(CONV-13、第 11 节):手机自己的语音引擎合成到文件,合成时一块一块交出声音,App 自己用 AudioTrack 播。
 *
 * - 只用装在手机上的离线语音;某种语言没有离线语音时,那一句不念(屏幕上照样有字),
 *   并在 [voiceIssues] 里报出来(「对话」页写明缺哪种语言、给「打开语音设置」);语音引擎整个用不了也报。
 * - 一句一个语言:[SpeechLang] 定语言(任何语言;中英夹杂沿用汉字比例 0.3 的规则)。拉丁字母的句子拿不准是哪种、
 *   又没有那种语音时按英文念、不提示;只有表情、符号的不念;只有数字的沿用上一句的语言。
 * - 默认语音引擎换了、或者从语音设置回来,不在念的时候重新连一次引擎(新装的语音有的引擎要重连才列出来)。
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
        // 点了「念」:念不出来就再提示(哪怕之前关掉过)
        resetVoiceNotices()
        val c = SentenceChunker()
        c.finish(text).forEach { say(context, it) }
    }

    // ---- 念不出来的提示(对话页上的卡片) ----

    /** 念不出来的原因:某种语言没有离线语音;或者语音引擎整个用不了(没装、起不来) */
    sealed interface VoiceIssue {
        val atMs: Long
        /** [lang]:语言代码(BCP-47,如 zh、de、yue) */
        data class MissingVoice(val lang: String, override val atMs: Long) : VoiceIssue
        data class NoEngine(override val atMs: Long) : VoiceIssue
    }

    private fun VoiceIssue.key(): String = when (this) { is VoiceIssue.MissingVoice -> "lang:$lang"; is VoiceIssue.NoEngine -> "engine" }

    private val _voiceIssues = MutableStateFlow<List<VoiceIssue>>(emptyList())
    /** 现在要提示的(每种缺的语言一条;关掉的不在里面,直到 [resetVoiceNotices]) */
    val voiceIssues: StateFlow<List<VoiceIssue>> = _voiceIssues.asStateFlow()
    private val dismissedIssues = HashSet<String>()

    private fun report(issue: VoiceIssue) {
        synchronized(dismissedIssues) {
            val k = issue.key()
            if (k in dismissedIssues || _voiceIssues.value.any { it.key() == k }) return
            _voiceIssues.value = _voiceIssues.value + issue
        }
    }

    /** 这种语言念出来了(或引擎起来了):它的提示不用再挂着 */
    private fun resolved(key: String) {
        synchronized(dismissedIssues) {
            if (_voiceIssues.value.any { it.key() == key }) _voiceIssues.value = _voiceIssues.value.filterNot { it.key() == key }
        }
    }

    /** 用户关掉了这条提示:这种语言(或引擎)再缺也不提示,直到下一次对话或点「念」 */
    fun dismissVoiceIssue(issue: VoiceIssue) {
        synchronized(dismissedIssues) {
            dismissedIssues += issue.key()
            _voiceIssues.value = _voiceIssues.value.filterNot { it.key() == issue.key() }
        }
    }

    /** 新的对话、点「念」:关掉过的提示可以再出来 */
    fun resetVoiceNotices() { synchronized(dismissedIssues) { dismissedIssues.clear() } }

    /** 语音引擎的包名(起来过才知道),打开它自己的「装语音」页用 */
    @Volatile private var enginePackage: String? = null

    /**
     * 打开装语音的地方:语音引擎自己的「装语音数据」页(知道默认引擎就指定它),不行就系统的「文字转语音」设置,再不行就系统设置。
     * [engineMissing]:引擎整个用不了时直接去「文字转语音」设置(选 / 装引擎)。
     */
    fun openVoiceSettings(context: Context, engineMissing: Boolean = false) {
        // 回来以后重连引擎、重新查有没有这种语音(装好了就能念;缓存在重连和 [recheckVoiceIssues] 里清,不在主线程上等锁)
        val tries = buildList {
            if (!engineMissing) add(android.content.Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply { enginePackage?.let { setPackage(it) } })
            add(android.content.Intent("com.android.settings.TTS_SETTINGS"))
            add(android.content.Intent(android.provider.Settings.ACTION_SETTINGS))
        }
        rebindOnNextUse = true
        for (i in tries) {
            if (context !is android.app.Activity) i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            try { context.startActivity(i); Logger.i(TAG, "打开语音设置: ${i.action}"); return }
            catch (_: android.content.ActivityNotFoundException) {}
            catch (_: SecurityException) { Logger.w(TAG, "打开语音设置被拒: ${i.action}") }
        }
        Logger.w(TAG, "没有能打开的语音设置")
    }

    /**
     * 回到前台时(比如从语音设置回来)再查一遍挂着的提示:装好了的语言、起来了的引擎,提示就收起来。
     * 没有挂着的提示、也没去过语音设置,什么都不做。
     */
    fun recheckVoiceIssues(context: Context) {
        if (_voiceIssues.value.isEmpty() && !rebindOnNextUse) return
        val app = context.applicationContext
        scope.launch {
            synchronized(voiceCache) { voiceCache.clear(); voiceMissAt.clear() }
            val t = engine(app) ?: return@launch
            resolved("engine")
            var back = 0
            for (issue in _voiceIssues.value) {
                if (issue is VoiceIssue.MissingVoice && offlineVoice(t, issue.lang) != null) { resolved(issue.key()); back++ }
            }
            if (back > 0) Logger.i(TAG, "回来后又有了 $back 种语言的离线语音")
        }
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
                    lastLang = null
                    releaseFocus(app)
                    _speaking.value = false
                }
            }
        }
    }

    /** 起引擎、换引擎一次只一个 */
    private val engineLock = Mutex()
    /** 正在用引擎合成一句:这时不重连引擎 */
    @Volatile private var busy = false
    /** 去过语音设置:下次不在念的时候重连一次引擎 */
    @Volatile private var rebindOnNextUse = false

    /** 手机上的语音引擎;[forSpeech]:拿来念一句(拿到就算 [busy],念完由调用的一方放开) */
    private suspend fun engine(app: Context, forSpeech: Boolean = false): TextToSpeech? = engineLock.withLock {
        tts?.let { old ->
            val nowDefault = try { old.defaultEngine } catch (_: Exception) { null }
            val changed = nowDefault != null && nowDefault != enginePackage
            if (busy || !(changed || rebindOnNextUse)) {
                if (forSpeech) busy = true
                return@withLock old
            }
            // 默认引擎换了(比如三星的换成 Google 的)或者从语音设置回来:重连,好用上新装的语音
            Logger.i(TAG, "重连语音引擎(${if (changed) "默认引擎换了" else "从语音设置回来"})")
            try { old.shutdown() } catch (_: Exception) {}
            tts = null
            synchronized(voiceCache) { voiceCache.clear(); voiceMissAt.clear() }
        }
        rebindOnNextUse = false
        val ready = CompletableDeferred<Boolean>()
        val t = TextToSpeech(app) { status -> ready.complete(status == TextToSpeech.SUCCESS) }
        val ok = withTimeoutOrNull(8_000) { ready.await() } ?: false
        if (!ok) {
            val engines = try { t.engines.size } catch (_: Exception) { -1 }
            Logger.w(TAG, "语音引擎起不来(手机上有 $engines 个引擎)")
            try { t.shutdown() } catch (_: Exception) {}
            report(VoiceIssue.NoEngine(System.currentTimeMillis()))
            return@withLock null
        }
        enginePackage = try { t.defaultEngine } catch (_: Exception) { null }
        resolved("engine")
        tts = t
        if (forSpeech) busy = true
        t
    }

    /** 设置页显示:引擎能不能用,装在手机上的离线语音有哪些语言(语言代码,中文、英文在前) */
    data class OfflineVoices(val engineOk: Boolean, val langs: List<String>) {
        fun has(lang: String) = lang in langs
    }

    suspend fun offlineVoices(context: Context): OfflineVoices {
        val t = engine(context.applicationContext) ?: return OfflineVoices(false, emptyList())
        synchronized(voiceCache) { voiceCache.clear(); voiceMissAt.clear() }
        val voices = try { t.voices } catch (_: Exception) { null }.orEmpty()
        val langs = voices.filter(::usable).map { normLang(it.locale.language) }.distinct()
            .sortedWith(compareBy<String> { when (it) { "zh" -> 0; "en" -> 1; else -> 2 } }.thenBy { it })
        return OfflineVoices(true, langs)
    }

    /** 语言代码 → 找到的语音;找不到的记下查的时刻,过一会儿再查(用户可能刚装好) */
    private val voiceCache = HashMap<String, Voice>()
    private val voiceMissAt = HashMap<String, Long>()
    private const val MISS_RECHECK_MS = 15_000L

    /** 对话开始时先把引擎起来、语音选好,第一句不用等这些;关掉过的「缺语音」提示这次对话可以再出来 */
    fun warm(context: Context) {
        val app = context.applicationContext
        resetVoiceNotices()
        scope.launch { engine(app)?.let { t -> for (l in linkedSetOf("zh", "en", normLang(Locale.getDefault().language))) offlineVoice(t, l) } }
    }

    /** 这种语言([lang],语言代码)装在手机上的离线语音里最好的一个;没有返回 null(找到了就记住) */
    fun offlineVoice(t: TextToSpeech, lang: String): Voice? = synchronized(voiceCache) {
        voiceCache[lang]?.let { return@synchronized it }
        val missed = voiceMissAt[lang]
        if (missed != null && System.currentTimeMillis() - missed < MISS_RECHECK_MS) return@synchronized null
        val v = findVoice(t, lang)
        if (v != null) { voiceCache[lang] = v; voiceMissAt.remove(lang) } else voiceMissAt[lang] = System.currentTimeMillis()
        v
    }

    private fun usable(v: Voice): Boolean =
        !v.isNetworkConnectionRequired && TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in (v.features ?: emptySet())

    /** Java 的老语言代码换成现在的(iw → he 等) */
    private fun normLang(l: String): String = when (l) { "iw" -> "he"; "in" -> "id"; "ji" -> "yi"; else -> l }

    private fun findVoice(t: TextToSpeech, lang: String): Voice? {
        val voices = try { t.voices } catch (_: Exception) { null } ?: return null
        val offline = voices.filter(::usable)
        if (lang == "yue") {
            // 粤语:yue 的语音,或者香港 / 澳门的中文语音;都没有就用普通话的
            offline.filter { normLang(it.locale.language) == "yue" || (it.locale.language == "zh" && it.locale.country in setOf("HK", "MO")) }
                .maxByOrNull { it.quality }?.let { return it }
            return findVoice(t, "zh")
        }
        return offline.filter { normLang(it.locale.language) == lang }
            .sortedWith(compareByDescending<Voice> { preferredCountry(it, lang) }.thenByDescending { it.quality }).firstOrNull()
    }

    /** 同一语言里先挑哪个地区的:中文 大陆 > 台湾等 > 香港(香港的多半是粤语);英文 美国 */
    private fun preferredCountry(v: Voice, lang: String): Int = when (lang) {
        "zh" -> when (v.locale.country) { "CN" -> 2; "HK", "MO" -> 0; else -> 1 }
        "en" -> if (v.locale.country == "US") 1 else 0
        else -> 0
    }

    /** 这一串句子里上一句的语言(只有数字的句子沿用它);排着的念完就清掉 */
    @Volatile private var lastLang: String? = null

    private suspend fun speakOne(app: Context, item: Item): Boolean {
        // 只有表情、符号:不念,也不算缺语音
        if (item.text.none { it.isLetterOrDigit() }) return false
        val guess = SpeechLang.guess(item.text)
        val t = engine(app, forSpeech = true) ?: return false
        try {
            return speakWith(app, t, item, guess)
        } finally {
            busy = false
        }
    }

    /** 这一句用哪种语言、哪个语音;不念返回 null(缺语音的提示在这里报) */
    private fun pickVoice(t: TextToSpeech, guess: SpeechLang.Guess?): Pair<String, Voice>? {
        if (guess == null) {
            // 只有数字:沿用上一句的语言,没有上一句就用手机的语言;找不到语音就不念,也不提示
            val lang = lastLang ?: normLang(Locale.getDefault().language)
            val v = offlineVoice(t, lang) ?: run { Logger.d(TAG, "只有数字的一句,没有 $lang 的语音,不念"); return null }
            return lang to v
        }
        offlineVoice(t, guess.lang)?.let { resolved("lang:${guess.lang}"); lastLang = guess.lang; return guess.lang to it }
        if (!guess.sure) {
            // 拉丁字母的句子拿不准是哪种(可能是英文里的人名、地名):有英文语音就按英文念,不提示
            offlineVoice(t, "en")?.let { Logger.d(TAG, "${guess.lang} 拿不准、也没有语音,按 en 念"); lastLang = "en"; return "en" to it }
        }
        // 拿不准的按英文算:提示缺的是英文
        val missing = if (guess.sure) guess.lang else "en"
        Logger.w(TAG, "没有 $missing 的离线语音,这一句不念")
        report(VoiceIssue.MissingVoice(missing, System.currentTimeMillis()))
        return null
    }

    private suspend fun speakWith(app: Context, t: TextToSpeech, item: Item, guess: SpeechLang.Guess?): Boolean {
        val (lang, voice) = pickVoice(t, guess) ?: return false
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
            Logger.d(TAG, "念了一句($lang,${end - start} ms,${if (gotChunks) "边合成边播" else "合成完再播"}," +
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
