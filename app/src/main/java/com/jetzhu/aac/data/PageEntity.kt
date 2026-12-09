package com.jetzhu.aac.data

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 页面(记录模型第 d 层,见 protocol/records.md)。
 *
 * 页面是**跨笔记的视图**:每日摘要、某个人、某个项目……由笔记(c 层)汇总生成,
 * 通过 [RecordLinkEntity] 链接到笔记和其他页面。
 *
 * - [kind] 是开放集合(REC-6):先有 day / person / project,以后加新主题不用改表。
 * - ([kind], [pageKey]) 唯一:同一天 / 同一个人只有一页。写入走
 *   [com.jetzhu.aac.records.RecordStore.savePage](按自然键查重,复用已有 id)。
 */
@Entity(
    tableName = "pages",
    indices = [
        Index(value = ["kind", "pageKey"], unique = true),
        Index("startMs"),
        Index("updatedAt"),
    ]
)
data class PageEntity(
    @PrimaryKey
    val id: String,

    /** 页面类型。已定义值见 [com.jetzhu.aac.records.PageKind] */
    val kind: String,

    /**
     * kind 内唯一的自然键(协议里叫 `key`)。
     * - day:本地日期 "2026-12-07"
     * - person / project:规范化后的名字
     */
    val pageKey: String,

    val title: String,

    /** 正文(Markdown) */
    val body: String,

    /** 页面覆盖的时间段(day 页 = 当天起止;人物/项目页 = 首末次出现)。未知为 null */
    val startMs: Long? = null,

    val endMs: Long? = null,

    /** 生成者(模型 / provider 标识);用户手写为 null */
    val generator: String? = null,
    /** 生成时用的提示词版本(如 "digest-1");见 [NoteEntity.promptVersion] */
    val promptVersion: String? = null,

    /** 临时版本,同步后可被 PC 版替换(同 [NoteEntity.provisional]) */
    val provisional: Boolean = false,

    /** 用户改过。为 true 时,生成器不得覆盖(REC-5) */
    val userEdited: Boolean = false,

    val createdAt: Long,

    val updatedAt: Long,

    /** 墓碑:非 null = 已删除,内容已清空 */
    val deletedAt: Long? = null,

    /** PC 确认持有此版本的时间;见 [NoteEntity.syncedAt] */
    val syncedAt: Long? = null,
)
