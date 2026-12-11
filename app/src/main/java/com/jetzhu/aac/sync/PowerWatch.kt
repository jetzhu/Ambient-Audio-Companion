package com.jetzhu.aac.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.jetzhu.aac.core.Logger

/**
 * 插上电就同步(2026-12-11,jet):App 进程活着时收"接上电源"的系统广播,马上排 [SyncJob] 的插电任务。
 * 进程不在时收不到这个广播(Android 8 起不许在清单里收),App 在后台被冻住时广播要等它醒了才到(Android 14);
 * 那时靠 [SyncJob.armCharging] 一直排着的任务,系统插电时叫。
 * 交什么照样看网络:音频只在 Wi-Fi 上,文字在移动数据上要设置里允许。
 */
object PowerWatch {
    private const val TAG = "PowerWatch"

    @Volatile private var started = false

    fun start(context: Context) {
        if (started) return
        val app = context.applicationContext
        started = true
        try {
            ContextCompat.registerReceiver(app, object : BroadcastReceiver() {
                override fun onReceive(c: Context, intent: Intent) {
                    if (intent.action != Intent.ACTION_POWER_CONNECTED) return
                    if (!SyncJob.chargingWaiting(app)) return     // 系统自己会马上叫插电那个,不用再排
                    Logger.i(TAG, "接上电源了:排一次同步")
                    SyncJob.armCharging(app, 0L, replace = true)
                }
            }, IntentFilter(Intent.ACTION_POWER_CONNECTED), ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (e: Exception) {
            started = false
            Logger.w(TAG, "收不到插电的广播:${e.javaClass.simpleName}")
        }
        SyncJob.armChargingOnStart(app)
    }
}
