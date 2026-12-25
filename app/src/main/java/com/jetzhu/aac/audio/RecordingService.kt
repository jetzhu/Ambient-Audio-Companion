package com.jetzhu.aac.audio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.room.withTransaction
import com.jetzhu.aac.MainActivity
import com.jetzhu.aac.R
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.EncryptedFileStore
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.ForgetDao
import com.jetzhu.aac.data.RecordingDao
import com.jetzhu.aac.data.RecordingEntity
import com.jetzhu.aac.data.TranscriptSegmentDao
import com.jetzhu.aac.data.TranscriptSegmentEntity
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.stt.LangText
import com.jetzhu.aac.stt.LiveTranscriber
import com.jetzhu.aac.stt.SherpaLiveTranscriber
import com.jetzhu.aac.stt.SherpaOnnxProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 后台录音前台服务(Step 6 重构版)。
 *
 * 跟 Step 2 版的区别:
 * - 用 [AudioRecorderEngine] 取代 MediaRecorder,拿到 raw PCM
 * - PCM 流分两路:[OpusEncoder] 编码 + [VadFrameChecker] 决策切片
 * - **VAD-driven 切片**:到达 user-config 切片时长后,等 VAD silence ≥ 2s
 *   才真切;最多多录 30s(防长时间无停顿连续讲话)。边界永远在自然停顿处。
 *
 * 切片旋转:rotate 时立即开新 encoder(无 gap),老 encoder 异步 finish + 加密入库。
 *
 * 优雅停止:cancel 协程后 finally + NonCancellable 收尾当前切片,保证不丢。
 */
class RecordingService : Service() {

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)

    private lateinit var store: EncryptedFileStore
    private lateinit var dao: RecordingDao
    private lateinit var transcriptDao: TranscriptSegmentDao
    private lateinit var db: AacDatabase
    private lateinit var forgetDao: ForgetDao
    private lateinit var notificationManager: NotificationManager

    // ---- 实时转写(Stage D):sherpa-onnx 流式,直连 live PCM ----
    // 录音的加密切片照旧;额外开一路把 PCM 喂 sherpa 流,endpoint 即时出段写库。
    // 解耦:转写走独立 Channel + 协程,慢了只丢转写、绝不拖累录音/编码主路。
    @Volatile private var sherpaProvider: SherpaOnnxProvider? = null
    /** 正在加载的那一份(同一时刻只加载一份,见 [getSherpaProvider]) */
    private var sherpaLoad: Deferred<SherpaOnnxProvider?>? = null
    private val sherpaLoadLock = Any()
    /** sherpa 加载失败后的冷却:不在每个切片边界都换过去、重载一遍模型再落回 Google */
    private val sherpaInitBackoff = SherpaInitBackoff()
    /** 录音那一路往这里放给识别的帧(trySend,永不等);null = 当前没有接收的会话(停了 / 作废了) */
    private var transcriptChannel: Channel<CapturedFrame>? = null
    /** 最近开的那一路实时转写会话(作废了还没收尾的也在这儿,下一路先等它,见 [startTranscription]) */
    @Volatile private var live: LiveSession? = null
    /** 看着实时转写:卡住 / 死了另起,sherpa 好了换过去(只在 collect 协程上用) */
    private val liveSupervisor = LiveSupervisor()
    /** 刚换了一片:下一帧在切片边界上看一眼要不要换引擎(collect 协程独占) */
    private var liveBoundaryPending = false
    /** 后台补下 sherpa 的只跑一个(Google 会话每起一路都会想下) */
    private val sherpaBgDownload = AtomicBoolean(false)
    /** 对话要求"现在定稿":转写协程处理下一帧时执行(会话不是线程安全的),完成后回报识别器支不支持 */
    @Volatile private var flushRequest: CompletableDeferred<Boolean>? = null

    /** 当前切片的 recordingId(段写库要 FK);openNewSlice 时生成 + 落占位行 */
    @Volatile private var currentRecordingId: String? = null

    // 录音引擎(SharedFlow 出 PCM)
    private val audioEngine: FrameSource = AudioRecorderEngine()
    private val vad = VadFrameChecker()

    // 切片状态(由 collect 协程独占访问,无锁)
    private var currentEncoder: OpusEncoder? = null
    private var currentTmpFile: File? = null
    private var currentSliceStartMs: Long = 0L
    private var inSilenceMs: Long = 0L

    // PCM accumulator,凑够 480 samples 喂 VAD
    private var vadAccum: FloatArray = FloatArray(0)

    // 切片旋转锁 — rotate 时与 stop 互斥
    private val rotateMutex = Mutex()

    // ---- 忘掉一段(FGT-1)要动到正在录的这一片时 ----
    /** 有人要求"在这里切一刀":collect 协程在下一帧执行(切片状态归它独占),完成后回报切成了没有 */
    @Volatile private var cutRequest: CutRequest? = null

    private class CutRequest(val discardLive: Boolean) {
        val done = CompletableDeferred<Boolean>()
    }
    /** 正在落盘(收尾编码 + 加密 + 改库)的切片数 */
    private val persisting = MutableStateFlow(0)

    private var sessionStartMs: Long = 0L
    // persistOldSlice 在多个并发协程里 ++,必须原子;collector / 通知线程也读它
    private val completedSlices = AtomicInteger(0)

    private var collectJob: Job? = null

    // 暂停状态
    private var resumeJob: Job? = null
    @Volatile private var pausedResumeAtMs: Long = 0L

    private val callListener by lazy { CallStateListener(applicationContext) }

    // R3 屏幕感知:亮→云端实时;熄屏>1min→延后。更新 ScreenStateMonitor;屏亮补跑延后占位。
    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_ON -> {
                    com.jetzhu.aac.stt.ScreenStateMonitor.onScreenOn()
                    maybeReprocessDeferred()
                    maybeRunRepass("screen-on")
                }
                Intent.ACTION_POWER_CONNECTED -> {
                    maybeRunRepass("power-connected")
                    maybeRunRetention("power-connected")
                    maybeRunNotes("power-connected")
                    maybeRunSync("power-connected")
                }
                Intent.ACTION_SCREEN_OFF -> com.jetzhu.aac.stt.ScreenStateMonitor.onScreenOff()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        serviceScope.launch {
            com.jetzhu.aac.converse.ConversationController.state.collect {
                if (RecordingController.state.value !is RecordingState.Idle) try { refreshNotification() } catch (_: Exception) {}
            }
        }
        store = EncryptedFileStore(applicationContext)
        AacDatabase.get(applicationContext).let {
            db = it
            dao = it.recordingDao()
            transcriptDao = it.transcriptDao()
            forgetDao = it.forgetDao()
        }
        ConversationFeed.flushHandler = {
            val req = CompletableDeferred<Boolean>()
            flushRequest = req
            // 正常一帧 100 毫秒内就轮到;转写落后时最多等 1.5 秒
            withTimeoutOrNull(1_500) { req.await() } ?: run { if (flushRequest === req) flushRequest = null; false }
        }
        RecordingController.liveCapture = object : RecordingController.LiveCapture {
            override suspend fun settle(cut: Boolean, discardLive: Boolean): Boolean = settleSlices(cut, discardLive)
            override fun currentCaptureId(): String? = currentRecordingId.takeIf { collectJob?.isActive == true }
            override fun currentTmpName(): String? = currentTmpFile?.name
        }
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        // 来电监听:通话开始 → 自动 PAUSE,通话结束 → 自动 RESUME
        // 没有 READ_PHONE_STATE 权限就跳过(用户没授不影响录音功能)
        callListener.start()
        // 屏幕态:初始化 + 注册广播(SCREEN_ON/OFF 必须运行时注册)
        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        com.jetzhu.aac.stt.ScreenStateMonitor.init(pm.isInteractive)
        androidx.core.content.ContextCompat.registerReceiver(
            this,
            screenReceiver,
            android.content.IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_POWER_CONNECTED)   // 3d-ii:插充电 → 触发省电档重转
            },
            androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        // 3d-ii 周期 tick:每 30s 按"重转时机"设置检查并 drain(ASAP 持续补质量 / Wi-Fi+充电 条件就绪即跑)
        serviceScope.launch {
            while (true) {
                kotlinx.coroutines.delay(30_000)
                maybeRunRepass("tick")
                maybeRunRetention("tick")
                maybeRunNotes("tick")
                maybeRunSync("tick")
            }
        }
        Logger.i(TAG, "RecordingService onCreate")
    }

    // 3d-ii 高质量重转触发:防止并发 drain 堆叠
    private val repassDraining = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 是否在充电(BatteryManager)。 */
    private fun isCharging(): Boolean =
        (getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager)?.isCharging == true

    /** 是否在不计费的 Wi-Fi(用于"省电:Wi-Fi+充电"判断 + 避免蜂窝流量)。 */
    private fun isUnmeteredWifi(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    /**
     * 按用户「重转触发时机」设置(3d-ii)自动跑高质量重转。
     * MANUAL→不自动;WIFI_CHARGING→仅充电+Wi-Fi;ASAP→联网即跑(引擎可达性由 QwenReprocessor 自行跳过)。
     * 引擎=NONE 直接跳过。drain 单飞(repassDraining 守卫)。
     */
    private fun maybeRunRepass(reason: String) {
        if (ApiKeyStore.getOfflineSttModel(applicationContext) == ApiKeyStore.OfflineSttModel.NONE) return
        val trigger = ApiKeyStore.getRepassTrigger(applicationContext)
        val gateOk = when (trigger) {
            ApiKeyStore.RepassTrigger.MANUAL -> return
            ApiKeyStore.RepassTrigger.WIFI_CHARGING -> isCharging() && isUnmeteredWifi()
            ApiKeyStore.RepassTrigger.ASAP -> true
        }
        if (!gateOk) return
        if (!repassDraining.compareAndSet(false, true)) return  // 已在跑
        serviceScope.launch {
            try {
                val n = com.jetzhu.aac.stt.QwenReprocessor(applicationContext).drain(
                    shouldContinue = {
                        // 每轮重读设置:切到「手动」即停;WIFI_CHARGING 条件掉了也停;ASAP 跑到清空
                        when (ApiKeyStore.getRepassTrigger(applicationContext)) {
                            ApiKeyStore.RepassTrigger.MANUAL -> false
                            ApiKeyStore.RepassTrigger.WIFI_CHARGING -> isCharging() && isUnmeteredWifi()
                            ApiKeyStore.RepassTrigger.ASAP -> true
                        }
                    }
                )
                if (n > 0) Logger.i(TAG, "重转 drain($reason/${trigger.key}) 完成 $n 段")
            } catch (e: Throwable) {
                Logger.w(TAG, "重转 drain 异常", e)
            } finally {
                repassDraining.set(false)
            }
        }
    }

    /**
     * 保留与清理(CAP-7):删过期音频;充电时顺带检查文字空间上限。
     * RetentionRunner 自己限频(12 小时一次),这里只管触发。
     */
    private fun maybeRunRetention(reason: String) {
        serviceScope.launch {
            com.jetzhu.aac.records.RetentionRunner.maybeRun(applicationContext, isCharging(), reason)
        }
    }

    /**
     * 写笔记(NOTE-1、NOTE-10):结束了的段交给模型写成笔记,一天的笔记再汇总成日摘要。
     * 什么时候可以跑(触发时机设置)、多久跑一次,NotesRunner 自己把关,这里只管触发。
     */
    private fun maybeRunNotes(reason: String) {
        serviceScope.launch {
            com.jetzhu.aac.notes.NotesRunner.maybeRun(applicationContext, isCharging(), isUnmeteredWifi(), reason)
        }
    }

    /** 同步到自己的电脑(STO-4):什么时候可以跑、多久跑一次,SyncRunner 自己把关。 */
    private fun maybeRunSync(reason: String) {
        serviceScope.launch {
            com.jetzhu.aac.sync.SyncRunner.maybeRun(applicationContext, reason)
        }
    }

    /** 屏亮时:若处于云端实时模式,补跑一次云端批量重转,填熄屏期间的延后占位段(R3)。 */
    private fun maybeReprocessDeferred() {
        if (!ApiKeyStore.isRealtimeSttCloud(applicationContext)) return
        if (!com.jetzhu.aac.stt.CloudSttRouter.hasAnyProvider(applicationContext)) return
        serviceScope.launch {
            try {
                val r = com.jetzhu.aac.stt.QwenReprocessor(applicationContext).runOnce(forceCloud = true)
                Logger.i(TAG, "屏亮补跑延后占位重转: $r")
            } catch (e: Throwable) {
                Logger.w(TAG, "延后占位重转异常", e)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart()
            ACTION_STOP -> handleStop()
            ACTION_PAUSE -> {
                val dur = intent.getLongExtra(EXTRA_PAUSE_DURATION_MS, 10 * 60_000L)
                handlePause(dur)
            }
            ACTION_RESUME -> handleResume()
            ACTION_REDUCE_PAUSE -> {
                val dur = intent.getLongExtra(EXTRA_PAUSE_DURATION_MS, 10 * 60_000L)
                handleReducePause(dur)
            }
            ACTION_VOICE_PAUSE -> handleVoicePause()
            ACTION_CONVERSATION_STOP -> com.jetzhu.aac.converse.ConversationController.stop()
            else -> Logger.w(TAG, "未知 action: ${intent?.action}")
        }
        return START_NOT_STICKY
    }

    private fun handleStart() {
        if (collectJob?.isActive == true) {
            Logger.d(TAG, "已经在录音,忽略 START")
            return
        }

        sessionStartMs = System.currentTimeMillis()
        completedSlices.set(0)
        liveSupervisor.onRecordingStarted()
        startForegroundCompat(buildNotification())

        // 开第一片
        try {
            openNewSlice(sessionStartMs)
        } catch (e: Exception) {
            Logger.e(TAG, "OpusEncoder 启动失败", e)
            RecordingController.updateState(RecordingState.Error("Opus 启动失败: ${e.message}"))
            stopForegroundCompat()
            stopSelf()
            return
        }

        // 启录音 + 启 PCM 消费
        audioEngine.start(serviceScope)
        startTranscription(sessionStartMs)
        publishRecordingState()

        collectJob = serviceScope.launch {
            try {
                // 5 秒一次通知刷新(独立协程)
                val notifyJob = launch {
                    while (isActive) {
                        delay(RecorderConfig.TICK_MS)
                        refreshNotification()
                    }
                }
                try {
                    audioEngine.frames.collect { f ->
                        processFrame(f)
                    }
                } finally {
                    notifyJob.cancel()
                }
            } catch (_: CancellationException) {
                Logger.d(TAG, "PCM 消费协程被取消(stop)")
            } catch (e: Throwable) {
                Logger.e(TAG, "PCM 消费异常", e)
                RecordingController.updateState(RecordingState.Error(e.message ?: "未知错误"))
            }
        }
    }

    private fun handleStop() {
        Logger.i(TAG, "收到 STOP,准备收尾")
        serviceScope.launch {
            // 取消 pending resume(如有)
            resumeJob?.cancel(); resumeJob = null
            pausedResumeAtMs = 0L
            // 1. 停 AudioRecord:不再 emit 新 frame
            audioEngine.stop()
            // 2. cancel collect 协程
            collectJob?.cancelAndJoin()
            collectJob = null
            // 3. 收尾当前切片(NonCancellable 保证落盘)
            withContext(NonCancellable) {
                closeCurrentSlice(reason = "stop")
                stopTranscription()
            }
            RecordingController.updateState(RecordingState.Idle)
            // 最后一段交给电脑:过了"等一等"的时限就交,不在 Wi-Fi 上就等连上(由系统任务来跑,停了录音 App 在后台也行)
            com.jetzhu.aac.sync.SyncJob.scheduleAfterRecordingStops(applicationContext)
            stopForegroundCompat()
            stopSelf()
        }
    }

    /**
     * 暂停录音 [durationMs] 毫秒。Service 保持 foreground,不录音。
     * 叠加:当前已是 Paused,resumeAtMs 累加 durationMs。
     */
    private fun handlePause(durationMs: Long) {
        Logger.i(TAG, "收到 PAUSE +${durationMs}ms")
        val now = System.currentTimeMillis()
        val current = RecordingController.state.value
        val newResumeAt = when (current) {
            is RecordingState.Paused -> current.resumeAtMs + durationMs // 累加
            else -> now + durationMs
        }
        serviceScope.launch {
            if (current is RecordingState.Recording) {
                // 停录,收尾当前切片
                audioEngine.stop()
                collectJob?.cancelAndJoin()
                collectJob = null
                withContext(NonCancellable) {
                    closeCurrentSlice(reason = "pause")
                    stopTranscription()
                }
            }
            pausedResumeAtMs = newResumeAt
            val sessionStartMs = when (current) {
                is RecordingState.Recording -> current.sessionStartMs
                is RecordingState.Paused -> current.sessionStartMs
                else -> this@RecordingService.sessionStartMs.takeIf { it > 0 } ?: now
            }
            this@RecordingService.sessionStartMs = sessionStartMs
            RecordingController.updateState(
                RecordingState.Paused(
                    sessionStartMs = sessionStartMs,
                    completedSlices = completedSlices.get(),
                    resumeAtMs = newResumeAt,
                )
            )
            refreshNotification()
            scheduleResume(newResumeAt)
        }
    }

    /**
     * 用户后悔多加了暂停时间 — 回退 [durationMs]。
     * 仅在 Paused 状态有效。剩余 ≤ 5s 则直接 resume。
     */
    private fun handleReducePause(durationMs: Long) {
        val current = RecordingController.state.value
        if (current !is RecordingState.Paused) {
            Logger.d(TAG, "handleReducePause: 当前不在 Paused,忽略")
            return
        }
        val now = System.currentTimeMillis()
        val newResumeAt = current.resumeAtMs - durationMs
        if (newResumeAt <= now + REDUCE_PAUSE_GRACE_MS) {
            Logger.i(TAG, "reduce pause 至 grace 内,直接 resume")
            handleResume()
        } else {
            Logger.i(TAG, "reduce pause -${durationMs}ms → 新 resumeAt=${newResumeAt}")
            pausedResumeAtMs = newResumeAt
            RecordingController.updateState(current.copy(resumeAtMs = newResumeAt))
            refreshNotification()
            scheduleResume(newResumeAt)
        }
    }

    /**
     * 语音设暂停时长:复用 sherpa 流式 + 自带 endpoint 听一句中/英口令 → [DurationParser] 解析 → 绝对设暂停。
     * 录音态:先停录释放麦再听;暂停态:麦已空,直接听。Idle:忽略。
     * 没听懂时:来自录音 → 退回设置里的入口单位暂停;来自暂停 → 保持原剩余。
     */
    private fun handleVoicePause() {
        val current = RecordingController.state.value
        if (current !is RecordingState.Recording && current !is RecordingState.Paused) {
            Logger.d(TAG, "handleVoicePause: 非录音/暂停态,忽略")
            return
        }
        serviceScope.launch {
            val provider = getSherpaProvider(respectBackoff = false)
            if (provider == null) {
                Logger.w(TAG, "voicePause: sherpa 未就位,语音不可用")
                RecordingController.updateVoiceState(RecordingController.VoiceState.Failed(""))
                delay(2500); RecordingController.updateVoiceState(RecordingController.VoiceState.Idle)
                return@launch
            }
            val sessionStart = when (current) {
                is RecordingState.Recording -> current.sessionStartMs
                is RecordingState.Paused -> current.sessionStartMs
                else -> sessionStartMs.takeIf { it > 0 } ?: System.currentTimeMillis()
            }
            // 录音态:先停录释放麦
            if (current is RecordingState.Recording) {
                audioEngine.stop()
                collectJob?.cancelAndJoin(); collectJob = null
                withContext(NonCancellable) {
                    closeCurrentSlice(reason = "voice_pause")
                    stopTranscription()
                }
            }
            // 听这段期间先取消 pending 自动恢复
            resumeJob?.cancel(); resumeJob = null

            RecordingController.updateVoiceState(RecordingController.VoiceState.Listening)
            val heard = captureVoiceCommand(provider)
            val ms = DurationParser.parseMs(heard)
            val now = System.currentTimeMillis()

            if (ms != null) {
                Logger.i(TAG, "voicePause 听到「$heard」→ ${ms}ms")
                enterPaused(now + ms, sessionStart)
                RecordingController.updateVoiceState(RecordingController.VoiceState.Heard(heard ?: "", ms))
            } else {
                Logger.i(TAG, "voicePause 没听懂(原话「${heard ?: ""}」)")
                val fallback = if (current is RecordingState.Paused) {
                    (current.resumeAtMs - now).coerceAtLeast(60_000L)  // 保持原剩余
                } else {
                    ApiKeyStore.getPauseDurationMs(applicationContext)   // 录音来的 → 入口单位兜底
                }
                enterPaused(now + fallback, sessionStart)
                RecordingController.updateVoiceState(RecordingController.VoiceState.Failed(heard ?: ""))
            }
            delay(2500); RecordingController.updateVoiceState(RecordingController.VoiceState.Idle)
        }
    }

    /**
     * 开麦录一句,喂 sherpa 流式;命中 endpoint(用户说完静音)或 8s 超时即返回识别文本。
     * 调用前必须确保麦空闲(录音已停)。
     */
    private suspend fun captureVoiceCommand(provider: SherpaOnnxProvider): String? {
        val session = provider.newStreamSession() ?: return null
        audioEngine.start(serviceScope)
        var result: String?
        try {
            // 喂每帧给 sherpa 流;命中 endpoint(用户说完静音)即出第一段并停;8s 超时返回 null。
            // first() 取首段后干净地结束 collect,不抛 CancellationException 污染外层协程。
            result = withTimeoutOrNull(8_000L) {
                audioEngine.frames
                    .map { f -> session.feed(f.pcm) }
                    .filter { it.isNotEmpty() }
                    .map { segs -> segs.joinToString(" ") { it.text }.trim() }
                    .first()
            }
        } finally {
            audioEngine.stop()
        }
        if (result.isNullOrBlank()) {
            result = session.finish().joinToString(" ") { it.text }.trim()
        }
        return result?.takeIf { it.isNotBlank() }
    }

    /** 进入(或更新到)暂停态:绝对 resumeAt + 重排自动恢复。 */
    private fun enterPaused(resumeAtMs: Long, sessionStart: Long) {
        pausedResumeAtMs = resumeAtMs
        this.sessionStartMs = sessionStart
        RecordingController.updateState(
            RecordingState.Paused(
                sessionStartMs = sessionStart,
                completedSlices = completedSlices.get(),
                resumeAtMs = resumeAtMs,
            )
        )
        refreshNotification()
        scheduleResume(resumeAtMs)
    }

    private fun scheduleResume(resumeAtMs: Long) {
        resumeJob?.cancel()
        resumeJob = serviceScope.launch {
            val wait = resumeAtMs - System.currentTimeMillis()
            if (wait > 0) {
                Logger.d(TAG, "scheduleResume: 等 ${wait}ms")
                delay(wait)
            }
            handleResume()
        }
    }

    /** 恢复录音(从 Paused 或 alarm-triggered) */
    private fun handleResume() {
        Logger.i(TAG, "收到 RESUME")
        val current = RecordingController.state.value
        if (current !is RecordingState.Paused) {
            Logger.d(TAG, "handleResume: 当前不在 Paused 状态,忽略")
            return
        }
        resumeJob?.cancel(); resumeJob = null
        pausedResumeAtMs = 0L
        liveSupervisor.onRecordingStarted()

        val now = System.currentTimeMillis()
        try {
            openNewSlice(now)
        } catch (e: Exception) {
            Logger.e(TAG, "resume: OpusEncoder 启动失败", e)
            RecordingController.updateState(RecordingState.Error("Resume 失败: ${e.message}"))
            stopForegroundCompat()
            stopSelf()
            return
        }
        audioEngine.start(serviceScope)
        startTranscription(now)
        publishRecordingState()

        collectJob = serviceScope.launch {
            try {
                val notifyJob = launch {
                    while (isActive) {
                        delay(RecorderConfig.TICK_MS)
                        refreshNotification()
                    }
                }
                try {
                    audioEngine.frames.collect { f -> processFrame(f) }
                } finally {
                    notifyJob.cancel()
                }
            } catch (_: CancellationException) {
                Logger.d(TAG, "PCM 消费协程被取消(stop)")
            } catch (e: Throwable) {
                Logger.e(TAG, "PCM 消费异常", e)
                RecordingController.updateState(RecordingState.Error(e.message ?: "未知错误"))
            }
        }
        refreshNotification()
    }

    /**
     * 每次 AudioRecord 出一帧(100ms / 1600 samples)调一次。
     * 1) 喂 encoder
     * 2) 累积 PCM,凑够 480 samples (30ms) 喂 VAD
     * 3) 根据 VAD silence + 用户设的切片时长决定是否 rotate
     */
    private suspend fun processFrame(frame: CapturedFrame) {
        val pcm = frame.pcm
        // 0. 有人要求在这里切一刀(用户忘掉的一段碰到了正在录的这一片):先切,这一帧算新的一片
        cutRequest?.let { req ->
            cutRequest = null
            req.done.complete(cutHere(req.discardLive))
        }

        // 0.5 看一眼实时转写(卡住 / 死了 / sherpa 下好了):要换就在这一帧换,这一帧给新的那一路
        try { superviseLive(frame.atMs) } catch (e: Throwable) { Logger.w(TAG, "看实时转写时出错", e) }

        // 1. 喂 encoder
        currentEncoder?.let { it.encode(pcm); CaptureStats.encoded.incrementAndGet() }

        // 1.5 喂实时转写(非阻塞;满了丢旧帧,只影响转写不拖累录音/编码)。对话也从这一份拿(C0)
        transcriptChannel?.trySend(frame)

        // 2. VAD 子帧分析
        // 拼接到 accum,按 480 samples 切
        val combined = if (vadAccum.isEmpty()) pcm else {
            val merged = FloatArray(vadAccum.size + pcm.size)
            System.arraycopy(vadAccum, 0, merged, 0, vadAccum.size)
            System.arraycopy(pcm, 0, merged, vadAccum.size, pcm.size)
            merged
        }

        var off = 0
        var shouldRotate = false
        while (off + VAD_FRAME_SAMPLES <= combined.size) {
            val frame = combined.copyOfRange(off, off + VAD_FRAME_SAMPLES)
            off += VAD_FRAME_SAMPLES

            val isSpeech = try {
                vad.isSpeechF(frame)
            } catch (e: Throwable) {
                Logger.w(TAG, "VAD isSpeech 异常,当 silence", e)
                false
            }
            inSilenceMs = if (isSpeech) 0L else (inSilenceMs + VAD_FRAME_MS)

            if (!shouldRotate && shouldCutSlice()) {
                shouldRotate = true
            }
        }

        // 余下不足 480 samples 留到下次
        vadAccum = if (off < combined.size) {
            combined.copyOfRange(off, combined.size)
        } else {
            FloatArray(0)
        }

        if (shouldRotate) {
            rotateSlice()
        }
    }

    private fun shouldCutSlice(): Boolean {
        val now = System.currentTimeMillis()
        val elapsed = now - currentSliceStartMs
        val targetMs = ApiKeyStore.getSliceDurationMs(applicationContext)
        return when {
            // 硬上限:超 target + 30s 强切
            elapsed >= targetMs + MAX_OVERSHOOT_MS -> {
                Logger.d(TAG, "切片硬上限触发 (${elapsed}ms >= ${targetMs}+${MAX_OVERSHOOT_MS}ms)")
                true
            }
            // 软目标:超 target 后等 VAD 静音 ≥ 2s 才切
            elapsed >= targetMs && inSilenceMs >= SILENCE_FOR_CUT_MS -> {
                Logger.d(TAG, "切片软目标触发 (${elapsed}ms >= ${targetMs}ms, silence ${inSilenceMs}ms)")
                true
            }
            else -> false
        }
    }

    /**
     * 旋转切片:close 旧的(异步加密入库),立刻开新的(无 gap)。
     * @return 换成了没有(新片的编码器起不来时旧片继续用,返回 false)
     */
    private suspend fun rotateSlice(): Boolean = rotateMutex.withLock {
        val oldEncoder = currentEncoder
        val oldFile = currentTmpFile
        val oldStartMs = currentSliceStartMs
        val oldRecordingId = currentRecordingId
        val newStartMs = System.currentTimeMillis()
        try {
            openNewSlice(newStartMs)
        } catch (e: Exception) {
            Logger.e(TAG, "rotate: 新片 OpusEncoder 启动失败", e)
            // 旧切片继续用
            return@withLock false
        }
        liveBoundaryPending = true
        // 异步收尾老切片。先记上"有一片在落盘"再放出去:等落盘的一方不会在这个空当里以为已经没有了
        if (oldRecordingId != null) {
            persisting.update { it + 1 }
            serviceScope.launch {
                try {
                    if (oldEncoder != null && oldFile != null) {
                        persistOldSlice(oldRecordingId, oldEncoder, oldFile, oldStartMs, newStartMs)
                    } else {
                        closeTextOnlySlice(oldRecordingId, oldStartMs, newStartMs)
                    }
                } finally {
                    persisting.update { it - 1 }
                }
            }
        }
        true
    }

    /**
     * 忘掉一段要动到正在录的这一片时,在 collect 协程里执行:收尾当前切片、另起一片。
     * @param discardLive 忘掉的那一段一直到刚才:实时转写里还没出来的丢掉(不出段,也不再发给云端),换一路新的会话接着转。
     *   那一段早就结束了时不丢 —— 还没出来的话是这会儿说的,不在要忘掉的里面。
     */
    private suspend fun cutHere(discardLive: Boolean): Boolean {
        if (!rotateSlice()) return false
        if (discardLive) {
            discardTranscription()
            startTranscription(currentSliceStartMs)
        }
        publishRecordingState()
        Logger.i(TAG, "按要求切了一刀(忘掉一段), 丢掉在途转写=$discardLive")
        return true
    }

    /**
     * 等正在落盘的切片写完;[cut] 时先把正在录的这一片收尾(见 [RecordingController.settleCapture])。可以从任何协程调。
     * 返回 true 后:此刻之前的音频要么已经是库里的切片,要么(管线正好被暂停 / 停止)由那边收尾完了。
     */
    private suspend fun settleSlices(cut: Boolean, discardLive: Boolean): Boolean {
        var cutDone = true
        if (cut && collectJob?.isActive == true) {
            val req = CutRequest(discardLive)
            cutRequest = req
            // collect 协程下一帧(约 100 毫秒)动手。这期间录音要是正好被暂停 / 停止,那边会自己收尾当前切片
            cutDone = withTimeoutOrNull(CUT_TIMEOUT_MS) { req.done.await() } ?: false
            if (cutRequest === req) cutRequest = null
        }
        // 等正在落盘的切片写完(加密一片要一两秒)
        val settled = withTimeoutOrNull(PERSIST_TIMEOUT_MS) { persisting.first { it == 0 } } != null
        return (cutDone || collectJob?.isActive != true) && settled
    }

    /** 只留文字的切片没有音频要落盘,但结束时间要记上(否则这一行永远停在"开始 = 结束")。 */
    private suspend fun closeTextOnlySlice(recordingId: String, sliceStartMs: Long, endMs: Long) {
        try {
            dao.finalizeSlice(recordingId, endTime = endMs, durationMs = endMs - sliceStartMs, filePath = "", fileSizeBytes = 0L)
        } catch (e: Throwable) {
            Logger.w(TAG, "记切片结束时间失败", e)
        }
    }

    /** 开启一个新的 OpusEncoder 写新文件 */
    private fun openNewSlice(startMs: Long) {
        // 仅文字模式:不编码/不落盘音频(转写照常,实时引擎吃内存 PCM)。encoder 留 null。
        val keepAudio = ApiKeyStore.getKeepAudio(applicationContext)
        if (keepAudio) {
            val tmp = File(cacheDir, "recording_tmp_$startMs.opus")
            if (tmp.exists()) tmp.delete()
            val enc = OpusEncoder(tmp)
            enc.start()
            currentEncoder = enc
            currentTmpFile = tmp
        } else {
            currentEncoder = null
            currentTmpFile = null
        }
        currentSliceStartMs = startMs
        inSilenceMs = 0L
        vadAccum = FloatArray(0)
        // 切片一开始就生成 id + 落占位行 — 实时转写段要靠它做 FK(切片要等旋转才持久化,
        // 但段在录音过程中就产出了)。持久化时 insert REPLACE 同 id 把占位行补全。
        val recId = UUID.randomUUID().toString()
        currentRecordingId = recId
        serviceScope.launch {
            try {
                dao.insert(
                    RecordingEntity(
                        id = recId,
                        startTime = startMs,
                        endTime = startMs,
                        durationMs = 0L,
                        filePath = "",                 // 占位,持久化时补
                        fileSizeBytes = 0L,
                        sampleRate = RecorderConfig.SAMPLE_RATE,
                        bitrateBps = RecorderConfig.BITRATE_BPS,
                        // 录的时候手机在哪个时区:"这段话算哪一天"按它算(REC-11)
                        timeZone = java.util.TimeZone.getDefault().id,
                    )
                )
            } catch (e: Throwable) {
                Logger.w(TAG, "占位 recording 行插入失败", e)
            }
        }
        Logger.i(TAG, "切片开始: rec=$recId (${if (keepAudio) "音频落盘" else "仅文字·丢音频"})")
    }

    /** finish encoder + 加密 + 更新占位行(同 id REPLACE)+ 删明文 */
    private suspend fun persistOldSlice(
        recordingId: String,
        encoder: OpusEncoder,
        tmp: File,
        sliceStartMs: Long,
        endMs: Long,
    ) {
        try {
            encoder.finish()
        } catch (e: Throwable) {
            Logger.w(TAG, "encoder.finish 失败", e)
        } finally {
            try { encoder.close() } catch (_: Throwable) {}
        }

        if (!tmp.exists() || tmp.length() == 0L) {
            Logger.w(TAG, "切片文件为空: ${tmp.name}(保留占位行 + 已出的实时转写段)")
            tmp.delete()
            return
        }

        // 用户忘掉的时间段碰到了这一片(FGT-1):音频不留,连加密都不做。行照样记上结束时间。
        if (forgetDao.overlaps(sliceStartMs, maxOf(endMs, sliceStartMs + 1))) {
            tmp.delete()
            closeTextOnlySlice(recordingId, sliceStartMs, endMs)
            Logger.i(TAG, "切片碰到已忘掉的时间段,音频不留: rec=$recordingId")
            return
        }

        val relPath = "recordings/$recordingId.opus.enc"
        when (val result = store.encryptInto(tmp, relPath)) {
            is AacResult.Success -> {
                val enc = result.value
                // ⚠️ 必须 UPDATE 不能 INSERT-REPLACE:REPLACE 会先 DELETE 占位行,
                // 触发 transcript_segments 的 ON DELETE CASCADE,把这切片的实时转写段全删掉。
                // UPDATE 原地改占位行(filePath/endTime/size),转写段安全保留。
                //
                // "再查一次忘掉的时间段"和"把音频路径记进库"在同一个事务里:加密要一两秒,这期间用户可能正好忘掉了
                // 这一段。事务保证两边谁先谁后都对 —— 这边先:那边扫库时看得到这个文件,会删;那边先:这边看得到记号,不留。
                val kept = db.withTransaction {
                    if (forgetDao.overlaps(sliceStartMs, maxOf(endMs, sliceStartMs + 1))) {
                        dao.finalizeSlice(recordingId, endTime = endMs, durationMs = endMs - sliceStartMs, filePath = "", fileSizeBytes = 0L)
                        false
                    } else {
                        dao.finalizeSlice(
                            id = recordingId,
                            endTime = endMs,
                            durationMs = endMs - sliceStartMs,
                            filePath = relPath,
                            fileSizeBytes = enc.length(),
                        ) > 0
                    }
                }
                if (!kept) {
                    // 忘掉了,或者这一行已经不在了(整段被忘掉 / 抹掉):不能留下没有行指着的音频文件
                    store.delete(relPath)
                    Logger.i(TAG, "切片音频不留(已忘掉,或它的记录已删): rec=$recordingId")
                    tmp.delete()
                    return
                }
                completedSlices.incrementAndGet()
                Logger.i(
                    TAG,
                    "切片入库: $relPath (${endMs - sliceStartMs}ms, ${enc.length()}B)"
                )
                publishRecordingState()
                refreshNotification()
            }
            is AacResult.Failure -> {
                // 加密失败:留着占位行 + 实时转写段(文本才是价值),只是没音频可重转
                Logger.e(TAG, "加密失败,切片无音频(转写保留): ${result.error.message}")
            }
        }
        tmp.delete()
    }

    /** Stop 时收尾当前切片 — 同步完成,保证落盘 */
    private suspend fun closeCurrentSlice(reason: String) {
        val encoder = currentEncoder
        val tmp = currentTmpFile
        val startMs = currentSliceStartMs
        val recId = currentRecordingId
        currentEncoder = null
        currentTmpFile = null
        if (recId == null) return
        persisting.update { it + 1 }
        try {
            if (encoder != null && tmp != null) {
                Logger.i(TAG, "closeCurrentSlice($reason): persisting ${tmp.name}")
                persistOldSlice(recId, encoder, tmp, startMs, System.currentTimeMillis())
            } else {
                closeTextOnlySlice(recId, startMs, System.currentTimeMillis())
            }
        } finally {
            persisting.update { it - 1 }
        }
    }

    // ---------------- 实时转写(sherpa-onnx 流式)----------------

    /** 开一路实时转写:独立 Channel + 协程,绝不阻塞录音主路。引擎按可用性选(见 selectTranscriber)。 */
    private fun startTranscription(sessionStartMs: Long) {
        // 满了丢旧帧;丢的记数(C0:对话那一头慢只丢转写这一份,时间线一帧不少)
        val ch = recognitionChannel()
        transcriptChannel = ch
        val session = LiveSession(ch)
        val discard = session.discard
        // 上一路会话还没收尾(刚被作废 / 换引擎,见 discardTranscription、superviseLive)时先等它:同一个识别器不同时跑两路。
        // 等的这会儿新的音频帧在 ch 里排着,不丢。慢但在走的照等;卡住了才丢下它(见 LiveSession.stop)
        val previous = live
        live = session
        val job = serviceScope.launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
            if (previous != null && !previous.isAbandoned) {
                try {
                    val t0 = System.currentTimeMillis()
                    if (!previous.stop()) {
                        Logger.w(TAG, "上一路实时转写 ${System.currentTimeMillis() - t0}ms 没收尾(卡在 ${previous.gaveUpBecause}),丢下它")
                    }
                } catch (e: CancellationException) {
                    previous.abandon(); throw e
                }
            }
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            // 段回调:从任意线程(sherpa 同步 / Google 主线程回调)都安全地异步写库。
            // 时间基准用这一路会话自己的开始时间(闭包里的 sessionStartMs),不读会变的成员变量:
            // 会话换了之后才回来的迟到段,时间不会被算到新会话头上
            val onSeg: (LiveTranscriber.Seg) -> Unit = { raw ->
                // 文字过滤(第 8.4 节):和 AAC 出声重叠的段,和它那时念的话比;是 AAC 自己的话就不当成有人说的
                val seg = if (raw.pending || raw.text.isBlank()) raw else {
                    val said = com.jetzhu.aac.converse.SpeechOut.spokenAround(sessionStartMs + raw.startMs, sessionStartMs + raw.endMs)
                    when (val v = com.jetzhu.aac.converse.EchoTextFilter.judge(raw.text, said)) {
                        com.jetzhu.aac.converse.EchoTextFilter.Verdict.Keep -> raw
                        com.jetzhu.aac.converse.EchoTextFilter.Verdict.Drop -> { CaptureStats.echoTextDropped.incrementAndGet(); null }
                        is com.jetzhu.aac.converse.EchoTextFilter.Verdict.Trim -> { CaptureStats.echoTextTrimmed.incrementAndGet(); raw.copy(text = v.text) }
                    }
                }
                if (seg != null && !discard.get()) {
                    serviceScope.launch { writeLiveSegment(seg, sessionStartMs) }
                    // 也给对话(有人接时);占位段没有可用的字
                    if (!seg.pending && seg.text.isNotBlank()) ConversationFeed.sink?.let { s ->
                        try { s.onSentence(seg.text, sessionStartMs + seg.startMs, sessionStartMs + seg.endMs) } catch (e: Throwable) { Logger.w(TAG, "对话收句子出错", e) }
                    }
                    if (!seg.pending && seg.text.isNotBlank()) ConversationFeed.hotWordSink?.let { s ->
                        try { s.onSentence(seg.text, sessionStartMs + seg.startMs, sessionStartMs + seg.endMs) } catch (e: Throwable) { Logger.w(TAG, "唤醒词收句子出错", e) }
                    }
                }
            }
            // 实时行:在途假设推给 UI(不入库),也给对话
            val onInterim: (String) -> Unit = {
                if (!discard.get()) {
                    RecordingController.updateInterim(it)
                    ConversationFeed.sink?.let { s -> try { s.onInterim(it) } catch (e: Throwable) { Logger.w(TAG, "对话收在途文字出错", e) } }
                    ConversationFeed.hotWordSink?.let { s -> try { s.onInterim(it) } catch (e: Throwable) { Logger.w(TAG, "唤醒词收在途文字出错", e) } }
                }
            }
            val transcriber = selectTranscriber(onSeg, onInterim) ?: run {
                Logger.w(TAG, "实时转写跳过 — 无可用引擎(sherpa 下载中 / 无 Google SODA)")
                return@launch
            }
            // 选的这会儿这一路已经被丢下了(停录超时):没人会再释放它,自己释放
            if (!session.attach(transcriber)) {
                try { transcriber.release() } catch (_: Throwable) {}
                Logger.i(TAG, "实时转写会话还没开始就被丢下了")
                return@launch
            }
            Logger.i(TAG, "实时转写会话启动: ${transcriber.javaClass.simpleName}")
            val voice = ConversationVoice()
            // 喂帧循环在 LiveSession.run 里(测试和这里用同一份);这里只给录音服务自己的那几件事
            session.run(transcriber, object : LiveSession.Hooks {
                // 给识别那一份先过回声处理(没有对话时原样);录进时间线的不经过这里
                override fun prepare(f: CapturedFrame): FloatArray {
                    val pcm = if (ConversationFeed.playbackGate?.invoke(f.atMs) == true) { CaptureStats.recognitionGated.incrementAndGet(); FloatArray(f.pcm.size) }
                        else try { ConversationFeed.echoStage.process(f.pcm, f.atMs) } catch (e: Throwable) { f.pcm }
                    CaptureStats.recognitionFed.incrementAndGet()
                    return pcm
                }

                override fun afterFeed(t: LiveTranscriber, pcm: FloatArray, f: CapturedFrame) {
                    // 有对话在听时:在处理过的这一份上算有没有人声,报给它(CONV-4)
                    ConversationFeed.sink?.let { s -> voice.frame(pcm)?.let { sp -> try { s.onVoice(sp, f.atMs) } catch (_: Throwable) {} } }
                    // 对话要求现在定稿
                    flushRequest?.let { req ->
                        flushRequest = null
                        val ok = try { t.flush() } catch (e: Throwable) { Logger.w(TAG, "定稿出错", e); false }
                        req.complete(ok)
                    }
                }

                override fun beforeFinish() { flushRequest?.let { flushRequest = null; it.complete(false) } }
                override fun info(msg: String) = Logger.i(TAG, msg)
                override fun warn(msg: String, e: Throwable?) = Logger.w(TAG, msg, e)
            })
            Logger.i(TAG, "实时转写会话结束")
        }
        session.job = job
        job.start()
    }

    /**
     * 每帧在 collect 协程上看一眼实时转写这一路(便宜:几个字段;查模型文件只在切片边界 / 会话死了时)。
     * 卡住了丢下另起;死了另起(或换 sherpa);sherpa 下好了在切片边界换过去。见 [LiveSupervisor]。
     * @param frameAtMs 这一帧的采集时刻:要另起的话,新的那一路从这一帧开始,时间也从这里算
     */
    private fun superviseLive(frameAtMs: Long) {
        val boundary = liveBoundaryPending
        liveBoundaryPending = false
        val s = live ?: return
        if (transcriptChannel == null || s.channel !== transcriptChannel) return   // 停了 / 作废了:那边会接上
        val now = System.currentTimeMillis()
        val t = s.transcriber
        val engine = when {
            t is com.jetzhu.aac.stt.GoogleLiveTranscriber -> LiveSupervisor.Engine.GOOGLE
            t != null -> LiveSupervisor.Engine.OTHER
            s.job?.isCompleted == true -> LiveSupervisor.Engine.NONE
            else -> LiveSupervisor.Engine.PENDING
        }
        // 协程自己没了(出异常退出)而通道还开着:帧没人喂,也算死了
        val dead = if (t != null && s.job?.isCompleted == true) "job-ended"
            else try { t?.deadReason(now) } catch (_: Throwable) { null }
        val busy = s.feedBusyMs(now)
        val from = t?.javaClass?.simpleName ?: "无"
        when (liveSupervisor.decide(now, engine, dead, busy, boundary) { sherpaUsableNow() }) {
            LiveSupervisor.Decision.KEEP -> return
            LiveSupervisor.Decision.HOLD_OFF -> {
                Logger.w(TAG, "实时转写($from)不行了(${dead ?: "feed 卡 ${busy}ms"}),这一小时另起次数已满,先不动,下一片再看;录音照常")
                return
            }
            LiveSupervisor.Decision.RESTART_WEDGED -> {
                Logger.w(TAG, "实时转写($from)一次 feed 卡了 ${busy}ms → 丢下它,另起一路;录音照常")
                transcriptChannel = null
                s.abandon()
            }
            LiveSupervisor.Decision.RESTART_DEAD -> {
                Logger.w(TAG, "实时转写($from)会话死了($dead)→ 收尾它,另起一路")
                transcriptChannel = null
                s.channel.close()
            }
            LiveSupervisor.Decision.SWITCH_TO_SHERPA -> {
                Logger.i(TAG, "sherpa 已就位 → 实时转写从 $from 换到 sherpa(${if (boundary) "切片边界" else "原会话死了: $dead"})")
                transcriptChannel = null
                s.channel.close()
            }
        }
        startTranscription(frameAtMs)
    }

    /**
     * sherpa 模型文件齐了且没在下载 / 解压(解压时文件是一个个写的,不能半截就用),
     * 而且最近没加载失败过(失败了换过去也是落回 Google,每一片都白白重载一次模型,见 [SherpaInitBackoff])
     */
    private fun sherpaUsableNow(): Boolean {
        val st = com.jetzhu.aac.stt.ModelDownloader.sherpa.value
        if (st is com.jetzhu.aac.stt.ModelDownloader.Status.Downloading ||
            st is com.jetzhu.aac.stt.ModelDownloader.Status.Extracting) return false
        if (!com.jetzhu.aac.stt.ModelDownloader.isSherpaReady(applicationContext)) return false
        return sherpaInitBackoff.allowed(System.currentTimeMillis(), sherpaModelStamp())
    }

    /** sherpa 模型文件的"样子"(字节数 + 修改时间):重下了就变,加载失败的冷却随之作废 */
    private fun sherpaModelStamp(): Long {
        val dir = com.jetzhu.aac.stt.ModelDownloader.sherpaDir(applicationContext)
        return com.jetzhu.aac.stt.download.ModelCatalog.SHERPA.files.fold(17L) { h, mf ->
            val f = File(dir, mf.name)
            (h * 31 + f.length()) * 31 + f.lastModified()
        }
    }

    /**
     * 选实时引擎:
     * 1. sherpa 模型已就位 → sherpa(默认,后台稳)。
     * 2. 否则 GMS 设备 → Google SODA bootstrap 顶上,同时后台下 sherpa + 拉 zh 语音包;
     *    下次录音 sherpa 就绪后自动切回。
     * 3. 否则(非 GMS / 旧系统)→ 等 sherpa 下完(Wi-Fi)再转;期间跳过。
     */
    private suspend fun selectTranscriber(
        onSeg: (LiveTranscriber.Seg) -> Unit,
        onInterim: (String) -> Unit,
    ): LiveTranscriber? {
        val ctx = applicationContext
        // 最高质量:用户开启「实时转写用云端」且云端链已配 → 云端实时(R1+R2+R3,关本地)。
        // sherpa 就位时作 scout(标点句界切块 + 即时 interim,阶段③);否则退回 VAD 纯静音切块。
        if (ApiKeyStore.isRealtimeSttCloud(ctx) &&
            com.jetzhu.aac.stt.CloudSttRouter.hasAnyProvider(ctx)
        ) {
            val scout = if (com.jetzhu.aac.stt.ModelDownloader.isSherpaReady(ctx)) getSherpaProvider() else null
            Logger.i(TAG, "实时转写:云端(最高质量)scout=${if (scout != null) "sherpa句界" else "VAD"}")
            return com.jetzhu.aac.stt.CloudLiveTranscriber(ctx, onSeg, onInterim, scout = scout)
        }
        if (com.jetzhu.aac.stt.ModelDownloader.isSherpaReady(ctx)) {
            getSherpaProvider()?.let { return SherpaLiveTranscriber(it, onSeg, onInterim) }
        }
        if (com.jetzhu.aac.stt.GoogleLiveTranscriber.isAvailable(ctx)) {
            Logger.i(TAG, "sherpa 未就位 → Google SODA bootstrap(后台下 sherpa;下好了下一片换过去)")
            // 后台下载,只跑一个(Google 会话死了另起时不再叠一个)
            if (sherpaBgDownload.compareAndSet(false, true)) serviceScope.launch {
                try { com.jetzhu.aac.stt.ModelDownloader.ensureSherpa(ctx) } finally { sherpaBgDownload.set(false) }
            }
            // 输入语言用户在顶栏 ⋮ 选(仅 Google 时出现),默认 en-US
            val loc = com.jetzhu.aac.query.ApiKeyStore.getSttInputLocale(ctx)
            com.jetzhu.aac.stt.GoogleLiveTranscriber.ensureLanguageModel(ctx, loc)
            return com.jetzhu.aac.stt.GoogleLiveTranscriber(ctx, loc, onSeg, onInterim)
        }
        // 无 Google:等 sherpa 下完
        if (com.jetzhu.aac.stt.ModelDownloader.ensureSherpa(ctx)) {
            getSherpaProvider()?.let { return SherpaLiveTranscriber(it, onSeg, onInterim) }
        }
        return null
    }

    /**
     * 懒加载 sherpa provider(整进程一次,跨 start/stop 复用,避免每次重载 ~几百 MB)。
     * 同一时刻只加载一份:加载在 serviceScope 里跑,后来的调用方等同一个结果。
     * 调用方被取消(停录时丢下了还在加载的那一路)不会把加载一起取消、也不会让结果丢掉,下一路直接用上。
     * @param respectBackoff true = 最近加载失败过就先不试(见 [SherpaInitBackoff]);语音设暂停是用户点的,不管冷却
     */
    private suspend fun getSherpaProvider(respectBackoff: Boolean = true): SherpaOnnxProvider? {
        sherpaProvider?.let { return it }
        val load = synchronized(sherpaLoadLock) {
            sherpaProvider?.let { return it }
            sherpaLoad?.takeIf { it.isActive } ?: run {
                if (respectBackoff && !sherpaInitBackoff.allowed(System.currentTimeMillis(), sherpaModelStamp())) {
                    Logger.i(TAG, "sherpa 刚加载失败过,冷却中,这次不试")
                    return null
                }
                serviceScope.async { loadSherpa() }.also { sherpaLoad = it }
            }
        }
        return load.await()
    }

    private suspend fun loadSherpa(): SherpaOnnxProvider? {
        val stamp = sherpaModelStamp()
        val dir = com.jetzhu.aac.stt.ModelDownloader.sherpaDir(applicationContext)
        // 标点模型在 → 句子级重断句;不在 → 退回 endpoint 断句
        val punctPath = com.jetzhu.aac.stt.ModelDownloader.punctModelFile(applicationContext)
        val p = SherpaOnnxProvider(dir.absolutePath, punctModelPath = punctPath)
        val t0 = System.currentTimeMillis()
        val r = try { p.initialize() } catch (e: CancellationException) { throw e } catch (e: Throwable) {
            Logger.e(TAG, "sherpa 初始化出错: ${e.javaClass.simpleName}")
            null
        }
        return if (r is AacResult.Success) {
            sherpaProvider = p
            sherpaInitBackoff.onLoaded()
            Logger.i(TAG, "sherpa 加载好了,用时 ${System.currentTimeMillis() - t0}ms")
            p
        } else {
            if (r is AacResult.Failure) Logger.e(TAG, "sherpa 初始化失败: ${r.error.message}")
            sherpaInitBackoff.onFailed(System.currentTimeMillis(), stamp)
            null
        }
    }

    /**
     * 关闭转写 channel(协程 drain 完 + flush 残段后自然结束),等它。
     * 慢但在走的照等(sherpa 追积压、云端等最后一批);卡住了(一次 feed / 收尾卡太久)才丢下它:
     * 暂停 / 停录不能被识别器拖住(2026-12-17:等了它 10 小时)。见 [LiveSession.stop]。
     */
    private suspend fun stopTranscription() {
        transcriptChannel?.close()
        transcriptChannel = null
        live?.let { s ->
            val t0 = System.currentTimeMillis()
            if (!s.stop()) {
                Logger.w(TAG, "实时转写 ${System.currentTimeMillis() - t0}ms 没收尾(卡在 ${s.gaveUpBecause}),丢下它,接着停")
            }
            if (live === s) live = null
        }
        RecordingController.updateInterim("")  // 停了清实时行
        // 录音停了或暂停了:对话跟着结束(CONV-3)
        ConversationFeed.listener?.let { try { it.onCaptureEnded() } catch (e: Throwable) { Logger.w(TAG, "对话收停录出错", e) } }
    }

    /**
     * 作废当前这一路实时转写(忘掉一段时用):它缓冲里的音频不再转、不再发给云端,之后回来的段也不写。
     * 不等它收尾(这里在 collect 协程里,不能卡住录音):下一路会话启动时会先等它,见 [startTranscription]。
     */
    private fun discardTranscription() {
        live?.discard?.set(true)
        transcriptChannel?.close()
        transcriptChannel = null
        RecordingController.discardInterim()   // 不是定稿:时间线不留这截话
    }

    /**
     * 把一段实时转写写库:绝对时间 → 当前切片的相对时间,挂当前切片 recordingId。
     * @param sessionStartMs 出这一段的那路转写会话的开始时间(段的时间是相对它的)
     */
    private suspend fun writeLiveSegment(seg: LiveTranscriber.Seg, sessionStartMs: Long) {
        val recId = currentRecordingId ?: return
        val sliceStart = currentSliceStartMs
        val absStart = sessionStartMs + seg.startMs
        val absEnd = sessionStartMs + seg.endMs
        val relStart = (absStart - sliceStart).coerceAtLeast(0L)
        val relEnd = (absEnd - sliceStart).coerceAtLeast(relStart)
        val lang = if (LangText.chineseCharRatio(seg.text) >= LangText.HAN_RATIO_PRIMARY_KEEP) "zh" else "en"
        // 一次调用云端转写+翻译带回的译文 → 注入翻译缓存,显示层直接命中不再二次调用(R2)
        if (!seg.translated.isNullOrBlank() && seg.target != null) {
            com.jetzhu.aac.stt.TranslationManager.seedTranslation(seg.target, seg.text, seg.translated)
        }
        try {
            // 这句话说的时候落在用户已经忘掉的时间段里(FGT-1):不写。用它真正的时间判断,不用换算到当前切片之后的。
            // 检查和写入在同一个事务里,和"忘掉"的事务谁先谁后都不会漏。
            val written = db.withTransaction {
                if (forgetDao.overlaps(absStart, maxOf(absEnd, absStart + 1))) return@withTransaction false
                transcriptDao.insert(
                    TranscriptSegmentEntity(
                        recordingId = recId,
                        text = seg.text,
                        startMs = relStart,
                        endMs = relEnd,
                        language = lang,
                        // 熄屏延后产生的空占位段:标 needsQwen,留云端批量重转补全(R3)
                        needsQwen = if (seg.pending) true else null,
                        // 这段文字是谁转的(REC-10);没有字的占位段不记
                        engine = seg.engine.takeIf { seg.text.isNotBlank() },
                    )
                )
                true
            }
            if (!written) {
                Logger.i(TAG, "实时段落在已忘掉的时间段里,不写")
                return
            }
            // 日志只记字数,不记内容
            Logger.i(TAG, "实时段[+${relStart}ms]: ${if (seg.pending) "⏳占位(手机转写 ${seg.text.length} 字)" else "${seg.text.length} 字"}")
        } catch (e: Throwable) {
            Logger.w(TAG, "写实时转写段失败(FK?): ${e.message}")
        }
    }

    private fun publishRecordingState() {
        RecordingController.updateState(
            RecordingState.Recording(
                sessionStartMs = sessionStartMs,
                currentSliceStartMs = currentSliceStartMs,
                completedSlices = completedSlices.get(),
            )
        )
    }

    // ---------------- 通知 ----------------

    /** 用应用内所选语言取串(Service 不经 MainActivity 的 attachBaseContext)。 */
    private fun L(): Context = com.jetzhu.aac.core.LocaleManager.wrap(applicationContext)

    private fun createNotificationChannel() {
        val ctx = L()
        val channel = NotificationChannel(
            CHANNEL_ID,
            ctx.getString(R.string.notif_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = ctx.getString(R.string.notif_channel_desc)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(): android.app.Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopPi = PendingIntent.getService(
            this, 1,
            Intent(this, RecordingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val resumePi = PendingIntent.getService(
            this, 2,
            Intent(this, RecordingService::class.java).setAction(ACTION_RESUME),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        // 「忘掉…」:打开 App 里的确认框(不在通知上直接删 —— 删了不能撤销,要先看清楚会删什么)
        val forgetPi = PendingIntent.getActivity(
            this, 3,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra(MainActivity.EXTRA_OPEN_FORGET, true)
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val ctx = L()
        val state = RecordingController.state.value
        val (title, text, primaryAction, primaryLabel) = when (state) {
            is RecordingState.Paused -> {
                val remain = state.resumeAtMs - System.currentTimeMillis()
                val resumeAtFmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(state.resumeAtMs))
                Quad(
                    ctx.getString(R.string.notif_paused_title),
                    ctx.getString(
                        R.string.notif_paused_text,
                        state.completedSlices, resumeAtFmt, formatElapsed(remain.coerceAtLeast(0))
                    ),
                    resumePi,
                    ctx.getString(R.string.notif_resume)
                )
            }
            is RecordingState.Recording, RecordingState.Idle, is RecordingState.Error -> {
                val elapsed = if (sessionStartMs > 0) System.currentTimeMillis() - sessionStartMs else 0
                Quad(
                    ctx.getString(R.string.notif_recording_title),
                    ctx.getString(R.string.notif_recording_text, formatElapsed(elapsed), completedSlices.get()),
                    stopPi,
                    ctx.getString(R.string.notif_stop)
                )
            }
        }

        // 对话进行中:多一行状态和「结束对话」(CONV-16)
        val conv = com.jetzhu.aac.converse.ConversationController.state.value
        val convLine = when (conv) {
            com.jetzhu.aac.converse.ConversationController.State.Starting,
            com.jetzhu.aac.converse.ConversationController.State.Listening -> ctx.getString(R.string.conv_notif_listening)
            is com.jetzhu.aac.converse.ConversationController.State.Hearing -> ctx.getString(R.string.conv_notif_hearing)
            com.jetzhu.aac.converse.ConversationController.State.Thinking -> ctx.getString(R.string.conv_notif_thinking)
            com.jetzhu.aac.converse.ConversationController.State.LookingUp -> ctx.getString(R.string.conv_notif_looking_up)
            com.jetzhu.aac.converse.ConversationController.State.Speaking -> ctx.getString(R.string.conv_notif_speaking)
            else -> null
        }
        val shownText = if (convLine != null) "$convLine\n$text" else text
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setContentText(convLine ?: text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(shownText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .addAction(0, primaryLabel, primaryAction)
            .addAction(0, ctx.getString(R.string.notif_forget), forgetPi)
        if (convLine != null) {
            val endPi = PendingIntent.getService(
                this, 4,
                Intent(this, RecordingService::class.java).setAction(ACTION_CONVERSATION_STOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            builder.addAction(0, ctx.getString(R.string.conv_notif_end), endPi)
        }
        return builder.build()
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun refreshNotification() {
        notificationManager.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun startForegroundCompat(notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun formatElapsed(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s)
        else "%d:%02d".format(m, s)
    }

    override fun onDestroy() {
        Logger.i(TAG, "RecordingService onDestroy")
        RecordingController.liveCapture = null
        try { callListener.stop() } catch (_: Throwable) {}
        try { unregisterReceiver(screenReceiver) } catch (_: Throwable) {}
        try { audioEngine.stop() } catch (_: Throwable) {}
        try { transcriptChannel?.close(); live?.abandon() } catch (_: Throwable) {}
        try { vad.close() } catch (_: Throwable) {}
        currentEncoder?.let {
            try { it.finish() } catch (_: Throwable) {}
            try { it.close() } catch (_: Throwable) {}
        }
        currentEncoder = null
        currentTmpFile = null
        serviceJob.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.jetzhu.aac.action.START_RECORDING"
        const val ACTION_STOP = "com.jetzhu.aac.action.STOP_RECORDING"
        const val ACTION_PAUSE = "com.jetzhu.aac.action.PAUSE_RECORDING"
        const val ACTION_RESUME = "com.jetzhu.aac.action.RESUME_RECORDING"
        const val ACTION_REDUCE_PAUSE = "com.jetzhu.aac.action.REDUCE_PAUSE"
        const val ACTION_VOICE_PAUSE = "com.jetzhu.aac.action.VOICE_PAUSE"
        /** 通知上的「结束对话」(CONV-16) */
        const val ACTION_CONVERSATION_STOP = "com.jetzhu.aac.action.CONVERSATION_STOP"
        const val EXTRA_PAUSE_DURATION_MS = "com.jetzhu.aac.extra.PAUSE_DURATION_MS"

        /** reduce pause 时,若剩余 ≤ 此值就直接 resume(避免负值或卡在 1s) */
        private const val REDUCE_PAUSE_GRACE_MS = 5_000L

        private const val TAG = "RecordingService"
        private const val CHANNEL_ID = "recording_service"
        private const val NOTIFICATION_ID = 1001

        private const val VAD_FRAME_SAMPLES = 480
        private const val VAD_FRAME_MS = 30L

        /** 软目标后等多少静音才切片 */
        private const val SILENCE_FOR_CUT_MS = 2_000L

        /** 切片超 target 后,最多多录多少毫秒强切(防长时间无停顿) */
        private const val MAX_OVERSHOOT_MS = 30_000L

        /** 忘掉一段时等 collect 协程切一刀,最多等多久(它每 100 毫秒来一帧) */
        private const val CUT_TIMEOUT_MS = 3_000L

        /** 忘掉一段时等正在落盘的切片写完,最多等多久 */
        private const val PERSIST_TIMEOUT_MS = 30_000L

    }
}

/**
 * 对话用的"这一帧有没有人声"(CONV-4):一帧 100 毫秒拆成 30 毫秒的小帧给 WebRTC VAD,一半以上是人声算有。
 * 自己一个 VAD 实例(切片用的那个有它自己的状态)。只在转写协程上用。
 */
private class ConversationVoice {
    private val vad = VadFrameChecker()
    private var carry = FloatArray(0)

    /** 返回这一帧有没有人声;不够一个小帧时为 null */
    fun frame(pcm: FloatArray): Boolean? {
        val all = if (carry.isEmpty()) pcm else carry + pcm
        var off = 0
        var speech = 0
        var total = 0
        while (off + SUB <= all.size) {
            total++
            if (try { vad.isSpeechF(all.copyOfRange(off, off + SUB)) } catch (_: Throwable) { false }) speech++
            off += SUB
        }
        carry = if (off < all.size) all.copyOfRange(off, all.size) else FloatArray(0)
        return if (total == 0) null else speech * 2 >= total
    }

    private companion object { const val SUB = 480 }
}
