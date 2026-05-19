package com.jetzhu.aac.audio

/**
 * 录音状态,UI 通过 [RecordingController.state] 观察。
 */
sealed interface RecordingState {

    /** 未在录音 */
    data object Idle : RecordingState

    /**
     * 正在录音。
     * @param sessionStartMs 本次会话开始时间(epoch ms)
     * @param currentSliceStartMs 当前切片开始时间
     * @param completedSlices 本次会话已经收尾入库的切片数
     */
    data class Recording(
        val sessionStartMs: Long,
        val currentSliceStartMs: Long,
        val completedSlices: Int,
    ) : RecordingState

    /**
     * 暂停中 — Service 保持 foreground,不录音,到 [resumeAtMs] 自动恢复。
     */
    data class Paused(
        val sessionStartMs: Long,
        val completedSlices: Int,
        val resumeAtMs: Long,
    ) : RecordingState

    /** 录音出错(权限/资源/编码器不支持) */
    data class Error(val message: String) : RecordingState
}
