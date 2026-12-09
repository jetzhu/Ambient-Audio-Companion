package com.jetzhu.aac.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 一段录音(对应一个加密文件)。
 *
 * v0.1 切片策略:每 15 分钟一片,或用户手动停止时收尾。
 * 一次"录音会话"会产生多个 RecordingEntity。
 *
 * Step 3 接入 STT 后:
 * - transcribedAt 置为完成时间
 * - 转写片段写入 TranscriptSegmentEntity(另一张表),通过 id 关联
 */
@Entity(
    tableName = "recordings",
    indices = [
        Index("startTime"),
        Index("transcribedAt"),
    ]
)
data class RecordingEntity(
    @PrimaryKey
    val id: String,

    /** 开始时间(epoch ms,本地时区) */
    val startTime: Long,

    /** 结束时间(epoch ms) */
    val endTime: Long,

    /** 时长(ms),= endTime - startTime */
    val durationMs: Long,

    /**
     * 加密文件路径(相对 app filesDir 的路径,例如 "recordings/<uuid>.opus.enc")。
     * 不存绝对路径,便于备份/迁移。
     */
    val filePath: String,

    /** 加密文件字节数 */
    val fileSizeBytes: Long,

    /** 采样率(Hz)*/
    val sampleRate: Int,

    /** 编码比特率(bps)*/
    val bitrateBps: Int,

    /** 转写完成时间(epoch ms),null 表示尚未转写 */
    val transcribedAt: Long? = null,
    /**
     * 录这一段时手机所在的时区(IANA 名字,如 "Asia/Shanghai";REC-11)。
     * "这段话算哪一天"按它算([com.jetzhu.aac.records.DayClock]):出差跨了时区,旧录音仍归在当时当地的那一天。
     * null = 加这一列之前录的,按手机现在的时区算。
     */
    val timeZone: String? = null,
)
