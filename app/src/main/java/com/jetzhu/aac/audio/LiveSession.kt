package com.jetzhu.aac.audio

import com.jetzhu.aac.stt.LiveTranscriber
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * 一路实时转写会话:它的帧通道、协程、识别器,喂帧的循环([run]),和"正在 feed / 正在收尾的那一下从什么时候开始"。
 *
 * 收尾只在它**卡住**时才不等(2026-12-17:Google 识别器卡在 feed 里,停录 / 暂停一直等它,麦克风已经关了界面还在计时):
 * 一次 feed 卡太久、收尾超过识别器自己说的时间、还没起来就等太久,才丢下它 —— 释放识别器、取消协程。
 * 慢但在走的照等:sherpa 在追积压、云端在等最后一批,丢下它就丢了最后几句话。
 * 卡在原生调用里的线程醒不过来也不要紧,录音那一路不依赖它。识别器只释放一次(丢下它的线程和它自己的 finally 都会来释放)。
 */
internal class LiveSession(val channel: Channel<CapturedFrame>) {
    /** "作废"开关:置位后它不再出段、不再喂音频(忘掉一段时用) */
    val discard = AtomicBoolean(false)

    /** 跑这一路的协程;创建者 launch(LAZY) 后马上填,再 start */
    @Volatile var job: Job? = null

    @Volatile var transcriber: LiveTranscriber? = null
        private set

    private val feedSince = AtomicLong(0L)
    /** 开始收尾([LiveTranscriber.finish])的时刻;0 = 还没到收尾 */
    private val finishSince = AtomicLong(0L)
    private var released = false
    @Volatile var isAbandoned = false
        private set

    /** 上一次 [stop] 为什么没等到它(进日志):"feed" / "finish" / "start" / "total";null = 等到了 */
    @Volatile var gaveUpBecause: String? = null
        private set

    /** 收尾时怎么判断"卡住了"(见 [stop]) */
    data class StopLimits(
        /** 一次 feed 卡这么久 = 卡住了(一帧只有 100 ms 音频,正常几十毫秒就喂完) */
        val stuckFeedMs: Long = 8_000L,
        /** 收尾超过识别器自己说的 [LiveTranscriber.finishTimeoutMs] 再这么久 = 卡住了 */
        val finishGraceMs: Long = 3_000L,
        /** 还没挂上识别器(在等上一路收尾、在加载模型)最多等多久 */
        val startMs: Long = 20_000L,
        /** 最后一道保险:不管在不在走,总共最多等这么久 */
        val maxTotalMs: Long = 90_000L,
        /** 多久看一次 */
        val pollMs: Long = 100L,
    )

    /**
     * 喂帧时录音服务要插进来做的事:给识别那一份的处理、对话的人声、定稿请求、日志。
     * 测试里用默认的(原样喂、什么都不做)。都在喂音频的那个线程上调。
     */
    interface Hooks {
        /** 喂之前给识别那一份做处理(回声处理 / AAC 出声时静音);默认原样 */
        fun prepare(f: CapturedFrame): FloatArray = f.pcm
        /** 喂完一帧以后 */
        fun afterFeed(t: LiveTranscriber, pcm: FloatArray, f: CapturedFrame) {}
        /** 通道关了、收尾之前 */
        fun beforeFinish() {}
        fun info(msg: String) {}
        fun warn(msg: String, e: Throwable? = null) {}
    }

    /** 挂上选好的识别器。已经被丢下 / 释放过了返回 false(调用方自己释放它) */
    @Synchronized
    fun attach(t: LiveTranscriber): Boolean {
        if (released || isAbandoned) return false
        transcriber = t
        return true
    }

    fun feedStarted(nowMs: Long) { feedSince.set(nowMs.coerceAtLeast(1L)) }
    fun feedEnded() { feedSince.set(0L) }

    /** 当前这一次 feed 已经进行了多久;0 = 没在 feed */
    fun feedBusyMs(nowMs: Long): Long = feedSince.get().let { if (it == 0L) 0L else (nowMs - it).coerceAtLeast(0L) }

    /**
     * 跑这一路(在它自己的协程里调,先 [attach]):把通道里的帧喂给 [t],通道关了就收尾残段
     * (最多等 [LiveTranscriber.finishTimeoutMs]);作废 / 被丢下的不收尾(缓冲里的不转、不发)。最后释放识别器(只一次)。
     */
    suspend fun run(t: LiveTranscriber, hooks: Hooks, clock: () -> Long = System::currentTimeMillis) {
        // finish / discard 已经调过了(两个只调一个、只调一次:sherpa 的流在里面释放,调两次会释放两次)
        var closedOut = false
        try {
            for (f in channel) {
                if (isAbandoned) break          // 被丢下了(卡住后醒过来):排着的帧不再喂
                if (discard.get()) continue     // 作废了:排着队的帧不再喂
                val pcm = hooks.prepare(f)
                // 记下"正在 feed":一次 feed 卡太久,录音那边会丢下这一路另起,停录时也不再等它
                feedStarted(clock())
                try { t.feed(pcm) } catch (e: Throwable) { hooks.warn("feed 异常", e) } finally { feedEnded() }
                hooks.afterFeed(t, pcm, f)
            }
            hooks.beforeFinish()
            closedOut = true
            if (discard.get() || isAbandoned) {
                t.discard()
            } else {
                finishSince.set(clock().coerceAtLeast(1L))
                if (withTimeoutOrNull(t.finishTimeoutMs) { t.finish() } == null) {
                    hooks.warn("实时转写收尾 ${t.finishTimeoutMs}ms 没完,不等了")
                }
            }
        } catch (e: CancellationException) {
            hooks.info("实时转写协程被取消(丢下了)")
            // 被丢下(卡在 feed 里时被取消,醒来就到这儿):缓冲里的照样丢掉,不转、不发
            if (!closedOut) {
                closedOut = true
                try { t.discard() } catch (_: Throwable) {}
            }
        } catch (e: Throwable) {
            hooks.warn("实时转写协程异常", e)
        } finally {
            releaseOnce()
        }
    }

    /** 释放识别器(只一次) */
    fun releaseOnce() {
        val t = synchronized(this) {
            if (released) return
            released = true
            transcriber
        }
        try { t?.release() } catch (_: Throwable) {}
    }

    /** 不等了:关通道、释放识别器、取消协程。马上返回 */
    fun abandon() {
        isAbandoned = true
        channel.close()
        releaseOnce()
        job?.cancel()
    }

    /**
     * 正常收尾:关通道让它把排着的帧喂完、收尾残段,等它跑完;只有它卡住了(见 [StopLimits])才丢下它。
     * 返回是否正常收完。
     */
    suspend fun stop(limits: StopLimits = StopLimits(), clock: () -> Long = System::currentTimeMillis): Boolean {
        channel.close()
        val j = job ?: return true
        val t0 = clock()
        while (true) {
            if (withTimeoutOrNull(limits.pollMs) { j.join() } != null) {
                gaveUpBecause = null
                return true
            }
            val why = stuckReason(clock(), t0, limits) ?: continue
            gaveUpBecause = why
            abandon()
            return false
        }
    }

    /** 收尾这会儿它是不是卡住了;null = 还在走(或者在等它该等的) */
    private fun stuckReason(nowMs: Long, t0: Long, limits: StopLimits): String? {
        val t = transcriber
        val fin = finishSince.get()
        return when {
            nowMs - t0 >= limits.maxTotalMs -> "total"
            feedBusyMs(nowMs) >= limits.stuckFeedMs -> "feed"
            t != null && fin > 0L && nowMs - fin >= t.finishTimeoutMs + limits.finishGraceMs -> "finish"
            t == null && nowMs - t0 >= limits.startMs -> "start"
            else -> null
        }
    }
}
