package com.jetzhu.aac.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.SharedFlow
import java.util.concurrent.atomic.AtomicLong

/** 麦克风的一帧(16 kHz、单声道、float)和它第一个样本的采集时刻(墙钟 ms) */
class CapturedFrame(val pcm: FloatArray, val atMs: Long)

/**
 * 采集的来源(CONV-2、C0):录音服务只认这个接口。真机上是 [AudioRecorderEngine];
 * 测试时可以换成假的,模拟器上还能往真的那一路里插一段 WAV([InjectedAudio])。
 */
interface FrameSource {
    val frames: SharedFlow<CapturedFrame>
    val isRunning: Boolean
    fun start(scope: CoroutineScope)
    fun stop()
}

/**
 * 采集各路的帧数(C0):以后每一步都拿它证明"时间线一帧不少"。只有数字。
 * - [captured]:采集出来的帧;[sourceDropped]:采集端因为接收方太慢丢的(时间线也跟着少了这一帧,应当永远是 0)
 * - [encoded]:进了编码器的帧
 * - [recognitionFed]、[recognitionDropped]:给识别的那一份,喂进去的 / 因为识别太慢丢掉的(只影响转写,不影响录音)
 */
object CaptureStats {
    val captured = AtomicLong()
    val sourceDropped = AtomicLong()
    val encoded = AtomicLong()
    val recognitionFed = AtomicLong()
    val recognitionDropped = AtomicLong()
    /** AAC 自己出声时给识别的那一份换成了静音的帧数(半双工,第 8.2 节) */
    val recognitionGated = AtomicLong()
    /** 文字过滤(第 8.4 节)丢掉的整段 / 去掉一截的段:AAC 自己的话被认成了有人说的 */
    val echoTextDropped = AtomicLong()
    val echoTextTrimmed = AtomicLong()

    fun snapshot(): Map<String, Long> = mapOf(
        "captured" to captured.get(), "sourceDropped" to sourceDropped.get(), "encoded" to encoded.get(),
        "recognitionFed" to recognitionFed.get(), "recognitionDropped" to recognitionDropped.get(),
        "recognitionGated" to recognitionGated.get(),
    )

    fun reset() { listOf(captured, sourceDropped, encoded, recognitionFed, recognitionDropped, recognitionGated).forEach { it.set(0) } }
}

/**
 * 模拟器上的测试用:把一段 16 kHz 的声音"当成麦克风说的"插进真的采集那一路(debug 动作 converse_feed)。
 * 排着的样本按真实的节奏一帧一帧顶替麦克风的那一帧,放完了接着用麦克风。真手机上没人往里放东西。
 */
object InjectedAudio {
    private val queue = ArrayDeque<Float>()

    @Synchronized fun queue(samples: FloatArray) { samples.forEach { queue.addLast(it) } }

    @Synchronized fun pending(): Int = queue.size

    /** 取出来的那一帧没能发出去(采集那一路满了,模拟器上编码器慢):放回最前面,下一帧再发,测试的话不丢 */
    @Synchronized fun putBack(samples: FloatArray) { for (i in samples.indices.reversed()) queue.addFirst(samples[i]) }

    /** 有排着的就取 [n] 个(不够的补 0);没有返回 null */
    @Synchronized fun take(n: Int): FloatArray? {
        if (queue.isEmpty()) return null
        return FloatArray(n) { if (queue.isEmpty()) 0f else queue.removeFirst() }
    }
}

/**
 * 给识别的那一份走的通道:满了丢最旧的,丢的记在 [CaptureStats.recognitionDropped]。
 * 往里放永远不等(trySend 总是成功):识别、对话再慢,也只丢这一份,不拖住编码器那一路(Q-6、CONV-2)。
 */
internal fun recognitionChannel(capacity: Int = 256): Channel<CapturedFrame> =
    Channel(capacity = capacity, onBufferOverflow = BufferOverflow.DROP_OLDEST,
        onUndeliveredElement = { CaptureStats.recognitionDropped.incrementAndGet() })
