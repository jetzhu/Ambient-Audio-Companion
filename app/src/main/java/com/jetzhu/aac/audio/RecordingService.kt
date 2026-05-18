package com.jetzhu.aac.audio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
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
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * 后台录音前台服务。
 *
 * 生命周期:
 * 1. UI 调 [RecordingController.start] → 发 ACTION_START Intent
 * 2. onStartCommand:启动 FGS(microphone type)+ 启动切片循环协程
 * 3. 循环:打开 MediaRecorder 写**明文临时文件**(cacheDir)→ 等满 15 分钟或被取消
 *         → 关 recorder → 加密复制到 filesDir/recordings/<uuid>.opus.enc → 写 Room → 删明文
 *         → 进入下一片
 * 4. UI 调 [RecordingController.stop] → 发 ACTION_STOP → cancelAndJoin 协程
 *    (协程 finally 块用 NonCancellable 包住"收尾 + 加密 + 入库",保证最后一片不丢)
 *
 * 设计取舍:
 * - 用明文临时文件 + 切片末端一次性加密,而非流式加密 — AndroidX EncryptedFile 是 AES-GCM,
 *   不支持追加。明文只在 app private cacheDir 短暂存在,落盘后立即删除。
 * - 切换切片时会有 ~200-500ms 的录音空隙(stop 旧 + start 新)。玩具版接受;
 *   如果用户反馈关键瞬间被切掉,Step 3 之后再考虑双 Recorder 交替。
 */
class RecordingService : Service() {

    private val serviceJob = SupervisorJob()
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)

    private lateinit var store: EncryptedFileStore
    private lateinit var dao: RecordingDao
    private lateinit var notificationManager: NotificationManager

    private var recorder: MediaRecorder? = null
    private var currentTmpFile: File? = null

    private var sessionStartMs: Long = 0L
    private var currentSliceStartMs: Long = 0L
    private var completedSlices: Int = 0

    private var sliceJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        store = EncryptedFileStore(applicationContext)
        dao = AacDatabase.get(applicationContext).recordingDao()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createNotificationChannel()
        Logger.i(TAG, "RecordingService onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart()
            ACTION_STOP -> handleStop()
            else -> Logger.w(TAG, "未知 action: ${intent?.action}")
        }
        // 系统因内存压力杀掉时,不要自动重启 — 玩具版让用户重新点开始,避免静默录音造成困惑。
        return START_NOT_STICKY
    }

    private fun handleStart() {
        if (sliceJob?.isActive == true) {
            Logger.d(TAG, "已经在录音,忽略 START")
            return
        }

        sessionStartMs = System.currentTimeMillis()
        completedSlices = 0

        startForegroundCompat(buildNotification(elapsedMs = 0, slices = 0))

        sliceJob = serviceScope.launch {
            try {
                while (isActive) {
                    val sliceStart = System.currentTimeMillis()
                    currentSliceStartMs = sliceStart

                    try {
                        openSliceRecorder(sliceStart)
                    } catch (e: Exception) {
                        Logger.e(TAG, "MediaRecorder 启动失败", e)
                        RecordingController.updateState(
                            RecordingState.Error("录音启动失败: ${e.message}")
                        )
                        // 启动失败,自停 Service,避免空挂
                        stopForegroundCompat()
                        stopSelf()
                        return@launch
                    }

                    publishRecordingState()

                    try {
                        // 每片开头读用户设置(切设置后,下一片立即生效)
                        val sliceMs = com.jetzhu.aac.query.ApiKeyStore.getSliceDurationMs(applicationContext)
                        val deadline = sliceStart + sliceMs
                        while (System.currentTimeMillis() < deadline) {
                            delay(RecorderConfig.TICK_MS)
                            refreshNotification()
                        }
                    } finally {
                        // stop 触发的 cancel 也会进这里。NonCancellable 保证最后一片落盘。
                        withContext(NonCancellable) {
                            closeAndPersistSlice(sliceStart)
                        }
                    }
                }
            } catch (_: CancellationException) {
                Logger.d(TAG, "切片协程被取消(stop)")
            } catch (e: Exception) {
                Logger.e(TAG, "切片协程异常", e)
                RecordingController.updateState(RecordingState.Error(e.message ?: "未知错误"))
            }
        }
    }

    private fun handleStop() {
        Logger.i(TAG, "收到 STOP,准备收尾")
        serviceScope.launch {
            sliceJob?.cancelAndJoin()
            sliceJob = null
            RecordingController.updateState(RecordingState.Idle)
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun openSliceRecorder(sliceStart: Long) {
        val tmp = File(cacheDir, "recording_tmp_$sliceStart.opus")
        if (tmp.exists()) tmp.delete()

        @Suppress("DEPRECATION")
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            MediaRecorder()
        }
        rec.apply {
            setAudioSource(MediaRecorder.AudioSource.MIC)
            setOutputFormat(MediaRecorder.OutputFormat.OGG)
            setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            setAudioSamplingRate(RecorderConfig.SAMPLE_RATE)
            setAudioChannels(RecorderConfig.CHANNELS)
            setAudioEncodingBitRate(RecorderConfig.BITRATE_BPS)
            setOutputFile(tmp.absolutePath)
            prepare()
            start()
        }
        recorder = rec
        currentTmpFile = tmp
        Logger.i(TAG, "切片开始: ${tmp.name}")
    }

    private suspend fun closeAndPersistSlice(sliceStartMs: Long) {
        val rec = recorder
        val tmp = currentTmpFile
        recorder = null
        currentTmpFile = null
        if (rec == null || tmp == null) return

        val endMs = System.currentTimeMillis()
        try {
            rec.stop()
        } catch (e: RuntimeException) {
            // 切片过短(<1s)或异常状态时 stop 会抛
            Logger.w(TAG, "MediaRecorder.stop 失败(切片过短?)", e)
        } finally {
            try {
                rec.release()
            } catch (e: Exception) {
                Logger.w(TAG, "MediaRecorder.release 失败", e)
            }
        }

        if (!tmp.exists() || tmp.length() == 0L) {
            Logger.w(TAG, "切片文件为空,丢弃")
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

    private fun buildNotification(elapsedMs: Long, slices: Int): android.app.Notification {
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle("AAC 正在录音")
            .setContentText("已录 ${formatElapsed(elapsedMs)} · $slices 段")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPi)
            .addAction(0, "停止", stopPi)
            .build()
    }

    private fun refreshNotification() {
        val elapsed = if (sessionStartMs > 0) System.currentTimeMillis() - sessionStartMs else 0
        notificationManager.notify(NOTIFICATION_ID, buildNotification(elapsed, completedSlices))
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
        // 防御性:Service 被系统直接销毁时,确保 MediaRecorder 资源释放
        recorder?.let {
            try { it.stop() } catch (_: Exception) {}
            try { it.release() } catch (_: Exception) {}
        }
        recorder = null
        currentTmpFile?.delete()
        currentTmpFile = null
        serviceJob.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_START = "com.jetzhu.aac.action.START_RECORDING"
        const val ACTION_STOP = "com.jetzhu.aac.action.STOP_RECORDING"

        private const val TAG = "RecordingService"
        private const val CHANNEL_ID = "recording_service"
        private const val NOTIFICATION_ID = 1001
    }
}
