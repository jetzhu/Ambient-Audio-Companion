package com.jetzhu.aac.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Query
import androidx.room.Upsert

/**
 * 写笔记的记账(只在手机上,不属于 protocol/records.md 的契约,不同步)。
 *
 * 一段转写(见 [com.jetzhu.aac.notes.Sectioner])写出了笔记,笔记本身就是记录,这里不留行。
 * 这里只记**没有笔记的两种情况**,免得每一轮都重新去问模型:
 * - [OUTCOME_EMPTY]:模型看过了,认为没有值得记的内容(闲聊、电视声、只言片语)。
 * - [OUTCOME_FAILED]:调用失败或者回来的东西看不懂。隔一阵再试([attempts] 越多隔得越久)。
 *
 * 主键是这一段的时间范围 —— 和笔记认段的办法一样(笔记 → 转写的链接就是时间段)。
 */
@Entity(tableName = "note_sections", primaryKeys = ["startMs", "endMs"])
data class NoteSectionEntity(
    val startMs: Long,
    val endMs: Long,
    val outcome: String,
    /** 当时这一段转写的新鲜度(同 [NoteEntity.sourceStamp]):之后重转出了更好的文字,[OUTCOME_EMPTY] 的结论要重来 */
    val sourceStamp: Long,
    val promptVersion: String?,
    /** 连着失败了几次 */
    val attempts: Int,
    val triedAt: Long,
    /** 失败原因(给日志和界面看,不含转写内容) */
    val detail: String? = null,
) {
    companion object {
        const val OUTCOME_EMPTY = "empty"
        const val OUTCOME_FAILED = "failed"
    }
}

@Dao
interface NoteSectionDao {
    @Upsert
    suspend fun upsert(row: NoteSectionEntity)

    @Query("SELECT * FROM note_sections WHERE startMs >= :startMs AND startMs < :endMs")
    suspend fun listBetween(startMs: Long, endMs: Long): List<NoteSectionEntity>

    @Query("DELETE FROM note_sections WHERE startMs = :startMs AND endMs = :endMs")
    suspend fun delete(startMs: Long, endMs: Long)

    /** 文字被清理掉的那段时间里的记账行也清掉。 */
    @Query("DELETE FROM note_sections WHERE endMs <= :through")
    suspend fun deleteThrough(through: Long): Int
}
