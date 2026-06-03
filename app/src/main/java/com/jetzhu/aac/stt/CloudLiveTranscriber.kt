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
 * 实现 [LiveTranscriber]:用 [VadSegmenter] 把 live PCM 按语音停顿切成 utterance,
 * 每段:
 * - **屏亮 / 熄屏 ≤ 宽限期**([ScreenStateMonitor]):立即调 [CloudSttRouter] 近实时转写
 *   (开翻译时优先 Gemini-audio 一次出原文+译文),回调 onSegment。
 * - **熄屏 > 宽限期**:不调云端(省钱省电),发**空文本占位段(needsQwen)**,
 *   由空闲时的云端批量重转(`QwenReprocessor` forceCloud)事后补全。
 *
 * feed 同步只做 VAD(轻);网络调用在内部 worker 协程,绝不阻塞录音/编码主路。
 */
class CloudLiveTranscriber(
    private val context: Context,
    private val onSegment: (LiveTranscriber.Seg) -> Unit,
    private val onInterim: (String) -> Unit = {},
    private val deferGraceMs: Long = 60_000L,
) : LiveTranscriber {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val segmenter = VadSegmenter(silenceDurationMs = 700, maxSegmentMs = 15_000L)
    private val channel = Channel<SpeechSegment>(capacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    private val worker: Job = scope.launch {
        for (seg in channel) {
            try { process(seg) } catch (e: Throwable) { Logger.w(TAG, "云端转写处理异常", e) }
        }
    }

    override fun feed(pcm: FloatArray) {
        segmenter.feed(pcm).forEach { dispatch(it) }
    }

    private fun dispatch(seg: SpeechSegment) {
        if (ScreenStateMonitor.realtimeAllowed(deferGraceMs)) {
            channel.trySend(seg)  // 满了丢旧(只影响实时转写,音频切片照存)
        } else {
            // 延后:发空占位段(needsQwen),批量云端重转事后补全
            onSegment(LiveTranscriber.Seg("", seg.startMs, seg.endMs, pending = true))
        }
    }

    private suspend fun process(seg: SpeechSegment) {
        val wav = WavEncoder.pcm16Wav(seg.pcm, 16_000)
        val target = TranslationManager.activeTarget()
        val hint = com.jetzhu.aac.query.ApiKeyStore.getTranscriptionLanguage(context).langCode()
        when (val r = CloudSttRouter.transcribeAndTranslate(context, wav, hint, target)) {
            is AacResult.Success -> {
                val res = r.value
                if (res.original.isNotBlank()) {
                    onSegment(
                        LiveTranscriber.Seg(
                            text = res.original,
                            startMs = seg.startMs,
                            endMs = seg.endMs,
                            translated = res.translated,
                            target = if (res.translated != null) target else null,
                        )
                    )
                }
            }
            // 失败:该 utterance 实时转写丢失,但音频切片已存 → 批量重转兜底
            is AacResult.Failure -> Logger.w(TAG, "云端实时转写失败(留批量兜底): ${r.error.message}")
        }
    }

    override suspend fun finish() {
        segmenter.flush()?.let { dispatch(it) }
        channel.close()
        worker.join()
        onInterim("")
    }

    override fun release() {
        try { segmenter.close() } catch (_: Throwable) {}
        scope.cancel()
    }

    companion object {
        private const val TAG = "CloudLiveTranscriber"
    }
}
