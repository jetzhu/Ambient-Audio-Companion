package com.jetzhu.aac.stt

/**
 * Google 端侧识别会话死没死(纯判断,不碰 Android,好测)。
 * 死了录音服务另起一路,或者 sherpa 已经下好时换过去(见 [com.jetzhu.aac.audio.LiveSupervisor])。
 */
object GoogleSessionHealth {
    /** pipe 这么久一点都没被读 = 识别器不再读音频了(内核 pipe 只够装约 2 秒) */
    const val PIPE_STALL_MS = 15_000L

    /** 这么久一个回调都没有(连音量回调都没有)= 会话没了。静音时 Google 可能不回调,所以放得很宽 */
    const val SILENT_MS = 30 * 60_000L

    /**
     * 刚起的会话还没有任何正常回调时,pipe 没被读不算(识别服务在绑定 / 加载语言包,冷启动要一会儿):
     * 这段时间不计入"pipe 没人读"。有了第一个正常回调就从那一刻起算。
     */
    const val START_GRACE_MS = 10_000L

    /** 起来这么久以内、还没有正常回调时报的 [EARLY_RETRYABLE] 错误,原地重开,不算死 */
    const val EARLY_RETRY_WINDOW_MS = 10_000L

    /** 分段会话里静音段常报的、不算死的错误码:ERROR_SPEECH_TIMEOUT(6)、ERROR_NO_MATCH(7)、ERROR_CANNOT_LISTEN_TO_DOWNLOAD_EVENTS(15) */
    private val NON_FATAL = setOf(6, 7, 15)

    /**
     * 刚起时可能只是"上一路还没在识别服务里收拾完"的错误:ERROR_CLIENT(5)、ERROR_RECOGNIZER_BUSY(8)。
     * 另起一路时上一路的 destroy 是异步到达服务的,新的一路马上 startListening 就可能撞上。
     * 这种当成死了会再另起一路、再撞上,一分钟内把一小时 6 次的另起额度用光。
     */
    private val EARLY_RETRYABLE = setOf(5, 8)

    fun isFatalError(code: Int): Boolean = code !in NON_FATAL

    /** 这个错误是不是"刚起时撞上了上一路",该等一下原地重开(见 [EARLY_RETRYABLE]) */
    fun isRetryableAtStart(code: Int, sinceStartMs: Long, readySeen: Boolean): Boolean =
        code in EARLY_RETRYABLE && !readySeen && sinceStartMs < EARLY_RETRY_WINDOW_MS

    /**
     * @param lastCallbackAtMs 最后一次收到任何回调的时刻;0 = 还没收到过
     * @param pipeStalledMs pipe 已经多久没被读(见 [PcmPipeFeeder.stalledMs])
     * @param readyAtMs 第一次收到正常回调(不是 onError)的时刻;0 = 还没有。没有时 pipe 没人读从 [START_GRACE_MS] 以后才算
     * @param fatalError 收到过的致命错误码;null = 没有
     * @return null = 活着;否则死因代号(进日志,不含任何内容)
     */
    fun deadReason(
        nowMs: Long,
        startedAtMs: Long,
        lastCallbackAtMs: Long,
        pipeStalledMs: Long,
        ended: Boolean,
        fatalError: Int?,
        pipeBroken: Boolean,
        startFailed: Boolean,
        readyAtMs: Long = startedAtMs,
    ): String? {
        // pipe 没人读的时钟:识别器还没起来时不算(见 START_GRACE_MS)
        val stallClockFrom = if (readyAtMs > 0) readyAtMs else startedAtMs + START_GRACE_MS
        val stalled = minOf(pipeStalledMs, (nowMs - stallClockFrom).coerceAtLeast(0L))
        return when {
            startFailed -> "start-failed"
            ended -> "ended"
            fatalError != null -> "error-$fatalError"
            pipeBroken -> "pipe-broken"
            stalled >= PIPE_STALL_MS -> "pipe-stalled"
            nowMs - maxOf(startedAtMs, lastCallbackAtMs) >= SILENT_MS -> "silent"
            else -> null
        }
    }
}
