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
    /** 开始以后、或者回答完以后,这么久没人说话就结束(jet 定的) */
    const val IDLE_END_MS = 10_000L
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

    val isOn: Boolean get() = _state.value.let { it is State.Listening || it is State.Hearing || it is State.Thinking || it is State.Speaking || it is State.Starting }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
    private var job: Job? = null
    private var events: Channel<Event>? = null

    private sealed interface Event {
        data class Voice(val speech: Boolean, val at: Long) : Event
        data class Interim(val text: String) : Event
        data class Sentence(val text: String) : Event
        data class FlushDone(val supported: Boolean, val drop: Boolean) : Event
        data object AnswerDone : Event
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
    fun start(context: Context): Boolean {
        if (isOn) return false
        val app = context.applicationContext
        if (!com.jetzhu.aac.stt.ModelDownloader.isSherpaReady(app)) { _state.value = State.Unavailable(Why.NO_RECOGNISER); return false }
        if (!com.jetzhu.aac.query.LlmRouter.hasAnyProvider(app)) { _state.value = State.Unavailable(Why.NO_MODEL); return false }
        _state.value = State.Starting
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
            run(app, ch)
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

    private suspend fun run(app: Context, ch: Channel<Event>) {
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
        var ignoreSentences = true  // 开始时先定稿一次:那之前环境里没说完的半句单独成段,不算进第一轮
        val startedAt = System.currentTimeMillis()
        var idleSince = startedAt
        var screenOffMs = 0L
        var lastTick = startedAt

        ConversationFeed.attach(sink)
        Logger.i(TAG, "对话开始,等识别器")
        var live = false   // 识别器真的在听了(刚开始录音时它要先载入,模拟器上要十来秒)
        var heardUpTo = 0L  // 识别器处理到的那一帧的采集时刻:10 秒的钟按它走,识别落后时钟也跟着慢
        var lastVoiceEventAt = 0L
        val ticker = scope.launch { while (isActive) { delay(200); ch.trySend(Event.Tick) } }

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
                        if (!thinking && !collecting && detector.started && e.text.isNotBlank()) _state.value = State.Hearing(e.text)
                    }
                    is Event.Sentence -> if (!ignoreSentences && !thinking && (detector.started || collecting)) sentences += e.text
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
                            // 先定稿一次:开始之前环境里没说完的半句单独成段,不算进第一轮
                            scope.launch { ConversationFeed.flush(); ch.trySend(Event.FlushDone(supported = true, drop = true)) }
                            continue
                        }
                        if (thinking || collecting || ignoreSentences) continue
                        when (detector.onVoice(e.speech, e.at)) {
                            TurnDetector.Verdict.ENDED -> endTurn(drop = false)
                            TurnDetector.Verdict.TOO_SHORT -> backToListening()
                            TurnDetector.Verdict.NONE -> if (detector.started && _state.value == State.Listening) _state.value = State.Hearing(lastInterim)
                        }
                    }
                    Event.SendNow -> if (!thinking && (detector.started || lastInterim.isNotBlank())) endTurn(drop = false)
                    Event.DropTurn -> if (!thinking && (detector.started || lastInterim.isNotBlank())) endTurn(drop = true)
                    is Event.FlushDone -> {
                        if (ignoreSentences) { ignoreSentences = false; sentences.clear(); continue }
                        collecting = false
                        val text = (if (e.supported) sentences.joinToString(" ") else lastInterim).trim()
                        if (e.drop || !TurnDetector.enoughText(text)) {
                            Logger.i(TAG, if (e.drop) "这一轮不发(用户点了不发)" else "这一轮太短,不算")
                            backToListening()
                            continue
                        }
                        thinking = true
                        _state.value = State.Thinking
                        val locked = (app.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
                        val recordsAllowed = !(locked && ApiKeyStore.isConvLockedChatOnly(app))
                        val t0 = System.currentTimeMillis()
                        val sent = AskRunner.ask(app, text, spoken = true, recordsAllowed = recordsAllowed) {
                            Logger.i(TAG, "这一轮回答完了(${System.currentTimeMillis() - t0} ms)")
                            ch.trySend(Event.AnswerDone)
                        }
                        if (!sent) { Logger.w(TAG, "正在回答别的问题,这一轮没发"); thinking = false; backToListening() }
                    }
                    Event.AnswerDone -> {
                        thinking = false
                        idleSince = maxOf(heardUpTo, System.currentTimeMillis() - IDLE_LAG_GRACE_MS)
                        backToListening()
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
                        // 没人在说、不在想:识别器听到的 10 秒里没人说话,就结束
                        if (!thinking && !collecting && !detector.started && heardUpTo - idleSince >= IDLE_END_MS) {
                            finishNow(sink, ticker, EndReason.NO_SPEECH); return
                        }
                        // 识别器 30 秒没出一帧(卡住了):按墙钟结束
                        if (!thinking && now - lastVoiceEventAt >= STALLED_MS) { finishNow(sink, ticker, EndReason.NO_SPEECH); return }
                    }
                }
            }
        } finally {
            ConversationFeed.detach(sink)
            ticker.cancel()
        }
    }

    private fun finishNow(sink: ConversationSink, ticker: Job, reason: EndReason) {
        ConversationFeed.detach(sink)
        ticker.cancel()
        finish(reason)
    }

    private fun finish(reason: EndReason) {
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
