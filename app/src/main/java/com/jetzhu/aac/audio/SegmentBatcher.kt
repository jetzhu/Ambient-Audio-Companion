package com.jetzhu.aac.audio

import com.jetzhu.aac.core.Logger

/**
 * Step 6 折中方案 — 把 VadSegmenter 出的多个 SpeechSegment **批量化**给 Whisper。
 *
 * 设计依据:Pixel 6a Tensor G1 上 Whisper 短段(<10s)RTF ~2(因 encoder 固定开销),
 * 长段(25-30s)RTF ~0.24。所以累积语音段 → 一次性 transcribe 25-28s 大段最经济。
 *
 * 拼接时段间填 silence(零样本)维持每段绝对时间戳不丢失:
 * Whisper 输出 sub-segment 的 startMs 加上 [SegmentBatch.startMs] 即真实时间。
 *
 * @param targetBatchMs 触发 flush 的累积时长阈值(实际 batch 可能略超)
 * @param maxBatchMs 单 batch 上限(防 Whisper context 溢出,< 30s)
 */
class SegmentBatcher(
    /**
     * 目标 batch 时长。15s 是 Whisper sweet spot — base-q5_1 在 25-30s 大段上偶发
     * 主题重复 hallucination(decoder 进入循环),15s 段质量稳得多。
     */
    private val targetBatchMs: Long = 15_000L,
    private val maxBatchMs: Long = 20_000L,
) {

    private val accum = ArrayList<SpeechSegment>()
    private var batchStartMs = 0L

    /**
     * 加一段语音。如果加入后累积 batch ≥ targetBatchMs 或 加上下一段会超 maxBatchMs,
     * 返回 flushed batch;否则 null。
     */
    fun addAndMaybeEmit(seg: SpeechSegment): SegmentBatch? {
        if (accum.isEmpty()) {
            batchStartMs = seg.startMs
        }
        accum.add(seg)
        val batchSpan = seg.endMs - batchStartMs
        return if (batchSpan >= targetBatchMs || batchSpan >= maxBatchMs) {
            buildAndReset()
        } else null
    }

    /** 主动 flush(录音停止 / service 关闭时)。 */
    fun flush(): SegmentBatch? {
        if (accum.isEmpty()) return null
        return buildAndReset()
    }

    private fun buildAndReset(): SegmentBatch {
        val endMs = accum.last().endMs
        val spanMs = endMs - batchStartMs
        val totalSamples = (spanMs * SAMPLE_RATE / 1000).toInt()
        // 全 0 = silence
        val pcm = FloatArray(totalSamples)
        for (seg in accum) {
            val offsetMs = seg.startMs - batchStartMs
            val offset = (offsetMs * SAMPLE_RATE / 1000).toInt()
            val copyLen = seg.pcm.size.coerceAtMost(pcm.size - offset).coerceAtLeast(0)
            if (copyLen > 0) {
                System.arraycopy(seg.pcm, 0, pcm, offset, copyLen)
            }
        }
        val batch = SegmentBatch(
            startMs = batchStartMs,
            endMs = endMs,
            pcm = pcm,
            speechSpans = accum.map { it.startMs - batchStartMs to it.endMs - batchStartMs },
            speechSegs = accum.toList(),
        )
        Logger.d(
            TAG,
            "出 batch: ${batch.startMs}→${batch.endMs}ms (span ${spanMs}ms, ${accum.size} segs)"
        )
        accum.clear()
        return batch
    }

    companion object {
        private const val TAG = "SegmentBatcher"
        private const val SAMPLE_RATE = 16_000
    }
}

/**
 * 一个 batch 喂 Whisper 的合并 PCM。
 * @param startMs 相对 segmenter 启动的绝对时间(ms)
 * @param endMs 相对 segmenter 启动的绝对时间(ms)
 * @param pcm 16kHz mono float32,段间填了 silence,长度 = (endMs - startMs) * 16
 * @param speechSpans 每段语音在 pcm 内的相对偏移(startMs..endMs)— 调试用
 * @param speechSegs batch 内原始 VAD 段(per-batch detect_language 用纯语音 concat 出 mel)
 */
data class SegmentBatch(
    val startMs: Long,
    val endMs: Long,
    val pcm: FloatArray,
    val speechSpans: List<Pair<Long, Long>>,
    val speechSegs: List<SpeechSegment> = emptyList(),
) {
    override fun equals(other: Any?): Boolean = this === other
    override fun hashCode(): Int = startMs.hashCode() * 31 + endMs.hashCode()
}
