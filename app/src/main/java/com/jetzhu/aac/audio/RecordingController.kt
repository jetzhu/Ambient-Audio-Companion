package com.jetzhu.aac.audio

import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * UI 启停录音的入口 + 状态来源。
 *
 * 玩具版不引 DI,这里 object 单例。Service 进程内只会有一个实例。
 */
object RecordingController {

    private val _state = MutableStateFlow<RecordingState>(RecordingState.Idle)
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    /** 实时行:当前在途(未定稿)的转写假设文本。定稿/停止时清空。UI 在底部灰显。 */
    private val _interim = MutableStateFlow("")
    val interim: StateFlow<String> = _interim.asStateFlow()

    /** 语音设暂停时长的进度,供胶囊给反馈。 */
    sealed interface VoiceState {
        data object Idle : VoiceState
        /** 正在听用户说暂停多久。 */
        data object Listening : VoiceState
        /** 听懂了:[text] 原话,[ms] 解析出的时长。 */
        data class Heard(val text: String, val ms: Long) : VoiceState
        /** 没听懂([heard] 是听到的原话,可能为空)。 */
        data class Failed(val heard: String) : VoiceState
    }

    private val _voice = MutableStateFlow<VoiceState>(VoiceState.Idle)
    val voice: StateFlow<VoiceState> = _voice.asStateFlow()

    /**
     * 录音服务活着时由它填上。忘掉一段(FGT-1)要动到正在录的这一片时,靠它把这一片收尾落盘、另起一片接着录。
     * 不直接暴露服务本身:这边只需要这两件事。
     */
    internal interface LiveCapture {
        /**
         * 等还在落盘的切片都写完。
         * @param cut 先把正在录的这一片收尾(之后的音频录在新的一片上)
         * @param discardLive 收尾时把实时转写里还没出来的丢掉(不出段,也不再发给云端)
         * @return 做成了没有(没切成,或者等落盘超时 = false)
         */
        suspend fun settle(cut: Boolean, discardLive: Boolean): Boolean

        /** 正在录的那一片的采集 id;没在录为 null */
        fun currentCaptureId(): String?

        /** 正在录的那一片的明文临时文件名;没在录(或只留文字)为 null */
        fun currentTmpName(): String?
    }

    @Volatile
    internal var liveCapture: LiveCapture? = null

    /**
     * 忘掉一段之前调:等还在落盘的切片写完;[cut] 时先把正在录的这一片收尾,此刻之前的音频落成库里的切片,之后的录在新的一片上。
     * 做不成也不要紧 —— 落盘时还会再查一次忘掉的时间段,碰到的音频不留;这一步只是让多删的音频尽量少。
     */
    suspend fun settleCapture(cut: Boolean, discardLive: Boolean): Boolean =
        liveCapture?.settle(cut, discardLive) ?: true

    /** 正在录的那一片的采集 id(它的行不能删:后面的话还要挂上去)。 */
    fun currentCaptureId(): String? = liveCapture?.currentCaptureId()

    /** 正在录的那一片的明文临时文件名。 */
    fun currentTmpName(): String? = liveCapture?.currentTmpName()

    /** 仅 Service 内部调用 */
    internal fun updateState(s: RecordingState) {
        _state.value = s
    }

    /** 仅 Service 内部调用 — 推送实时行文本(频繁,~10/s)。 */
    internal fun updateInterim(text: String) {
        _interim.value = text
    }

    /** 仅 Service 内部调用 — 推送语音设时长进度。 */
    internal fun updateVoiceState(s: VoiceState) {
        _voice.value = s
    }

    fun start(context: Context) {
        val intent = Intent(context, RecordingService::class.java).apply {
            action = RecordingService.ACTION_START
        }
        ContextCompat.startForegroundService(context, intent)
    }

    fun stop(context: Context) {
        val intent = Intent(context, RecordingService::class.java).apply {
            action = RecordingService.ACTION_STOP
        }
        // 已经是 FGS,直接 startService 即可
        context.startService(intent)
    }

    /** 暂停录音 [durationMs] 毫秒后自动恢复。叠加:已暂停时再 pause = 累加。 */
    fun pause(context: Context, durationMs: Long) {
        val intent = Intent(context, RecordingService::class.java).apply {
            action = RecordingService.ACTION_PAUSE
            putExtra(RecordingService.EXTRA_PAUSE_DURATION_MS, durationMs)
        }
        context.startService(intent)
    }

    /** 立即恢复(从 Paused 状态) */
    fun resume(context: Context) {
        val intent = Intent(context, RecordingService::class.java).apply {
            action = RecordingService.ACTION_RESUME
        }
        context.startService(intent)
    }

    /**
     * 语音设暂停时长:听一句中/英口令(如"十分钟"/"half an hour")→ 端侧解析 → 绝对设定暂停。
     * 录音态触发会先停录释放麦再听;暂停态直接听(麦已空)。进度见 [voice]。
     */
    fun voicePause(context: Context) {
        val intent = Intent(context, RecordingService::class.java).apply {
            action = RecordingService.ACTION_VOICE_PAUSE
        }
        context.startService(intent)
    }

    /**
     * 减少暂停时长(回退多加的)。仅在 Paused 状态有效。
     * 若剩余 ≤ 5 秒,直接 resume。
     */
    fun reducePause(context: Context, durationMs: Long) {
        val intent = Intent(context, RecordingService::class.java).apply {
            action = RecordingService.ACTION_REDUCE_PAUSE
            putExtra(RecordingService.EXTRA_PAUSE_DURATION_MS, durationMs)
        }
        context.startService(intent)
    }
}
