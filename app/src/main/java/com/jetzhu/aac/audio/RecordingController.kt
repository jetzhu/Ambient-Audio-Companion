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
}
