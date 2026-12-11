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
 * 另外几个一次性的(2026-12-11,jet):
 * - **接着传**:一轮最多传 200 MB 音频,还有没传的就马上排下一轮(同样只在不计费的网络上),攒了很多的几分钟内交完;
 * - **插上电**:一充电就同步一次(有没交的才同步)。交什么照样看网络:音频只在 Wi-Fi 上,文字在移动数据上要设置里允许。
 *   [CHARGING_JOB_ID] 一直排着("要在充电",跑完隔 15 分钟才能再跑):插上电时只要离上次超过 15 分钟,系统马上叫,
 *   App 被冻住、进程不在都一样(模拟器上试过:Android 14 把后台 App 冻住时,插电的广播要等它醒了才送到);
 *   一直插着电时,大约每 15 分钟看一次有没有没交的。App 醒着时 [PowerWatch] 收到插电广播,不等这 15 分钟。
 *
 * 用系统自带的 JobScheduler(不多引一个库)。不开机自启(App 没有开机广播权限,是有意的):重启手机后,
 * 下次打开 App 或开始录音时重新排上。
 */
class SyncJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var running: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val held = params.jobId in setOf(HELD_JOB_ID, AFTER_STOP_JOB_ID, CONTINUE_JOB_ID, CONTINUE_JOB_ID_B, CHARGING_JOB_ID)
        val reason = when (params.jobId) {
            CONTINUE_JOB_ID, CONTINUE_JOB_ID_B -> "continue-job"
            CHARGING_JOB_ID -> "charging-job"
            JOB_ID -> "job"
            else -> "wifi-job"
        }
        runningIds.add(params.jobId)
        running = scope.launch {
            try {
                if (SyncRunner.maybeRun(applicationContext, reason, soon = held) == null) {
                    Logger.i(TAG, "后台同步:这次不用(15 分钟内同步过、没认电脑、没同意,或者没什么可交)")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                Logger.i(TAG, "后台同步被系统停下了(换了网络、拔了电,或者重排了),下次接着")
                throw e
            } catch (e: Exception) {
                Logger.w(TAG, "后台同步出错:${e.javaClass.simpleName}")
            } finally {
                runningIds.remove(params.jobId)
                jobFinished(params, false)
                // 插电那个跑完了再重新排(跑着的时候排同一个编号,系统会把正在跑的这次停掉):
                // 再排上:15 分钟以后,插着电就叫(拔了的话下次插上就叫)
                if (params.jobId == CHARGING_JOB_ID) armCharging(applicationContext, chargingAgainMs(applicationContext), replace = true)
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

        /**
         * 一次性的:系统一连上不计费的网络就叫(已经连着就马上叫;不管 App 在不在、进程冻没冻)。
         * 排的时机:同步时有东西因为网络留下了、停了录音、手机刚连上 Wi-Fi 而手上有没交的。
         */
        private const val HELD_JOB_ID = 4_205

        /** 停录音后的那一次:等最后一段过了 [Syncer.SETTLE_MS] 再跑(早了它还不交),同样要不计费的网络 */
        private const val AFTER_STOP_JOB_ID = 4_206

        /** 上一轮音频传到了上限还有剩的:隔一会儿接着来,要不计费的网络 */
        private const val CONTINUE_JOB_ID = 4_207
        /** 接着传的那一轮自己又排下一轮时用另一个编号:排同一个编号会把正在跑的这次停掉 */
        private const val CONTINUE_JOB_ID_B = 4_209
        private const val CONTINUE_AFTER_MS = 30_000L

        private val runningIds = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()

        /** 插上电就叫(要有网;交什么由同步自己按网络决定) */
        private const val CHARGING_JOB_ID = 4_208
        private const val CHARGING_AGAIN_MS = 15 * 60_000L

        /**
         * 插电广播到了,要不要自己再叫一次:插电那个排着、而且 15 分钟的等已经过了的话,系统自己会马上叫它,
         * 这里再排反而会把它停掉重来(App 刚被冻住又叫醒时,广播和任务几乎同时到)。只有还在等的时候才提前叫。
         */
        fun chargingWaiting(context: Context): Boolean {
            val js = context.getSystemService(JobScheduler::class.java) ?: return true
            if (js.getPendingJob(CHARGING_JOB_ID) == null) return true
            val readyAt = context.getSharedPreferences("sync_job", Context.MODE_PRIVATE).getLong("charging_ready_at", 0L)
            return System.currentTimeMillis() < readyAt
        }

        fun scheduleContinue(context: Context) {
            val js = context.getSystemService(JobScheduler::class.java) ?: return
            val id = if (CONTINUE_JOB_ID in runningIds) CONTINUE_JOB_ID_B else CONTINUE_JOB_ID
            val info = JobInfo.Builder(id, ComponentName(context, SyncJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setMinimumLatency(CONTINUE_AFTER_MS)
                .build()
            if (js.schedule(info) == JobScheduler.RESULT_SUCCESS) Logger.i(TAG, "排上了:音频还有,${CONTINUE_AFTER_MS / 1000} 秒后接着传一轮")
        }

        /**
         * 插电那个:[delayMs] = 0 时下次(或现在正)插着电就叫;App 启动时排上一次,之后每次跑完重新排。
         * [replace] = true:刚插上电([PowerWatch]),不管原来排着的,马上叫。
         */
        fun armCharging(context: Context, delayMs: Long = 0L, replace: Boolean = false) {
            val js = context.getSystemService(JobScheduler::class.java) ?: return
            if (!replace && delayMs == 0L && js.getPendingJob(CHARGING_JOB_ID) != null) return
            val info = JobInfo.Builder(CHARGING_JOB_ID, ComponentName(context, SyncJob::class.java))
                .setRequiresCharging(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .apply { if (delayMs > 0) setMinimumLatency(delayMs) }
                .build()
            if (js.schedule(info) == JobScheduler.RESULT_SUCCESS) {
                context.getSharedPreferences("sync_job", Context.MODE_PRIVATE).edit()
                    .putLong("charging_ready_at", System.currentTimeMillis() + delayMs).apply()
            }
        }

        /** App 启动时:插电那个没排着就排上(正插着电的话,15 分钟后才因为插电叫,免得每次打开 App 都同步) */
        fun armChargingOnStart(context: Context) {
            val js = context.getSystemService(JobScheduler::class.java) ?: return
            if (js.getPendingJob(CHARGING_JOB_ID) != null) return
            armCharging(context, if (isCharging(context)) chargingAgainMs(context) else 0L)
            Logger.i(TAG, "排上了:插上电就同步")
        }

        fun isCharging(context: Context): Boolean =
            context.getSystemService(android.os.BatteryManager::class.java)?.isCharging == true

        /** 只在模拟器上:把一轮的音频上限改小,好试"接着传"(0 = 恢复 200 MB) */
        fun debugAudioBudget(context: Context): Long? = debugLong(context, "audio_budget")

        private fun chargingAgainMs(context: Context): Long = debugLong(context, "charging_again_ms") ?: CHARGING_AGAIN_MS

        private fun debugLong(context: Context, key: String): Long? =
            if (!com.jetzhu.aac.notes.NotesDebug.isEmulator()) null
            else context.getSharedPreferences("sync_debug", Context.MODE_PRIVATE).getLong(key, 0L).takeIf { it > 0 }

        fun scheduleAfterRecordingStops(context: Context) {
            val js = context.getSystemService(JobScheduler::class.java) ?: return
            val info = JobInfo.Builder(AFTER_STOP_JOB_ID, ComponentName(context, SyncJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setMinimumLatency(Syncer.SETTLE_MS + 10_000L)
                .build()
            if (js.schedule(info) == JobScheduler.RESULT_SUCCESS) {
                Logger.i(TAG, "排上了:最后一段过 ${(Syncer.SETTLE_MS + 10_000L) / 1000} 秒、连着不计费的网络时同步")
            }
        }

        fun scheduleWhenUnmetered(context: Context) {
            val js = context.getSystemService(JobScheduler::class.java) ?: return
            if (js.getPendingJob(HELD_JOB_ID) != null) return
            val info = JobInfo.Builder(HELD_JOB_ID, ComponentName(context, SyncJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .build()
            if (js.schedule(info) == JobScheduler.RESULT_SUCCESS) Logger.i(TAG, "排上了:连着不计费的网络时就同步")
        }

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
