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
    /**
     * 丢掉还没出来的东西:缓冲里的音频不再转、不再发出去,不再回调出段。之后仍要调 [release]。
     * 用户忘掉刚才这一段时用(FGT-1),代替 [finish]。
     */
    fun discard() {}

    /**
     * 现在就把在途的话定稿、作为段吐出来,但不结束(对话判定"这一轮说完了"时,CONV-8)。
     * 不支持的引擎返回 false(对话那边就用最后一次在途文字)。只能在喂音频的那个线程上调。
     */
    fun flush(): Boolean = false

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
        /** [text] 是哪个引擎转的(REC-10),写库时记到 transcript_segments.engine。见 [ENGINE_SHERPA] 等 */
        val engine: String? = null,
    )

    companion object {
        const val ENGINE_SHERPA = "sherpa"
        const val ENGINE_GOOGLE = "google-ondevice"
        /** 云端实时(「最高质量」预设):具体是哪家由云端转写的兜底链决定 */
        const val ENGINE_CLOUD_LIVE = "cloud-live"
    }
}
