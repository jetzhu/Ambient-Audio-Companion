package com.jetzhu.aac.stt.download

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.stt.ModelDownloader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * 自动下载的模型(sherpa、标点)没下成、或者在等 Wi-Fi 时,由系统在连着**不按流量计费的网络**时叫(设计 10.3)。
 * 写法照 SyncJob。系统给一个任务的时间有限:到点 [onStopJob] 时停下,.part 留着,下次接着下(能续传,每次都有进展)。
 *
 * - [scheduleWhenUnmetered]:一连上不计费的网络就叫(NetworkWatch 发现变成 Wi-Fi、自动下载因为计费网络停下时排);
 * - [scheduleRetry]:自动下载失败后,最早 30 分钟后再试,每失败一次间隔翻倍,最多 6 小时;下成了 [resetBackoff]。
 * 录音中前台服务让进程一直活着,不靠这个任务。Qwen 只在用户点了才下,不归这里管。
 */
class ModelDownloadJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        runningIds.add(params.jobId)
        running = scope.launch {
            try {
                val app = applicationContext
                if (ModelDownloader.ensureSherpa(app, userInitiated = false)) {
                    ModelDownloader.ensurePunct(app, userInitiated = false)
                }
            } catch (e: CancellationException) {
                Logger.i(TAG, "模型下载任务被系统停下了(换了网络,或者到点了),.part 留着,下次接着")
                throw e
            } catch (e: Exception) {
                Logger.w(TAG, "模型下载任务出错:${e.javaClass.simpleName}")
            } finally {
                runningIds.remove(params.jobId)
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return true
    }

    companion object {
        private const val TAG = "ModelDownloadJob"
        private const val NOW_JOB_ID = 4_220
        private const val RETRY_JOB_ID = 4_221
        /** 正在跑的任务自己排下一次时用另一个编号:排同一个编号会把正在跑的这次停掉 */
        private const val RETRY_JOB_ID_B = 4_222
        private const val NOW_JOB_ID_B = 4_223
        private val NOW_JOB_IDS = listOf(NOW_JOB_ID, NOW_JOB_ID_B)
        private const val FIRST_BACKOFF_MS = 30 * 60_000L
        private const val MAX_BACKOFF_MS = 6 * 3600_000L
        private const val PREFS = "model_dl"

        private val runningIds = ConcurrentHashMap.newKeySet<Int>()

        fun scheduleWhenUnmetered(context: Context) {
            val js = context.getSystemService(JobScheduler::class.java) ?: return
            if (NOW_JOB_IDS.any { js.getPendingJob(it) != null }) return
            // 正在跑的那个任务自己停在"等 Wi-Fi"时也要排下一次(它结束时 jobFinished(false),系统不会替它重排):
            // 用另一个编号,排同一个编号会把正在跑的这次停掉
            val id = NOW_JOB_IDS.firstOrNull { it !in runningIds } ?: return
            val info = JobInfo.Builder(id, ComponentName(context, ModelDownloadJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .build()
            if (js.schedule(info) == JobScheduler.RESULT_SUCCESS) Logger.i(TAG, "排上了:连着不计费的网络时下模型")
        }

        /** 网络变成不计费的时候(NetworkWatch):还有没下好的自动模型就排上 */
        fun scheduleIfMissing(context: Context) {
            if (!ModelDownloader.isSherpaReady(context) || !ModelDownloader.isPunctReady(context)) scheduleWhenUnmetered(context)
        }

        fun scheduleRetry(context: Context) {
            val js = context.getSystemService(JobScheduler::class.java) ?: return
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val delay = prefs.getLong("job_backoff_ms", FIRST_BACKOFF_MS).coerceIn(FIRST_BACKOFF_MS, MAX_BACKOFF_MS)
            prefs.edit().putLong("job_backoff_ms", (delay * 2).coerceAtMost(MAX_BACKOFF_MS)).apply()
            val id = if (RETRY_JOB_ID in runningIds) RETRY_JOB_ID_B else RETRY_JOB_ID
            val info = JobInfo.Builder(id, ComponentName(context, ModelDownloadJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setMinimumLatency(delay)
                .build()
            if (js.schedule(info) == JobScheduler.RESULT_SUCCESS) Logger.i(TAG, "排上了:${delay / 60_000} 分钟后、连着不计费的网络时再试下模型")
        }

        fun resetBackoff(context: Context) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("job_backoff_ms").apply()
        }
    }
}
