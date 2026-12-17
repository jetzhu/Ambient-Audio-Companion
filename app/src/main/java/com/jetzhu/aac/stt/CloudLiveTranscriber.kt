package com.jetzhu.aac.stt

import android.content.Context
import com.jetzhu.aac.audio.SpeechSegment
import com.jetzhu.aac.audio.VadSegmenter
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 云端实时转写(R1)+ 一次调用转写+翻译(R2)+ 屏幕感知分级(R3)。
 *
 * **v2(阶段③,标点句界切块)**:当传入 sherpa [scout] 时,用 sherpa 流式做 scout ——
 * 它产出**标点句界分段 + 时间戳**(见 SherpaOnnxProvider.StreamSession),据此按**句子**
 * 在录音里的时间窗切音频(最小长度批量 + 前后重叠),再喂云端 LLM。比纯 VAD 静音切块
 * 给云端的是「句子对齐、长度受控、带上下文」的段 → 短句不准消失、延迟有界。
 * sherpa 文本同时作**即时灰色 interim**(云端 ~1–2s 延迟期间给反馈)。
 *
 * **fallback**:无 scout(sherpa 未就)时退回 [VadSegmenter] 纯静音切块(v1 行为)。
 *
 * 屏幕分级:屏亮/熄屏≤宽限 → 立即调云端;熄屏>宽限 → 发占位段(needsQwen),
 * 由 `QwenReprocessor` forceCloud 事后补全。feed 只做轻量 VAD/sherpa,网络在 worker 协程。
 *
 * **占位段带着手机自己的转写**:有 scout 时,sherpa 已经把这几句转出来了,就把它的文字放进占位段
 * (云端实时调用失败时也一样留一段)。这样每段话在手机上都至少有一份文字 —— 云端补转出来之前可以搜、可以问,
 * 音频到期被清掉之后它就是记录。没有 scout(纯 VAD)时才是真的空占位。
 */
class CloudLiveTranscriber(
    private val context: Context,
    private val onSegment: (LiveTranscriber.Seg) -> Unit,
    private val onInterim: (String) -> Unit = {},
    private val deferGraceMs: Long = 60_000L,
    private val scout: SherpaOnnxProvider? = null,
) : LiveTranscriber {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val channel = Channel<Job0>(capacity = 16, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    // --- scout 模式(v2)---
    private val session = scout?.newStreamSession()
    private val buf = PcmTimeBuffer(SR, capSamples = SR * 120)   // 留最近 120s PCM
    private var batchStartMs = -1L
    private var batchEndMs = 0L
    private val batchText = StringBuilder()   // 当前批里 sherpa 转出的文字(手机自己的转写)

    // --- fallback 模式(v1,无 scout)---
    private val vad: VadSegmenter? = if (scout == null) VadSegmenter(silenceDurationMs = 700, maxSegmentMs = 15_000L) else null

    // --- 收尾等不及时(见 [finish]):剩下的批留占位,之后回来的结果不再写(免得一段写两次)---
    private val emitLock = Any()
    private var gaveUp = false
    /** 正在发云端的那一批 */
    private var inFlight: Job0? = null

    private val worker: Job = scope.launch {
        for (job in channel) {
            val take = synchronized(emitLock) { if (gaveUp) false else { inFlight = job; true } }
            if (!take) { writePlaceholder(job); continue }
            try { process(job) } catch (e: CancellationException) { throw e } catch (e: Throwable) { Logger.w(TAG, "云端转写处理异常", e) }
            synchronized(emitLock) { if (inFlight === job) inFlight = null }
        }
    }

    /** 收尾还没放弃时才出段(放弃时已经给这一批留了占位) */
    private fun emitUnlessGaveUp(seg: LiveTranscriber.Seg) {
        synchronized(emitLock) { if (!gaveUp) onSegment(seg) }
    }

    /** 占位段:带着手机自己的转写(没有就是空的),写库标 needsQwen,批量重转补 */
    private fun writePlaceholder(job: Job0) {
        onSegment(
            LiveTranscriber.Seg(
                job.scoutText, job.startMs, job.endMs, pending = true,
                engine = if (job.scoutText.isNotBlank()) LiveTranscriber.ENGINE_SHERPA else null,
            )
        )
    }

    override fun feed(pcm: FloatArray) {
        if (session != null) {
            // scout 模式:缓冲 PCM + sherpa 句界分段
            buf.append(pcm)
            val segs = session.feed(pcm)
            onInterim(session.currentText())  // 即时灰色行(sherpa 临时假设)
            for (s in segs) accumulate(s.startMs, s.endMs, s.text)
        } else {
            vad?.feed(pcm)?.forEach { dispatchVad(it) }
        }
    }

    /** scout:把一句累进当前批,够 [MIN_CHUNK_MS] 即切音频喂云端。 */
    private fun accumulate(startMs: Long, endMs: Long, text: String) {
        if (batchStartMs < 0) batchStartMs = startMs
        batchEndMs = endMs
        if (text.isNotBlank()) {
            if (batchText.isNotEmpty()) batchText.append(' ')
            batchText.append(text.trim())
        }
        if (batchEndMs - batchStartMs >= MIN_CHUNK_MS) flushBatch()
    }

    private fun flushBatch() {
        val s = batchStartMs
        val e = batchEndMs
        val scoutText = batchText.toString()
        batchStartMs = -1
        batchText.setLength(0)
        if (s < 0 || e <= s) return
        if (ScreenStateMonitor.realtimeAllowed(deferGraceMs)) {
            val pcm = buf.slice(s - OVERLAP_MS, e + OVERLAP_MS)
            if (pcm.size >= SR / 4) channel.trySend(Job0(WavEncoder.pcm16Wav(pcm, SR), s, e, scoutText))
        } else {
            // 延后:占位段(needsQwen)带着手机自己的转写,批量云端事后补
            onSegment(LiveTranscriber.Seg(scoutText, s, e, pending = true, engine = LiveTranscriber.ENGINE_SHERPA))
        }
    }

    /** fallback(VAD):每 utterance 一次云端调用,时间用 utterance 自带范围。 */
    private fun dispatchVad(seg: SpeechSegment) {
        if (ScreenStateMonitor.realtimeAllowed(deferGraceMs)) {
            channel.trySend(Job0(WavEncoder.pcm16Wav(seg.pcm, SR), seg.startMs, seg.endMs))
        } else {
            onSegment(LiveTranscriber.Seg("", seg.startMs, seg.endMs, pending = true))
        }
    }

    private suspend fun process(job: Job0) {
        // 合并规则:仅当翻译后端=云端 LLM 时请求一次出译文(同模型 Gemini);否则 STT 只转写,显示层翻译
        val target = TranslationManager.oneCallTarget()
        val hint = com.jetzhu.aac.query.ApiKeyStore.getTranscriptionLanguage(context).langCode()
        when (val r = CloudSttRouter.transcribeAndTranslate(context, job.wav, hint, target)) {
            is AacResult.Success -> {
                val res = r.value
                if (res.original.isNotBlank()) {
                    emitUnlessGaveUp(
                        LiveTranscriber.Seg(
                            text = res.original,
                            startMs = job.startMs,
                            endMs = job.endMs,
                            translated = res.translated,
                            target = if (res.translated != null) target else null,
                            engine = LiveTranscriber.ENGINE_CLOUD_LIVE,
                        )
                    )
                }
            }
            is AacResult.Failure -> {
                Logger.w(TAG, "云端实时转写失败(留批量兜底): ${r.error.message}")
                // 留一个占位段让批量重转有东西可补;带上手机自己的转写,这段话不至于什么都没留下。
                // 没有 scout 文字(纯 VAD 模式)时不留:那种情况原来就不留,保持不变。
                if (job.scoutText.isNotBlank()) {
                    emitUnlessGaveUp(LiveTranscriber.Seg(job.scoutText, job.startMs, job.endMs, pending = true, engine = LiveTranscriber.ENGINE_SHERPA))
                }
            }
        }
    }

    override suspend fun finish() {
        if (session != null) {
            session.finish().forEach { accumulate(it.startMs, it.endMs, it.text) }
            if (batchStartMs >= 0) flushBatch()   // 残批不论长度都冲
        } else {
            vad?.flush()?.let { dispatchVad(it) }
        }
        channel.close()
        // 等最后几批的云端调用回来,但有时限(推理模型 / 慢网络一次就要好几秒):
        // 到点没回来的(正在发的、还排着的)都留占位段,让批量重转补,不能什么都不留
        if (withTimeoutOrNull(FINISH_WAIT_MS) { worker.join() } == null) {
            val left = synchronized(emitLock) {
                gaveUp = true
                val l = mutableListOf<Job0>()
                inFlight?.let { l += it }
                inFlight = null
                while (true) l += channel.tryReceive().getOrNull() ?: break
                l
            }
            worker.cancel()
            Logger.w(TAG, "云端收尾 ${FINISH_WAIT_MS}ms 没等完,剩下 ${left.size} 批留占位给批量重转")
            left.forEach { writePlaceholder(it) }
        }
        onInterim("")
    }

    /** 自己最多等 [FINISH_WAIT_MS],再留一点写占位的余量 */
    override val finishTimeoutMs: Long get() = FINISH_WAIT_MS + 5_000L

    /** 攒着的这一批不发云端;排着队、正在发的由 [release] 取消。 */
    override fun discard() {
        batchStartMs = -1
        batchText.setLength(0)
        try { session?.discard() } catch (_: Throwable) {}
        channel.close()
        onInterim("")
    }

    override fun release() {
        try { vad?.close() } catch (_: Throwable) {}
        scope.cancel()
    }

    private data class Job0(val wav: ByteArray, val startMs: Long, val endMs: Long, val scoutText: String = "")

    /**
     * ms→样本可切片的 PCM 环形缓冲(单生产单消费,同一 feed 线程写)。
     * 超过 [capSamples] 从头丢整块并前移基准。slice 按全局 ms 取交集,best-effort。
     */
    private class PcmTimeBuffer(private val sr: Int, private val capSamples: Int) {
        private val chunks = ArrayDeque<FloatArray>()
        private var baseSample = 0L   // chunks.first()[0] 的全局样本序号
        private var total = 0

        fun append(pcm: FloatArray) {
            if (pcm.isEmpty()) return
            chunks.addLast(pcm); total += pcm.size
            while (total > capSamples && chunks.size > 1) {
                val r = chunks.removeFirst(); total -= r.size; baseSample += r.size
            }
        }

        fun slice(startMs: Long, endMs: Long): FloatArray {
            val gStart = (startMs * sr / 1000).coerceAtLeast(baseSample)
            val gEnd = (endMs * sr / 1000).coerceAtMost(baseSample + total)
            if (gEnd <= gStart) return FloatArray(0)
            val out = FloatArray((gEnd - gStart).toInt())
            var written = 0
            var chunkStart = baseSample
            for (c in chunks) {
                val chunkEnd = chunkStart + c.size
                val a = maxOf(gStart, chunkStart)
                val b = minOf(gEnd, chunkEnd)
                if (b > a) {
                    System.arraycopy(c, (a - chunkStart).toInt(), out, written, (b - a).toInt())
                    written += (b - a).toInt()
                }
                chunkStart = chunkEnd
            }
            return out
        }
    }

    companion object {
        private const val TAG = "CloudLiveTranscriber"
        private const val SR = 16_000
        /** 批量最小时长:不足则向后合并(避免给云端极短碎片)。 */
        private const val MIN_CHUNK_MS = 4_000L
        /** 切音频时前后各留的上下文重叠。 */
        private const val OVERLAP_MS = 400L
        /** 收尾时等最后几批云端调用最多多久;没回来的留占位 */
        const val FINISH_WAIT_MS = 10_000L
    }
}
