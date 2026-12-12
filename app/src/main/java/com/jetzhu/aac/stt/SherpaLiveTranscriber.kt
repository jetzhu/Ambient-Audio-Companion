package com.jetzhu.aac.stt

/**
 * sherpa-onnx 流式实时转写(默认引擎)。包一层 [SherpaOnnxProvider.StreamSession]
 * 成统一的 [LiveTranscriber]。feed 同步出段,直接回调。
 */
class SherpaLiveTranscriber(
    provider: SherpaOnnxProvider,
    private val onSegment: (LiveTranscriber.Seg) -> Unit,
    private val onInterim: (String) -> Unit = {},
) : LiveTranscriber {

    private val session = provider.newStreamSession()

    override fun feed(pcm: FloatArray) {
        val s = session ?: return
        s.feed(pcm).forEach { onSegment(LiveTranscriber.Seg(it.text, it.startMs, it.endMs, engine = LiveTranscriber.ENGINE_SHERPA)) }
        onInterim(s.currentText())  // endpoint 后 currentText 为空 → 实时行自动清掉
    }

    override suspend fun finish() {
        session?.finish()?.forEach { onSegment(LiveTranscriber.Seg(it.text, it.startMs, it.endMs, engine = LiveTranscriber.ENGINE_SHERPA)) }
        onInterim("")
    }

    override fun flush(): Boolean {
        val s = session ?: return false
        s.flush().forEach { onSegment(LiveTranscriber.Seg(it.text, it.startMs, it.endMs, engine = LiveTranscriber.ENGINE_SHERPA)) }
        onInterim("")
        return true
    }

    override fun discard() {
        session?.discard()
        onInterim("")
    }

    override fun release() { /* StreamSession 在 finish() / discard() 里 release 了 stream */ }
}
