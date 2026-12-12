package com.jetzhu.aac.converse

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
}
