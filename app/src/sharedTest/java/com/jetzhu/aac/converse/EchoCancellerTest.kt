package com.jetzhu.aac.converse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlin.random.Random

/**
 * 回声消除(第 8.3 节)离线测:真人说话的样本当 AAC 的声音,合成一条"喇叭到麦克风"的路
 * (延迟、房间回响、喇叭开大了的一点失真、底噪),中间一段有另一个人同时说话。
 * 真机上的数(Pixel 4)另外量;这里只保证算法本身站得住。
 */
class EchoCancellerTest {
    private val sr = 16
    private fun speech(): FloatArray {
        val f = listOf("src/main/assets/test/jfk.wav", "app/src/main/assets/test/jfk.wav").map(::File).first { it.exists() }
        val b = f.readBytes()
        val bb = ByteBuffer.wrap(b, 44, b.size - 44).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray((b.size - 44) / 2) { bb.short / 32768f }
    }

    private class Scene(val mic: FloatArray, val ref: FloatArray, val near: FloatArray, val inputLagMs: Int)

    /** [nearFrom]..[nearTo] 秒有另一个人说话(样本倒着放,和 AAC 的话不相关) */
    private fun scene(echoGain: Float = 0.6f, delayMs: Int = 30, inputLagMs: Int = 50, nearFrom: Int = 6, nearTo: Int = 8, distort: Boolean = true): Scene {
        val s = speech()
        val n = 10 * 1000 * sr
        val ref = FloatArray(n) { if (it < s.size) s[it] else 0f }
        val rnd = Random(7)
        // 房间:直达声 + 120 毫秒内指数衰减的反射
        val ir = FloatArray(delayMs * sr + 120 * sr)
        ir[delayMs * sr] = 1f
        for (i in 1 until 120 * sr) ir[delayMs * sr + i] += (rnd.nextFloat() * 2 - 1) * 0.35f * exp(-i / (25.0 * sr)).toFloat()
        val near = FloatArray(n)
        for (i in nearFrom * 1000 * sr until nearTo * 1000 * sr) near[i] = s[s.size - 1 - (i % s.size)] * 0.5f
        val mic = FloatArray(n)
        for (t in 0 until n) {
            var e = 0f
            var k = 0
            while (k < ir.size && k <= t) { if (ir[k] != 0f) e += ir[k] * ref[t - k]; k++ }
            e *= echoGain
            if (distort) e = tanh(e * 1.5f) / 1.5f
            mic[t] = e + near[t] + (rnd.nextFloat() * 2 - 1) * 3e-4f
        }
        return Scene(mic, ref, near, inputLagMs)
    }

    /** 按 100 毫秒一帧喂(帧上的时刻比真实的晚 [Scene.inputLagMs],和真机一样);返回消过的、已对齐回原时刻的信号 */
    private fun run(sc: Scene, aec: Aec = Aec()): FloatArray {
        val ec = EchoCanceller({ from, out -> for (i in out.indices) { val j = Math.round(from * sr).toInt() + i; out[i] = if (j in sc.ref.indices) sc.ref[j] else 0f } }, aec = aec)
        val out = FloatArray(sc.mic.size)
        val frame = 100 * sr
        var at = 0
        while (at + frame <= sc.mic.size) {
            val o = ec.process(sc.mic.copyOfRange(at, at + frame), (at / sr + sc.inputLagMs).toLong())
            System.arraycopy(o, 0, out, at, frame)
            at += frame
        }
        // 输出固定晚 128 个样本
        return FloatArray(out.size) { if (it + Aec.N < out.size) out[it + Aec.N] else 0f }
    }

    private fun energy(x: FloatArray, from: Double, to: Double): Double {
        var s = 0.0
        for (i in (from * 1000 * sr).toInt() until (to * 1000 * sr).toInt()) s += x[i] * x[i].toDouble()
        return s
    }

    private fun db(a: Double, b: Double) = 10 * log10(a / b)

    @Test
    fun removes_most_of_the_echo_when_only_aac_speaks() {
        val sc = scene(nearFrom = 9, nearTo = 9)
        for ((name, a) in listOf("纯线性" to Aec(dtd = false, nlp = false), "加同时说话判断" to Aec(nlp = false))) {
            val o = run(sc, a)
            println("$name:${"%.1f".format(db(energy(sc.mic, 2.0, 9.0), energy(o, 2.0, 9.0)))} dB,重来 ${a.resets} 次")
        }
        val out = run(sc)
        val erle = db(energy(sc.mic, 2.0, 9.0), energy(out, 2.0, 9.0))
        println("回声衰减(2–9 秒,只有 AAC):${"%.1f".format(erle)} dB")
        assertTrue("回声衰减 $erle dB", erle > 20)
    }

    @Test
    fun keeps_the_other_persons_voice_while_aac_speaks() {
        val sc = scene()
        val out = run(sc)
        // 同时说话那两秒:输出里留下的应当主要是那个人的声音
        val a = (6.2 * 1000 * sr).toInt(); val b = (7.8 * 1000 * sr).toInt()
        var dot = 0.0; var oo = 0.0; var nn = 0.0
        for (i in a until b) { dot += out[i] * sc.near[i].toDouble(); oo += out[i] * out[i].toDouble(); nn += sc.near[i] * sc.near[i].toDouble() }
        val corr = dot / sqrt(oo * nn)
        val level = db(oo, nn)
        println("同时说话:和那个人的声音相关 ${"%.2f".format(corr)},电平差 ${"%.1f".format(level)} dB")
        assertTrue("相关 $corr", corr > 0.8)
        assertTrue("电平差 $level dB", abs(level) < 4)
        // 之后只剩 AAC 时还消得掉(同时说话没把滤波器带坏)
        val after = db(energy(sc.mic, 8.3, 9.8), energy(out, 8.3, 9.8))
        println("之后的回声衰减:${"%.1f".format(after)} dB")
        assertTrue("之后 $after dB", after > 20)
    }

    @Test
    fun copes_with_a_long_output_and_input_delay() {
        // 输入晚 120 毫秒、喇叭到麦克风 60 毫秒:都还在 320 毫秒的滤波器里
        val sc = scene(delayMs = 60, inputLagMs = 120, nearFrom = 9, nearTo = 9)
        val erle = db(energy(sc.mic, 3.0, 9.0), energy(run(sc), 3.0, 9.0))
        println("长延迟的回声衰减:${"%.1f".format(erle)} dB")
        assertTrue("长延迟 $erle dB", erle > 15)
    }

    @Test
    fun passes_the_microphone_through_when_aac_is_quiet() {
        val s = speech()
        val ec = EchoCanceller({ _, out -> out.fill(0f) })
        val frame = 1600
        val out = ArrayList<Float>()
        var at = 0
        while (at + frame <= s.size) { ec.process(s.copyOfRange(at, at + frame), at / 16L).forEach(out::add); at += frame }
        for (i in 0 until at - Aec.N) assertTrue(abs(out[i + Aec.N] - s[i]) < 1e-6f)
    }

    /**
     * 和 [run] 一样喂,但帧上的时刻像真机上那样:只有整毫秒,而且读完得晚就偏晚([lateMs] 以内,偶尔晚 35 毫秒)。
     * [dropAt] 那一帧丢掉(真机上消费的那头慢了会丢帧);[gapAt] 那一帧之前少了 [gapMs] 毫秒的声音(不是整帧:录音断过);
     * [firstLateMs]:第一帧(定时刻的那一帧)自己读晚了这么多;[stampPpm]:帧上的时刻(系统的钟)比样本(声卡的钟)走得快这么多;
     * [tick] 每帧之前叫一次(给播放那头更新时刻用)。
     */
    private fun runJittery(
        sc: Scene, lateMs: Double = 6.0, dropAt: Int = -1,
        reference: ((Double, FloatArray) -> Unit)? = null, tick: (Double) -> Unit = {},
        aec: Aec = Aec(), clock: MicClock = MicClock(), seed: Int = 11, gapAt: Int = -1, gapMs: Int = 250,
        firstLateMs: Double = 0.0, stampPpm: Double = 0.0,
    ): Pair<FloatArray, EchoCanceller> {
        val rnd = Random(seed)
        val ec = EchoCanceller(reference ?: { from, out -> for (i in out.indices) { val j = Math.round(from * sr).toInt() + i; out[i] = if (j in sc.ref.indices) sc.ref[j] else 0f } }, aec = aec, clock = clock)
        val out = FloatArray(sc.mic.size)
        val frame = 100 * sr
        var at = 0
        var k = 0
        while (at + frame <= sc.mic.size) {
            if (k == gapAt) at += gapMs * sr
            if (k++ == dropAt) { at += frame; continue }
            if (at + frame > sc.mic.size) break
            tick(at / sr.toDouble())
            val late = rnd.nextDouble() * lateMs + (if (rnd.nextInt(40) == 0) 35.0 else 0.0) + if (at == 0) firstLateMs else 0.0
            val stamp = Math.floor(at / sr * (1 + stampPpm * 1e-6) + sc.inputLagMs + 0.37 + late).toLong()
            val o = ec.process(sc.mic.copyOfRange(at, at + frame), stamp)
            System.arraycopy(o, 0, out, at, frame)
            at += frame
        }
        return FloatArray(out.size) { if (it + Aec.N < out.size) out[it + Aec.N] else 0f } to ec
    }

    @Test
    fun stays_locked_when_frame_times_are_late_and_rounded() {
        // 2026-12-24 之前每一帧都直接用帧上的时刻:最多晚 1 毫秒时回声衰减就从 21.9 dB 掉到 7.8 dB
        val sc = scene(nearFrom = 9, nearTo = 9)
        val exact = db(energy(sc.mic, 2.0, 9.0), energy(run(sc), 2.0, 9.0))
        for (late in listOf(0.0, 1.0, 6.0, 20.0)) {
            val (out, ec) = runJittery(sc, lateMs = late)
            val erle = db(energy(sc.mic, 2.0, 9.0), energy(out, 2.0, 9.0))
            println("帧上的时刻只有整毫秒、最多晚 $late 毫秒:${"%.1f".format(erle)} dB(时刻分毫不差时 ${"%.1f".format(exact)} dB),重新对时 ${ec.clockResyncs} 次")
            // 定时刻的那一帧自己晚了多少,每次不一样,差出来的那个固定的量让头两秒学得快慢不同:
            // 换 5 组随机数,晚 6 毫秒时是 18.1 到 22.3 dB,晚 20 毫秒时是 19.0 到 22.5 dB
            assertTrue("晚 $late 毫秒:$erle dB,分毫不差时 $exact dB", erle > exact - 4 && erle > 17)
            assertEquals("没丢帧就不该重新定时刻", 0, ec.clockResyncs)
            assertEquals(0, ec.clockSkips)
        }
        // 帧上的时刻(系统的钟)比样本走得快、慢 500 ppm:钟不跟着挪,消得和不差时一样
        for (ppm in listOf(500.0, -500.0)) {
            val (out, ec) = runJittery(sc, stampPpm = ppm)
            val erle = db(energy(sc.mic, 2.0, 9.0), energy(out, 2.0, 9.0))
            println("帧上的时刻快 $ppm ppm:${"%.1f".format(erle)} dB,重新对时 ${ec.clockResyncs} 次,记下走开 ${"%.1f".format(ec.clockDriftMs)} 毫秒")
            assertTrue("快 $ppm ppm:$erle dB", erle > exact - 4 && erle > 17)
            assertEquals(0, ec.clockResyncs)
        }
    }

    @Test
    fun picks_up_again_after_a_lost_frame() {
        // 第 40 帧(4.0 秒)丢了:后面的帧比按样本数走的钟晚 100 毫秒,连着 3 帧以后按整帧往前跳。
        // 帧里面的对应没动,滤波器学到的还作数:一秒以后就又消得掉
        val sc = scene(nearFrom = 9, nearTo = 9)
        val (out, ec) = runJittery(sc, dropAt = 40)
        assertEquals(1, ec.clockSkips)
        assertEquals(0, ec.clockResyncs)
        val after = db(energy(sc.mic, 5.0, 9.0), energy(out, 5.0, 9.0))
        println("丢了一帧以后(5–9 秒)的回声衰减:${"%.1f".format(after)} dB")
        assertTrue("丢帧以后 $after dB", after > 15)
        // 定时刻的那一帧自己读晚了 45 毫秒也一样(晚多少是和平常的帧比,不是和定时刻的那一帧比)
        val (out2, ec2) = runJittery(sc, dropAt = 40, firstLateMs = 45.0)
        assertEquals(1, ec2.clockSkips)
        assertEquals(0, ec2.clockResyncs)
        val after2 = db(energy(sc.mic, 5.0, 9.0), energy(out2, 5.0, 9.0))
        println("第一帧读晚 45 毫秒、又丢了一帧以后(5–9 秒):${"%.1f".format(after2)} dB")
        assertTrue("第一帧读晚、丢帧以后 $after2 dB", after2 > 15)
    }

    @Test
    fun learns_again_after_a_break_that_is_not_whole_frames() {
        // 4.0 秒那里少了 250 毫秒的声音(录音断过):不是整帧,帧里面的对应接不上了,只能重新定时刻、滤波器从头学。
        // 这套滤波器重新学得慢(这里要 4 秒多),但学得回来
        val sc = scene(nearFrom = 9, nearTo = 9)
        val (out, ec) = runJittery(sc, gapAt = 40)
        assertEquals(1, ec.clockResyncs)
        assertEquals(0, ec.clockSkips)
        val relearned = db(energy(sc.mic, 8.0, 9.0), energy(out, 8.0, 9.0))
        println("录音断过 250 毫秒以后,第 8 到 9 秒(断后第 4 秒)的回声衰减:${"%.1f".format(relearned)} dB")
        assertTrue("断过以后 $relearned dB", relearned > 10)
    }

    @Test
    fun a_break_too_short_to_tell_is_left_to_the_filter() {
        // 断 5、8 毫秒:和读晚分不出来(不到 MicClock.BREAK_MS),钟不动;滤波器自己缓过来,不比重新定时刻从头学慢
        val sc = scene(nearFrom = 9, nearTo = 9)
        for (gap in listOf(5, 8)) {
            val (out, ec) = runJittery(sc, gapAt = 40, gapMs = gap)
            assertEquals(0, ec.clockResyncs)
            assertEquals(0, ec.clockSkips)
            val per = (4..8).joinToString(" ") { "%.0f".format(db(energy(sc.mic, it.toDouble(), it + 1.0), energy(out, it.toDouble(), it + 1.0))) }
            val fourth = db(energy(sc.mic, 8.0, 9.0), energy(out, 8.0, 9.0))
            println("录音断过 $gap 毫秒(钟不动):第 4 到 8 秒每秒 $per dB")
            assertTrue("断 $gap 毫秒以后第 4 秒 $fourth dB", fourth > 13)
        }
    }

    @Test
    fun the_filter_cannot_follow_a_sliding_reference() {
        // 为什么麦克风的钟不能"慢慢挪":参考信号相对麦克风每秒滑几个样本,这套滤波器就跟不住了。
        // (所以两种钟走开了也不挪钟,只改"平常晚多少";真机上两种钟差多少还没量过)
        val sc = scene(nearFrom = 9, nearTo = 9)
        val got = listOf(0.0, 0.8, 1.6, 2.5, 10.0).associateWith { slide ->
            val ref: (Double, FloatArray) -> Unit = { from, o -> for (i in o.indices) { val j = Math.round(from * sr + (from / 1000.0) * slide).toInt() + i; o[i] = if (j in sc.ref.indices) sc.ref[j] else 0f } }
            val (out, _) = runJittery(sc, reference = ref)
            db(energy(sc.mic, 2.0, 9.0), energy(out, 2.0, 9.0))
        }
        println("参考信号每秒滑 0 / 0.8 / 1.6 / 2.5 / 10 个样本:" + got.values.joinToString(" / ") { "%.1f".format(it) } + " dB")
        assertTrue(got.getValue(0.0) > 19)
        assertTrue("每秒滑 10 个样本还有 ${got.getValue(10.0)} dB?", got.getValue(10.0) < got.getValue(0.0) - 10)
        assertTrue(got.getValue(0.8) > got.getValue(2.5))
    }

    /** 第 k 帧真的时刻是 1000 + 100k(加上 [shift] 给的);帧上的时刻整毫秒、晚 0 到 [jitter] 毫秒。返回每一帧(钟说的时刻 − 真的时刻) */
    private fun clockRun(c: MicClock, frames: Int, seed: Int = 7, jitter: Double = 6.0, firstLate: Double = 0.0, drop: Int = -1,
                         extraLate: (Int) -> Double = { 0.0 }, shift: (Int) -> Double = { 0.0 }): DoubleArray {
        val rnd = Random(seed)
        val err = DoubleArray(frames) { Double.NaN }
        for (k in 0 until frames) {
            val truth = 1000 + k * 100.0 + shift(k)
            val late = rnd.nextDouble() * jitter + (if (k == 0) firstLate else 0.0) + extraLate(k)
            if (k == drop) continue
            err[k] = c.frameStart(Math.floor(truth + 0.37 + late).toLong(), 1600) - truth
        }
        return err
    }

    private fun clockRunDrops(c: MicClock, frames: Int, drops: Set<Int>): DoubleArray {
        val rnd = Random(7)
        val err = DoubleArray(frames) { Double.NaN }
        for (k in 0 until frames) {
            val truth = 1000 + k * 100.0
            val late = rnd.nextDouble() * 6.0
            if (k in drops) continue
            err[k] = c.frameStart(Math.floor(truth + 0.37 + late).toLong(), 1600) - truth
        }
        return err
    }

    @Test
    fun the_microphone_clock_tells_lost_frames_from_other_breaks() {
        // 定时刻的那一帧读晚了多少都一样:第 200 帧丢了 → 按整帧跳一次,不重新定时刻,前后和真的时刻差的量不变
        for (first in listOf(0.0, 35.0, 45.0, 65.0)) {
            val c = MicClock()
            val e = clockRun(c, 400, firstLate = first, drop = 200)
            assertEquals("第一帧晚 $first:跳", 1, c.skips)
            assertEquals("第一帧晚 $first:重新定时刻", 0, c.resyncs)
            assertTrue("第一帧晚 $first:丢帧前后差 ${e[399] - e[150]}", abs(e[399] - e[150]) < 1e-9)
        }
        // 不是整帧的断(少了一段声音,或者系统时间往前改了):重新定时刻,不当成丢帧、也不当成两种钟慢慢走开
        for (gap in listOf(15.0, 40.0, 120.0, 180.0, 250.0, 1020.0)) {
            val c = MicClock()
            val e = clockRun(c, 400, shift = { if (it >= 200) gap else 0.0 })
            assertEquals("断 $gap 毫秒:重新定时刻", 1, c.resyncs)
            assertEquals("断 $gap 毫秒:跳", 0, c.skips)
            // 两秒以后钟已经跟上(和帧上的时刻一样,只晚读晚的那一点)
            assertTrue("断 $gap 毫秒:20 帧以后差 ${e[220]}", e[220] > -0.5 && e[220] < 8.0)
        }
        // 正好少了整帧数的声音(300 毫秒):和丢帧分不出来,也不用分 —— 跳过去就对了
        MicClock().let { c ->
            val e = clockRun(c, 400, shift = { if (it >= 200) 300.0 else 0.0 })
            assertEquals(1, c.skips); assertEquals(0, c.resyncs)
            assertTrue(abs(e[399] - e[150]) < 1e-9)
        }
        // 紧接着又丢(隔 1 到 6 帧;连丢三回):还是按整帧跳,不重新定时刻,和真的时刻差的量不变
        for (drops in listOf(setOf(200, 201), setOf(200, 202), setOf(200, 203), setOf(200, 204), setOf(200, 206), setOf(200, 202, 204))) {
            val c = MicClock()
            val e = clockRunDrops(c, 400, drops)
            assertEquals("丢 $drops:重新定时刻", 0, c.resyncs)
            assertTrue("丢 $drops:跳 ${c.skips} 次", c.skips in 1..drops.size)
            assertTrue("丢 $drops:前后差 ${e[399] - e[150]}", abs(e[399] - e[150]) < 1e-9)
        }
        // 卡了一下(270、300、390 毫秒)以后连着补读:帧上的时刻一帧比一帧少晚一帧,样本没少 → 什么都不动
        for (stall in listOf(270.0, 300.0, 390.0)) {
            val c = MicClock()
            val e = clockRun(c, 400, extraLate = { k -> (stall - (k - 200) * 100.0).takeIf { k >= 200 && it > 0 } ?: 0.0 })
            assertEquals("卡 $stall 毫秒:跳", 0, c.skips)
            assertEquals("卡 $stall 毫秒:重新定时刻", 0, c.resyncs)
            assertTrue(abs(e[399] - e[150]) < 1e-9)
        }
        // 偶尔一帧读晚很多(80 毫秒):不动
        MicClock().let { c ->
            clockRun(c, 400, extraLate = { if (it % 37 == 5) 80.0 else 0.0 })
            assertEquals(0, c.skips); assertEquals(0, c.resyncs)
        }
    }

    @Test
    fun the_microphone_clock_counts_samples_and_never_slides() {
        // 真的时刻:第 k 帧在 1000 + 100k 毫秒;帧上的时刻(系统的钟)比样本(声卡的钟)快 50 ppm:每帧多 0.005 毫秒,整毫秒、晚 0 到 5 毫秒
        fun feed(c: MicClock, frames: Int, perFrame: Double, seed: Int = 3): Double {
            val rnd = Random(seed)
            var prev = Double.NaN
            var worst = 0.0
            for (k in 0 until frames) {
                val at = c.frameStart(Math.floor(1000 + k * perFrame + rnd.nextDouble() * 5).toLong(), 1600)
                if (!prev.isNaN() && !c.rebased) worst = maxOf(worst, abs(at - prev - 100.0))
                prev = at
            }
            return worst
        }
        // 5 分钟里两种钟走开 15 毫秒:钟一帧接一帧正好 100 毫秒,一个样本也不挪(挪的时候回声消不掉),只记下走开了多少
        val c = MicClock()
        val worst = feed(c, 3000, 100.005)
        println("麦克风的钟:5 分钟、帧上的时刻快 50 ppm:相邻两帧之间最多挪了 ${"%.4f".format(worst)} 毫秒,记下走开 ${"%.1f".format(c.driftMs)} 毫秒,重新定时刻 ${c.resyncs} 次")
        assertEquals(0, c.resyncs)
        assertEquals(0, c.skips)
        assertTrue("相邻两帧挪了 $worst 毫秒", worst < 1e-9)
        assertTrue("记下走开 ${c.driftMs} 毫秒(真的 15)", c.driftMs > 11.0 && c.driftMs < 16.5)
        // 反过来(慢 50 ppm)一样
        MicClock().let { d ->
            assertTrue(feed(d, 3000, 99.995) < 1e-9)
            assertEquals(0, d.resyncs)
            assertTrue("记下走开 ${d.driftMs} 毫秒(真的 -15)", d.driftMs < -11.0 && d.driftMs > -16.5)
        }
        // 走开得太远(10 分钟 30 毫秒,过了 MicClock.DRIFT_MAX_MS):重新定一次时刻,对回去
        MicClock().let { d ->
            feed(d, 6000, 100.005)
            assertEquals(1, d.resyncs)
            assertEquals(0, d.skips)
        }
        // 两种钟一样快:什么都不记
        MicClock().let { d ->
            assertTrue(feed(d, 3000, 100.0) < 1e-9)
            assertEquals(0, d.resyncs)
            assertTrue("没走开却记了 ${d.driftMs} 毫秒", abs(d.driftMs) < 2.5)
        }
        // 系统时间被往回改了 3 秒:连着三帧都早,重新定时刻,并且说一声"接不上了"
        var truth = 1000 + 3000 * 100.005
        c.frameStart(Math.floor(truth - 3000).toLong(), 1600); truth += 100.005
        c.frameStart(Math.floor(truth - 3000).toLong(), 1600); truth += 100.005
        assertEquals(0, c.resyncs)
        c.frameStart(Math.floor(truth - 3000).toLong(), 1600); truth += 100.005
        assertEquals(1, c.resyncs)
        assertTrue(c.rebased)
        c.frameStart(Math.floor(truth - 3000).toLong(), 1600)
        assertTrue(!c.rebased)
    }

    @Test
    fun the_play_anchor_averages_timestamps_and_follows_a_real_jump() {
        val rate = 24_000
        val trueZero = 50_000.0
        val a = PlayAnchor(rate, trueZero - 80)   // 一开始是估的,差 80 毫秒
        val rnd = Random(5)
        var frame = 0L
        fun stamp(extraMs: Double = 0.0) {
            frame += rate / 50   // 每 20 毫秒一次
            a.onTimestamp(frame, trueZero + frame * 1000.0 / rate + (rnd.nextDouble() - 0.5) * 0.8 + extraMs)
        }
        stamp(2.0)                                  // 头一次偏了 2 毫秒(刚开始播)
        assertEquals(1, a.fixes)
        repeat(9) { stamp() }
        assertTrue("10 次以后差 ${a.zeroWallMs - trueZero}", abs(a.zeroWallMs - trueZero) < 0.35)
        var before = a.zeroWallMs
        var worst = 0.0
        repeat(40) { stamp(); worst = maxOf(worst, abs(a.zeroWallMs - before)); before = a.zeroWallMs }
        println("播放的对时:50 次以后差 ${"%.3f".format(a.zeroWallMs - trueZero)} 毫秒,10 次以后每次最多挪 ${"%.3f".format(worst)} 毫秒")
        assertTrue("50 次以后差 ${a.zeroWallMs - trueZero}", abs(a.zeroWallMs - trueZero) < 0.15)
        assertTrue("每次挪 $worst", worst < 0.1)
        // 一次离得远的:不信
        val kept = a.zeroWallMs
        stamp(8.0)
        assertEquals(kept, a.zeroWallMs, 0.0)
        // 连着三次都远、而且彼此对得上(断流过,整体晚了 30 毫秒):跟过去。前面那一次偏 8 毫秒的和它们对不上,不算在三次里
        repeat(2) { stamp(30.0) }
        assertEquals("才两次,还不信", kept, a.zeroWallMs, 0.0)
        stamp(30.0)
        assertTrue("断流以后差 ${a.zeroWallMs - trueZero - 30}", abs(a.zeroWallMs - trueZero - 30) < 0.5)
        // 各说各的三次(比现在的偏 8、偏 30、偏 -20):不是真的跳了,不动
        val kept2 = a.zeroWallMs
        stamp(38.0); stamp(60.0); stamp(10.0)
        assertEquals(kept2, a.zeroWallMs, 0.0)
    }

    @Test
    fun stays_locked_with_phone_like_timing_on_both_sides() {
        // 两头都像真机:麦克风的帧整毫秒、偏晚;播放那头每 20 毫秒来一个带 ±0.4 毫秒出入的时间戳,头一个偏 2 毫秒,
        // 一开始的时刻是估的(差 60 毫秒)。参考信号按 PlaybackTap 的办法从 [PlayAnchor] 换算、线性插值。
        val sc = scene(nearFrom = 9, nearTo = 9)
        val exact = db(energy(sc.mic, 2.0, 9.0), energy(run(sc), 2.0, 9.0))
        val rate = 16_000
        val anchor = PlayAnchor(rate, -60.0)
        val rnd = Random(13)
        var stamped = 0.0
        val tick = { nowMs: Double ->
            while (stamped + 20 <= nowMs) {
                stamped += 20
                val f = (stamped * rate / 1000).toLong()
                if (f > 0) anchor.onTimestamp(f, stamped + (rnd.nextDouble() - 0.5) * 0.8 + if (anchor.fixes == 0) 2.0 else 0.0)
            }
        }
        val reference = { from: Double, out: FloatArray ->
            val zero = anchor.zeroWallMs
            for (i in out.indices) {
                val pos = (from + i / 16.0 - zero) * rate / 1000.0
                val j = Math.floor(pos).toInt()
                out[i] = if (j >= 0 && j + 1 < sc.ref.size) { val fr = (pos - j).toFloat(); sc.ref[j] * (1 - fr) + sc.ref[j + 1] * fr } else 0f
            }
        }
        val (out, ec) = runJittery(sc, lateMs = 6.0, reference = reference, tick = tick)
        val erle = db(energy(sc.mic, 2.0, 9.0), energy(out, 2.0, 9.0))
        println("两头都像真机的时刻:${"%.1f".format(erle)} dB(时刻分毫不差时 ${"%.1f".format(exact)} dB),重新对时 ${ec.clockResyncs} 次;每秒 " +
            (1 until 9).joinToString(" ") { "%.0f".format(db(energy(sc.mic, it.toDouble(), it + 1.0), energy(out, it.toDouble(), it + 1.0))) })
        // 播放那头的时刻头一秒还在收拢,所以比只有麦克风那头抖的时候晚一秒学好(第 3 秒 15 dB 对 28 dB)
        assertTrue("两头都抖:$erle dB,分毫不差时 $exact dB", erle > exact - 4.5 && erle > 17)
    }
}
