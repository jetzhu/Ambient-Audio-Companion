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
import com.jetzhu.aac.query.ApiKeyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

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
    private lateinit var notificationManager: NotificationManager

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
    private var completedSlices: Int = 0

    private var collectJob: Job? = null

    // 暂停状态
    private var resumeJob: Job? = null
    @Volatile private var pausedResumeAtMs: Long = 0L

    private val callListener by lazy { CallStateListener(applicationContext) }

    override fun onCreate() {
        super.onCreate()
        store = EncryptedFileStore(applicationContext)
        dao = AacDatabase.get(applicationContext).recordingDao()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        // 来电监听:通话开始 → 自动 PAUSE,通话结束 → 自动 RESUME
        // 没有 READ_PHONE_STATE 权限就跳过(用户没授不影响录音功能)
        callListener.start()
        Logger.i(TAG, "RecordingService onCreate")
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
        completedSlices = 0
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
                    completedSlices = completedSlices,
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
        val newStartMs = System.currentTimeMillis()
        try {
            openNewSlice(newStartMs)
        } catch (e: Exception) {
            Logger.e(TAG, "rotate: 新片 OpusEncoder 启动失败", e)
            // 旧切片继续用
            return@withLock
        }
        // 异步收尾老切片
        if (oldEncoder != null && oldFile != null) {
            serviceScope.launch {
                persistOldSlice(oldEncoder, oldFile, oldStartMs, newStartMs)
            }
        }
    }

    /** 开启一个新的 OpusEncoder 写新文件 */
    private fun openNewSlice(startMs: Long) {
        val tmp = File(cacheDir, "recording_tmp_$startMs.opus")
        if (tmp.exists()) tmp.delete()
        val enc = OpusEncoder(tmp)
        enc.start()
        currentEncoder = enc
        currentTmpFile = tmp
        currentSliceStartMs = startMs
        inSilenceMs = 0L
        vadAccum = FloatArray(0)
        Logger.i(TAG, "切片开始: ${tmp.name}")
    }

    /** finish encoder + 加密 + 入库 + 删明文 */
    private suspend fun persistOldSlice(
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
            Logger.w(TAG, "切片文件为空,丢弃: ${tmp.name}")
            tmp.delete()
            return
        }

        val id = UUID.randomUUID().toString()
        val relPath = "recordings/$id.opus.enc"
        when (val result = store.encryptInto(tmp, relPath)) {
            is AacResult.Success -> {
                val enc = result.value
                dao.insert(
                    RecordingEntity(
                        id = id,
                        startTime = sliceStartMs,
                        endTime = endMs,
                        durationMs = endMs - sliceStartMs,
                        filePath = relPath,
                        fileSizeBytes = enc.length(),
                        sampleRate = RecorderConfig.SAMPLE_RATE,
                        bitrateBps = RecorderConfig.BITRATE_BPS,
                    )
                )
                completedSlices++
                Logger.i(
                    TAG,
                    "切片入库: $relPath (${endMs - sliceStartMs}ms, ${enc.length()}B)"
                )
                publishRecordingState()
                refreshNotification()
            }
            is AacResult.Failure -> {
                Logger.e(TAG, "加密失败,丢弃切片: ${result.error.message}")
            }
        }
        tmp.delete()
    }

    /** Stop 时收尾当前切片 — 同步完成,保证落盘 */
    private suspend fun closeCurrentSlice(reason: String) {
        val encoder = currentEncoder
        val tmp = currentTmpFile
        val startMs = currentSliceStartMs
        currentEncoder = null
        currentTmpFile = null
        if (encoder != null && tmp != null) {
            Logger.i(TAG, "closeCurrentSlice($reason): persisting ${tmp.name}")
            persistOldSlice(encoder, tmp, startMs, System.currentTimeMillis())
        }
    }

    private fun publishRecordingState() {
        RecordingController.updateState(
            RecordingState.Recording(
                sessionStartMs = sessionStartMs,
                currentSliceStartMs = currentSliceStartMs,
                completedSlices = completedSlices,
            )
        )
    }

    // ---------------- 通知 ----------------

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "录音服务",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "AAC 后台录音状态"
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

        val state = RecordingController.state.value
        val (title, text, primaryAction, primaryLabel) = when (state) {
            is RecordingState.Paused -> {
                val remain = state.resumeAtMs - System.currentTimeMillis()
                val resumeAtFmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date(state.resumeAtMs))
                Quad(
                    "AAC 暂停中",
                    "${state.completedSlices} 段 · ${resumeAtFmt} 自动恢复 (${formatElapsed(remain.coerceAtLeast(0))})",
                    resumePi,
                    "立即恢复"
                )
            }
            is RecordingState.Recording, RecordingState.Idle, is RecordingState.Error -> {
                val elapsed = if (sessionStartMs > 0) System.currentTimeMillis() - sessionStartMs else 0
                Quad(
                    "AAC 正在录音",
                    "已录 ${formatElapsed(elapsed)} · $completedSlices 段",
                    stopPi,
                    "停止"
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
        try { audioEngine.stop() } catch (_: Throwable) {}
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
