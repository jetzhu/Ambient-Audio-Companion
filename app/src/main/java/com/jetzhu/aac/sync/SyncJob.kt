package com.jetzhu.aac.sync

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 不录音时也同步(2026-12-10):系统在连着**不按流量计费的网络**时每半小时左右叫一次,比如夜里在家的 Wi-Fi 上把白天的补交完。
 * 录音时录音服务自己定时调 [SyncRunner.maybeRun],这里不管。
 *
 * 用系统自带的 JobScheduler(不多引一个库)。不开机自启(App 没有开机广播权限,是有意的):重启手机后,
 * 下次打开 App 或开始录音时重新排上。
 */
class SyncJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        running = scope.launch {
            try {
                if (SyncRunner.maybeRun(applicationContext, "job") == null) {
                    Logger.i(TAG, "后台同步:这次不用(15 分钟内同步过、没认电脑、没同意,或者没什么可交)")
                }
            } catch (e: Exception) {
                Logger.w(TAG, "后台同步出错:${e.javaClass.simpleName}")
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    /** 网络变了(离开 Wi-Fi)等:停下,下次接着来(音频一块一块传,不会白传)。 */
    override fun onStopJob(params: JobParameters): Boolean {
        running?.cancel()
        return true
    }

    companion object {
        private const val TAG = "SyncJob"
        private const val JOB_ID = 4_204

        /** 排上(已经排着就不动)。 */
        fun schedule(context: Context) {
            val js = context.getSystemService(JobScheduler::class.java) ?: return
            if (js.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(context, SyncJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setPeriodic(30 * 60_000L, 10 * 60_000L)
                .build()
            val r = js.schedule(info)
            Logger.i(TAG, if (r == JobScheduler.RESULT_SUCCESS) "后台同步排上了(Wi-Fi 时约每半小时)" else "后台同步没排上")
        }
    }
}
