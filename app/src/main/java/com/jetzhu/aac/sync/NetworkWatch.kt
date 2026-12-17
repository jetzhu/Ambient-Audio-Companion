package com.jetzhu.aac.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.link.DirectLinks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 看着手机的默认网络(2026-12-10,jet:连上 Wi-Fi 就该经直连把东西都交给电脑)。只在 App 进程活着时收得到;
 * 进程不在时,同步时留下的、停录音时排上的 [SyncJob] 一次性任务照样在连上 Wi-Fi 时跑。
 *
 * - **换了网络**(移动数据 ↔ Wi-Fi,或者换了一个 Wi-Fi):关掉留着的直连通道,忘掉"刚才打洞没通"。
 *   原来那条是在旧网络上打的洞,新网络上要重新打(在家里的 Wi-Fi 上常常能走局域网地址直接连)。
 * - **变成不按流量计费的网络**,而且有没交的:排上 [SyncJob] 的一次性任务,系统马上叫它;
 *   端侧模型还没下好的,同样排上 [com.jetzhu.aac.stt.download.ModelDownloadJob]。
 *   不在这里直接同步:不录音时 App 在后台,Android 会把后台进程冻住(模拟器上试过:连上 Wi-Fi 后等了 3 分钟,
 *   直到 App 回到前台才交);系统任务跑的时候进程不会被冻。
 */
object NetworkWatch {
    private const val TAG = "NetworkWatch"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var started = false
    @Volatile private var lastNetwork: Long? = null
    @Volatile private var lastKind: NetKind = NetKind.NONE

    fun start(context: Context) {
        if (started) return
        val app = context.applicationContext
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return
        started = true
        try {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                    changed(app, network.networkHandle, SyncPolicy.kindOf(caps))
                }

                override fun onLost(network: Network) {
                    if (lastNetwork == network.networkHandle) changed(app, null, NetKind.NONE)
                }
            })
        } catch (e: Exception) {
            started = false
            Logger.w(TAG, "看不了网络变化:${e.javaClass.simpleName}")
        }
    }

    @Synchronized
    private fun changed(app: Context, network: Long?, kind: NetKind) {
        val newNetwork = network != lastNetwork
        val becameUnmetered = kind == NetKind.UNMETERED && (newNetwork || lastKind != NetKind.UNMETERED)
        val first = lastNetwork == null && lastKind == NetKind.NONE
        lastNetwork = network
        lastKind = kind
        if (newNetwork && !first) {
            Logger.i(TAG, "默认网络换了(现在:$kind),关掉旧网络上的直连通道")
            scope.launch { DirectLinks.networkChanged() }
        }
        if (!becameUnmetered) return
        scope.launch {
            try {
                if (SyncRunner.hasPending(app)) SyncJob.scheduleWhenUnmetered(app)
            } catch (e: Exception) {
                Logger.w(TAG, "连上 Wi-Fi 后排同步出错:${e.javaClass.simpleName}")
            }
            // 端侧模型还没下好(上次失败 / 在等 Wi-Fi):排上模型下载任务
            try {
                com.jetzhu.aac.stt.download.ModelDownloadJob.scheduleIfMissing(app)
            } catch (e: Exception) {
                Logger.w(TAG, "连上 Wi-Fi 后排模型下载出错:${e.javaClass.simpleName}")
            }
        }
    }
}
