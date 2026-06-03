package com.jetzhu.aac.stt

import android.content.Context
import com.jetzhu.aac.audio.SpeechSegment
import com.jetzhu.aac.audio.VadSegmenter
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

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
 * 屏幕分级:屏亮/熄屏≤宽限 → 立即调云端;熄屏>宽限 → 发空占位段(needsQwen),
 * 由 `QwenReprocessor` forceCloud 事后补全。feed 只做轻量 VAD/sherpa,网络在 worker 协程。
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

    // --- fallback 模式(v1,无 scout)---
    private val vad: VadSegmenter? = if (scout == null) VadSegmenter(silenceDurationMs = 700, maxSegmentMs = 15_000L) else null

    private val worker: Job = scope.launch {
        for (job in channel) {
            try { process(job) } catch (e: Throwable) { Logger.w(TAG, "云端转写处理异常", e) }
        }
    }

    override fun feed(pcm: FloatArray) {
        if (session != null) {
            // scout 模式:缓冲 PCM + sherpa 句界分段
            buf.append(pcm)
            val segs = session.feed(pcm)
            onInterim(session.currentText())  // 即时灰色行(sherpa 临时假设)
            for (s in segs) accumulate(s.startMs, s.endMs)
        } else {
            vad?.feed(pcm)?.forEach { dispatchVad(it) }
        }
    }

    /** scout:把一句累进当前批,够 [MIN_CHUNK_MS] 即切音频喂云端。 */
    private fun accumulate(startMs: Long, endMs: Long) {
        if (batchStartMs < 0) batchStartMs = startMs
        batchEndMs = endMs
        if (batchEndMs - batchStartMs >= MIN_CHUNK_MS) flushBatch()
    }

    private fun flushBatch() {
        val s = batchStartMs
        val e = batchEndMs
        batchStartMs = -1
        if (s < 0 || e <= s) return
        if (ScreenStateMonitor.realtimeAllowed(deferGraceMs)) {
            val pcm = buf.slice(s - OVERLAP_MS, e + OVERLAP_MS)
            if (pcm.size >= SR / 4) channel.trySend(Job0(WavEncoder.pcm16Wav(pcm, SR), s, e))
        } else {
            // 延后:空占位段(needsQwen),批量云端事后补
            onSegment(LiveTranscriber.Seg("", s, e, pending = true))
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
                    onSegment(
                        LiveTranscriber.Seg(
                            text = res.original,
                            startMs = job.startMs,
                            endMs = job.endMs,
                            translated = res.translated,
                            target = if (res.translated != null) target else null,
                        )
                    )
                }
            }
            is AacResult.Failure -> Logger.w(TAG, "云端实时转写失败(留批量兜底): ${r.error.message}")
        }
    }

    override suspend fun finish() {
        if (session != null) {
            session.finish().forEach { accumulate(it.startMs, it.endMs) }
            if (batchStartMs >= 0) flushBatch()   // 残批不论长度都冲
        } else {
            vad?.flush()?.let { dispatchVad(it) }
        }
        channel.close()
        worker.join()
        onInterim("")
    }

    override fun release() {
        try { vad?.close() } catch (_: Throwable) {}
        scope.cancel()
    }

    private data class Job0(val wav: ByteArray, val startMs: Long, val endMs: Long)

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
    }
}
