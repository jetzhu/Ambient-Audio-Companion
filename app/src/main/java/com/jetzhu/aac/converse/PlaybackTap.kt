package com.jetzhu.aac.converse

import android.media.AudioTimestamp
import android.media.AudioTrack

/**
 * 回声消除的参考信号(第 8.3 节):AAC 每交给 AudioTrack 一块声音,这里记下来,连同它从喇叭出来的时刻。
 * 时刻按 [AudioTrack.getTimestamp](播到第几帧、在什么时候)换算成墙钟,各次取平均([PlayAnchor]:每次直接换会前后抖);
 * 还没拿到时间戳时按"开始播的时刻 + 上一句量到的出声延迟 + 帧数"估。
 * 只在内存里留最近 20 秒;不存、不同步。
 */
object PlaybackTap {
    private class Segment(val track: AudioTrack, val rate: Int, val startWall: Long, guessLatencyMs: Double) {
        var samples = FloatArray(rate * 4)
        var count = 0
        // 帧 ↔ 墙钟的对应
        val anchor = PlayAnchor(rate, startWall + guessLatencyMs)
        @Volatile var released = false
        fun wallOf(frame: Double): Double = anchor.wallOf(frame)
        fun endWall(): Double = wallOf(count.toDouble())
    }

    private val segments = ArrayDeque<Segment>()
    private val ts = AudioTimestamp()
    /** 上一句量到的"交给 AudioTrack 到从喇叭出来"隔了多久:下一句拿到时间戳之前先按它估 */
    @Volatile private var latencyMs = 0.0

    /** 开始播一句(track 已经 play) */
    fun begin(track: AudioTrack, startWall: Long) {
        synchronized(segments) {
            segments.addLast(Segment(track, track.sampleRate, startWall, latencyMs))
            val cut = startWall - 20_000
            while (segments.size > 1 && segments.first().endWall() < cut) segments.removeFirst()
        }
    }

    /** 交给 track 的 16 位 PCM */
    fun append(track: AudioTrack, bytes: ByteArray, len: Int = bytes.size) {
        val seg = synchronized(segments) { segments.lastOrNull { it.track === track } } ?: return
        synchronized(seg) {
            val n = len / 2
            if (seg.count + n > seg.samples.size) seg.samples = seg.samples.copyOf(maxOf(seg.samples.size * 2, seg.count + n))
            for (i in 0 until n) {
                val v = (bytes[2 * i].toInt() and 0xff) or (bytes[2 * i + 1].toInt() shl 8)
                seg.samples[seg.count + i] = v.toShort() / 32768f
            }
            seg.count += n
        }
        refresh(seg)
    }

    /** 这一句播完了(track 要释放了) */
    fun end(track: AudioTrack) {
        val seg = synchronized(segments) { segments.lastOrNull { it.track === track } } ?: return
        refresh(seg)
        seg.released = true
        // 这一句的时间戳够多了:它的出声延迟留给下一句开头用
        if (seg.anchor.fixes >= 5) latencyMs = (seg.anchor.zeroWallMs - seg.startWall).coerceIn(0.0, 500.0)
    }

    /** 用时间戳更新帧和墙钟的对应 */
    fun refresh(track: AudioTrack) { synchronized(segments) { segments.lastOrNull { it.track === track } }?.let(::refresh) }

    private fun refresh(seg: Segment) {
        if (seg.released) return
        try {
            synchronized(ts) {
                // 时间戳在开机以来的钟上(纳秒):用只量一次的差换成墙钟,不带进整毫秒的出入
                if (seg.track.getTimestamp(ts) && ts.framePosition > 0) seg.anchor.onTimestamp(ts.framePosition, WallOffset.wallOfNanos(ts.nanoTime))
            }
        } catch (_: Exception) {}
    }

    /** 有没有在 [fromWallMs] 前后 [spanMs] 内出过声 */
    fun active(fromWallMs: Double, spanMs: Double): Boolean = synchronized(segments) {
        segments.any { it.wallOf(0.0) <= fromWallMs + spanMs && it.endWall() >= fromWallMs }
    }

    /** 从墙钟 [fromWallMs] 起,16 kHz 的 [out.size] 个样本:那时喇叭里出的 AAC 的声音;没有的地方是 0 */
    fun fill(fromWallMs: Double, out: FloatArray) {
        out.fill(0f)
        val segs = synchronized(segments) { segments.toList() }
        val toWall = fromWallMs + out.size / 16.0
        for (seg in segs) {
            if (seg.wallOf(0.0) > toWall || seg.endWall() < fromWallMs) continue
            synchronized(seg) {
                // 这一块里用同一个对应(中途更新了也不在块里跳)
                val zero = seg.anchor.zeroWallMs
                for (i in out.indices) {
                    val t = fromWallMs + i / 16.0
                    val pos = (t - zero) * seg.rate / 1000.0
                    if (pos < 0 || pos >= seg.count - 1) continue
                    val j = pos.toInt(); val fr = (pos - j).toFloat()
                    out[i] += seg.samples[j] * (1 - fr) + seg.samples[j + 1] * fr
                }
            }
        }
    }
}
