package com.jetzhu.aac.audio

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.jetzhu.aac.R
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore

/**
 * 手机开机后(设了锁屏的话是开机后第一次解锁以后;那之前 App 的数据和钥匙都还锁着,本来也录不了)。
 *
 * - 设置里「手机开机后自己启动」没开:什么都不做。
 * - 开了:进程起来这一下 AacApplication 就把后台同步、插电同步重新排上(重启后系统把它们都清了)。
 * - 「App 启动后自动开始录音」也开着:有「显示在其他应用上层」的许可就打开透明的 [BootStartActivity] 开始录音,
 *   不用人碰;没有就发一条通知,点一下开始(从后台 Android 不许开麦克风,见 [AutoStart])。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val app = context.applicationContext
        if (!ApiKeyStore.getStartOnBoot(app)) return
        Logger.i(TAG, "开机了:App 自己启动(后台同步已经重新排上)")
        if (!ApiKeyStore.getAutoStartRecording(app)) return
        val blocked = AutoStart.blockedReason(app)
        if (blocked != null) {
            Logger.i(TAG, "开机后不开始录音:$blocked")
            return
        }
        if (AutoStart.canStartUnattended(app)) {
            try {
                app.startActivity(BootStartActivity.intent(app))
                Logger.i(TAG, "开机后打开透明界面开始录音")
                return
            } catch (e: Exception) {
                Logger.w(TAG, "开机后打开界面失败:${e.javaClass.simpleName},改发通知")
            }
        } else {
            Logger.i(TAG, "没有「显示在其他应用上层」的许可:发通知,点一下开始录音")
        }
        notifyTapToStart(app)
    }

    companion object {
        private const val TAG = "BootReceiver"
        private const val CHANNEL_ID = "boot_start"
        const val NOTIFICATION_ID = 4_301

        fun notifyTapToStart(context: Context) {
            val nm = NotificationManagerCompat.from(context)
            if (!nm.areNotificationsEnabled()) return
            try {
                context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, context.getString(R.string.boot_channel), NotificationManager.IMPORTANCE_HIGH)
                )
                val pending = PendingIntent.getActivity(
                    context, 0, BootStartActivity.intent(context),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val n = NotificationCompat.Builder(context, CHANNEL_ID)
                    .setSmallIcon(R.drawable.ic_mic)
                    .setContentTitle(context.getString(R.string.boot_notify_title))
                    .setContentText(context.getString(R.string.boot_notify_text))
                    .setContentIntent(pending)
                    .setAutoCancel(true)
                    .build()
                @Suppress("MissingPermission") // 上面查过 areNotificationsEnabled
                nm.notify(NOTIFICATION_ID, n)
            } catch (e: Exception) {
                Logger.w(TAG, "发通知失败:${e.javaClass.simpleName}")
            }
        }
    }
}
