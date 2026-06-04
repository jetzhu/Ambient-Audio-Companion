package com.jetzhu.aac.companion

import android.content.Context
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore

/**
 * 连接前确保 companion **身份正确且可达**(slice 3b)。
 *
 * - 用 `/health` 校验服务器的实例 `id` 与配对时存下的一致(只认身份不认 IP)。
 * - 不可达 / id 不符(此 IP 上换成了别的机器,如同事的)→ **按 id 重新 mDNS 解析**当前 IP 并写回。
 * - 旧配对(无 id)→ 采纳服务器 id 自愈。
 * - 短期验证缓存(TTL),避免每段转写都 health 往返。
 *
 * 见 tiered §5.1:解 IP 漂移 + 同网多服务器防串台。明文 HTTP 下仍有"audio 先发后被拒"窗口,
 * slice 4 的 TLS 证书 pin 才彻底关闭(握手即拒)。
 */
object CompanionConnector {
    private const val TAG = "CompanionConnector"
    private const val TTL_MS = 30_000L

    @Volatile private var verifiedKey: String? = null
    @Volatile private var verifiedAtMs = 0L

    /** 当下可用且 id 匹配的 companion(必要时按 id 重解析并写回新地址);不可用 → null。 */
    suspend fun current(context: Context): CompanionConfig? {
        val cfg = ApiKeyStore.getCompanion(context) ?: return null
        val key = "${cfg.host}:${cfg.port}"
        if (verifiedKey == key && System.currentTimeMillis() - verifiedAtMs < TTL_MS) return cfg

        return when (val h = CompanionClient.health(cfg)) {
            is AacResult.Success -> {
                val serverId = h.value.id
                when {
                    cfg.id.isBlank() -> {
                        // 旧配对无 id:采纳服务器 id 并持久化(自愈)
                        val healed = cfg.copy(id = serverId.orEmpty())
                        if (!serverId.isNullOrBlank()) ApiKeyStore.setCompanion(context, healed)
                        markVerified(key); healed
                    }
                    serverId == cfg.id -> { markVerified(key); cfg }
                    else -> {
                        Logger.w(TAG, "id 不符(此 IP 上是别的服务器):期望 ${cfg.id.take(6)} 实得 ${serverId?.take(6)} → 按 id 重解析")
                        reResolve(context, cfg)
                    }
                }
            }
            is AacResult.Failure -> {
                Logger.i(TAG, "${cfg.host}:${cfg.port} 不可达 → 按 id 重解析")
                reResolve(context, cfg)
            }
        }
    }

    /** 转写失败后调用:作废验证缓存,下次 [current] 会重新校验/重解析。 */
    fun invalidate() {
        verifiedKey = null
    }

    private suspend fun reResolve(context: Context, cfg: CompanionConfig): CompanionConfig? {
        if (cfg.id.isBlank()) {
            Logger.w(TAG, "无 id,无法按身份重解析(请重新配对)")
            return null
        }
        val found = CompanionDiscovery(context).resolveById(cfg.id)
        if (found == null) {
            Logger.w(TAG, "重解析超时:局域网内找不到 id=${cfg.id.take(6)} 的服务器")
            return null
        }
        ApiKeyStore.updateCompanionAddress(context, found.host, found.port)
        markVerified("${found.host}:${found.port}")
        Logger.i(TAG, "按 id 重解析成功:${cfg.host}:${cfg.port} → ${found.host}:${found.port}")
        return cfg.copy(host = found.host, port = found.port)
    }

    private fun markVerified(key: String) {
        verifiedKey = key
        verifiedAtMs = System.currentTimeMillis()
    }
}
