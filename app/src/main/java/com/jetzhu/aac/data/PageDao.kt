package com.jetzhu.aac.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** 页面表访问。写入规则在 [com.jetzhu.aac.records.RecordStore]。 */
@Dao
interface PageDao {

    /**
     * 按主键 upsert。**注意**:(kind, pageKey) 另有唯一索引 — 换了 id 写同一个自然键会冲突,
     * 所以调用方必须先 [getByKey] 复用已有 id(RecordStore.savePage 已处理)。
     */
    @Upsert
    suspend fun upsert(page: PageEntity)

    /** 含墓碑。 */
    @Query("SELECT * FROM pages WHERE id = :id")
    suspend fun getById(id: String): PageEntity?

    /** 含墓碑(自然键被墓碑占着时,重建页面要复用它的 id)。 */
    @Query("SELECT * FROM pages WHERE kind = :kind AND pageKey = :pageKey")
    suspend fun getByKey(kind: String, pageKey: String): PageEntity?

    @Query("SELECT * FROM pages WHERE id IN (:ids) AND deletedAt IS NULL")
    suspend fun listByIds(ids: List<String>): List<PageEntity>

    /** 某类页面,新的在前(有时间段的按时间段,否则按更新时间)。 */
    @Query(
        """
        SELECT * FROM pages
        WHERE kind = :kind AND deletedAt IS NULL
        ORDER BY COALESCE(startMs, updatedAt) DESC
        LIMIT :limit
        """
    )
    suspend fun listByKind(kind: String, limit: Int = 200): List<PageEntity>

    @Query(
        """
        SELECT * FROM pages
        WHERE kind = :kind AND deletedAt IS NULL
        ORDER BY COALESCE(startMs, updatedAt) DESC
        LIMIT :limit
        """
    )
    fun observeByKind(kind: String, limit: Int = 200): Flow<List<PageEntity>>

    /** 真删一个页面。只用于"它引用的内容被忘掉了,要重写";用户删除走墓碑([tombstone])。 */
    @Query("DELETE FROM pages WHERE id = :id")
    suspend fun deleteRow(id: String)

    /** 墓碑化:清空内容,保留 id 和自然键。 */
    @Query("UPDATE pages SET title = '', body = '', deletedAt = :at, updatedAt = :at WHERE id = :id")
    suspend fun tombstone(id: String, at: Long)

    @Query("SELECT * FROM pages WHERE deletedAt IS NULL ORDER BY createdAt ASC LIMIT :limit OFFSET :offset")
    suspend fun page(limit: Int, offset: Int): List<PageEntity>

    @Query("SELECT COUNT(*) FROM pages WHERE deletedAt IS NULL")
    suspend fun count(): Int
}
