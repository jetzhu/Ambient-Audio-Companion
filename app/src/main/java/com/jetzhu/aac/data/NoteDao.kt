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
          AND i.kind = :kind
          AND COALESCE(i.atMs, n.startMs) BETWEEN :startMs AND :endMs
        ORDER BY COALESCE(i.atMs, n.startMs) ASC, i.position ASC
        """
    )
    suspend fun listItemsByKind(kind: String, startMs: Long, endMs: Long): List<NoteItemEntity>

    @Query("UPDATE note_items SET done = :done WHERE id = :itemId")
    suspend fun setItemDone(itemId: String, done: Boolean)

    /** 把条目的改动记到笔记上:标记用户改过 + 更新时间(同步靠 updatedAt 发现变化)。 */
    @Query("UPDATE notes SET userEdited = 1, updatedAt = :at WHERE id = (SELECT noteId FROM note_items WHERE id = :itemId)")
    suspend fun touchByItem(itemId: String, at: Long)

    /** 墓碑化:清空内容,只留 id + 时间(条目另行删除)。 */
    @Query("UPDATE notes SET title = '', summary = '', deletedAt = :at, updatedAt = :at WHERE id = :id")
    suspend fun tombstone(id: String, at: Long)

    @Query("SELECT * FROM notes WHERE deletedAt IS NULL ORDER BY startMs ASC LIMIT :limit OFFSET :offset")
    suspend fun page(limit: Int, offset: Int): List<NoteEntity>

    @Query("SELECT COUNT(*) FROM notes WHERE deletedAt IS NULL")
    suspend fun count(): Int
}
