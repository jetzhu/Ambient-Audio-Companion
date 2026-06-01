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
