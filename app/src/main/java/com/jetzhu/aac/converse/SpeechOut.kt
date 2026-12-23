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
 * - 手机上可能有好几个语音引擎(三星的和 Google 的……):每种语言挑哪个引擎的哪个语音由 [SystemVoices] / [VoicePicker] 定
 *   (第 11.4 节),这一句就在那个引擎上合成。
 * - 一句一个语言:[SpeechLang] 定语言(任何语言;中英夹杂沿用汉字比例 0.3 的规则)。拉丁字母的句子拿不准是哪种、
 *   又没有那种语音时按英文念、不提示;只有表情、符号的不念;只有数字的沿用上一句的语言。
 * - 默认语音引擎换了、从语音设置回来、装了语音包,不在念的时候引擎全部重连、语音重新列(新装的语音有的引擎要重连才列出来)。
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

    /**
     * 最后一句播完以后,识别器里"在途的话"算到哪一刻为止([ConversationController] 在这一刻定稿、丢掉):
     * 关着闸的(外放)到尾音快完的时候——这段进识别器的本来就是静音,切在这里不伤用户接着说的话;
     * 不关闸的(耳机、回声消除)到播完为止。没播过 = 0
     */
    fun staleEndMs(): Long {
        val end = synchronized(recent) { recent.lastOrNull()?.get(1) } ?: return 0L
        return if (echoCancelling || OutputRoute.private) end else end + TAIL_MS - 100
    }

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

    /**
     * 打开装语音的地方:能装这种语言([lang])的那个引擎自己的「装语音数据」页(列着这种语言、但没装好的引擎先,不知道就默认引擎),
     * 不行就系统的「文字转语音」设置(选 / 换引擎),再不行就系统设置。
     * [engineMissing]:引擎整个用不了时直接去「文字转语音」设置(选 / 装引擎)。
     */
    fun openVoiceSettings(context: Context, engineMissing: Boolean = false, lang: String? = null) {
        // 回来以后([backFromVoiceSettings])引擎全部重连、重新查有没有这种语音。不在这里就定"要重来":
        // 人还在语音设置里时对话、预热可能先选一次,那时什么都还没装,重来就白做了
        val target = if (engineMissing) null else SystemVoices.installTarget(lang)
        val tries = buildList {
            if (!engineMissing) {
                if (target != null) add(android.content.Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).setPackage(target))
                add(android.content.Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA))
            }
            add(android.content.Intent("com.android.settings.TTS_SETTINGS"))
            add(android.content.Intent(android.provider.Settings.ACTION_SETTINGS))
        }
        for (i in tries) {
            if (context !is android.app.Activity) i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(i)
                settingsOpenedAt = System.currentTimeMillis()
                Logger.i(TAG, "打开语音设置: ${i.action} ${i.`package` ?: ""}")
                return
            }
            catch (_: android.content.ActivityNotFoundException) {}
            catch (_: SecurityException) { Logger.w(TAG, "打开语音设置被拒: ${i.action}") }
        }
        Logger.w(TAG, "没有能打开的语音设置")
    }

    /** 去了语音设置的时刻;回来时([backFromVoiceSettings])清掉 */
    @Volatile private var settingsOpenedAt = 0L

    /** 回到前台时调:去过语音设置就定下"下次不在念的时候引擎全部重来";返回去过没有 */
    fun backFromVoiceSettings(): Boolean {
        if (settingsOpenedAt == 0L) return false
        settingsOpenedAt = 0L
        SystemVoices.rescanPending = true
        return true
    }

    /**
     * 回到前台时(比如从语音设置回来)再查一遍挂着的提示:装好了的语言、起来了的引擎,提示就收起来。
     * 没有挂着的提示、也没去过语音设置,什么都不做。
     */
    fun recheckVoiceIssues(context: Context) {
        val back = backFromVoiceSettings()
        if (_voiceIssues.value.isEmpty() && !back && !SystemVoices.rescanPending) return
        val app = context.applicationContext
        scope.launch {
            SystemVoices.forgetMisses()
            for (l in listOf("zh", "en")) SystemVoices.choose(app, l)
            if (!SystemVoices.hasEngine()) return@launch
            resolved("engine")
            var n = 0
            for (issue in _voiceIssues.value) {
                if (issue is VoiceIssue.MissingVoice && SystemVoices.choose(app, issue.lang) != null) { resolved(issue.key()); n++ }
            }
            if (n > 0) Logger.i(TAG, "回来后又有了 $n 种语言的离线语音")
        }
    }

    /** 立刻安静:停掉正在播的、扔掉排着的;正在等引擎的那一句马上放手(引擎的服务死了也不会卡住) */
    fun stop() {
        generation.incrementAndGet()
        current?.let { try { it.pause(); it.flush() } catch (_: Exception) {} }
        currentSynth?.cancel()
        SystemVoices.stopAll()
    }

    /** 对话结束了:别的语音引擎(默认的以外)不在念的话马上断开 */
    fun conversationEnded() = SystemVoices.conversationEnded()

    /** 等到念完(排着的都念完或者被停掉) */
    suspend fun awaitIdle() { while (_speaking.value) delay(50) }

    // ---- 合成和播放 ----
    @Volatile private var current: AudioTrack? = null
    @Volatile private var currentSynth: Synth? = null
    private var focus: AudioFocusRequest? = null
    /** 用引擎合成的(念一句、诊断里的试念)一次一个:监听是装在引擎实例上的,两个一起会抢 */
    private val engineUse = Mutex()

    private fun ensureWorker(app: Context) {
        // 拔耳机就停(「念」按钮念的也一样)
        try { OutputRoute.init(app) } catch (e: Exception) { Logger.w(TAG, "看出声设备出错: ${e.javaClass.simpleName}") }
        SystemVoices.watchInstalls(app)
        if (worker?.isActive == true) return
        worker = scope.launch {
            for (item in queue) {
                val ok = if (item.gen != generation.get()) false else try { engineUse.withLock { speakOne(app, item) } } catch (e: Exception) {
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

    /** 设置页显示:引擎能不能用,装在手机上的离线语音有哪些语言(语言代码,中文、英文在前)、各用哪个引擎(引擎的名字);[engines]:手机上的引擎数 */
    data class OfflineVoices(val engineOk: Boolean, val langs: List<String>, val engineOf: Map<String, String> = emptyMap(), val engines: Int = 1) {
        fun has(lang: String) = lang in langs
    }

    suspend fun offlineVoices(context: Context): OfflineVoices = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val s = SystemVoices.summary(context.applicationContext)
        OfflineVoices(s.engineOk, s.langs.map { it.first }, s.langs.toMap(), s.engines)
    }

    /** 语音诊断(设置页、debug 动作):每个引擎有什么、每种语言选哪个;没有文字 */
    suspend fun diagnose(context: Context, voicesUnder: Int = 0): List<String> = kotlinx.coroutines.withContext(Dispatchers.IO) {
        SystemVoices.diagnose(context.applicationContext, voicesUnder)
    }

    /** 试念用的句子(App 自带的固定句子,不是回答) */
    private val SAMPLES = mapOf(
        "zh" to "今天天气不错,我们出去走走吧。",
        "en" to "The weather is nice today, let's go for a walk.",
        "yue" to "今日天氣好好,我哋出去行下啦。",
        "ja" to "今日はいい天気ですね。",
        "ko" to "오늘은 날씨가 좋네요.",
        "es" to "Hoy hace buen tiempo.",
        "fr" to "Il fait beau aujourd'hui.",
        "de" to "Heute ist schönes Wetter.",
    )

    /**
     * 诊断里的试念:用念回答的同一条路(选语音、[SystemVoices.apply]、合成)把一句自带的话合成到临时文件,不播。
     * 报出 setVoice 认不认、引擎给的格式、是不是一块一块给的、提交到第一块声音多久。没有文字。
     */
    suspend fun testRead(context: Context, lang: String): String = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val text = SAMPLES[LangCode.norm(lang)] ?: return@withContext "试念 $lang:没有自带的句子"
        if (_speaking.value) return@withContext "试念 $lang:正在念,等念完再试"
        engineUse.withLock {
            val c = SystemVoices.choose(app, lang) ?: return@withLock "试念 $lang:没有离线语音"
            val t = SystemVoices.engineFor(app, c.engine) ?: return@withLock "试念 $lang:${c.engine} 连不上"
            val file = File(app.cacheDir, "tts-test.wav").also { it.delete() }
            try {
                val a = SystemVoices.apply(t, c)
                val head = "试念 $lang:${c.engine} / ${c.voice.name},${a.via}"
                if (a.outcome != SystemVoices.Outcome.OK) return@withLock "$head 不行(${a.outcome})"
                val s = Synth("aac-test-${System.nanoTime()}")
                t.setOnUtteranceProgressListener(s.listener)
                val submitted = System.currentTimeMillis()
                @Suppress("DEPRECATION")
                val params = Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS, "true")
                    putString(TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS, "false")
                }
                if (t.synthesizeToFile(text, params, file, s.id) != TextToSpeech.SUCCESS) return@withLock "$head;提交失败"
                val fmt = withTimeoutOrNull(10_000) { s.format.await() } ?: run { t.stop(); return@withLock "$head;10 秒没开始合成" }
                if (fmt === CANCELLED) return@withLock "$head;被停了"
                var first = 0L
                var n = 0
                var bytes = 0L
                val done = withTimeoutOrNull(30_000) {
                    for (b in s.chunks) { if (n == 0) first = System.currentTimeMillis(); n++; bytes += b.size }
                    s.finished.await()
                }
                if (done == null) t.stop()
                val conv = PcmToMono16(fmt.encoding, fmt.channels)
                val end = System.currentTimeMillis()
                "$head;rate=${fmt.rate} enc=${fmt.encoding} ch=${fmt.channels}${if (conv.supported) "" else "(认不得)"};" +
                    (if (n > 0) "一块一块给的 $n 块 $bytes 字节,提交到第一块 ${first - submitted} ms" else "不给块,只写文件") +
                    ";合成完 ${end - submitted} ms;${if (done == true) "完成" else if (done == false) "出错 / 被停" else "30 秒没完"};文件 ${file.length()} 字节"
            } finally {
                SystemVoices.release()
                file.delete()
            }
        }
    }

    /**
     * debug 动作 tts_file:用念回答的同一条路(选语音、设语音、同一个引擎实例)把 [text] 合成到 [out](WAV),不播。
     * 返回合成好没有;日志里没有文字。
     */
    suspend fun synthToFile(context: Context, text: String, out: File): Boolean = kotlinx.coroutines.withContext(Dispatchers.IO) {
        val app = context.applicationContext
        engineUse.withLock {
            val c = SystemVoices.choose(app, SpeechLang.detect(text) ?: "en") ?: run { Logger.w(TAG, "tts_file: 没有离线语音"); return@withLock false }
            val t = SystemVoices.engineFor(app, c.engine) ?: run { Logger.w(TAG, "tts_file: 语音引擎 ${c.engine} 连不上"); return@withLock false }
            try {
                val a = SystemVoices.apply(t, c)
                if (a.outcome != SystemVoices.Outcome.OK) { Logger.w(TAG, "tts_file: 设不上离线语音(${a.outcome})"); return@withLock false }
                val s = Synth("aac-file-${System.nanoTime()}")
                t.setOnUtteranceProgressListener(s.listener)
                @Suppress("DEPRECATION")
                val params = Bundle().apply {
                    putString(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS, "true")
                    putString(TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS, "false")
                }
                if (t.synthesizeToFile(text, params, out, s.id) != TextToSpeech.SUCCESS) return@withLock false
                val ok = withTimeoutOrNull(wholeTimeoutMs(text)) { for (b in s.chunks) {}; s.finished.await() } ?: false
                if (!ok) try { t.stop() } catch (_: Exception) {}
                ok
            } finally { SystemVoices.release() }
        }
    }

    /** 对话开始时先把引擎起来、语音选好,第一句不用等这些;关掉过的「缺语音」提示这次对话可以再出来 */
    fun warm(context: Context) {
        val app = context.applicationContext
        resetVoiceNotices()
        SystemVoices.watchInstalls(app)
        scope.launch {
            // 别处装的语音包收不到广播:连着的引擎重新列一遍、选择重新挑;上次全部重来已经很久就全部重来
            SystemVoices.refresh(app, fullIfStale = true)
            for (l in linkedSetOf("zh", "en", LangCode.norm(Locale.getDefault().language))) SystemVoices.choose(app, l)
            if (SystemVoices.hasEngine()) resolved("engine") else report(VoiceIssue.NoEngine(System.currentTimeMillis()))
        }
    }

    /** 这一串句子里上一句的语言(只有数字的句子沿用它);排着的念完就清掉 */
    @Volatile private var lastLang: String? = null

    /** 一句最多换几次语音(设不上、引擎连不上时换下一个) */
    private const val MAX_TRIES = 6

    private suspend fun speakOne(app: Context, item: Item): Boolean {
        // 只有表情、符号:不念,也不算缺语音
        if (item.text.none { it.isLetterOrDigit() }) return false
        val guess = SpeechLang.guess(item.text)
        var engineDied = false
        repeat(MAX_TRIES) {
            val (lang, choice) = pickVoice(app, guess, engineDied) ?: return false
            engineDied = false
            if (item.gen != generation.get()) return false
            var t = SystemVoices.engineFor(app, choice.engine) ?: run {
                Logger.w(TAG, "${choice.engine} 连不上,换别的引擎"); return@repeat
            }
            try {
                // 引擎被停掉的这段时间里用户可能叫停了:不把旧的话交给引擎
                if (item.gen != generation.get()) return false
                var a = SystemVoices.apply(t, choice)
                if (a.outcome == SystemVoices.Outcome.ENGINE_ERROR) {
                    // 引擎的服务断了(被系统杀了、被强行停止):断开、重连一次再试
                    Logger.w(TAG, "${choice.engine} 设语音时出错(服务可能断了),重连一次")
                    SystemVoices.release()
                    SystemVoices.drop(choice.engine)
                    t = SystemVoices.engineFor(app, choice.engine) ?: run { engineDied = true; return@repeat }
                    a = SystemVoices.apply(t, choice)
                    if (a.outcome == SystemVoices.Outcome.ENGINE_ERROR) {
                        SystemVoices.release()
                        SystemVoices.failEngine(choice.engine)
                        engineDied = true
                        return@repeat
                    }
                }
                if (a.outcome == SystemVoices.Outcome.REFUSED) {
                    // 这个语音不能用(文字没交出去):这次不再选它,换下一个
                    SystemVoices.rejectVoice(choice)
                    return@repeat
                }
                if (item.gen != generation.get()) return false
                return speakWith(app, t, choice.engine, item, lang)
            } finally {
                SystemVoices.release()
            }
        }
        Logger.w(TAG, "换了 $MAX_TRIES 次语音都不行,这一句不念")
        return false
    }

    /** 这种语言的离线语音;没有、引擎整个用不了时报提示 */
    private suspend fun voiceFor(app: Context, lang: String): VoicePicker.Choice? = SystemVoices.choose(app, lang)

    /**
     * 这一句用哪种语言、哪个引擎的哪个语音;不念返回 null(缺语音的提示在这里报)。
     * [engineDied]:上一个引擎重连了也不行,这时什么都没找到就报"引擎用不了",不报缺语言。
     */
    private suspend fun pickVoice(app: Context, guess: SpeechLang.Guess?, engineDied: Boolean = false): Pair<String, VoicePicker.Choice>? {
        if (guess == null) {
            // 只有数字:沿用上一句的语言,没有上一句就用手机的语言;找不到语音就不念,也不提示
            val lang = lastLang ?: LangCode.norm(Locale.getDefault().language)
            val v = voiceFor(app, lang) ?: run { Logger.d(TAG, "只有数字的一句,没有 $lang 的语音,不念"); return null }
            return lang to v
        }
        voiceFor(app, guess.lang)?.let { resolved("engine"); resolved("lang:${guess.lang}"); lastLang = guess.lang; return guess.lang to it }
        if (!SystemVoices.hasEngine() || engineDied) {
            Logger.w(TAG, "语音引擎用不了,这一句不念")
            report(VoiceIssue.NoEngine(System.currentTimeMillis()))
            return null
        }
        if (!guess.sure) {
            // 拉丁字母的句子拿不准是哪种(可能是英文里的人名、地名):有英文语音就按英文念,不提示
            voiceFor(app, "en")?.let { Logger.d(TAG, "${guess.lang} 拿不准、也没有语音,按 en 念"); lastLang = "en"; return "en" to it }
        }
        // 拿不准的按英文算:提示缺的是英文
        val missing = if (guess.sure) guess.lang else "en"
        Logger.w(TAG, "没有 $missing 的离线语音,这一句不念")
        report(VoiceIssue.MissingVoice(missing, System.currentTimeMillis()))
        return null
    }

    /** 引擎报的格式:采样率、编码(AudioFormat 的编码号)、声道数 */
    private data class Fmt(val rate: Int, val encoding: Int, val channels: Int)

    /** [Synth.cancel] 交给等格式那里的:被停了 */
    private val CANCELLED = Fmt(-1, -1, -1)

    /**
     * 一次合成的进度:引擎回调把格式、声音块、结束交到这里。[cancel]:叫停、引擎没回音时,等着的地方马上放手
     * (引擎的服务死了不会有 onError / onStop)。
     */
    private class Synth(val id: String) {
        val chunks = Channel<ByteArray>(Channel.UNLIMITED)
        val format = CompletableDeferred<Fmt>()
        val finished = CompletableDeferred<Boolean>()

        fun cancel() { chunks.close(); format.complete(CANCELLED); finished.complete(false) }

        val listener = object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}
            override fun onBeginSynthesis(utteranceId: String?, sampleRateInHz: Int, audioFormat: Int, channelCount: Int) {
                if (utteranceId == id) format.complete(Fmt(sampleRateInHz, audioFormat, channelCount))
            }
            override fun onAudioAvailable(utteranceId: String?, audio: ByteArray?) {
                if (utteranceId == id && audio != null) chunks.trySend(audio)
            }
            override fun onDone(utteranceId: String?) { if (utteranceId == id) { chunks.close(); finished.complete(true) } }
            @Deprecated("deprecated") override fun onError(utteranceId: String?) { if (utteranceId == id) { chunks.close(); finished.complete(false) } }
            override fun onError(utteranceId: String?, errorCode: Int) { if (utteranceId == id) { chunks.close(); finished.complete(false) } }
            override fun onStop(utteranceId: String?, interrupted: Boolean) { if (utteranceId == id) { chunks.close(); finished.complete(false) } }
        }
    }

    /** 等引擎开始合成最多多久 */
    private const val BEGIN_TIMEOUT_MS = 10_000L
    /** 给过块以后,两块之间最多等多久(再久就当引擎死了) */
    private const val CHUNK_GAP_MS = 5_000L

    /** 整句合成完最多等多久(按字数放宽) */
    private fun wholeTimeoutMs(text: String) = 15_000L + text.length * 150L

    private suspend fun speakWith(app: Context, t: TextToSpeech, enginePkg: String, item: Item, lang: String): Boolean {
        t.setSpeechRate(ApiKeyStore.getConvSpeechRate(app))

        val file = File(app.cacheDir, "tts-out.wav").also { it.delete() }
        val s = Synth("aac-${System.nanoTime()}")
        t.setOnUtteranceProgressListener(s.listener)
        currentSynth = s
        val submitted = System.currentTimeMillis()
        // 请引擎用本机合成、不要联网(老引擎认这两个参数;新的引擎看设上的语音,已经是离线的)
        @Suppress("DEPRECATION")
        val params = Bundle().apply {
            putString(TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS, "true")
            putString(TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS, "false")
        }
        // 设语音、连引擎的时候用户可能叫停了
        if (item.gen != generation.get()) { currentSynth = null; return false }
        if (t.synthesizeToFile(item.text, params, file, s.id) != TextToSpeech.SUCCESS) {
            // 引擎的服务可能被系统杀了:断开,下一句重连
            Logger.w(TAG, "合成提交失败($enginePkg)")
            currentSynth = null
            SystemVoices.drop(enginePkg)
            return false
        }
        val gen = item.gen
        var track: AudioTrack? = null
        var frames = 0L
        var start = 0L
        var pieces = 0
        try {
            val fmt = withTimeoutOrNull(BEGIN_TIMEOUT_MS) { s.format.await() } ?: run {
                Logger.w(TAG, "$enginePkg 合成 ${BEGIN_TIMEOUT_MS / 1000} 秒没开始,断开、下一句重连")
                try { t.stop() } catch (_: Exception) {}
                SystemVoices.drop(enginePkg)
                return false
            }
            if (fmt === CANCELLED) return false
            fun write(bytes: ByteArray, rate: Int) {
                if (generation.get() != gen || bytes.isEmpty()) return
                val tr = track ?: newTrack(app, rate).also {
                    track = it; current = it; it.play(); start = System.currentTimeMillis(); playingSince = start
                    nowSaying = item.text
                    PlaybackTap.begin(it, start)
                }
                // 先记参考再写:写会阻塞到缓冲有空,那时前面的样本已经在出声
                PlaybackTap.append(tr, bytes)
                tr.write(bytes, 0, bytes.size)
                frames += bytes.size / 2
                pieces++
            }
            val conv = PcmToMono16(fmt.encoding, fmt.channels)
            if (!conv.supported || fmt.rate <= 0) {
                Logger.w(TAG, "引擎 $enginePkg 给的格式 rate=${fmt.rate} enc=${fmt.encoding} ch=${fmt.channels},不能边合成边播,等合成完读文件")
            } else if (!conv.passthrough) {
                Logger.d(TAG, "引擎 $enginePkg 给的格式 rate=${fmt.rate} enc=${fmt.encoding} ch=${fmt.channels},换成 16 位单声道播")
            }
            // 读块:还没给过块时等整句的时间(有的引擎只写文件、最后才 onDone),给过以后两块之间最多等 CHUNK_GAP_MS
            val whole = wholeTimeoutMs(item.text)
            var gotAny = false
            var stalled = false
            while (true) {
                val wait = if (gotAny) CHUNK_GAP_MS else maxOf(1L, whole - (System.currentTimeMillis() - submitted))
                val r = withTimeoutOrNull(wait) { s.chunks.receiveCatching() }
                if (r == null) { stalled = true; break }
                val b = r.getOrNull() ?: break
                gotAny = true
                if (conv.supported && fmt.rate > 0) write(conv.convert(b), fmt.rate)
            }
            val ok = if (stalled) false else withTimeoutOrNull(CHUNK_GAP_MS) { s.finished.await() } ?: run { stalled = true; false }
            if (stalled && generation.get() == gen) {
                Logger.w(TAG, "$enginePkg 合成到一半没动静了(服务可能断了),断开、下一句重连")
                try { t.stop() } catch (_: Exception) {}
                SystemVoices.drop(enginePkg)
            }
            if (pieces == 0 && ok && generation.get() == gen) {
                // 这个引擎合成到文件时不给块(或者给的格式这里认不得):等整句合成完,读文件播
                val wav = try { PcmToMono16.fromWav(file.readBytes()) } catch (_: Exception) { null }
                if (wav == null) Logger.w(TAG, "$enginePkg 合成的文件读不了(${file.length()} 字节)")
                wav?.let { (bytes, rate) -> write(bytes, rate) }
            }
            val tr = track ?: run {
                if (generation.get() == gen) Logger.w(TAG, "这一句没有声音可播($enginePkg,${if (ok) "合成完了" else "没合成完"},${if (gotAny) "给过块" else "没给块"})")
                return false
            }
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
            track = null
            val stopped = generation.get() != gen
            try { item.onPlayed?.invoke(start, end, !stopped) } catch (_: Exception) {}
            Logger.d(TAG, "念了一句($lang,$enginePkg,${end - start} ms,${if (gotAny) "边合成边播" else "合成完再播"},引擎${if (ok) "报完成(onDone)" else "没报完成"}," +
                "提交到出声 ${start - submitted} ms${if (stopped) ",被停了" else ""})")
            return !stopped
        } finally {
            if (currentSynth === s) currentSynth = null
            track?.let { tr ->
                // 半路出错、被停:没走到上面的收尾
                PlaybackTap.end(tr)
                try { tr.stop() } catch (_: Exception) {}
                tr.release()
                if (current === tr) current = null
            }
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
