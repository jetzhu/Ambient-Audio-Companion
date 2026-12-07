package com.jetzhu.aac.data

import androidx.room.Entity
import androidx.room.Index

/**
 * 记录之间的链接(有向边)。四层记录靠它连成图(REC-1):
 * 每日摘要页 → 笔记、笔记 → 人物页、项目页 → 相关页……
 *
 * - 端点 = (kind, id)。kind 见 [com.jetzhu.aac.records.RecordKind],不假设是音频(REC-7)。
 * - 主键 = 整条边,重复插入自然幂等。
 * - 笔记 → 转写**不走这张表**:用笔记自己的时间段(见 [NoteEntity])。
 */
@Entity(
    tableName = "record_links",
    primaryKeys = ["fromKind", "fromId", "relation", "toKind", "toId"],
    indices = [
        Index(value = ["toKind", "toId"]),
    ]
)
data class RecordLinkEntity(
    val fromKind: String,
    val fromId: String,

    /** 关系,开放集合。已定义值见 [com.jetzhu.aac.records.LinkRelation] */
    val relation: String,

    val toKind: String,
    val toId: String,

    val createdAt: Long,
)
