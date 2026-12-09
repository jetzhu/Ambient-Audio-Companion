package com.jetzhu.aac.data

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation

/**
 * 笔记(记录模型第 c 层,见 protocol/records.md)。
 *
 * 一条笔记 = 一天里**一段连贯的内容**(一次对话、一场会议):标题 + 摘要 + 若干条目
 * ([NoteItemEntity]:人物 / 决定 / 待办 / 关键事实)。由转写(b 层)生成,可随时由转写重建。
 *
 * 关键约定:
 * - **id 是 UUID**(全局唯一),手机与 PC 通用,不用本地自增。
 * - **与转写的链接 = 时间段** [[startMs], [endMs]](绝对 epoch ms)。不引用转写段的本地 id —
 *   时间轴是所有层(将来含照片/视频)共用的锚点。
 * - 写入一律走 [com.jetzhu.aac.records.RecordStore](它负责条目替换、索引、"不覆盖用户修改")。
 *   **不要对本表用 INSERT-REPLACE** — 会触发 note_items 的 CASCADE 把条目删光;用 @Upsert。
 */
@Entity(
    tableName = "notes",
    indices = [
        Index("startMs"),
        Index("endMs"),
        Index("updatedAt"),
    ]
)
data class NoteEntity(
    @PrimaryKey
    val id: String,

    /** 覆盖时间段的开始(绝对 epoch ms) */
    val startMs: Long,

    /** 覆盖时间段的结束(绝对 epoch ms) */
    val endMs: Long,

    val title: String,

    val summary: String,

    /** 主要语言 "zh" / "en" / "mixed";未知为 null */
    val language: String? = null,

    /**
     * 生成这条笔记时,所依据转写的"新鲜度戳":该时间段内转写的最新修改时间(epoch ms)。
     * 之后若该时间段出现 qwenAt > sourceStamp 的转写段 → 笔记已过时,可重新生成(NOTE-7)。
     */
    val sourceStamp: Long,

    /** 生成者(模型 / provider 标识,如 "claude-sonnet-4-6");用户手写为 null */
    val generator: String? = null,
    /** 生成时用的提示词版本(如 "note-1");用户手写为 null。提示词改了以后,靠它认出哪些笔记是旧版写的 */
    val promptVersion: String? = null,

    /** 临时笔记:PC 不可达时手机经远程 LLM 先写的版本,同步后可被 PC 版替换(NOTE-12) */
    val provisional: Boolean = false,

    /** 用户改过。为 true 时,生成器**不得**覆盖(REC-5) */
    val userEdited: Boolean = false,

    val createdAt: Long,

    val updatedAt: Long,

    /** 墓碑:非 null = 已删除。删除时内容被清空,只留 id + 时间供同步传播删除 */
    val deletedAt: Long? = null,

    /** PC 确认持有此版本的时间;null 或 < updatedAt = 尚未同步(同步在后续阶段实现) */
    val syncedAt: Long? = null,
)

/**
 * 笔记条目:人物 / 决定 / 待办 / 关键事实。单独成表,是为了能跨笔记查询
 * ("这周所有待办"、"提到过的人"),以及给待办挂完成状态。
 */
@Entity(
    tableName = "note_items",
    foreignKeys = [
        ForeignKey(
            entity = NoteEntity::class,
            parentColumns = ["id"],
            childColumns = ["noteId"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [
        Index("noteId"),
        Index(value = ["kind", "atMs"]),
    ]
)
data class NoteItemEntity(
    @PrimaryKey
    val id: String,

    val noteId: String,

    /** 条目类型,开放集合。已定义值见 [com.jetzhu.aac.records.NoteItemKind] */
    val kind: String,

    /** 在笔记内的顺序(从 0 起) */
    val position: Int,

    val text: String,

    /** 证据时间(绝对 epoch ms):这句话是什么时候说的。可据此跳到转写 / 音频。未知为 null */
    val atMs: Long? = null,

    /** 待办的负责人(听到的称呼);其他类型为 null */
    val owner: String? = null,

    /** 待办的期限,ISO-8601 日期(能解析出时);否则 null */
    val due: String? = null,

    /** 待办是否已完成(用户状态) */
    val done: Boolean = false,
    /**
     * 条目在这条笔记里的**稳定标识**(REC-5a):重新生成时条目的 [id] 会变,靠它认出"还是那一条",
     * 把用户动过的地方接回去。生成方给的不透明字符串,笔记内唯一;空串 = 加这一列之前的数据。
     */
    @ColumnInfo(defaultValue = "")
    val itemKey: String = "",
    /** 用户动过这一条(勾了完成 / 改了字 / 删掉)。重新生成笔记时,这一条以用户的为准(REC-5a) */
    @ColumnInfo(defaultValue = "0")
    val userEdited: Boolean = false,
    /**
     * 用户把这一条删了。内容已清空,只留 [itemKey]:重新生成时同一条不会再冒出来。
     * 这种行不显示、不进检索、不算条目。
     */
    @ColumnInfo(defaultValue = "0")
    val dismissed: Boolean = false,
)

/** 笔记 + 条目。[sortedItems] 是要显示的条目(不含用户删掉的),按 position 排好序;[items] 是库里的全部行。 */
data class NoteWithItems(
    @Embedded
    val note: NoteEntity,

    @Relation(parentColumn = "id", entityColumn = "noteId")
    val items: List<NoteItemEntity>,
) {
    val sortedItems: List<NoteItemEntity> get() = items.filter { !it.dismissed }.sortedBy { it.position }
}
