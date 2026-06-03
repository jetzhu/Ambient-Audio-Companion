package com.jetzhu.aac.core

/**
 * 每供应商速率限制器(ADR-017 阶段B)。令牌桶 + AIMD 自适应。
 *
 * 用法(在兜底链里):`tryAcquire(key)` **非阻塞**——有令牌即扣 1 返回 true;否则 false →
 * 调用方**跳过该档转下一档**(比"发出去再吃 429"省一次往返)。调用后 `onResult` 反馈结果:
 * - 429 → AIMD **乘性减半** + 冷却(有 Retry-After 用之,否则默认退避);清空令牌。
 * - 成功 → **加性恢复**(每次 +1,封顶 maxRpm)。
 *
 * 容量(突发)= 上限 RPM 留 [HEADROOM] 余量;按时间匀速回填。极低额度(如 5/min)余量占比
 * 自然偏大、且至少 1 个令牌。纯内存、线程安全(单锁,操作极短)。
 */
object RateLimiter {
    private const val HEADROOM = 0.15            // 留 15% 余量
    private const val RECOVER_STEP = 1.0         // 成功后加性恢复步长(rpm/次)
    private const val BACKOFF_MS = 20_000L       // 429 无 Retry-After 时的冷却
    private const val INTERACTIVE_RESERVE = 0.30 // 批量请求需为交互(问答)预留的容量比例(阶段C)

    /** 各档默认上限 RPM(无用户设置时);AIMD 会据 429 自动下调。 */
    private val DEFAULTS = mapOf(
        "claude" to 50.0,
        "gemini" to 15.0,
        "openrouter" to 60.0,
        "dashscope" to 20.0,
    )

    private class Bucket(var maxRpm: Double) {
        var rpm: Double = maxRpm                 // 当前 AIMD 速率
        var tokens: Double = cap()               // 起始给满
        var lastMs: Long = System.currentTimeMillis()
        var pausedUntil: Long = 0L               // 429 冷却到期时刻
        /** 生效容量/速率 = rpm 留余量,至少 1。 */
        fun cap(): Double = (rpm * (1.0 - HEADROOM)).coerceAtLeast(1.0)
    }

    private val lock = Any()
    private val buckets = HashMap<String, Bucket>()

    private fun bucket(key: String): Bucket =
        buckets.getOrPut(key) { Bucket(DEFAULTS[key] ?: 30.0) }

    /** 配置某档上限 RPM(设置里手动值;<=0 视为用默认,忽略)。 */
    fun configure(key: String, maxRpm: Double) {
        if (maxRpm <= 0) return
        synchronized(lock) {
            val b = bucket(key)
            b.maxRpm = maxRpm
            if (b.rpm > maxRpm) b.rpm = maxRpm
        }
    }

    /**
     * 非阻塞取令牌:有则扣 1 返回 true;无/冷却中返回 false(调用方跳过该档)。
     * @param bulk true=批量/后台(翻译·STT):需为交互(问答)预留 [INTERACTIVE_RESERVE] 容量,
     *   即令牌不足"1+预留"就让路 → 翻译不会把额度榨干、问答总有余量,且批量在低额度档更早跳过转高额度档。
     */
    fun tryAcquire(key: String, bulk: Boolean = false): Boolean {
        synchronized(lock) {
            val b = bucket(key)
            val now = System.currentTimeMillis()
            if (now < b.pausedUntil) return false
            val dt = now - b.lastMs
            b.lastMs = now
            b.tokens = (b.tokens + b.cap() * dt / 60_000.0).coerceAtMost(b.cap())
            val reserve = if (bulk) b.cap() * INTERACTIVE_RESERVE else 0.0
            return if (b.tokens >= 1.0 + reserve) { b.tokens -= 1.0; true } else false
        }
    }

    /** 反馈一次调用结果以驱动 AIMD。 */
    fun onResult(key: String, success: Boolean, is429: Boolean, retryAfterMs: Long? = null) {
        synchronized(lock) {
            val b = bucket(key)
            val now = System.currentTimeMillis()
            when {
                is429 -> {
                    b.rpm = (b.rpm * 0.5).coerceAtLeast(1.0)
                    b.tokens = 0.0
                    b.pausedUntil = now + (retryAfterMs ?: BACKOFF_MS)
                }
                success -> b.rpm = (b.rpm + RECOVER_STEP).coerceAtMost(b.maxRpm)
            }
        }
    }

    /** 当前学到的速率(给 UI 显示"自动:≈N/min")。 */
    fun currentRpm(key: String): Double = synchronized(lock) { bucket(key).rpm }
}
