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
import com.jetzhu.aac.MainActivity
import com.jetzhu.aac.R
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.EncryptedFileStore
import com.jetzhu.aac.data.AacDatabase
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.UUID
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
    private lateinit var notificationManager: NotificationManager

    // ---- 实时转写(Stage D):sherpa-onnx 流式,直连 live PCM ----
    // 录音的加密切片照旧;额外开一路把 PCM 喂 sherpa 流,endpoint 即时出段写库。
    // 解耦:转写走独立 Channel + 协程,慢了只丢转写、绝不拖累录音/编码主路。
    private var sherpaProvider: SherpaOnnxProvider? = null
    private var transcriptChannel: Channel<FloatArray>? = null
    private var transcriptJob: Job? = null
    /** 流式会话开始的绝对时间(epoch ms);段绝对时间 = 此值 + seg 相对 ms */
    @Volatile private var streamSessionStartMs: Long = 0L
    /** 当前切片的 recordingId(段写库要 FK);openNewSlice 时生成 + 落占位行 */
    @Volatile private var currentRecordingId: String? = null

    // 录音引擎(SharedFlow 出 PCM)
    private val audioEngine = AudioRecorderEngine()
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
                }
                Intent.ACTION_SCREEN_OFF -> com.jetzhu.aac.stt.ScreenStateMonitor.onScreenOff()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        store = EncryptedFileStore(applicationContext)
        AacDatabase.get(applicationContext).let {
            dao = it.recordingDao()
            transcriptDao = it.transcriptDao()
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
                    audioEngine.frames.collect { pcm ->
                        processFrame(pcm)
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
            val provider = getSherpaProvider()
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
                    .map { pcm -> session.feed(pcm) }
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
                    audioEngine.frames.collect { pcm -> processFrame(pcm) }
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
    private suspend fun processFrame(pcm: FloatArray) {
        // 1. 喂 encoder
        currentEncoder?.encode(pcm)

        // 1.5 喂实时转写(非阻塞;满了丢旧帧,只影响转写不拖累录音/编码)
        transcriptChannel?.trySend(pcm)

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

    /** 旋转切片:close 旧的(异步加密入库),立刻开新的(无 gap)。 */
    private suspend fun rotateSlice() = rotateMutex.withLock {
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
            return@withLock
        }
        // 异步收尾老切片
        if (oldEncoder != null && oldFile != null && oldRecordingId != null) {
            serviceScope.launch {
                persistOldSlice(oldRecordingId, oldEncoder, oldFile, oldStartMs, newStartMs)
            }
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

        val relPath = "recordings/$recordingId.opus.enc"
        when (val result = store.encryptInto(tmp, relPath)) {
            is AacResult.Success -> {
                val enc = result.value
                // ⚠️ 必须 UPDATE 不能 INSERT-REPLACE:REPLACE 会先 DELETE 占位行,
                // 触发 transcript_segments 的 ON DELETE CASCADE,把这切片的实时转写段全删掉。
                // UPDATE 原地改占位行(filePath/endTime/size),转写段安全保留。
                dao.finalizeSlice(
                    id = recordingId,
                    endTime = endMs,
                    durationMs = endMs - sliceStartMs,
                    filePath = relPath,
                    fileSizeBytes = enc.length(),
                )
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
        if (encoder != null && tmp != null && recId != null) {
            Logger.i(TAG, "closeCurrentSlice($reason): persisting ${tmp.name}")
            persistOldSlice(recId, encoder, tmp, startMs, System.currentTimeMillis())
        }
    }

    // ---------------- 实时转写(sherpa-onnx 流式)----------------

    /** 开一路实时转写:独立 Channel + 协程,绝不阻塞录音主路。引擎按可用性选(见 selectTranscriber)。 */
    private fun startTranscription(sessionStartMs: Long) {
        streamSessionStartMs = sessionStartMs
        val ch = Channel<FloatArray>(capacity = 256, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        transcriptChannel = ch
        transcriptJob = serviceScope.launch(Dispatchers.Default) {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            // 段回调:从任意线程(sherpa 同步 / Google 主线程回调)都安全地异步写库
            val onSeg: (LiveTranscriber.Seg) -> Unit = { seg ->
                serviceScope.launch { writeLiveSegment(seg) }
            }
            // 实时行:在途假设推给 UI(不入库)
            val onInterim: (String) -> Unit = { RecordingController.updateInterim(it) }
            val transcriber = selectTranscriber(onSeg, onInterim) ?: run {
                Logger.w(TAG, "实时转写跳过 — 无可用引擎(sherpa 下载中 / 无 Google SODA)")
                return@launch
            }
            Logger.i(TAG, "实时转写会话启动: ${transcriber.javaClass.simpleName}")
            try {
                for (pcm in ch) {
                    try { transcriber.feed(pcm) } catch (e: Throwable) { Logger.w(TAG, "feed 异常", e) }
                }
                transcriber.finish()  // channel 关闭 → 收尾残段
            } catch (e: Throwable) {
                Logger.e(TAG, "实时转写协程异常", e)
            } finally {
                transcriber.release()
            }
            Logger.i(TAG, "实时转写会话结束")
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
            Logger.i(TAG, "sherpa 未就位 → Google SODA bootstrap(后台下 sherpa)")
            serviceScope.launch { com.jetzhu.aac.stt.ModelDownloader.ensureSherpa(ctx) } // 后台下载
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

    /** 懒加载 sherpa provider(整进程一次,跨 start/stop 复用,避免每次重载 ~几百 MB)。 */
    private suspend fun getSherpaProvider(): SherpaOnnxProvider? {
        sherpaProvider?.let { return it }
        val dir = com.jetzhu.aac.stt.ModelDownloader.sherpaDir(applicationContext)
        // 标点模型在 → 句子级重断句;不在 → 退回 endpoint 断句
        val punctPath = com.jetzhu.aac.stt.ModelDownloader.punctModelFile(applicationContext)
        val p = SherpaOnnxProvider(dir.absolutePath, punctModelPath = punctPath)
        return when (val r = p.initialize()) {
            is AacResult.Success -> { sherpaProvider = p; p }
            is AacResult.Failure -> { Logger.e(TAG, "sherpa 初始化失败: ${r.error.message}"); null }
        }
    }

    /** 关闭转写 channel(协程 drain 完 + flush 残段后自然结束),join。 */
    private suspend fun stopTranscription() {
        transcriptChannel?.close()
        transcriptChannel = null
        transcriptJob?.join()
        transcriptJob = null
        RecordingController.updateInterim("")  // 停了清实时行
    }

    /** 把一段实时转写写库:绝对时间 → 当前切片的相对时间,挂当前切片 recordingId。 */
    private suspend fun writeLiveSegment(seg: LiveTranscriber.Seg) {
        val recId = currentRecordingId ?: return
        val sliceStart = currentSliceStartMs
        val relStart = (streamSessionStartMs + seg.startMs - sliceStart).coerceAtLeast(0L)
        val relEnd = (streamSessionStartMs + seg.endMs - sliceStart).coerceAtLeast(relStart)
        val lang = if (LangText.chineseCharRatio(seg.text) >= LangText.HAN_RATIO_PRIMARY_KEEP) "zh" else "en"
        // 一次调用云端转写+翻译带回的译文 → 注入翻译缓存,显示层直接命中不再二次调用(R2)
        if (!seg.translated.isNullOrBlank() && seg.target != null) {
            com.jetzhu.aac.stt.TranslationManager.seedTranslation(seg.target, seg.text, seg.translated)
        }
        try {
            transcriptDao.insert(
                TranscriptSegmentEntity(
                    recordingId = recId,
                    text = seg.text,
                    startMs = relStart,
                    endMs = relEnd,
                    language = lang,
                    // 熄屏延后产生的空占位段:标 needsQwen,留云端批量重转补全(R3)
                    needsQwen = if (seg.pending) true else null,
                )
            )
            Logger.i(TAG, "实时段[+${relStart}ms]: ${if (seg.pending) "⏳占位(手机转写 ${seg.text.length} 字)" else seg.text.take(60)}")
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .addAction(0, primaryLabel, primaryAction)
            .build()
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
        try { callListener.stop() } catch (_: Throwable) {}
        try { unregisterReceiver(screenReceiver) } catch (_: Throwable) {}
        try { audioEngine.stop() } catch (_: Throwable) {}
        try { transcriptChannel?.close(); transcriptJob?.cancel() } catch (_: Throwable) {}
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
    }
}
