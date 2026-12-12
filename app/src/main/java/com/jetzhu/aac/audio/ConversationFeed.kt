package com.jetzhu.aac.audio

import com.jetzhu.aac.converse.EchoStage

/**
 * 对话从录音那一路拿东西的口子(CONV-2、CONV-8,C0)。录音服务往这里推,对话来接;没人接时什么都不做。
 * 只在录音服务的线程上被调用,实现方要快(不许在回调里等),慢活自己丢到别的协程。
 */
interface ConversationSink {
    /** 在途文字(和时间线底部那行灰字是同一份) */
    fun onInterim(text: String) {}

    /** 每 100 毫秒一次:给识别的那一份里有没有人声;[atMs] 是这一帧的采集时刻 */
    fun onVoice(speech: Boolean, atMs: Long) {}

    /** 定稿的一句;[startMs]、[endMs] 是墙钟时刻 */
    fun onSentence(text: String, startMs: Long, endMs: Long) {}

    /** 录音停了、暂停了(对话跟着结束) */
    fun onCaptureEnded() {}
}

/** 录音服务一侧:谁在接、给识别那一份的处理 */
object ConversationFeed {
    @Volatile private var attached: ConversationSink? = null

    /** 录音服务往这里推;模拟器上模拟说话时([simulating])录音那一路不推,由测试来推 */
    val sink: ConversationSink? get() = if (simulating) null else attached

    /** 唤醒词(CONV-18):不管有没有在对话,开着时收在途文字和定稿的句子 */
    @Volatile var hotWord: ConversationSink? = null

    /** 给唤醒词的(模拟说话时录音那一路不推,由测试来推) */
    val hotWordSink: ConversationSink? get() = if (simulating) null else hotWord

    /** 对话自己接的那个(模拟说话时测试往它推) */
    val listener: ConversationSink? get() = attached

    /** 模拟器上的测试(debug 动作 conv_say):真的识别那一路不往对话推,只推测试给的 */
    @Volatile var simulating = false

    @Volatile var echoStage: EchoStage = EchoStage.PASS_THROUGH
        private set

    fun attach(s: ConversationSink) { attached = s }

    fun detach(s: ConversationSink) {
        if (attached === s) { attached = null; echoStage = EchoStage.PASS_THROUGH }
    }

    /** null = 原样 */
    fun setEchoStage(stage: EchoStage?) { echoStage = stage ?: EchoStage.PASS_THROUGH }

    /**
     * AAC 自己出声的时候(第 8.2 节,半双工):给识别的那一份换成静音,对话和时间线的转写都不会把 AAC 的话当成有人说的。
     * 由 [com.jetzhu.aac.converse.SpeechOut] 填上;参数是这一帧的采集时刻。
     */
    @Volatile var playbackGate: ((Long) -> Boolean)? = null

    /** 录音服务填上:在识别的那个线程上把在途的话定稿(最多晚一帧)。返回识别器支不支持 */
    @Volatile internal var flushHandler: (suspend () -> Boolean)? = null

    /** 现在定稿(这一轮说完了):定稿的句子照常经 [ConversationSink.onSentence] 出来,也照常写进时间线 */
    suspend fun flush(): Boolean = if (simulating) simulatedFlush?.invoke() ?: false else flushHandler?.invoke() ?: false

    /** 模拟说话时的"定稿":测试给的那句话在这时作为定稿的句子推出去 */
    @Volatile internal var simulatedFlush: (suspend () -> Boolean)? = null
}
