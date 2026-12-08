package com.jetzhu.aac.stt

/**
 * 实时流式转写会话的统一抽象 — RecordingService 直连 live PCM 用。
 *
 * 两个实现:
 * - [SherpaLiveTranscriber](默认,纯 native,后台稳)
 * - [GoogleLiveTranscriber](GMS 设备 bootstrap/fallback,系统 SpeechRecognizer)
 *
 * 段产出走 [onSegment] 回调(sherpa 同步出、Google 异步出,统一成回调)。
 * 时间戳相对会话开始(ms)。
 */
interface LiveTranscriber {
    /** 喂一块 16k mono float PCM。完成的段通过构造时给的 onSegment 回调吐出。 */
    fun feed(pcm: FloatArray)
    /** 收尾,flush 残段(同步等回调完成)。 */
    suspend fun finish()
    /** 释放底层资源。 */
    fun release()

    /**
     * 一段完成的语音(相对会话开始 ms)。
     * @param translated 一次调用云端转写+翻译时带回的译文(R2);否则 null(显示层另译)
     * @param target 译文目标语言 "zh"/"en";配合 [translated] 注入翻译缓存
     */
    data class Seg(
        val text: String,
        val startMs: Long,
        val endMs: Long,
        val translated: String? = null,
        val target: String? = null,
        /** true = 占位段(熄屏延后,或云端实时调用失败):写库标 needsQwen,留云端批量重转补全。[text] 是手机自己的转写,可能为空 */
        val pending: Boolean = false,
    )
}
