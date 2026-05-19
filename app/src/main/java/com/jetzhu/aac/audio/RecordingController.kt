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

    /** 仅 Service 内部调用 */
    internal fun updateState(s: RecordingState) {
        _state.value = s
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
