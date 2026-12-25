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
    /** 回答完以后等识别器处理到回答结束的那一刻,最多等这么久(它卡住了就不等了) */
    private const val STALE_WAIT_MS = 5_000L
    /** 把在途的话定稿,最多等这么久 */
    private const val FLUSH_WAIT_MS = 3_000L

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
        /** 发出去了,这一轮在查记录(CONV-16):从模型要查记录起,到回答开始念为止("我查一下记录"那句过场话在念的时候也是它) */
        data object LookingUp : State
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

    fun isOnState(s: State): Boolean =
        s is State.Listening || s is State.Hearing || s is State.Thinking || s is State.LookingUp || s is State.Speaking || s is State.Starting

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private var job: Job? = null
    private var events: Channel<Event>? = null

    /**
     * 一轮回答还要不要。模型的回答是在别的线程上一点一点交过来的([AskRunner.ask] 的回调),靠它知道这一轮停了没有。
     *
     * 用户让 AAC 停下、或者对话结束的时候,回答可能还在出(2026-12-24 以前那时只停了排着的那几句,模型后面出来的照样
     * 念、照样记)。现在先 [close] 再叫 [SpeechOut.stop]:[ifOpen] 和 [close] 互斥,所以一句话要么在关上之前排上
     * (随后被 stop 清掉),要么根本不排,不会有一句话在"关上、停下"之后才出声。
     */
    private class ReplyGate {
        private var closed = false
        /** 这一轮的结果已经回来了(回答完了、失败了,或者根本没发出去):没有还在出的东西要停 */
        @Volatile var done = false
        /** 这一轮真正的回答开始念了(之前念的只是"我查一下记录"那句过场话) */
        val answerVoiced = java.util.concurrent.atomic.AtomicBoolean(false)
        /** 这一轮的结果([done] 之前写好);[handled] = 已经交给记这一轮的那一头了(事件循环处理过,或者收尾时直接交的) */
        @Volatile var result: com.jetzhu.aac.ask.AskResult? = null
        @Volatile var handled = false
        /** 停掉这一轮的提问用的凭据 */
        val ticket = AskRunner.Ticket()
        val isClosed: Boolean get() = synchronized(this) { closed }
        fun close() { synchronized(this) { closed = true } }
        /** 还开着才做 [block](排一句话去念、报进度) */
        inline fun ifOpen(block: () -> Unit) { synchronized(this) { if (!closed) block() } }
    }

    /** 正在答的那一轮的闸;[finish] 在事件循环外面,靠它停掉还在出的回答 */
    @Volatile private var currentGate: ReplyGate? = null

    private sealed interface Event {
        data class Voice(val speech: Boolean, val at: Long) : Event
        data class Interim(val text: String) : Event
        data class Sentence(val text: String) : Event
        data class FlushDone(val supported: Boolean, val drop: Boolean) : Event
        data class AnswerDone(val gate: ReplyGate, val answer: String?, val lookedUp: Boolean, val result: com.jetzhu.aac.ask.AskResult? = null) : Event
        data class Speaking(val on: Boolean) : Event
        data object StopSpeaking : Event
        /** 已经开始念的那几句被收回了(不是给用户的回答,CONV-19) */
        data object TookBack : Event
        /** 这一轮开始查记录了(状态显示"在查记录") */
        data class Lookup(val gate: ReplyGate) : Event
        /** 这一轮真正的回答开始念了(状态显示"在说") */
        data class AnswerVoiced(val gate: ReplyGate) : Event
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
        var gate: ReplyGate? = null // 这一轮的闸(见 ReplyGate)
        var lookingUp = false      // 这一轮在查记录,回答还没开始念
        var spoke = false
        var chunker = SentenceChunker()
        var writer: AssistantTurnWriter? = null   // 这一轮 AAC 说的话,边念边记(CONV-7)
        var turnSpan: Pair<Long, Long>? = null
        var turnZh = true               // 这一轮用户说的是不是中文("后面的请看屏幕"用哪种话说)
        // 这次对话里 AAC 答过了没有、上一次的回答里有没有反问:答过以后用户随口应一声("好的""谢谢")不当成新的一轮(CONV-19)
        var afterReply = false
        var lastReplyAsked = false
        // > 0:回答完了,等识别器处理到这一刻,把在途的话定稿、丢掉(见 dropStale)
        var dropStaleAt = 0L
        var dropStaleAskedAt = 0L
        // 没关闸的时候(耳机、回声消除):念完以后的第一帧里有人声就不丢了
        var dropUnlessVoice = false
        // 刚才因为有人声没丢;要是那点声音后来不成一轮(太短),还是丢
        var sparedStale = false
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
            sparedStale = false
            collecting = true
            scope.launch { val ok = ConversationFeed.flush(); ch.trySend(Event.FlushDone(ok, drop)) }
        }

        fun backToListening() {
            detector.reset(); sentences.clear(); lastInterim = ""
            _state.value = State.Listening
        }

        /** 发出去了、AAC 没在念回答的时候显示什么 */
        fun waiting(): State = if (lookingUp) State.LookingUp else State.Thinking

        // 回答完了、回到在听的时候(CONV-19):AAC 想和念的那段时间里,识别器听到的话(屋里别人说的)还攒在"在途"里
        // 没定稿;不清掉的话,接下来随便一点人声就会把这一整段当成新的一轮发给模型(2026-12-23 就这样发出去过 29 个字)。
        // 做法:等识别器处理到回答结束的那一刻([at]),定稿一次、丢掉(那些话照常留在时间线里),回答完以后那 1 秒的钟
        // 从那以后起算。和对话刚开始时"先定稿一次"是同一个办法。
        fun dropStale(at: Long, unlessVoice: Boolean = false) {
            ignoreSentences = true
            dropStaleAt = at
            dropStaleAskedAt = System.currentTimeMillis()
            dropUnlessVoice = unlessVoice
            sparedStale = false
        }

        fun flushStale() {
            dropStaleAt = 0
            scope.launch { withTimeoutOrNull(FLUSH_WAIT_MS) { ConversationFeed.flush() }; ch.trySend(Event.FlushDone(supported = true, drop = true)) }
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
                        // 回答还在出的时候,念的是回答才算"在说":只是"我查一下记录"那句过场话的话,状态照旧(在想、在查记录)。
                        // 以前一出声就写"在说",查记录那十几秒的沉默里也一直是"在说"(CONV-16)
                        if (e.on && (answering || (thinking && gate?.answerVoiced?.get() == true))) _state.value = State.Speaking
                        // 已经出来的那几句念完了,模型还在写:不是"在说"
                        if (!e.on && thinking && _state.value == State.Speaking) _state.value = waiting()
                        if (!e.on && answering && !thinking) {
                            // 这一轮念完了:结束的钟(回答完以后 1 秒)从最后一个样本播完起算
                            answering = false
                            idleSince = maxOf(SpeechOut.lastEndMs(), heardUpTo)
                            idleLimit = IDLE_AFTER_REPLY_MS
                            // 能开口打断的时候(回声消除、耳机)用户可能已经在说了(识别器的字还没出来时只看得出有人声):
                            // 那是他这一轮的话,不丢
                            val talking = detector.started || detector.voicing
                            backToListening()
                            // 在途的话算到念完为止(外放:到尾音快完,那段本来就关着闸):用户紧接着说的不能一起丢掉。
                            // 没关闸的时候(耳机、回声消除)念完的那一刻已经过去了,切不到那么准:念完以后的第一帧里有人声,
                            // 就当用户紧接着开口了,不丢(和上面的 talking 一个意思)
                            if (!talking) dropStale(maxOf(SpeechOut.staleEndMs(), 1L), unlessVoice = canceller != null || OutputRoute.private)
                        }
                    }
                    Event.TookBack -> if (thinking) _state.value = waiting()
                    is Event.Lookup -> if (thinking && e.gate === gate) {
                        lookingUp = true
                        // 调工具之前说的那一句还在念的话,等它念完再换(见 Speaking)
                        if (_state.value != State.Speaking) _state.value = State.LookingUp
                    }
                    is Event.AnswerVoiced -> if (thinking && e.gate === gate) {
                        lookingUp = false
                        if (SpeechOut.speaking.value) _state.value = State.Speaking
                    }
                    Event.StopSpeaking -> if (thinking) {
                        // 回答还在出(CONV-4、CONV-13):这一轮整个停下。先关闸再停声音,模型后面出来的字不念、不记;
                        // 模型那边的调用也停掉(已经出来的那部分留在屏幕上,标着"已停下"),马上回到在听
                        Logger.i(TAG, "用户让 AAC 停下(回答还在出:这一轮不要了)")
                        gate?.close()
                        writer?.onStopped(stillArriving = true)
                        // 先停模型那边的调用,再叫语音引擎停:引擎忙的时候叫停要等它(模拟器上等过 7 秒),那期间模型不该还在出字
                        gate?.let { AskRunner.stopSpoken(it.ticket) }
                        SpeechOut.stop()
                        thinking = false; lookingUp = false; answering = false
                        afterReply = true; lastReplyAsked = false
                        // 和回答完了一样:接下来 1 秒没人说话就结束;AAC 想和念的时候听到的在途的话不算进下一轮
                        val nowMs = System.currentTimeMillis()
                        idleSince = maxOf(heardUpTo, nowMs - IDLE_LAG_GRACE_MS)
                        idleLimit = IDLE_AFTER_REPLY_MS
                        backToListening()
                        dropStale(maxOf(SpeechOut.staleEndMs(), nowMs), unlessVoice = canceller != null || OutputRoute.private)
                    } else {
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
                        // 回答完了:识别器处理到回答结束的那一刻,就把在途的话(AAC 想和念的时候听到的)定稿、丢掉
                        if (dropStaleAt > 0) {
                            if (!dropUnlessVoice) {
                                // 提前两帧要:这一帧已经进了识别器,定稿又要等下一帧进去以后才做,这样正好切在那一刻(之后 0.1 秒以内)
                                if (e.at + 2 * TurnDetector.FRAME_MS >= dropStaleAt) flushStale()
                                continue
                            }
                            // 没关闸:等念完以后的第一帧。没有人声就定稿(切在念完以后 0.2 秒上下);
                            // 有人声就是用户紧接着开口了,不定稿、不丢,这一帧照常算进他这一轮
                            if (e.at < dropStaleAt) continue
                            if (!e.speech) { flushStale(); continue }
                            dropStaleAt = 0; ignoreSentences = false; sparedStale = true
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
                            TurnDetector.Verdict.TOO_SHORT -> {
                                backToListening()
                                // 刚才那点声音不成一轮:在途的话还是丢
                                if (sparedStale) dropStale(e.at)
                            }
                            TurnDetector.Verdict.NONE -> if (detector.started && _state.value == State.Listening) _state.value = State.Hearing(lastInterim)
                        }
                    }
                    Event.SendNow -> if (!thinking && !answering && (detector.started || lastInterim.isNotBlank())) endTurn(drop = false)
                    Event.DropTurn -> if (!thinking && (detector.started || lastInterim.isNotBlank())) endTurn(drop = true)
                    is Event.FlushDone -> {
                        if (ignoreSentences) {
                            ignoreSentences = false; sentences.clear()
                            if (afterReply) {
                                // 回答完以后丢掉在途的那一次:从这里重新听,回答完以后那 1 秒的钟也从这里起算
                                detector.reset(); lastInterim = ""
                                idleSince = maxOf(idleSince, heardUpTo)
                                Logger.i(TAG, "回答完了,之前在途的话已经定稿、不算进下一轮")
                            }
                            continue
                        }
                        collecting = false
                        turnSpan = detector.turnSpan ?: turnSpan
                        // 唤醒词本身不发给模型(转写里照原样留着)
                        val text = HotWordWatch.strip((if (e.supported) sentences.joinToString(" ") else lastInterim).trim()).trim()
                        // AAC 答完以后用户随口应一声("好的""知道了""谢谢"):不是新的问题,不发(AAC 刚才在反问的除外)
                        val ack = !e.drop && afterReply && !lastReplyAsked && TurnDetector.justAck(text)
                        if (e.drop || ack || !TurnDetector.enoughText(text)) {
                            Logger.i(TAG, when { e.drop -> "这一轮不发(用户点了不发)"; ack -> "这一轮只是应了一声,不发"; else -> "这一轮太短,不算" })
                            backToListening()
                            continue
                        }
                        thinking = true
                        lookingUp = false
                        // 这一轮的话已经取出来了:重新开始看有没有人开口(开口打断要从零看起)。收着的句子也清掉:
                        // 以前只在回到在听时清,开口打断(耳机、回声消除)不走那条路,下一轮发出去时前面就带着这一轮的话
                        detector.reset(); lastInterim = ""; sentences.clear()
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
                        turnZh = zh
                        var fillerSaid = false
                        var firstSound = 0L
                        // 收回过几次:收回之前排上的句子,播到哪儿都不记
                        val taken = java.util.concurrent.atomic.AtomicInteger(0)
                        // 这一轮的闸:用户让 AAC 停下、对话结束以后关上,下面这些回调就什么都不做了
                        val g = ReplyGate()
                        gate = g
                        currentGate = g
                        // 刚被停下的上一轮可能还在收尾:等它一下,免得这一轮被当成"正在回答别的问题"
                        AskRunner.awaitStopped()
                        val sent = AskRunner.ask(app, text, spoken = true, recordsAllowed = recordsAllowed, ticket = g.ticket,
                            onProgress = { tool, partial ->
                                g.ifOpen {
                                    // 要查记录:状态写"在查记录";先说一句,等的时候不是一片沉默
                                    if (tool != null) ch.trySend(Event.Lookup(g))
                                    if (tool != null && !fillerSaid) {
                                        fillerSaid = true
                                        if (!textOnly) { SpeechOut.say(app, if (zh) "我查一下记录。" else "Let me check your records."); spoke = true }
                                    }
                                    // 回答边出边念;"来自记录的回答只显示文字"开着时等回答完了再看要不要念
                                    // 太长的只念开头(SentenceChunker.forSpeech),后面的在屏幕上
                                    if (!textOnly && partial.isNotBlank()) for (sentence in chunker.feed(SentenceChunker.forSpeech(partial, zh))) {
                                        if (firstSound == 0L) { firstSound = System.currentTimeMillis(); Logger.i(TAG, "第一句开始排上(说完后 ${firstSound - t0} ms)") }
                                        if (g.answerVoiced.compareAndSet(false, true)) ch.trySend(Event.AnswerVoiced(g))
                                        val n = taken.get()
                                        SpeechOut.say(app, sentence) { a, b, done -> if (n == taken.get()) w.onPlayed(sentence, a, b, done) }; spoke = true
                                    }
                                }
                            },
                            onReset = { takeBack ->
                                g.ifOpen {
                                    // 之前交过来的那部分回答作废:后面的文字从头切句子
                                    chunker = SentenceChunker()
                                    // 之前念的不算"真正的回答"(调工具之前说的一句,或者要收回的):后面"我查一下记录"那句不算"在说",
                                    // 真正的回答开始念时再报一次
                                    g.answerVoiced.set(false)
                                    if (takeBack) {
                                        // 那几句不是给用户的回答(像是模型想的过程):停下、不记,等重问出来的回答
                                        taken.incrementAndGet()
                                        Logger.i(TAG, "已经开始念的不是回答,停下、不记")
                                        SpeechOut.stop()
                                        w.retract()
                                        ch.trySend(Event.TookBack)
                                    }
                                }
                            },
                        ) { r ->
                            g.result = r
                            g.done = true
                            if (g.isClosed) {
                                // 这一轮已经被停下了:什么都不念。记下的那几句(念到哪儿算哪儿)补上是谁答的、查没查记录
                                Logger.i(TAG, "被停下的那一轮收尾了(${System.currentTimeMillis() - t0} ms)")
                                g.handled = true
                                if (r != null) w.onAnswer(r, null)
                            } else {
                                Logger.i(TAG, "这一轮回答完了(${System.currentTimeMillis() - t0} ms)")
                                // 没答上的(连不上模型、两条回复都不像回答……)和出错一样:说一句"现在答不上来",原因在屏幕上
                                ch.trySend(Event.AnswerDone(g, r?.takeIf { it.error == null && it.answer.isNotBlank() }?.answer, r?.lookedUp == true, r))
                            }
                        }
                        if (!sent) { Logger.w(TAG, "正在回答别的问题,这一轮没发"); g.done = true; g.handled = true; thinking = false; backToListening() }
                    }
                    is Event.AnswerDone -> {
                        // 结果刚排上队、还没轮到处理,这一轮就被停下了:不念,但记下的那几句照样补上是谁答的、查没查记录、看过哪些记录
                        if (e.gate === gate && e.gate.isClosed && !e.gate.handled) { e.gate.handled = true; e.result?.let { writer?.onAnswer(it, null) } }
                        // 不是正在等的那一轮的(那一轮已经被停下了):不算。以前晚到的结果会被当成当前这一轮的回答
                        if (e.gate !== gate || e.gate.isClosed || !thinking) continue
                        e.gate.handled = true
                        thinking = false
                        lookingUp = false
                        val textOnly = ApiKeyStore.isConvRecordsTextOnly(app)
                        // 没答上时那句提示用哪种话说:照这一轮用户说的(这一轮的句子发出去时已经清掉了)
                        val zh = e.answer?.let { com.jetzhu.aac.stt.LangText.chineseCharRatio(it) >= 0.3f } ?: turnZh
                        val w = writer
                        afterReply = true
                        lastReplyAsked = e.answer?.let { com.jetzhu.aac.ask.SpokenGuard.asksBack(it) } ?: false
                        fun sayLogged(s: String, into: AssistantTurnWriter?) { SpeechOut.say(app, s) { a, b, done -> into?.onPlayed(s, a, b, done) }; spoke = true }
                        // 念的那一份:太长的只念开头,后面接一句"后面的请看屏幕"(屏幕上、记录里是整段)
                        fun aloud(answer: String) = SentenceChunker.forSpeech(answer, turnZh)
                        when {
                            e.answer == null -> {
                                // 出错的提示也记一条(没有模型),时间线上看得到 AAC 当时说了什么
                                val ew = AssistantTurnWriter(app, AskRunner.threadId, nextSeq(AskRunner.threadId), turnSpan?.first, turnSpan?.second, fromModel = false)
                                sayLogged(if (zh) "现在答不上来,请看屏幕上的说明。" else "I can't answer right now. See the screen for why.", ew)
                            }
                            textOnly && e.lookedUp -> w?.onAnswer(e.result, e.answer)
                            textOnly -> { w?.onAnswer(e.result, e.answer); SentenceChunker().finish(aloud(e.answer)).forEach { sayLogged(it, w) } }
                            else -> { w?.onAnswer(e.result, e.answer); chunker.finish(aloud(e.answer)).forEach { sayLogged(it, w) } }
                        }
                        if (spoke && SpeechOut.speaking.value) {
                            answering = true
                            _state.value = State.Speaking
                        } else {
                            val nowMs = System.currentTimeMillis()
                            idleSince = maxOf(heardUpTo, nowMs - IDLE_LAG_GRACE_MS)
                            idleLimit = IDLE_AFTER_REPLY_MS
                            val talking = detector.started || detector.voicing
                            backToListening()
                            if (!talking) dropStale(nowMs)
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
                        // 回答完以后在等识别器赶上来好丢掉在途的话:它一直没赶上来(卡住了)就不等了
                        if (dropStaleAt > 0 && now - dropStaleAskedAt >= STALE_WAIT_MS) flushStale()
                        // 没人在说、不在想:识别器听到的这段时间(开始后 10 秒、回答完 1 秒)里没人说话,就结束
                        // (正在丢掉在途的话时先不算:钟从丢完起算)
                        if (!thinking && !answering && !collecting && !ignoreSentences && !detector.started && heardUpTo - idleSince >= idleLimit) {
                            finishNow(sink, ticker, EndReason.NO_SPEECH); return
                        }
                        // 识别器 30 秒没出一帧(卡住了):按墙钟结束
                        if (!thinking && now - lastVoiceEventAt >= STALLED_MS) { finishNow(sink, ticker, EndReason.NO_SPEECH); return }
                    }
                }
            }
        } finally {
            ConversationFeed.detach(sink); SpeechOut.echoCancelling = false
            canceller?.let { c -> if (c.frames > 0) Logger.i(TAG, "回声消除:${c.frames} 帧,平均每帧 ${"%.2f".format(c.nanos / 1e6 / c.frames)} ms,回声衰减 ${"%.0f".format(c.erleDb)} dB,重来 ${c.resets} 次,丢帧跳过 ${c.clockSkips} 次,重新对时 ${c.clockResyncs} 次,两种钟走开 ${"%.1f".format(c.clockDriftMs)} ms") }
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
        // 回答还在出就结束了(CONV-13、CONV-15):先关闸再停声音,模型后面出来的字不念、不记,模型那边的调用也停掉
        val g = currentGate
        currentGate = null
        val arriving = g != null && !g.done
        // 结果还没交到记这一轮的那一头(还在出,或者刚回来、还排着队):这一轮只记念到的,和按「停」一样
        val unhandled = g != null && !g.handled
        g?.close()
        currentWriter?.onStopped(stillArriving = unhandled)
        // 结果已经回来、还排着队没处理,对话就结束了(队列跟着关掉,那个结果不会再处理):在这里补上是谁答的、查没查记录
        if (g != null && g.done && !g.handled) { g.handled = true; g.result?.let { currentWriter?.onAnswer(it, null) } }
        currentWriter = null
        // 先停模型那边的调用,再叫语音引擎停(引擎忙的时候叫停要等它)
        if (g != null && arriving) AskRunner.stopSpoken(g.ticket)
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
