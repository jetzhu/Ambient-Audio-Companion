package com.jetzhu.aac.converse

/**
 * 语音引擎给的声音换成 16 位单声道 PCM(App 自己播、回声闸和参考信号都按这个算,设计第 11.2、11.4 节)。
 *
 * 大多数引擎给的就是 16 位单声道;有的第三方、厂商的引擎给 8 位、浮点、24 / 32 位或者双声道,原来这些一声不出。
 * 块可能在一个样本、一帧的中间断开:剩下的字节留到下一块。纯 Kotlin,可以单元测试。
 *
 * [encoding]:Android AudioFormat 的编码号(2 = 16 位、3 = 8 位、4 = 浮点、21 = 24 位、22 = 32 位);认不得的 [supported] 是 false。
 */
class PcmToMono16(val encoding: Int, val channels: Int) {
    companion object {
        const val PCM_16BIT = 2
        const val PCM_8BIT = 3
        const val PCM_FLOAT = 4
        const val PCM_24BIT_PACKED = 21
        const val PCM_32BIT = 22

        fun bytesPerSample(encoding: Int): Int = when (encoding) {
            PCM_8BIT -> 1; PCM_16BIT -> 2; PCM_24BIT_PACKED -> 3; PCM_FLOAT, PCM_32BIT -> 4; else -> 0
        }

        /**
         * 读一个 WAV(引擎合成到文件时写的)成 16 位单声道:返回 (字节, 采样率);读不了 = null。
         * 认 PCM(8 / 16 / 24 / 32 位)和浮点(32 位),几个声道取平均。
         */
        fun fromWav(b: ByteArray): Pair<ByteArray, Int>? {
            if (b.size < 44 || String(b, 0, 4, Charsets.US_ASCII) != "RIFF" || String(b, 8, 4, Charsets.US_ASCII) != "WAVE") return null
            var pos = 12
            var fmtTag = -1; var ch = 0; var sr = 0; var bits = 0
            var dataOff = -1; var dataLen = 0
            while (pos + 8 <= b.size) {
                val id = String(b, pos, 4, Charsets.US_ASCII)
                val sz = le32(b, pos + 4)
                val body = pos + 8
                when (id) {
                    "fmt " -> if (body + 16 <= b.size) {
                        fmtTag = le16(b, body); ch = le16(b, body + 2); sr = le32(b, body + 4); bits = le16(b, body + 14)
                        // WAVE_FORMAT_EXTENSIBLE:真正的格式在子格式的头两个字节
                        if (fmtTag == 0xFFFE && sz >= 26 && body + 26 <= b.size) fmtTag = le16(b, body + 24)
                    }
                    "data" -> { dataOff = body; dataLen = minOf(if (sz < 0) Int.MAX_VALUE else sz, b.size - body) }
                }
                if (sz < 0 || dataOff >= 0) break
                pos = body + sz + (sz and 1)
            }
            if (dataOff < 0 || ch <= 0 || sr <= 0) return null
            val enc = when {
                fmtTag == 1 && bits == 8 -> PCM_8BIT
                fmtTag == 1 && bits == 16 -> PCM_16BIT
                fmtTag == 1 && bits == 24 -> PCM_24BIT_PACKED
                fmtTag == 1 && bits == 32 -> PCM_32BIT
                fmtTag == 3 && bits == 32 -> PCM_FLOAT
                else -> return null
            }
            val c = PcmToMono16(enc, ch)
            return c.convert(b.copyOfRange(dataOff, dataOff + dataLen)) to sr
        }

        private fun le16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)
        private fun le32(b: ByteArray, o: Int) =
            (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or
                ((b[o + 2].toInt() and 0xFF) shl 16) or ((b[o + 3].toInt() and 0xFF) shl 24)
    }

    private val bps = bytesPerSample(encoding)
    val supported: Boolean = bps > 0 && channels in 1..8
    /** 不用换(16 位单声道) */
    val passthrough: Boolean = encoding == PCM_16BIT && channels == 1
    private val frameBytes = bps * channels
    private var rest = ByteArray(0)

    /** 换一块;返回 16 位单声道的字节(可能是空的:不到一帧,留着) */
    fun convert(chunk: ByteArray): ByteArray {
        if (!supported) return ByteArray(0)
        if (passthrough && rest.isEmpty() && chunk.size % 2 == 0) return chunk
        val all = if (rest.isEmpty()) chunk else rest + chunk
        val frames = all.size / frameBytes
        rest = all.copyOfRange(frames * frameBytes, all.size)
        val out = ByteArray(frames * 2)
        var p = 0
        for (f in 0 until frames) {
            var sum = 0.0
            for (c in 0 until channels) { sum += sample(all, p); p += bps }
            val v = (sum / channels * 32768.0).toInt().coerceIn(-32768, 32767)
            out[2 * f] = (v and 0xFF).toByte(); out[2 * f + 1] = (v shr 8).toByte()
        }
        return out
    }

    /** 一个样本换成 -1..1 */
    private fun sample(b: ByteArray, o: Int): Double = when (encoding) {
        PCM_8BIT -> ((b[o].toInt() and 0xFF) - 128) / 128.0
        PCM_16BIT -> ((b[o].toInt() and 0xFF) or (b[o + 1].toInt() shl 8)).toShort() / 32768.0
        PCM_24BIT_PACKED -> {
            val v = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8) or (b[o + 2].toInt() shl 16)
            v / 8388608.0
        }
        PCM_32BIT -> le32(b, o) / 2147483648.0
        PCM_FLOAT -> java.lang.Float.intBitsToFloat(le32(b, o)).toDouble().let { if (it.isNaN()) 0.0 else it.coerceIn(-1.0, 1.0) }
        else -> 0.0
    }
}
