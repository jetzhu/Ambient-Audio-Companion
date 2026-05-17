package com.jetzhu.aac.data

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 一个转写片段(Whisper 输出的一段连续语音对应一行)。
 * 一条 RecordingEntity 通常对应多条 TranscriptSegmentEntity。
 *
 * 时间戳设计:[startMs] / [endMs] 是**相对所属录音切片开头**的时间,
 * 要拿绝对时间用 `recording.startTime + segment.startMs`。
 */
@Entity(
    tableName = "transcript_segments",
    foreignKeys = [
        ForeignKey(
            entity = RecordingEntity::class,
            parentColumns = ["id"],
            childColumns = ["recordingId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [
        Index("recordingId"),
        Index("startMs"),
    ]
)
data class TranscriptSegmentEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    /** 所属录音 ID(FK → RecordingEntity.id) */
    val recordingId: String,

    /** 转写文本 */
    val text: String,

    /** 相对录音开始的起始时间(ms) */
    val startMs: Long,

    /** 相对录音开始的结束时间(ms) */
    val endMs: Long,

    /** 置信度 0.0-1.0;Whisper 默认不输出,留 0 */
    val confidence: Float = 0f,

    /** 检测到的语言(ISO 639-1),Whisper auto-detect */
    val language: String? = null,

    /** 说话人 ID;v0.1 暂不支持(Step 5+ 才考虑) */
    val speakerId: String? = null,
)
