package com.jetzhu.aac.stt.download

/**
 * "太慢就换"(设计 7.3)。每 5 秒看一次最近 10 秒的平均速度 [curBps];下一名能用的来源测出来(或记忆里)的速度是 [nextBps]。
 * 同时满足才换:
 * 1. 在当前来源上已经下了至少 20 秒;
 * 2. 当前速度不到下一名的 1/4;
 * 3. 换过去(连同重新建连接按 5 秒算)能省一分钟以上;
 * 4. 还剩超过 5 MB;
 * 5. 历史允许(当前来源本次还没因为太慢被换走过,本次太慢换源总共不到 3 次,见 [FailoverPlan.slowSwitchAllowed])。
 * 下一名速度不知道就不换:不能拿一个不知道多快的去换一个慢但在动的。
 */
object SlowSwitchRule {
    const val MIN_ELAPSED_MS = 20_000L
    const val MIN_SAVING_SEC = 60.0
    const val RECONNECT_SEC = 5.0
    const val MIN_REMAINING = 5_000_000L

    fun shouldSwitch(elapsedMs: Long, curBps: Long, nextBps: Long?, remainingBytes: Long, allowed: Boolean): Boolean {
        if (!allowed || nextBps == null || nextBps <= 0) return false
        if (elapsedMs < MIN_ELAPSED_MS) return false
        if (remainingBytes <= MIN_REMAINING) return false
        if (curBps * 4 >= nextBps) return false
        val curSec = if (curBps <= 0) Double.POSITIVE_INFINITY else remainingBytes.toDouble() / curBps
        val nextSec = remainingBytes.toDouble() / nextBps + RECONNECT_SEC
        return curSec - nextSec > MIN_SAVING_SEC
    }
}
