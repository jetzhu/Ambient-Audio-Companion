package com.jetzhu.aac.audio

/**
 * sherpa 模型加载失败以后的冷却(纯判断,好测)。
 *
 * 模型文件齐了(只看字节数)不等于加载得起来:内存不够、原生库和模型对不上都会失败。失败了录音服务会落回 Google,
 * 下一个切片边界 [LiveSupervisor] 又说"sherpa 好了,换过去" —— 不冷却的话每 3 分钟拆一路好好的 Google、
 * 重载几百 MB 的模型、再失败。所以失败以后 [backoffMs] 内不再试;模型文件变了(重下了,[modelStamp] 不同)马上可以再试。
 * 几个线程都会来问(切片边界在采集协程上,加载在 IO 线程上),方法都加锁。
 */
internal class SherpaInitBackoff(private val backoffMs: Long = 30 * 60_000L) {
    private var failedAtMs = 0L
    /** 失败时模型文件的样子;null = 没失败过(或之后加载成功了) */
    private var failedStamp: Long? = null

    @Synchronized
    fun onFailed(nowMs: Long, modelStamp: Long) {
        failedAtMs = nowMs
        failedStamp = modelStamp
    }

    @Synchronized
    fun onLoaded() {
        failedStamp = null
    }

    /** 现在能不能试着加载 / 换过去 */
    @Synchronized
    fun allowed(nowMs: Long, modelStamp: Long): Boolean {
        val s = failedStamp ?: return true
        return s != modelStamp || nowMs - failedAtMs >= backoffMs
    }
}
