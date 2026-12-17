package com.jetzhu.aac.stt.download

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred

/**
 * 几个模型排一个队(设计 10.1):同一时刻只下一个模型(测速也只在拿到号以后测,免得互相抢带宽测不准)。
 * 优先级数小的先(sherpa = 0、标点 = 1、Qwen = 2),同优先级先来先下。
 * 更要紧的来排队时,正在下的那个的 [Ticket.yieldRequested] 变成 true:下载器在下一个检查点停下(.part 留着),
 * 让出来,调用方再重新排队。
 */
class DownloadQueue {
    class Ticket internal constructor(val priority: Int, internal val seq: Long) {
        @Volatile var yieldRequested: Boolean = false
            internal set
        internal val granted = CompletableDeferred<Unit>()
    }

    private val lock = Any()
    private var holder: Ticket? = null
    private val waiters = mutableListOf<Ticket>()
    private var seq = 0L

    /** 排到了跑 [block];要排队时先调一次 [onQueued](界面显示"排队中") */
    suspend fun <T> withTurn(priority: Int, onQueued: () -> Unit, block: suspend (Ticket) -> T): T {
        val t: Ticket
        val now: Boolean
        synchronized(lock) {
            t = Ticket(priority, seq++)
            if (holder == null && waiters.isEmpty()) {
                holder = t
                now = true
            } else {
                waiters += t
                holder?.let { if (priority < it.priority) it.yieldRequested = true }
                now = false
            }
        }
        if (!now) {
            onQueued()
            try {
                t.granted.await()
            } catch (e: CancellationException) {
                synchronized(lock) {
                    if (!waiters.remove(t) && holder === t) releaseLocked()
                }
                throw e
            }
        }
        try {
            return block(t)
        } finally {
            synchronized(lock) { if (holder === t) releaseLocked() }
        }
    }

    private fun releaseLocked() {
        holder = null
        val next = waiters.minWithOrNull(compareBy<Ticket>({ it.priority }, { it.seq })) ?: return
        waiters.remove(next)
        holder = next
        next.granted.complete(Unit)
    }
}
