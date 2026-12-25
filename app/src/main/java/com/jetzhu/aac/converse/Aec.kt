package com.jetzhu.aac.converse

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * 回声消除的核心(第 8.3 节,C7):分块的频域自适应滤波(PBFDAF / MDF,和 speexdsp 用的是同一类做法),
 * 加一道按块的残余回声抑制。纯计算,不碰 Android,单元测试直接喂合成的回声。
 *
 * - 块长 [N] = 128 个样本(16 kHz 下 8 毫秒),FFT 长 2N;滤波器长 [N] × [partitions](默认 40 块 = 320 毫秒),
 *   盖住输入延迟、参考信号时刻的误差和房间的回响。
 * - 步长按每个频点的参考功率归一;两个人同时说话(参考和麦克风对不上)时少学或不学,免得把人声当回声学进去。
 * - 约束(把滤波器限制在 N 个样本内):第 0 块每次都做,其余的每块轮着做一个,省 CPU(speex 也这么做;
 *   只轮着做、第 0 块不每次做会发散,离线试过)。万一发散(消完比没消还响),整个滤波器清零重学。
 * - 残余抑制:估出"消完还剩多少回声"([leak]),按块压低只剩回声的那部分;有人说话时基本不动。
 *
 * 不是线程安全的:一个对话一份,在转写协程里用。
 */
class Aec(private val partitions: Int = 40, dtd: Boolean = true, private val nlp: Boolean = true) {
    private val dtdScale = if (dtd) 1.0 else 1e9
    companion object {
        const val N = 128
        private const val M = 2 * N
        private const val BINS = N + 1
        private const val MU = 0.3f
        private const val EPS = 1e-6f
        /** 参考有声音的块累计这么多(约 1 秒)之后才算学会,步长开始按剩下的回声调 */
        private const val ADAPT_BLOCKS = 125
        /** 残余抑制最低压到这么多(-26 dB);不压成全零,识别器不喜欢突然的数字静音 */
        private const val FLOOR = 0.05f
    }

    private val fft = Fft(M)
    // 参考信号每块的频谱:xs[k] 是 k 块之前的;实部、虚部分开存
    private val xRe = Array(partitions) { FloatArray(BINS) }
    private val xIm = Array(partitions) { FloatArray(BINS) }
    private var head = 0
    private val wRe = Array(partitions) { FloatArray(BINS) }
    private val wIm = Array(partitions) { FloatArray(BINS) }
    private val pow = FloatArray(BINS) { 1e-3f }
    private val lastRef = FloatArray(N)
    private var constrainAt = 0

    // 统计(对话里一直开着,不每句重来)
    private var lDD = 0.0; private var lEE = 0.0
    private var mY = 0.0; private var mE = 0.0; private var cEY = 0.0; private var vY = 0.0
    private var activeBlocks = 0
    /** 消完还剩下的回声占回声估计的比例(功率),由回归估出来 */
    var leak = 1.0f; private set
    /** 最近的回声衰减(dB,只有回声的块);给日志、给测试 */
    var erleDb = 0f; private set
    private var gain = 1f
    /** 发散后清零重学的次数(给日志) */
    var resets = 0; private set

    /**
     * 从头学:参考信号和麦克风的对应变了(时刻重新定过),以前学到的不作数了。
     * 不清的话它只会很慢地改过来(误差大的时候步长是压着的);清了以后头一秒又用大步长。
     */
    fun relearn() {
        lDD = 0.0; lEE = 0.0
        for (k in 0 until partitions) { wRe[k].fill(0f); wIm[k].fill(0f) }
        mY = 0.0; mE = 0.0; cEY = 0.0; vY = 0.0; activeBlocks = 0; leak = 1f
    }

    // 工作数组
    private val bufRe = FloatArray(M); private val bufIm = FloatArray(M)
    private val yRe = FloatArray(M); private val yIm = FloatArray(M)

    /**
     * 一块:[mic] 和同一时刻对齐的参考 [ref](AAC 播出去的声音),各 [N] 个样本 → 消过的 [N] 个样本写进 [out]。
     * 参考全是零的块(AAC 没在说)原样通过,滤波器不动。
     */
    fun process(mic: FloatArray, ref: FloatArray, out: FloatArray) {
        var refE = 0.0
        for (v in ref) refE += v * v
        // 1) 参考这一块的频谱:[上一块, 这一块]
        head = (head + partitions - 1) % partitions
        for (i in 0 until N) { bufRe[i] = lastRef[i]; bufRe[N + i] = ref[i] }
        bufIm.fill(0f)
        fft.forward(bufRe, bufIm)
        System.arraycopy(bufRe, 0, xRe[head], 0, BINS); System.arraycopy(bufIm, 0, xIm[head], 0, BINS)
        System.arraycopy(ref, 0, lastRef, 0, N)
        if (refE < 1e-9 && allQuiet()) { System.arraycopy(mic, 0, out, 0, N); gain = 1f; return }

        // 2) 回声估计 Y = Σ W_k X_k
        yRe.fill(0f); yIm.fill(0f)
        for (k in 0 until partitions) {
            val p = (head + k) % partitions
            val xr = xRe[p]; val xi = xIm[p]; val wr = wRe[k]; val wi = wIm[k]
            for (f in 0 until BINS) {
                yRe[f] += wr[f] * xr[f] - wi[f] * xi[f]
                yIm[f] += wr[f] * xi[f] + wi[f] * xr[f]
            }
        }
        mirror(yRe, yIm)
        fft.inverse(yRe, yIm)
        // 后一半是这一块的回声估计
        var dd = 0.0; var yy = 0.0; var dy = 0.0; var ee = 0.0
        val e = FloatArray(N)
        for (i in 0 until N) {
            val y = yRe[N + i]
            val d = mic[i]
            e[i] = d - y
            dd += d * d; yy += y * y; dy += d * y; ee += e[i] * e[i]
        }

        // 发散了(半秒左右的平均里,消完比没消还响得多):清零重学,这一块原样通过
        lDD = 0.98 * lDD + 0.02 * dd; lEE = 0.98 * lEE + 0.02 * ee
        if (lEE > 4 * lDD && lDD > 1e-7) {
            lDD = 0.0; lEE = 0.0
            for (k in 0 until partitions) { wRe[k].fill(0f); wIm[k].fill(0f) }
            mY = 0.0; mE = 0.0; cEY = 0.0; vY = 0.0; activeBlocks = 0; leak = 1f; resets++
            System.arraycopy(mic, 0, out, 0, N); return
        }

        // 3) 剩下多少回声:拿"误差功率"对"回声估计功率"做回归(speex 的做法)。另一个人的声音和 AAC 的话不相关,
        //    只抬高误差、不进协方差,所以同时说话时 leak 不会被带偏
        if (refE > 1e-9) {
            activeBlocks++
            val r = 0.95
            mY = r * mY + (1 - r) * yy; mE = r * mE + (1 - r) * ee
            val dY = yy - mY; val dE = ee - mE
            cEY = r * cEY + (1 - r) * dE * dY; vY = r * vY + (1 - r) * dY * dY
            if (vY > 1e-12) leak = (cEY / vY).toFloat().coerceIn(0.005f, 1f)
            if (mE > 1e-12) erleDb = (10 * kotlin.math.log10(max(mY + mE, 1e-12) / mE)).toFloat()
        }
        val adapted = activeBlocks > ADAPT_BLOCKS
        // 步长:学会以前固定;学会以后 = 剩下的回声 / 误差(有人同时说话时误差大,步长就小)
        val mu = if (!adapted) MU else (MU * min(1.0, if (ee > 1e-12) dtdScale * leak * yy / ee else 1.0)).toFloat()

        // 4) 学:步长按参考功率归一
        if (refE > 1e-9 && mu > 1e-4f) {
            for (f in 0 until BINS) pow[f] = 0.9f * pow[f] + 0.1f * (xRe[head][f] * xRe[head][f] + xIm[head][f] * xIm[head][f])
            bufRe.fill(0f); bufIm.fill(0f)
            for (i in 0 until N) bufRe[N + i] = e[i]
            fft.forward(bufRe, bufIm)
            // 正则:参考在某些频点几乎没声音时,步长不能因此变得很大(那里只有噪声,学了就发散)
            var mean = 0f
            for (f in 0 until BINS) mean += pow[f]
            val reg = partitions * (0.05f * mean / BINS) + EPS
            for (k in 0 until partitions) {
                val p = (head + k) % partitions
                val xr = xRe[p]; val xi = xIm[p]; val wr = wRe[k]; val wi = wIm[k]
                for (f in 0 until BINS) {
                    val s = mu / (partitions * pow[f] + reg)
                    // conj(X) · E
                    wr[f] += s * (xr[f] * bufRe[f] + xi[f] * bufIm[f])
                    wi[f] += s * (xr[f] * bufIm[f] - xi[f] * bufRe[f])
                }
            }
            constrain(0)
            if (partitions > 1) { constrain(1 + constrainAt); constrainAt = (constrainAt + 1) % (partitions - 1) }
        }

        // 5) 残余抑制:按块估"剩下的回声"和"剩下的总量"
        if (!nlp) { System.arraycopy(e, 0, out, 0, N); return }
        val residual = leak * yy
        val target = if (ee > 1e-12) (1.0 - 3.0 * residual / ee).toFloat().coerceIn(FLOOR, 1f) else 1f
        val g0 = gain
        gain = if (target < gain) target else 0.7f * gain + 0.3f * target
        for (i in 0 until N) out[i] = e[i] * (g0 + (gain - g0) * i / N)
    }

    private fun allQuiet(): Boolean {
        for (k in 0 until partitions) { val r = xRe[k]; val im = xIm[k]; for (f in 0 until BINS) if (r[f] != 0f || im[f] != 0f) return false }
        return true
    }

    /** 实信号的频谱:后一半是前一半的共轭 */
    private fun mirror(re: FloatArray, im: FloatArray) {
        for (f in 1 until N) { re[M - f] = re[f]; im[M - f] = -im[f] }
        im[0] = 0f; im[N] = 0f
    }

    /** 把第 k 块滤波器限制在 N 个样本里(时域后一半清零) */
    private fun constrain(k: Int) {
        for (f in 0 until BINS) { bufRe[f] = wRe[k][f]; bufIm[f] = wIm[k][f] }
        mirror(bufRe, bufIm)
        fft.inverse(bufRe, bufIm)
        for (i in N until M) bufRe[i] = 0f
        bufIm.fill(0f)
        fft.forward(bufRe, bufIm)
        System.arraycopy(bufRe, 0, wRe[k], 0, BINS); System.arraycopy(bufIm, 0, wIm[k], 0, BINS)
    }
}

/** 基 2 的 FFT(原地);inverse 带 1/n */
class Fft(private val n: Int) {
    private val levels = Integer.numberOfTrailingZeros(n)
    private val cosT = FloatArray(n / 2) { cos(2 * PI * it / n).toFloat() }
    private val sinT = FloatArray(n / 2) { sin(2 * PI * it / n).toFloat() }
    private val rev = IntArray(n) { Integer.reverse(it) ushr (32 - levels) }

    init { require(n >= 2 && n and (n - 1) == 0) }

    fun forward(re: FloatArray, im: FloatArray) = run(re, im, false)

    fun inverse(re: FloatArray, im: FloatArray) {
        run(re, im, true)
        val s = 1f / n
        for (i in 0 until n) { re[i] *= s; im[i] *= s }
    }

    private fun run(re: FloatArray, im: FloatArray, inv: Boolean) {
        for (i in 0 until n) {
            val j = rev[i]
            if (j > i) { var t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t }
        }
        var size = 2
        while (size <= n) {
            val half = size / 2
            val step = n / size
            var i = 0
            while (i < n) {
                var k = 0
                for (j in i until i + half) {
                    val c = cosT[k]; val s = if (inv) sinT[k] else -sinT[k]
                    val l = j + half
                    val tr = re[l] * c - im[l] * s
                    val ti = re[l] * s + im[l] * c
                    re[l] = re[j] - tr; im[l] = im[j] - ti
                    re[j] += tr; im[j] += ti
                    k += step
                }
                i += size
            }
            size *= 2
        }
    }
}

/**
 * 给识别那一份用的回声消除([EchoStage] 的第二个实现):把 100 毫秒的一帧拆成 8 毫秒的小块,
 * 参考信号由 [reference] 按墙钟时刻取(AAC 播出去的声音)。输出比输入固定晚 [Aec.N] 个样本(8 毫秒),帧长不变。
 * 每一块的时刻不直接用帧上的(整毫秒、还会偏晚),用按样本数走的 [MicClock]。
 */
class EchoCanceller(
    private val reference: (fromWallMs: Double, out: FloatArray) -> Unit,
    /** 取参考时往后多取这么多毫秒:参考信号的时刻偏晚时还在滤波器的范围里 */
    private val leadMs: Double = 40.0,
    private val aec: Aec = Aec(),
    private val clock: MicClock = MicClock(),
) : EchoStage {
    private val pendingMic = FloatArray(Aec.N)
    private var pendingCount = 0
    private var pendingAt = 0.0
    private val outQueue = ArrayDeque<Float>().apply { repeat(Aec.N) { addLast(0f) } }
    private val ref = FloatArray(Aec.N)
    private val blockOut = FloatArray(Aec.N)

    val erleDb: Float get() = aec.erleDb
    val resets: Int get() = aec.resets
    /** 麦克风那一路的钟重新定过几次时刻(断过:录音停过、系统时间被改,见 [MicClock]);每次滤波器从头学 */
    val clockResyncs: Int get() = clock.resyncs
    /** 按整帧跳过几次(丢帧) */
    val clockSkips: Int get() = clock.skips
    /** 帧上的时刻和按样本数走的钟一共走开了多少毫秒(声卡的钟和系统的钟差多少,见 [MicClock.driftMs]) */
    val clockDriftMs: Double get() = clock.driftMs

    /** 处理过多少帧、一共用了多少纳秒(给日志:费多少 CPU) */
    @Volatile var frames = 0L; private set
    @Volatile var nanos = 0L; private set

    override fun process(mic: FloatArray, capturedAtMs: Long): FloatArray {
        val t0 = System.nanoTime()
        try { return run(mic, capturedAtMs) } finally { frames++; nanos += System.nanoTime() - t0 }
    }

    private fun run(mic: FloatArray, capturedAtMs: Long): FloatArray {
        val at = clock.frameStart(capturedAtMs, mic.size)
        // 时刻接不上了:滤波器从头学(攒着的那半块照常走完:每进一个样本就要出一个,少了输出就对不齐了)
        if (clock.rebased) aec.relearn()
        for ((i, v) in mic.withIndex()) {
            if (pendingCount == 0) pendingAt = at + i / 16.0
            pendingMic[pendingCount++] = v
            if (pendingCount == Aec.N) {
                reference(pendingAt + leadMs, ref)
                aec.process(pendingMic, ref, blockOut)
                for (s in blockOut) outQueue.addLast(s)
                pendingCount = 0
            }
        }
        return FloatArray(mic.size) { outQueue.removeFirstOrNull() ?: 0f }
    }
}
