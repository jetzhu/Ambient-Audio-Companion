package com.jetzhu.aac.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * "PC 已确认保存"的账本:一行 = 一条采集(recordings.id)。**手机本地状态**,不属于两端共用的记录模型。
 *
 * 手机在删任何东西之前先看这里(STO-2:PC 确认持有之前什么都不删):
 * - [audioConfirmedAt] 非空 → 这段音频 PC 已保存,过了保留期可以从手机删(STO-3a)。
 * - [textConfirmedAt] 非空 → 这段转写 PC 已保存(该时刻的版本)。之后若又被重转
 *   (qwenAt > textConfirmedAt),就得等下一次确认,才允许因空间预算从手机清掉(STO-3)。
 *
 * 写入方是将来的同步代码;PC 归档还没实现,所以现在没有任何代码写它 → 有配对 PC 的手机不会删任何东西。
 * 不加外键:由清理代码在删采集时一并删这行。
 */
@Entity(tableName = "capture_archive")
data class CaptureArchiveEntity(
    @PrimaryKey
    val captureId: String,

    val audioConfirmedAt: Long? = null,

    val textConfirmedAt: Long? = null,
)
