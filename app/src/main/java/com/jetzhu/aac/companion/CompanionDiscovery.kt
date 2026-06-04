package com.jetzhu.aac.companion

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.withTimeoutOrNull
import java.util.ArrayDeque

/** 局域网里发现到的一台 companion。 */
data class DiscoveredCompanion(
    val name: String,
    val host: String,
    val port: Int,
    val engine: String?,
    val id: String?,   // 服务器持久实例 ID(TXT id=);用于「已配对」识别 + 按 id 重解析
)

/**
 * mDNS 发现近端 PC companion(服务类型 `_aac-sync._tcp.`,见 protocol/sync-protocol.md §2)。
 *
 * 用 [NsdManager]。注意经典 `resolveService` 同一时刻只能有一个在飞(否则 "listener already in use"),
 * 故用队列**串行解析**。Compose 侧观察 [found],在 DisposableEffect 里 [start]/[stop]。
 */
class CompanionDiscovery(context: Context) {
    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val multicastLock =
        (appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
            ?.createMulticastLock("aac-companion-discovery")
            ?.apply { setReferenceCounted(true) }

    private val _found = MutableStateFlow<List<DiscoveredCompanion>>(emptyList())
    val found: StateFlow<List<DiscoveredCompanion>> = _found

    private var discoveryListener: NsdManager.DiscoveryListener? = null

    // 串行解析队列
    private val pending = ArrayDeque<NsdServiceInfo>()
    private var resolving = false

    fun start() {
        if (discoveryListener != null) return
        _found.value = emptyList()
        runCatching { multicastLock?.acquire() }

        val listener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Logger.w(TAG, "发现启动失败 code=$errorCode")
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {
                Logger.i(TAG, "mDNS 发现开始 $serviceType")
            }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                Logger.i(TAG, "发现服务 ${serviceInfo.serviceName}")
                enqueueResolve(serviceInfo)
            }
            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                // 名字匹配的从列表里去掉(host 此时未必有,按 serviceName 粗去重)
                _found.value = _found.value.filterNot { it.name == serviceInfo.serviceName }
            }
        }
        discoveryListener = listener
        runCatching {
            nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        }.onFailure { Logger.e(TAG, "discoverServices 异常", it) }
    }

    /**
     * 一次性:按实例 [targetId] 在局域网里找回这台 companion 的当前 host:port(IP 漂移自愈用)。
     * 超时(默认 4s)返回 null。内部开一轮发现,命中即停。
     */
    suspend fun resolveById(targetId: String, timeoutMs: Long = 4_000L): DiscoveredCompanion? {
        if (targetId.isBlank()) return null
        start()
        return try {
            withTimeoutOrNull(timeoutMs) {
                found.mapNotNull { list -> list.firstOrNull { it.id == targetId } }.first()
            }
        } finally {
            stop()
        }
    }

    fun stop() {
        discoveryListener?.let { runCatching { nsd.stopServiceDiscovery(it) } }
        discoveryListener = null
        synchronized(pending) { pending.clear(); resolving = false }
        runCatching { if (multicastLock?.isHeld == true) multicastLock.release() }
    }

    @Synchronized
    private fun enqueueResolve(info: NsdServiceInfo) {
        pending.add(info)
        pumpResolve()
    }

    @Synchronized
    private fun pumpResolve() {
        if (resolving) return
        val next = pending.poll() ?: return
        resolving = true
        @Suppress("DEPRECATION")
        nsd.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Logger.w(TAG, "解析失败 ${serviceInfo.serviceName} code=$errorCode")
                onResolveDone()
            }
            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                @Suppress("DEPRECATION")
                val host = serviceInfo.host?.hostAddress
                if (!host.isNullOrBlank()) {
                    val engine = serviceInfo.attributes["engine"]?.let { String(it) }
                    val display = serviceInfo.attributes["name"]?.let { String(it) } ?: serviceInfo.serviceName
                    val id = serviceInfo.attributes["id"]?.let { String(it) }
                    val item = DiscoveredCompanion(display, host, serviceInfo.port, engine, id)
                    // 按 host:port 去重 + 更新
                    _found.value = (_found.value.filterNot { it.host == item.host && it.port == item.port } + item)
                        .sortedBy { it.name }
                    Logger.i(TAG, "解析到 ${item.name} @ ${item.host}:${item.port} engine=${item.engine}")
                }
                onResolveDone()
            }
        })
    }

    @Synchronized
    private fun onResolveDone() {
        resolving = false
        pumpResolve()
    }

    companion object {
        private const val TAG = "CompanionDiscovery"
        const val SERVICE_TYPE = "_aac-sync._tcp."
    }
}
