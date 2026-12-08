package com.jetzhu.aac.tailscale

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.jetzhu.aac.R
import com.jetzhu.aac.core.Logger
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * 连不上 tailnet 里的地址时,把官方 Tailscale App 的 VPN 叫起来再试。
 *
 * 用户自己的模型(或电脑)通常只在 Tailscale 里可达;手机上的 Tailscale 没连着时,调用会直接失败。
 * 我们能做的(2026-12-07 对照 tailscale-android 源码和发布包核实):
 *
 * 1. 发广播 `com.tailscale.ipn.CONNECT_VPN` 给它的 `IPNReceiver`(exported,不要权限,v1.40 起)。
 *    Tailscale 自己说这条路在它的 App 被系统冻结 / 强行停止后不可靠。
 * 2. 启动它的 `AutomationActivity`(v1.106.3 起,可靠)。但 Android 只允许前台 App 启动别人的 Activity,
 *    所以只在我们自己有界面在前台时用。
 * 3. 都不行:发一条通知,用户点一下就连。
 *
 * 前提都是用户已经在 Tailscale 里登录过、同意过 VPN 权限;否则 Tailscale 只会弹自己的界面 / 通知。
 * 规则和时序在 [Recovery](纯逻辑,有单元测试);这个 object 只是和 Android 打交道的那一半。
 */
object TailscaleWake {
    private const val TAG = "TailscaleWake"

    const val PACKAGE = "com.tailscale.ipn"
    const val ACTION_CONNECT = "com.tailscale.ipn.CONNECT_VPN"
    private const val RECEIVER = "com.tailscale.ipn.IPNReceiver"
    private const val AUTOMATION_ACTIVITY = "com.tailscale.ipn.AutomationActivity"

    private const val CHANNEL_ID = "connectivity"
    private const val NOTIFICATION_ID = 4201

    /** 同一条"请连接 Tailscale"的通知最多多久发一次 */
    private const val NOTIFY_INTERVAL_MS = 30L * 60 * 1000

    /** 后台(批量)调用:上次没叫起来之后,这么久之内不再折腾 */
    private const val BACKGROUND_COOLDOWN_MS = 5L * 60 * 1000

    @Volatile private var lastNotifiedAt = 0L
    @Volatile private var lastFailedAt = 0L

    /**
     * 这个主机是不是 Tailscale 里的地址:100.64.0.0/10、fd7a:115c:a1e0::/48、`*.ts.net`。
     * 100.64/10 是运营商级 NAT 的公用段,理论上别的网络也可能用;误判的代价只是多发一次没人理的广播。
     */
    fun isTailnetHost(host: String): Boolean {
        val h = host.trim().trimStart('[').trimEnd(']').lowercase()
        if (h.endsWith(".ts.net")) return true
        if (h.startsWith("fd7a:115c:a1e0:")) return true
        val m = IPV4.matchEntire(h) ?: return false
        val o = m.groupValues.drop(1).map { it.toInt() }
        return o.all { it <= 255 } && o[0] == 100 && o[1] in 64..127
    }

    private val IPV4 = Regex("""(\d{1,3})\.(\d{1,3})\.(\d{1,3})\.(\d{1,3})""")

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (e: Exception) {
        false
    }

    /** 发"请连接"的广播。返回 false = 没装 Tailscale。发出去不等于连上了,要自己探测。 */
    fun sendConnectBroadcast(context: Context): Boolean {
        if (!isInstalled(context)) return false
        val intent = Intent(ACTION_CONNECT)
            .setComponent(ComponentName(PACKAGE, RECEIVER)) // 必须显式指定:隐式广播到不了清单里注册的接收器
            .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
        return try {
            context.sendBroadcast(intent)
            Logger.i(TAG, "已请 Tailscale 连接(广播)")
            true
        } catch (e: Exception) {
            Logger.w(TAG, "给 Tailscale 发广播失败: ${e.message}")
            false
        }
    }

    /** Tailscale 那个不显示界面、只管连接的 Activity(v1.106.3 起才有);没有则为 null。 */
    private fun automationIntent(context: Context): Intent? {
        val intent = Intent(ACTION_CONNECT).setComponent(ComponentName(PACKAGE, AUTOMATION_ACTIVITY))
        return if (context.packageManager.resolveActivity(intent, 0) != null) intent else null
    }

    /** 用户点通知时要打开的东西:优先"只管连接"的 Activity,老版本退回打开 Tailscale 主界面。 */
    private fun userTapIntent(context: Context): Intent? =
        automationIntent(context) ?: context.packageManager.getLaunchIntentForPackage(PACKAGE)

    /** 我们自己有界面在前台吗(只有前台服务不算)。只有这时才允许启动别的 App 的 Activity。 */
    private fun appInForeground(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    /**
     * 我们在前台时,直接启动 Tailscale 的连接 Activity。
     * @return false = 没法走这条路(不在前台,或 Tailscale 版本太老)
     */
    fun startConnectActivityIfForeground(context: Context): Boolean {
        if (!appInForeground()) return false
        val intent = automationIntent(context) ?: return false
        return try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            Logger.i(TAG, "已请 Tailscale 连接(Activity)")
            true
        } catch (e: Exception) {
            Logger.w(TAG, "启动 Tailscale 连接 Activity 失败: ${e.message}")
            false
        }
    }

    /** 发一条"点这里连接 Tailscale"的通知(限频;没有通知权限时什么都不做)。 */
    fun notifyUser(context: Context, now: Long = System.currentTimeMillis()) {
        if (now - lastNotifiedAt < NOTIFY_INTERVAL_MS) return
        val tap = userTapIntent(context) ?: return
        val nm = NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled()) return
        try {
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    context.getString(R.string.tailscale_channel),
                    NotificationManager.IMPORTANCE_DEFAULT,
                )
            )
            val pending = PendingIntent.getActivity(
                context, 0, tap.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val n = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_mic)
                .setContentTitle(context.getString(R.string.tailscale_notify_title))
                .setContentText(context.getString(R.string.tailscale_notify_text))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            @Suppress("MissingPermission") // 上面查过 areNotificationsEnabled
            nm.notify(NOTIFICATION_ID, n)
            lastNotifiedAt = now
            Logger.i(TAG, "已发通知请用户连接 Tailscale")
        } catch (e: Exception) {
            Logger.w(TAG, "发通知失败: ${e.message}")
        }
    }

    /** 给调试动作看的现状:装没装、有没有"只管连接"的 Activity、我们在不在前台。 */
    fun describe(context: Context): String =
        "installed=${isInstalled(context)} automationActivity=${automationIntent(context) != null} " +
            "appInForeground=${appInForeground()} notifications=${NotificationManagerCompat.from(context).areNotificationsEnabled()}"

    /** 能不能和 host:port 建立 TCP 连接。域名解析失败也算连不上。 */
    suspend fun tcpProbe(host: String, port: Int, timeoutMs: Int = 1_500): Boolean = withContext(Dispatchers.IO) {
        try {
            Socket().use { it.connect(InetSocketAddress(host, port), timeoutMs) }
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 调用 tailnet 里的地址之前:看看连不连得上,连不上就把 Tailscale 叫起来。
     * @param interactive 用户正等着结果(问答):每次都完整试一遍。
     *   后台批量调用在上次没叫起来之后的一段时间内只探测、不再叫,免得每段都等十几秒、反复打扰 Tailscale。
     */
    suspend fun recover(context: Context, host: String, port: Int, interactive: Boolean): Recovery.Outcome {
        val now = System.currentTimeMillis()
        if (!interactive && now - lastFailedAt < BACKGROUND_COOLDOWN_MS) {
            return if (tcpProbe(host, port)) Recovery.Outcome.REACHABLE else Recovery.Outcome.SKIPPED
        }
        val app = context.applicationContext
        val outcome = Recovery(
            probe = { h, p -> tcpProbe(h, p) },
            sendBroadcast = { sendConnectBroadcast(app) },
            startActivity = { startConnectActivityIfForeground(app) },
            askUser = { notifyUser(app) },
        ).recover(host, port)
        if (outcome == Recovery.Outcome.STILL_DOWN) lastFailedAt = now
        Logger.i(TAG, "$host:$port → $outcome")
        return outcome
    }

    /**
     * 叫醒 Tailscale 的时序,不碰 Android,便于测试。
     *
     * 探测 → 不是 tailnet 地址就算了 → 发广播,等一会儿 → 还不通且我们在前台:启动它的 Activity,再等一会儿
     * → 还不通:请用户点通知。
     */
    class Recovery(
        private val probe: suspend (host: String, port: Int) -> Boolean,
        /** 发广播;false = 没装 Tailscale */
        private val sendBroadcast: () -> Boolean,
        /** 启动连接 Activity;false = 走不了这条路 */
        private val startActivity: () -> Boolean,
        private val askUser: () -> Unit,
        private val pause: suspend (ms: Long) -> Unit = { delay(it) },
        /** 每一步之后最多等多久 */
        private val waitMs: Long = 10_000,
        private val pollMs: Long = 1_000,
    ) {
        enum class Outcome {
            /** 本来就连得上,什么都不用做 */
            REACHABLE,

            /** 不是 Tailscale 里的地址 */
            NOT_TAILNET,

            /** 没装 Tailscale */
            NO_TAILSCALE,

            /** 叫起来了,现在连得上 */
            RECOVERED,

            /** 叫了,还是连不上;已请用户手动连接 */
            STILL_DOWN,

            /** 刚叫过没叫起来,这次只探测了一下,还是连不上(只对后台调用) */
            SKIPPED,
        }

        suspend fun recover(host: String, port: Int): Outcome {
            if (probe(host, port)) return Outcome.REACHABLE
            if (!isTailnetHost(host)) return Outcome.NOT_TAILNET
            if (!sendBroadcast()) return Outcome.NO_TAILSCALE
            if (waitUntilReachable(host, port)) return Outcome.RECOVERED
            if (startActivity() && waitUntilReachable(host, port)) return Outcome.RECOVERED
            askUser()
            return Outcome.STILL_DOWN
        }

        private suspend fun waitUntilReachable(host: String, port: Int): Boolean {
            var waited = 0L
            while (waited < waitMs) {
                pause(pollMs)
                waited += pollMs
                if (probe(host, port)) return true
            }
            return false
        }
    }
}
