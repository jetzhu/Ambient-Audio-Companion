package com.jetzhu.aac.audio

/**
 * 录音时看着实时转写这一路(纯判断,好测;只在 collect 协程上用,不加锁)。
 *
 * - 一次 feed 卡了 [wedgedFeedMs] 以上 → 卡住了:丢下它,另起一路
 * - 会话死了(识别器报的,见 [com.jetzhu.aac.stt.LiveTranscriber.deadReason])→ sherpa 好了就换 sherpa,否则另起一路
 * - Google 跑着、或者根本没有实时转写,而 sherpa 下好了 → 在切片边界换成 sherpa
 *
 * 另起(卡住 / 死了)一个窗口 [windowMs] 里最多 [maxRestarts] 次;超了报一次 [Decision.HOLD_OFF] 然后先不动,
 * 到下一个切片边界再看。换 sherpa 不受这个限。
 */
internal class LiveSupervisor(
    private val maxRestarts: Int = 6,
    private val windowMs: Long = 3_600_000L,
    private val wedgedFeedMs: Long = 20_000L,
) {
    enum class Engine {
        /** Google 端侧识别 */
        GOOGLE,
        /** sherpa / 云端实时 */
        OTHER,
        /** 这一路会话已经结束、没有识别器(没有可用引擎) */
        NONE,
        /** 还在选引擎 / 等上一路收尾 */
        PENDING,
    }

    enum class Decision { KEEP, RESTART_DEAD, RESTART_WEDGED, SWITCH_TO_SHERPA, HOLD_OFF }

    private val restarts = ArrayDeque<Long>()
    private var holdOff = false

    /** 新开始一次录音(开始 / 恢复):先不动的状态清掉,次数照算 */
    fun onRecordingStarted() { holdOff = false }

    /**
     * @param deadReason 识别器说它死了的原因;null = 活着
     * @param feedBusyMs 当前这一次 feed 已经进行了多久;0 = 没在 feed
     * @param atSliceBoundary 刚换了一片
     * @param sherpaReady 需要时才调(要查模型文件)
     */
    fun decide(
        nowMs: Long,
        engine: Engine,
        deadReason: String?,
        feedBusyMs: Long,
        atSliceBoundary: Boolean,
        sherpaReady: () -> Boolean,
    ): Decision {
        if (atSliceBoundary) holdOff = false
        val wedged = feedBusyMs >= wedgedFeedMs
        if (!wedged && deadReason != null && engine == Engine.GOOGLE && (!holdOff || atSliceBoundary) && sherpaReady()) {
            return Decision.SWITCH_TO_SHERPA
        }
        if (wedged || deadReason != null) {
            if (holdOff) return Decision.KEEP
            while (restarts.isNotEmpty() && nowMs - restarts.first() > windowMs) restarts.removeFirst()
            if (restarts.size >= maxRestarts) { holdOff = true; return Decision.HOLD_OFF }
            restarts.addLast(nowMs)
            return if (wedged) Decision.RESTART_WEDGED else Decision.RESTART_DEAD
        }
        if (atSliceBoundary && (engine == Engine.GOOGLE || engine == Engine.NONE) && sherpaReady()) {
            return Decision.SWITCH_TO_SHERPA
        }
        return Decision.KEEP
    }
}
