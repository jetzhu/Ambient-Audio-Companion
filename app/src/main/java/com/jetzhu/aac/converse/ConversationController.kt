package com.jetzhu.aac.converse

import android.app.KeyguardManager
import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import com.jetzhu.aac.ask.AskRunner
import com.jetzhu.aac.audio.ConversationFeed
import com.jetzhu.aac.audio.ConversationSink
import com.jetzhu.aac.audio.RecordingController
import com.jetzhu.aac.audio.RecordingState
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.stt.ScreenStateMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 语音对话(CONV-3、CONV-4、CONV-17):开始、听、判停、发给模型、回到听、结束。
 *
 * 只在录音时存在:麦克风是录音服务的,对话从 [ConversationFeed] 拿在途文字、定稿的句子和"有没有人声"。
 * 熄屏、离开页面都不停(录音的前台服务让进程活着)。界面、胶囊、通知看 [state]。
 * 所有事件排进一个通道,由一个协程依次处理,不用锁。日志里只有状态和用时,没有说的话。
 */
@OptIn(ExperimentalCoroutinesApi::class)
object ConversationController {
    private const val TAG = "Conversation"
    /** 开始以后这么久没人说话就结束(jet 定的) */
    const val IDLE_END_MS = 10_000L
    /** AAC 回答完以后这么久没人接着说就结束(jet 2026-12-20 从 10 秒改成 1 秒:要再问就再叫唤醒词) */
    const val IDLE_AFTER_REPLY_MS = 1_000L
    /** 熄屏时一次对话最长(jet 定的) */
    const val SCREEN_OFF_MAX_MS = 10 * 60_000L
    /** 识别器这么久还没开始听,就不等了 */
    const val RECOGNISER_WAIT_MS = 45_000L
    private const val STALLED_MS = 30_000L
    /** 回答完的那一刻识别器可能还落后几秒:最多按落后 3 秒算,免得回答完马上就结束 */
    private const val IDLE_LAG_GRACE_MS = 3_000L

    enum class EndReason { NO_SPEECH, USER, RECORDING_STOPPED, FORGOTTEN, SCREEN_OFF_TOO_LONG, NOT_RECORDING }

    sealed interface State {
        /** 没在对话;[reason] = 上一次为什么结束(刚开 App 时为 null) */
        data class Off(val reason: EndReason? = null) : State
        /** 正在开始(没在录的,先开始录音) */
        data object Starting : State
        data object Listening : State
        /** 有人在说;[interim] 是在途文字 */
        data class Hearing(val interim: String) : State
        /** 发出去了,在等回答 */
        data object Thinking : State
        /** AAC 在念回答(C3) */
        data object Speaking : State
        /** 用不了,写明原因 */
        data class Unavailable(val why: Why) : State
    }

    enum class Why { NO_RECOGNISER, NO_MODEL, NO_MIC_PERMISSION }

    private val _state = object {
        private val flow = MutableStateFlow<State>(State.Off())
        val ro: StateFlow<State> = flow.asStateFlow()
        var value: State
            get() = flow.value
            set(v) {
                val before = flow.value
                flow.value = v
                if (before.javaClass != v.javaClass) Logger.d(TAG, "状态: ${before.javaClass.simpleName} → ${v.javaClass.simpleName}")
            }
    }
    val state: StateFlow<State> = _state.ro

    val isOn: Boolean get() = isOnState(_state.value)

    fun isOnState(s: State): Boolean = s is State.Listening || s is State.Hearing || s is State.Thinking || s is State.Speaking || s is State.Starting

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private var job: Job? = null
    private var events: Channel<Event>? = null

    private sealed interface Event {
        data class Voice(val speech: Boolean, val at: Long) : Event
        data class Interim(val text: String) : Event
        data class Sentence(val text: String) : Event
        data class FlushDone(val supported: Boolean, val drop: Boolean) : Event
        data class AnswerDone(val answer: String?, val lookedUp: Boolean, val result: com.jetzhu.aac.ask.AskResult? = null) : Event
        data class Speaking(val on: Boolean) : Event
        data object StopSpeaking : Event
        data object CaptureEnded : Event
        data object Tick : Event
        data object SendNow : Event
        data object DropTurn : Event
        data class Stop(val reason: EndReason) : Event
    }

    /**
     * 开始对话。没在录就先开始录音(和时间线上的按钮同一条路;麦克风权限由界面先要),暂停着就恢复。
     * 返回开始了没有(已经在对话、用不了时 false)。
     */
    fun start(context: Context, byHotWord: Boolean = false): Boolean {
        if (isOn) return false
        // 不是唤醒词开始的:「听到:……(读音相近)」那一行是上一次的,不再显示
        if (!byHotWord) HotWordWatch.clearHeard()
        val app = context.applicationContext
        if (!com.jetzhu.aac.stt.ModelDownloader.isSherpaReady(app)) { _state.value = State.Unavailable(Why.NO_RECOGNISER); return false }
        if (!com.jetzhu.aac.query.LlmRouter.hasAnyProvider(app)) { _state.value = State.Unavailable(Why.NO_MODEL); return false }
        _state.value = State.Starting
        SpeechOut.warm(app)
        val ch = Channel<Event>(Channel.UNLIMITED)
        events = ch
        job = scope.launch {
            // 1) 录音:没在录就开始,暂停着就恢复;等它真的在录
            when (RecordingController.state.value) {
                is RecordingState.Recording -> {}
                is RecordingState.Paused -> RecordingController.resume(app)
                else -> RecordingController.start(app)
            }
            val recording = withTimeoutOrNull(15_000) { RecordingController.state.first { it is RecordingState.Recording } }
            if (recording == null) { finish(EndReason.NOT_RECORDING); return@launch }
            run(app, ch, byHotWord)
        }
        return true
    }

    /** 结束对话(页面、胶囊、通知上的「结束」) */
    fun stop(reason: EndReason = EndReason.USER) {
        val ch = events
        if (ch == null) { if (_state.value is State.Starting) finish(reason); return }
        ch.trySend(Event.Stop(reason))
    }

    /** 「发送」:不等停顿,现在就发 */
    fun sendNow() { events?.trySend(Event.SendNow) }

    /** 「不发这句」:这一轮不发给模型(这句话仍然在时间线里) */
    fun dropTurn() { events?.trySend(Event.DropTurn) }

    /** 「停」:AAC 停下这段话,回到在听 */
    private val seqs = HashMap<String, Int>()
    @Volatile private var currentWriter: AssistantTurnWriter? = null

    /** 这条线里的下一轮(从 1 起) */
    @Synchronized private fun nextSeq(threadId: String): Int = (seqs[threadId] ?: 0).plus(1).also { seqs[threadId] = it }

    /** 开口打断:在途文字至少两个字(词),而且不是 AAC 自己正在念的话(文字过滤) */
    private fun bargeIn(interim: String): Boolean {
        if (EchoTextFilter.tokens(interim).size < 2) return false
        val now = System.currentTimeMillis()
        return EchoTextFilter.judge(interim, SpeechOut.spokenAround(now - 5_000, now)) == EchoTextFilter.Verdict.Keep
    }

    fun stopSpeaking() { val ch = events; if (ch != null) ch.trySend(Event.StopSpeaking) else SpeechOut.stop() }

    private suspend fun run(app: Context, ch: Channel<Event>, byHotWord: Boolean = false) {
        val sink = object : ConversationSink {
            override fun onVoice(speech: Boolean, atMs: Long) { ch.trySend(Event.Voice(speech, atMs)) }
            override fun onInterim(text: String) { ch.trySend(Event.Interim(text)) }
            override fun onSentence(text: String, startMs: Long, endMs: Long) { ch.trySend(Event.Sentence(text)) }
            override fun onCaptureEnded() { ch.trySend(Event.CaptureEnded) }
        }
        val detector = TurnDetector(ApiKeyStore.getConvPauseMs(app))
        val sentences = ArrayList<String>()
        var lastInterim = ""
        var collecting = false      // 判了说完,等定稿
        var thinking = false
        var answering = false      // 这一轮的回答还在念(或者排着)
        var spoke = false
        var chunker = SentenceChunker()
        var writer: AssistantTurnWriter? = null   // 这一轮 AAC 说的话,边念边记(CONV-7)
        var turnSpan: Pair<Long, Long>? = null
        // 开始时先定稿一次:那之前环境里没说完的半句单独成段,不算进第一轮。
        // 由唤醒词开始的除外:这个人可能还在接着说("xiaojia xiaojia,明天几点开会"),那句话就是第一轮
        var ignoreSentences = !byHotWord
        val startedAt = System.currentTimeMillis()
        var idleSince = startedAt
        // 没人说话多久就结束:刚开始 10 秒,回答完以后 1 秒
        var idleLimit = IDLE_END_MS
        var screenOffMs = 0L
        var lastTick = startedAt

        ConversationFeed.attach(sink)
        // 回声消除(C7):开着时 AAC 出声也照常识别(吃消过回声的那一份),可以开口打断;关着时半双工
        val echoOn = ApiKeyStore.isConvEchoCancel(app)
        OutputRoute.newConversation(app)
        val bargeAllowed = ApiKeyStore.isConvBargeIn(app)
        val canceller = if (echoOn) EchoCanceller(PlaybackTap::fill) else null
        if (canceller != null) { ConversationFeed.setEchoStage(canceller); SpeechOut.echoCancelling = true }
        Logger.i(TAG, "对话开始,等识别器" + if (echoOn) "(回声消除开着)" else "")
        var live = false   // 识别器真的在听了(刚开始录音时它要先载入,模拟器上要十来秒)
        var heardUpTo = 0L  // 识别器处理到的那一帧的采集时刻:10 秒的钟按它走,识别落后时钟也跟着慢
        var lastVoiceEventAt = 0L
        val ticker = scope.launch { while (isActive) { delay(200); ch.trySend(Event.Tick) } }
        val speakingWatch = scope.launch { SpeechOut.speaking.collect { ch.trySend(Event.Speaking(it)) } }

        fun endTurn(drop: Boolean) {
            if (collecting) return
            collecting = true
            scope.launch { val ok = ConversationFeed.flush(); ch.trySend(Event.FlushDone(ok, drop)) }
        }

        fun backToListening() {
            detector.reset(); sentences.clear(); lastInterim = ""
            _state.value = State.Listening
        }

        try {
            for (e in ch) {
                when (e) {
                    is Event.Stop -> { finishNow(sink, ticker, e.reason); return }
                    Event.CaptureEnded -> { finishNow(sink, ticker, EndReason.RECORDING_STOPPED); return }
                    is Event.Interim -> {
                        lastInterim = e.text
                        detector.onInterim(e.text, System.currentTimeMillis())
                        if (!thinking && !answering && !collecting && detector.started && e.text.isNotBlank()) _state.value = State.Hearing(e.text)
                    }
                    is Event.Sentence -> if (!ignoreSentences && !thinking && (detector.started || collecting)) sentences += e.text
                    is Event.Speaking -> {
                        if (e.on && (thinking || answering)) _state.value = State.Speaking
                        if (!e.on && answering && !thinking) {
                            // 这一轮念完了:结束的钟(回答完以后 1 秒)从最后一个样本播完起算
                            answering = false
                            idleSince = maxOf(SpeechOut.lastEndMs(), heardUpTo)
                            idleLimit = IDLE_AFTER_REPLY_MS
                            backToListening()
                        }
                    }
                    Event.StopSpeaking -> {
                        writer?.onStopped()
                        SpeechOut.stop()
                        Logger.i(TAG, "用户让 AAC 停下")
                    }
                    is Event.Voice -> {
                        heardUpTo = e.at
                        lastVoiceEventAt = System.currentTimeMillis()
                        if (!live) {
                            // 第一帧到了识别器:这时才算在听,提示音、10 秒的钟都从这里起
                            live = true
                            idleSince = maxOf(e.at, startedAt)
                            Logger.i(TAG, "在听了(等了 ${System.currentTimeMillis() - startedAt} ms)")
                            beep(start = true)
                            _state.value = State.Listening
                            if (byHotWord) {
                                // 叫完唤醒词还在接着说:不定稿,这一帧照常算
                                detector.onVoice(e.speech, e.at)
                                if (detector.started) _state.value = State.Hearing(lastInterim)
                                continue
                            }
                            // 先定稿一次:开始之前环境里没说完的半句单独成段,不算进第一轮
                            scope.launch { ConversationFeed.flush(); ch.trySend(Event.FlushDone(supported = true, drop = true)) }
                            continue
                        }
                        // 开着回声消除、或者 AAC 的声音进耳机,回答已经出完、AAC 还在念:有人开口(说的不是 AAC 自己的话)就停下来听
                        if (bargeAllowed && (canceller != null || OutputRoute.private) && answering && !thinking && !collecting) {
                            detector.onVoice(e.speech, e.at)
                            if (detector.started && EchoTextFilter.tokens(lastInterim).size >= 2) {
                                val own = !bargeIn(lastInterim)
                                val phones = canceller == null
                                if (phones && own) {
                                    // 戴着"耳机"却听到了 AAC 自己的话:其实是外放(蓝牙音箱之类),从现在起关闸
                                    OutputRoute.onInterruptedOnPhones(0, ownWords = true)
                                    detector.reset(); lastInterim = ""
                                } else if (!own) {
                                    val into = System.currentTimeMillis() - SpeechOut.sentenceStartedAt()
                                    Logger.i(TAG, if (phones) "开口打断(耳机)" else "开口打断(回声衰减 ${"%.0f".format(canceller!!.erleDb)} dB)")
                                    writer?.onStopped()
                                    SpeechOut.stop()
                                    answering = false
                                    _state.value = State.Hearing(lastInterim)
                                    if (phones) OutputRoute.onInterruptedOnPhones(into, ownWords = false)
                                }
                            }
                            continue
                        }
                        if (thinking || answering || collecting || ignoreSentences) continue
                        when (detector.onVoice(e.speech, e.at)) {
                            TurnDetector.Verdict.ENDED -> endTurn(drop = false)
                            TurnDetector.Verdict.TOO_SHORT -> backToListening()
                            TurnDetector.Verdict.NONE -> if (detector.started && _state.value == State.Listening) _state.value = State.Hearing(lastInterim)
                        }
                    }
                    Event.SendNow -> if (!thinking && !answering && (detector.started || lastInterim.isNotBlank())) endTurn(drop = false)
                    Event.DropTurn -> if (!thinking && (detector.started || lastInterim.isNotBlank())) endTurn(drop = true)
                    is Event.FlushDone -> {
                        if (ignoreSentences) { ignoreSentences = false; sentences.clear(); continue }
                        collecting = false
                        turnSpan = detector.turnSpan ?: turnSpan
                        // 唤醒词本身不发给模型(转写里照原样留着)
                        val text = HotWordWatch.strip((if (e.supported) sentences.joinToString(" ") else lastInterim).trim()).trim()
                        if (e.drop || !TurnDetector.enoughText(text)) {
                            Logger.i(TAG, if (e.drop) "这一轮不发(用户点了不发)" else "这一轮太短,不算")
                            backToListening()
                            continue
                        }
                        thinking = true
                        // 这一轮的话已经取出来了:重新开始看有没有人开口(开口打断要从零看起)
                        detector.reset(); lastInterim = ""
                        _state.value = State.Thinking
                        val locked = (app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
                        val recordsAllowed = !(locked && ApiKeyStore.isConvLockedChatOnly(app))
                        val t0 = System.currentTimeMillis()
                        chunker = SentenceChunker()
                        spoke = false
                        val w = AssistantTurnWriter(app, AskRunner.threadId, nextSeq(AskRunner.threadId), turnSpan?.first, turnSpan?.second)
                        writer = w
                        currentWriter = w
                        val textOnly = ApiKeyStore.isConvRecordsTextOnly(app)
                        val zh = com.jetzhu.aac.stt.LangText.chineseCharRatio(text) >= 0.3f
                        var fillerSaid = false
                        var firstSound = 0L
                        val sent = AskRunner.ask(app, text, spoken = true, recordsAllowed = recordsAllowed,
                            onProgress = { tool, partial ->
                                // 要查记录:先说一句,等的时候不是一片沉默
                                if (tool != null && !fillerSaid) {
                                    fillerSaid = true
                                    if (!textOnly) { SpeechOut.say(app, if (zh) "我查一下记录。" else "Let me check your records."); spoke = true }
                                }
                                // 回答边出边念;"来自记录的回答只显示文字"开着时等回答完了再看要不要念
                                if (!textOnly && partial.isNotBlank()) for (sentence in chunker.feed(partial)) {
                                    if (firstSound == 0L) { firstSound = System.currentTimeMillis(); Logger.i(TAG, "第一句开始排上(说完后 ${firstSound - t0} ms)") }
                                    SpeechOut.say(app, sentence) { a, b, done -> w.onPlayed(sentence, a, b, done) }; spoke = true
                                }
                            },
                        ) { r ->
                            Logger.i(TAG, "这一轮回答完了(${System.currentTimeMillis() - t0} ms)")
                            ch.trySend(Event.AnswerDone(r?.answer, r?.lookedUp == true, r))
                        }
                        if (!sent) { Logger.w(TAG, "正在回答别的问题,这一轮没发"); thinking = false; backToListening() }
                    }
                    is Event.AnswerDone -> {
                        thinking = false
                        val textOnly = ApiKeyStore.isConvRecordsTextOnly(app)
                        val zh = com.jetzhu.aac.stt.LangText.chineseCharRatio(e.answer ?: sentences.joinToString("")) >= 0.3f
                        val w = writer
                        fun sayLogged(s: String, into: AssistantTurnWriter?) { SpeechOut.say(app, s) { a, b, done -> into?.onPlayed(s, a, b, done) }; spoke = true }
                        when {
                            e.answer == null -> {
                                // 出错的提示也记一条(没有模型),时间线上看得到 AAC 当时说了什么
                                val ew = AssistantTurnWriter(app, AskRunner.threadId, nextSeq(AskRunner.threadId), turnSpan?.first, turnSpan?.second, fromModel = false)
                                sayLogged(if (zh) "现在答不上来,请看屏幕上的说明。" else "I can't answer right now. See the screen for why.", ew)
                            }
                            textOnly && e.lookedUp -> w?.onAnswer(e.result, e.answer)
                            textOnly -> { w?.onAnswer(e.result, e.answer); SentenceChunker().finish(e.answer).forEach { sayLogged(it, w) } }
                            else -> { w?.onAnswer(e.result, e.answer); chunker.finish(e.answer).forEach { sayLogged(it, w) } }
                        }
                        if (spoke && SpeechOut.speaking.value) {
                            answering = true
                            _state.value = State.Speaking
                        } else {
                            idleSince = maxOf(heardUpTo, System.currentTimeMillis() - IDLE_LAG_GRACE_MS)
                            idleLimit = IDLE_AFTER_REPLY_MS
                            backToListening()
                        }
                    }
                    Event.Tick -> {
                        val now = System.currentTimeMillis()
                        if (!ScreenStateMonitor.isScreenOn()) screenOffMs += now - lastTick
                        lastTick = now
                        if (screenOffMs >= SCREEN_OFF_MAX_MS) { finishNow(sink, ticker, EndReason.SCREEN_OFF_TOO_LONG); return }
                        if (!live) {
                            if (now - startedAt >= RECOGNISER_WAIT_MS) { finishNow(sink, ticker, EndReason.NOT_RECORDING); return }
                            continue
                        }
                        // 没人在说、不在想:识别器听到的这段时间(开始后 10 秒、回答完 1 秒)里没人说话,就结束
                        if (!thinking && !answering && !collecting && !detector.started && heardUpTo - idleSince >= idleLimit) {
                            finishNow(sink, ticker, EndReason.NO_SPEECH); return
                        }
                        // 识别器 30 秒没出一帧(卡住了):按墙钟结束
                        if (!thinking && now - lastVoiceEventAt >= STALLED_MS) { finishNow(sink, ticker, EndReason.NO_SPEECH); return }
                    }
                }
            }
        } finally {
            ConversationFeed.detach(sink); SpeechOut.echoCancelling = false
            canceller?.let { c -> if (c.frames > 0) Logger.i(TAG, "回声消除:${c.frames} 帧,平均每帧 ${"%.2f".format(c.nanos / 1e6 / c.frames)} ms,回声衰减 ${"%.0f".format(c.erleDb)} dB,重来 ${c.resets} 次") }
            ticker.cancel()
            speakingWatch.cancel()
        }
    }

    private fun finishNow(sink: ConversationSink, ticker: Job, reason: EndReason) {
        ConversationFeed.detach(sink)
        ticker.cancel()
        finish(reason)
    }

    private fun finish(reason: EndReason) {
        currentWriter?.onStopped()
        currentWriter = null
        SpeechOut.stop()
        SpeechOut.conversationEnded()
        // 「听到:……」那几个字只活到这次对话结束(包括忘掉这一段时)
        HotWordWatch.clearHeard()
        events?.close()
        events = null
        Logger.i(TAG, "对话结束:$reason")
        if (_state.value !is State.Off) beep(start = false)
        _state.value = State.Off(reason)
    }

    /** 开始、结束的短提示音(熄屏时没有屏幕可看) */
    private fun beep(start: Boolean) {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_MUSIC, 40)
            tg.startTone(if (start) ToneGenerator.TONE_PROP_BEEP else ToneGenerator.TONE_PROP_ACK, 150)
            scope.launch { delay(400); tg.release() }
        } catch (e: Exception) {
            Logger.w(TAG, "提示音出错: ${e.javaClass.simpleName}")
        }
    }
}
