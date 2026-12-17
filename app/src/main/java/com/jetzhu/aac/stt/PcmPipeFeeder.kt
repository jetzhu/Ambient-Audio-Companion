package com.jetzhu.aac.stt

import java.io.IOException

/**
 * 非阻塞的写端:能写多少写多少,一点都写不进(对方没在读)返回 0;对方关了 / 出错抛 [IOException]。
 * 真机上是设了 O_NONBLOCK 的 pipe 写端(见 [GoogleLiveTranscriber])。
 */
interface NonBlockingSink {
    fun write(buf: ByteArray, off: Int, len: Int): Int
    fun close()
}

/**
 * 往识别器的 pipe 里喂 PCM,**永远不等**(2026-12-17:Google 识别器跑了 3 小时 43 分后不再读 pipe,
 * 阻塞的 write 卡死了转写协程,停录跟着停不下来)。
 *
 * 写不进去的先攒在内存里(最多 [maxPendingBytes]),攒满了新来的整块丢掉(不丢半块,16 位样本不错位),
 * 丢了多少记多少。对方一直不读时 [stalledMs] 会涨,调用方据此判断会话死了。
 * 所有方法都加锁:喂音频的线程和收尾 / 丢下它的线程可能同时调;写端非阻塞,锁只占一瞬。
 */
class PcmPipeFeeder(
    private val sink: NonBlockingSink,
    private val maxPendingBytes: Int = DEFAULT_MAX_PENDING_BYTES,
) {
    private val pending = ArrayDeque<ByteArray>()
    /** 队头那块已经写出去的字节数 */
    private var headOffset = 0
    /** 从什么时候起对方一点都没读;[NOT_BLOCKED] = 没在等 */
    private var blockedSince = NOT_BLOCKED
    private var closed = false

    @get:Synchronized var pendingBytes = 0; private set
    @get:Synchronized var writtenBytes = 0L; private set
    @get:Synchronized var droppedBytes = 0L; private set
    @get:Synchronized var droppedChunks = 0L; private set
    /** 写端出错了(对方关了 pipe):之后什么都不写 */
    @get:Synchronized var isBroken = false; private set

    /**
     * 放一块进去,不等。返回 true = 收下了(可能还攒在内存里);false = 丢了(放不下 / 已断 / 已关)。
     * @param nowMs 现在(墙钟),只用来算 [stalledMs]
     */
    @Synchronized
    fun offer(bytes: ByteArray, nowMs: Long): Boolean {
        if (closed || isBroken) { drop(bytes.size); return false }
        drain(nowMs)
        if (isBroken) { drop(bytes.size); return false }
        if (pendingBytes + bytes.size > maxPendingBytes) {
            drop(bytes.size)
            if (pendingBytes > 0 && blockedSince == NOT_BLOCKED) blockedSince = nowMs
            return false
        }
        if (bytes.isNotEmpty()) { pending.addLast(bytes); pendingBytes += bytes.size }
        drain(nowMs)
        return !isBroken
    }

    /** 对方已经多久一点都没读了(有东西等着写的时候才算);0 = 没在等 */
    @Synchronized
    fun stalledMs(nowMs: Long): Long = if (blockedSince == NOT_BLOCKED) 0L else (nowMs - blockedSince).coerceAtLeast(0L)

    /** 关掉写端(对方读到结尾 = 音频结束)。攒着没写出去的丢掉。可以重复调。 */
    @Synchronized
    fun close() {
        if (closed) return
        closed = true
        droppedBytes += pendingBytes
        clearPending()
        try { sink.close() } catch (_: Throwable) {}
    }

    private fun drop(n: Int) {
        droppedBytes += n
        droppedChunks++
    }

    private fun clearPending() {
        pending.clear(); headOffset = 0; pendingBytes = 0; blockedSince = NOT_BLOCKED
    }

    private fun drain(nowMs: Long) {
        var progressed = false
        while (pending.isNotEmpty()) {
            val head = pending.first()
            val n = try {
                sink.write(head, headOffset, head.size - headOffset)
            } catch (e: IOException) {
                isBroken = true
                droppedBytes += pendingBytes
                clearPending()
                return
            }
            if (n <= 0) break
            progressed = true
            writtenBytes += n
            pendingBytes -= n
            headOffset += n
            if (headOffset >= head.size) { pending.removeFirst(); headOffset = 0 }
        }
        blockedSince = when {
            pending.isEmpty() -> NOT_BLOCKED
            progressed -> nowMs                       // 对方还在读,只是慢:从这一刻重新算
            blockedSince == NOT_BLOCKED -> nowMs
            else -> blockedSince
        }
    }

    companion object {
        private const val NOT_BLOCKED = Long.MIN_VALUE

        /** 内存里最多攒 2 秒(16 kHz 16 位单声道);内核 pipe 自己还有 64 KB */
        const val DEFAULT_MAX_PENDING_BYTES = 64_000

        /** float [-1, 1] → 16 位小端 PCM(超出的截掉) */
        fun pcm16le(pcm: FloatArray): ByteArray {
            val out = ByteArray(pcm.size * 2)
            for (i in pcm.indices) {
                val s = (pcm[i].coerceIn(-1f, 1f) * 32767f).toInt()
                out[2 * i] = (s and 0xFF).toByte()
                out[2 * i + 1] = ((s shr 8) and 0xFF).toByte()
            }
            return out
        }
    }
}
