package com.jetzhu.aac.tailscale

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.jetzhu.aac.R
import com.jetzhu.aac.core.Logger
import java.net.InetSocketAddress
import java.net.Socket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 调用用户自己的模型之前,确认那个地址连得上;是 Tailscale 里的地址而 Tailscale 没连着时,把它叫起来。
 *
 * 用户自己的模型(或电脑)通常只在 Tailscale 里可达;手机上的 Tailscale 没连着时,调用会直接失败。
 * 我们能做的(2026-12-07 对照 tailscale-android 源码和发布包核实):
 *
 * a. 发广播 `com.tailscale.ipn.CONNECT_VPN` 给它的 `IPNReceiver`(exported,不要权限,v1.40 起)。
 *    Tailscale 自己说这条路在它的 App 被系统冻结 / 强行停止后不可靠。
 * b. 启动它的 `AutomationActivity`(v1.106.3 起,可靠)。但 Android 只允许前台 App 启动别人的 Activity,
 *    所以只在我们自己有界面在前台时用。
 * c. 都不行:发一条通知,用户点一下就连。
 *
 * **每一步都有时限,不会一直等**(jet 2026-12-07 定):a 最多等 [BROADCAST_WAIT_MS],b 最多等 [ACTIVITY_WAIT_MS],
 * c 不等;整个过程再有一个总上限 [TOTAL_CAP_MS]。到点还连不上就立刻让调用方去试顺序里的下一家。
 *
 * 前提都是用户已经在 Tailscale 里登录过、同意过 VPN 权限;否则 Tailscale 只会弹自己的界面 / 通知。
 * 规则和时序在 [Recovery](纯逻辑,有单元测试);这个 object 只是和 Android 打交道的那一半。
 *
 * 一个模型可以填几个地址(家里局域网的、Tailscale 里的、公网的),见 [Recovery.recover]:几个地址一起探测,
 * 排在前面的优先;只有全都不通、其中有 Tailscale 里的地址而 Tailscale 没连着时,才去叫 Tailscale。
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

    /** 第一次探测等多久;连得上的时候这一步只花几毫秒 */
    const val PROBE_MS = 1_500

    /** 下结论前的第二次探测等多久(刚连上的链路头一个包可能慢) */
    const val SLOW_PROBE_MS = 3_000

    /** 几个地址一起探测时:排在后面的先通了,还为排在前面的再等这么久(前面的通常是更直接的那条路) */
    const val PREFER_EARLIER_MS = 300L

    /** a. 发了广播之后最多等多久 */
    const val BROADCAST_WAIT_MS = 10_000L

    /** b. 启动了 Tailscale 的 Activity 之后最多等多久 */
    const val ACTIVITY_WAIT_MS = 10_000L

    /** 整个"探测 + 叫醒"的总上限。正常走不到(各步加起来约 25 秒),是防万一哪一步卡住。 */
    const val TOTAL_CAP_MS = 30_000L

    /** 没叫起来之后,这么久之内别的调用只探测、不再叫:交互(用户等着)短,后台长 */
    const val INTERACTIVE_QUIET_MS = 60_000L
    const val BACKGROUND_QUIET_MS = 5L * 60 * 1000

    @Volatile private var lastNotifiedAt = 0L
    @Volatile private var recovery: Recovery? = null

    /** 探测用的连接跑在这里:阻塞的解析 / 连接没法中途打断,不能让它拖住等结果的人 */
    private val probeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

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

    /**
     * 手机上现在是不是已经有一条带 tailnet 地址的 VPN(= Tailscale 连着)。
     * 连着而对方不应答,说明是那台机器的问题,叫 Tailscale 没用。查不出来按"没连"算(那就照常去叫)。
     */
    fun tailnetUp(context: Context): Boolean = try {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        @Suppress("DEPRECATION") // allNetworks:没有不需要回调的替代,这里只是看一眼现状
        cm.allNetworks.any { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true &&
                cm.getLinkProperties(n)?.linkAddresses.orEmpty().any { isTailnetHost(it.address.hostAddress.orEmpty()) }
        }
    } catch (e: Exception) {
        false
    }

    /** 给调试动作看的现状:装没装、有没有"只管连接"的 Activity、Tailscale 连没连、我们在不在前台。 */
    fun describe(context: Context): String =
        "installed=${isInstalled(context)} automationActivity=${automationIntent(context) != null} " +
            "tailnetUp=${tailnetUp(context)} appInForeground=${appInForeground()} " +
            "notifications=${NotificationManagerCompat.from(context).areNotificationsEnabled()}"

    /**
     * 能不能在 timeoutMs 内和 host:port 建立 TCP 连接。域名解析失败也算连不上。
     *
     * 时限管到整个过程:域名解析没有自己的超时(网络不好时可能卡十几秒),所以连接放到 [probeScope] 里跑,
     * 这里只等 timeoutMs;到点或者调用方不等了(取消)就返回,并把连接关掉。
     */
    suspend fun tcpProbe(host: String, port: Int, timeoutMs: Int = PROBE_MS): Boolean {
        val socket = Socket()
        val connected = CompletableDeferred<Boolean>()
        probeScope.launch {
            connected.complete(
                try {
                    socket.connect(InetSocketAddress(host, port), timeoutMs)
                    true
                } catch (e: Exception) {
                    false
                }
            )
        }
        return try {
            withTimeoutOrNull(timeoutMs + PROBE_SLACK_MS) { connected.await() } ?: false
        } finally {
            try {
                socket.close()
            } catch (e: Exception) {
                // 关不掉也无所谓:它自己到时限会结束
            }
        }
    }

    /** 连接自己的时限之外,再多等这么一点(线程调度的余量)才算超时 */
    private const val PROBE_SLACK_MS = 200L

    /**
     * 调用自己的模型之前:看看那个地址连不连得上;是 tailnet 地址而 Tailscale 没连着时把它叫起来。
     * 最多花 [TOTAL_CAP_MS];返回之后调用方要么去调用(连得上),要么直接去试下一家。
     *
     * @param interactive 用户正等着结果(问答、设置里的"测试")
     * @param wake 设置里"自动连接 Tailscale"的开关;关了就只探测、不叫
     */
    suspend fun recover(
        context: Context, host: String, port: Int, interactive: Boolean, wake: Boolean = true,
    ): Recovery.Outcome = recover(context, listOf(Recovery.Target(host, port)), interactive, wake).outcome

    /**
     * 同上,一个模型有几个地址时用:按 [targets] 的顺序,排在前面的优先。
     * 返回的 [Recovery.Found.index] 是该用哪一个地址。
     */
    suspend fun recover(
        context: Context, targets: List<Recovery.Target>, interactive: Boolean, wake: Boolean = true,
        skipQuickProbe: Boolean = false,
    ): Recovery.Found {
        val r = recovery(context)
        // 总上限:各步自己都有时限,这里只防哪一步意外卡住
        val found = withTimeoutOrNull(TOTAL_CAP_MS) { r.recover(targets, interactive, wake, skipQuickProbe) }
            ?: Recovery.Found(Recovery.Outcome.STILL_DOWN)
        when {
            found.outcome != Recovery.Outcome.REACHABLE -> Logger.i(TAG, "$targets → ${found.outcome}")
            found.index > 0 -> Logger.i(TAG, "$targets → 用第 ${found.index + 1} 个地址")
        }
        return found
    }

    /**
     * 只做第一步的快速探测(最多 [PROBE_MS]),不叫 Tailscale:返回 [targets] 里该用哪一个,都不通返回 null。
     * 在"填的地址"和"叫 Tailscale"之间还有别的路要试(直连)时用;之后再调 [recover] 并让它跳过这一步。
     */
    suspend fun quickProbe(context: Context, targets: List<Recovery.Target>): Int? {
        if (targets.isEmpty()) return null
        val r = recovery(context)
        return withTimeoutOrNull(PROBE_MS + 2 * PROBE_SLACK_MS) { r.quick(targets) }
    }

    private fun recovery(context: Context): Recovery {
        val app = context.applicationContext
        return recovery ?: synchronized(this) {
            recovery ?: Recovery(
                probe = { h, p, t -> tcpProbe(h, p, t) },
                tailnetUp = { tailnetUp(app) },
                sendBroadcast = { sendConnectBroadcast(app) },
                startActivity = { startConnectActivityIfForeground(app) },
                askUser = { notifyUser(app) },
            ).also { recovery = it }
        }
    }

    /**
     * 探测和叫醒的时序,不碰 Android,便于测试。一个实例一直用(记着上次什么时候没叫起来)。
     *
     * 1. 探测一次([probeMs])。通 → 完。
     * 2. 不归 Tailscale 管(没有 tailnet 地址 / Tailscale 本来就连着 / 开关关了):再探测一次([slowProbeMs]),
     *    还不通就下结论"那台机器没应答"。
     * 3. 归 Tailscale 管:a 发广播,最多等 [broadcastWaitMs];b 我们在前台时启动它的 Activity,最多等 [activityWaitMs];
     *    c 还不通就请用户点通知,不等。等的过程中 Tailscale 一旦连上而那台机器仍不应答,立刻下结论,不把时间等完。
     * 4. 没叫起来之后的一段时间内,别的调用只做第 1 步,不再重复第 3 步(顺序里的下一个也在 Tailscale 里时,不必再等一遍)。
     *
     * 一个模型有几个地址时,每次"探测"是几个地址**同时**探测(所以地址多了不会更慢),取排在最前面的那个通的:
     * 排在后面的先通了,再为前面的等 [preferEarlierMs],还没结果就用后面的。
     *
     * 所有等待都按真实流逝的时间算([now]),探测本身花的时间也算在内。
     */
    class Recovery(
        /** 能不能在 timeoutMs 内连上 */
        private val probe: suspend (host: String, port: Int, timeoutMs: Int) -> Boolean,
        /** 手机上是不是已经有一条 Tailscale 的 VPN 连着 */
        private val tailnetUp: () -> Boolean,
        /** 发广播;false = 没装 Tailscale */
        private val sendBroadcast: () -> Boolean,
        /** 启动连接 Activity;false = 走不了这条路 */
        private val startActivity: () -> Boolean,
        private val askUser: () -> Unit,
        private val pause: suspend (ms: Long) -> Unit = { delay(it) },
        /** 单调时钟,毫秒 */
        private val now: () -> Long = { System.nanoTime() / 1_000_000 },
        private val probeMs: Int = PROBE_MS,
        private val slowProbeMs: Int = SLOW_PROBE_MS,
        private val broadcastWaitMs: Long = BROADCAST_WAIT_MS,
        private val activityWaitMs: Long = ACTIVITY_WAIT_MS,
        private val pollMs: Long = 1_000,
        private val interactiveQuietMs: Long = INTERACTIVE_QUIET_MS,
        private val backgroundQuietMs: Long = BACKGROUND_QUIET_MS,
        private val preferEarlierMs: Long = PREFER_EARLIER_MS,
    ) {
        /** 一个要探测的地址 */
        data class Target(val host: String, val port: Int) {
            override fun toString(): String = "$host:$port"
        }

        /**
         * 探测的结论。
         * @param index 该用 targets 里的第几个(从 0 起);连不上时为 -1
         */
        data class Found(val outcome: Outcome, val index: Int = -1)

        enum class Outcome {
            /** 连得上,什么都不用做 */
            REACHABLE,

            /** 把 Tailscale 叫起来了,现在连得上 */
            RECOVERED,

            /** 那台机器 / 端口没应答,而且不是 Tailscale 没连的问题 */
            HOST_DOWN,

            /** 是 Tailscale 里的地址,连不上,手机上也没装 Tailscale */
            NO_TAILSCALE,

            /** 叫了 Tailscale,到时限还是连不上;已请用户手动连接 */
            STILL_DOWN,

            /** 刚叫过没叫起来,这次只探测了一下,还是连不上 */
            SKIPPED;

            /** 现在可以去调用了吗 */
            val canCall: Boolean get() = this == REACHABLE || this == RECOVERED
        }

        private val mutex = Mutex()
        private var lastFailedAt: Long? = null

        /** 只有一个地址时的写法。 */
        suspend fun recover(host: String, port: Int, interactive: Boolean = true, wake: Boolean = true): Outcome =
            recover(listOf(Target(host, port)), interactive, wake).outcome

        /**
         * 只做第 1 步:探测一次([probeMs]),返回该用哪一个地址,都不通返回 null。不叫 Tailscale,也不记"刚失败过"。
         * 调用方在"探测"和"叫 Tailscale"之间还有别的路要试时用,之后调 [recover] 时传 skipQuickProbe。
         * 不排队:它不改任何状态,别的调用正在等 Tailscale 时也不该被它堵住。
         */
        suspend fun quick(targets: List<Target>): Int? = if (targets.isEmpty()) null else firstReachable(targets, probeMs)

        /**
         * @param targets 这个模型的几个地址,排在前面的优先;不能为空
         * @param skipQuickProbe 第 1 步刚由 [quick] 做过了,直接从第 2 步开始
         */
        suspend fun recover(
            targets: List<Target>, interactive: Boolean = true, wake: Boolean = true, skipQuickProbe: Boolean = false,
        ): Found {
            require(targets.isNotEmpty()) { "没有可探测的地址" }
            mutex.withLock {
                if (!skipQuickProbe) firstReachable(targets, probeMs)?.let { return Found(Outcome.REACHABLE, it) }
                // 只有"其中有 Tailscale 里的地址、而 Tailscale 没连着"才归 Tailscale 管
                if (!wake || targets.none { isTailnetHost(it.host) } || tailnetUp()) {
                    return secondChance(targets, Outcome.HOST_DOWN)
                }

                val quietMs = if (interactive) interactiveQuietMs else backgroundQuietMs
                lastFailedAt?.let { if (now() - it < quietMs) return Found(Outcome.SKIPPED) }

                if (!sendBroadcast()) return secondChance(targets, Outcome.NO_TAILSCALE)
                waitFor(targets, broadcastWaitMs)?.let { return it }
                if (startActivity()) waitFor(targets, activityWaitMs)?.let { return it }
                askUser()
                lastFailedAt = now()
                return Found(Outcome.STILL_DOWN)
            }
        }

        /** 下结论之前再探测一次,时限长一点。 */
        private suspend fun secondChance(targets: List<Target>, otherwise: Outcome): Found =
            firstReachable(targets, slowProbeMs)?.let { Found(Outcome.REACHABLE, it) } ?: Found(otherwise)

        /**
         * 叫了 Tailscale 之后最多等 budgetMs(真实时间,含探测本身),每 [pollMs] 探测一次。
         * @return 有结论了(连上了 / 那台机器没应答)就返回它;null = 到时限还没结论
         */
        private suspend fun waitFor(targets: List<Target>, budgetMs: Long): Found? {
            val deadline = now() + budgetMs
            while (true) {
                val beforePause = deadline - now()
                if (beforePause < MIN_LEFT_MS) return null
                pause(minOf(pollMs, beforePause))
                val left = deadline - now()
                if (left < MIN_LEFT_MS) return null
                firstReachable(targets, minOf(probeMs.toLong(), left).toInt())?.let { return Found(Outcome.RECOVERED, it) }
                // Tailscale 已经起来了而对方还不应答:再给一次机会就下结论,不把剩下的时间等完
                if (tailnetUp()) {
                    return firstReachable(targets, slowProbeMs)?.let { Found(Outcome.RECOVERED, it) }
                        ?: Found(Outcome.HOST_DOWN)
                }
            }
        }

        /**
         * 几个地址同时探测,返回该用哪一个(下标);都不通返回 null。
         *
         * 排在前面的优先,但不为它白等:后面的某个先通了,只再等 [preferEarlierMs];
         * 这段时间里前面的也通了就用前面的,否则用已经通的里面最靠前的。
         * 例:在外面时家里局域网的地址要等满时限才知道不通,而 Tailscale 的地址几十毫秒就通了 —— 不该为前者等 1.5 秒。
         */
        private suspend fun firstReachable(targets: List<Target>, timeoutMs: Int): Int? {
            if (targets.size == 1) return if (probe(targets[0].host, targets[0].port, timeoutMs)) 0 else null
            return coroutineScope {
                // 容量留够:每个探测一条结果 + 一条"不等了",发的人永远不会被堵住
                val results = Channel<Pair<Int, Boolean>>(targets.size + 1)
                targets.forEachIndexed { i, t -> launch { results.send(i to probe(t.host, t.port, timeoutMs)) } }
                val failed = BooleanArray(targets.size)
                var best = -1
                var left = targets.size
                while (left > 0) {
                    val (i, ok) = results.receive()
                    if (i == STOP_WAITING) break
                    left--
                    if (!ok) {
                        failed[i] = true
                    } else {
                        if (best < 0) launch { delay(preferEarlierMs); results.send(STOP_WAITING to false) }
                        if (best < 0 || i < best) best = i
                    }
                    // 排在它前面的都已经确定不通:不用再等
                    if (best >= 0 && (0 until best).all { failed[it] }) break
                }
                coroutineContext.cancelChildren() // 还没结束的探测不要了
                best.takeIf { it >= 0 }
            }
        }

        private companion object {
            /** 剩下的时间不到这么多就不再探测了(探测也来不及) */
            const val MIN_LEFT_MS = 200L

            /** [firstReachable] 里"为前面的地址等够了"的记号 */
            const val STOP_WAITING = -1
        }
    }
}
