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

    /**
     * 段内音频 RMS(0-1)。<0.02 视作环境噪声/silence,离线重转跳过省 CPU。
     * Scheduler 算 batch 时同步算,写库。null = 旧数据没算过。
     */
    val audioRms: Float? = null,

    /**
     * Qwen 离线重转结果。null = 未重转。
     * UI 优先显示这个(若存在),回退到 [text](Whisper 原始输出)。
     */
    val qwenText: String? = null,

    /** Qwen 重转完成时间(epoch ms),null = 未重转 */
    val qwenAt: Long? = null,

    /**
     * 非英文标记。true = 实时 Whisper 探测到这段不是英文(主工作语言),
     * 没用英文 prior 硬转(会出乱码),只存了个占位 marker(text 为空),
     * 等 Qwen 离线用原生语言转。[language] 记探测到的语言码。
     * null/false = 正常英文段(或旧数据)。Reprocessor 优先处理 needsQwen 段。
     */
    val needsQwen: Boolean? = null,
    /**
     * [text] 是哪个引擎转的(REC-10):"sherpa" / "google-ondevice" / "cloud-live"。
     * 它的时间就是这句话说出来的时间(实时转写,边录边写)。null = 加这一列之前的数据。
     */
    val engine: String? = null,
    /**
     * [qwenText] 是哪条路重转的(REC-10):"qwen-local"(端侧)/ "cloud-chain"(云端)/ "pc/<引擎名>"(自己的电脑,
     * 比如 "pc/sensevoice-small";老数据里是 "pc-only");
     * 时间在 [qwenAt]。列名里的 qwen 是历史叫法,指"高质量重转的那一版"。null = 没重转过,或加这一列之前的数据。
     */
    val qwenEngine: String? = null,
)
