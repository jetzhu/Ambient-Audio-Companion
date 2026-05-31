package com.jetzhu.aac.stt

/**
 * sherpa-onnx 流式实时转写(默认引擎)。包一层 [SherpaOnnxProvider.StreamSession]
 * 成统一的 [LiveTranscriber]。feed 同步出段,直接回调。
 */
class SherpaLiveTranscriber(
    provider: SherpaOnnxProvider,
    private val onSegment: (LiveTranscriber.Seg) -> Unit,
) : LiveTranscriber {

    private val session = provider.newStreamSession()

    override fun feed(pcm: FloatArray) {
        session?.feed(pcm)?.forEach { onSegment(LiveTranscriber.Seg(it.text, it.startMs, it.endMs)) }
    }

    override suspend fun finish() {
        session?.finish()?.let { onSegment(LiveTranscriber.Seg(it.text, it.startMs, it.endMs)) }
    }

    override fun release() { /* StreamSession 在 finish() 里 release 了 stream */ }
}
