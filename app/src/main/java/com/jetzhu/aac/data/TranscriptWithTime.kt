package com.jetzhu.aac.data

/**
 * UI 时间线展示用 — 把 transcript_segments 和 recordings 表 join 出来,
 * 提供绝对时间(epoch ms)+ 文本,无需 UI 层自己算。
 *
 * 字段名必须和 Dao 里 SELECT alias 一致(Room 自动映射)。
 */
data class TranscriptWithTime(
    val id: Long,
    val text: String,
    /** 录音真实绝对时间 = recordings.startTime + segments.startMs */
    val absoluteStartMs: Long,
    /** 片段时长(ms),= segments.endMs - segments.startMs */
    val durationMs: Long,
    val language: String?,
    val recordingId: String,
    /** Qwen 离线重转结果。null = 未重转。UI 优先显示这个 + ✨ 标记。 */
    val qwenText: String? = null,
    /** Qwen 重转完成时间(epoch ms),null = 未重转 */
    val qwenAt: Long? = null,
    /** 非英文待 Qwen 标记。true 且 qwenText 为空 → UI 显示占位 marker。 */
    val needsQwen: Boolean? = null,
)
