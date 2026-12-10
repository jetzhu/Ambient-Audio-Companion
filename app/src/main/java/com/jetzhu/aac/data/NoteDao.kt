package com.jetzhu.aac.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * 笔记表访问。业务规则(不覆盖用户修改、条目替换、建索引)在
 * [com.jetzhu.aac.records.RecordStore];这里只是 SQL。
 */
@Dao
interface NoteDao {

    /** 用 @Upsert 而不是 INSERT-REPLACE:REPLACE 会先删旧行,触发 note_items 的 CASCADE。 */
    @Upsert
    suspend fun upsert(note: NoteEntity)

    /** 含墓碑。判断"是否存在 / 是否被用户改过"用。 */
    @Query("SELECT * FROM notes WHERE id = :id")
    suspend fun getById(id: String): NoteEntity?

    @Transaction
    @Query("SELECT * FROM notes WHERE id = :id AND deletedAt IS NULL")
    suspend fun getWithItems(id: String): NoteWithItems?

    @Transaction
    @Query("SELECT * FROM notes WHERE id IN (:ids) AND deletedAt IS NULL")
    suspend fun listWithItemsByIds(ids: List<String>): List<NoteWithItems>

    /** 与 [startMs, endMs] 有交集的笔记,按时间正序。 */
    @Transaction
    @Query(
        """
        SELECT * FROM notes
        WHERE deletedAt IS NULL AND startMs <= :endMs AND endMs >= :startMs
        ORDER BY startMs ASC
        """
    )
    suspend fun listOverlapping(startMs: Long, endMs: Long): List<NoteWithItems>

    @Transaction
    @Query(
        """
        SELECT * FROM notes
        WHERE deletedAt IS NULL AND startMs <= :endMs AND endMs >= :startMs
        ORDER BY startMs ASC
        """
    )
    fun observeOverlapping(startMs: Long, endMs: Long): Flow<List<NoteWithItems>>

    /**
     * 时间段和 ([startMs], [endMs]) 真的有重叠的笔记,**含墓碑**。只是首尾相接的不算。
     * 生成器写一段的笔记之前用它:和用户改过 / 删过的笔记撞上就不写,和以前生成的撞上就换掉(NOTE-2a)。
     */
    @Query("SELECT * FROM notes WHERE startMs < :endMs AND endMs > :startMs ORDER BY startMs ASC")
    suspend fun listOverlappingAll(startMs: Long, endMs: Long): List<NoteEntity>

    /** 一条笔记在库里的全部条目行(含用户删掉后留下的标记行)。 */
    @Query("SELECT * FROM note_items WHERE noteId = :noteId ORDER BY position ASC")
    suspend fun listItems(noteId: String): List<NoteItemEntity>

    @Query("SELECT * FROM note_items WHERE id = :itemId")
    suspend fun getItem(itemId: String): NoteItemEntity?

    /** 按 id 取条目(检索命中回源用);笔记已删(墓碑)或条目被用户删掉的不返回。 */
    @Query(
        """
        SELECT i.* FROM note_items i
        JOIN notes n ON n.id = i.noteId
        WHERE i.id IN (:ids) AND n.deletedAt IS NULL AND i.dismissed = 0
        """
    )
    suspend fun listLiveItemsByIds(ids: List<String>): List<NoteItemEntity>

    /** 真删一条笔记(条目随外键 CASCADE)。只用于"被新生成的一版换掉";用户删除走墓碑([tombstone])。 */
    @Query("DELETE FROM notes WHERE id = :id")
    suspend fun deleteRow(id: String)

    @Insert
    suspend fun insertItems(items: List<NoteItemEntity>)

    @Query("DELETE FROM note_items WHERE noteId = :noteId")
    suspend fun deleteItems(noteId: String)

    /**
     * 跨笔记按类型取条目("这周所有待办")。条目没有自己的证据时间时,用所属笔记的开始时间。
     */
    @Query(
        """
        SELECT i.* FROM note_items i
        JOIN notes n ON n.id = i.noteId
        WHERE n.deletedAt IS NULL
          AND i.dismissed = 0
          AND i.kind = :kind
          AND COALESCE(i.atMs, n.startMs) BETWEEN :startMs AND :endMs
        ORDER BY COALESCE(i.atMs, n.startMs) ASC, i.position ASC
        """
    )
    suspend fun listItemsByKind(kind: String, startMs: Long, endMs: Long): List<NoteItemEntity>

    /** 勾 / 取消待办。这一条从此算用户动过(REC-5a)。 */
    @Query("UPDATE note_items SET done = :done, userEdited = 1 WHERE id = :itemId")
    suspend fun setItemDone(itemId: String, done: Boolean)

    /** 用户改了这一条的字。 */
    @Query("UPDATE note_items SET text = :text, userEdited = 1 WHERE id = :itemId")
    suspend fun setItemText(itemId: String, text: String)

    /** 用户删掉这一条:清空内容,留下标记行(itemKey 还在,重新生成时同一条不再出现)。 */
    @Query("UPDATE note_items SET dismissed = 1, userEdited = 1, text = '', owner = NULL, due = NULL, done = 0 WHERE id = :itemId")
    suspend fun dismissItem(itemId: String)

    /**
     * 条目有改动时更新所属笔记的时间(同步靠 updatedAt 发现变化)。
     * **不**把整条笔记标成用户改过:被保护的只是那一条,笔记其余部分还可以重新生成(REC-5a)。
     */
    @Query("UPDATE notes SET updatedAt = :at WHERE id = (SELECT noteId FROM note_items WHERE id = :itemId)")
    suspend fun touchByItem(itemId: String, at: Long)

    /** 墓碑化:清空内容,只留 id + 时间(条目另行删除)。 */
    @Query("UPDATE notes SET title = '', summary = '', deletedAt = :at, updatedAt = :at WHERE id = :id")
    suspend fun tombstone(id: String, at: Long)

    @Query("SELECT * FROM notes WHERE deletedAt IS NULL ORDER BY startMs ASC LIMIT :limit OFFSET :offset")
    suspend fun page(limit: Int, offset: Int): List<NoteEntity>

    @Query("SELECT COUNT(*) FROM notes WHERE deletedAt IS NULL")
    suspend fun count(): Int
}
