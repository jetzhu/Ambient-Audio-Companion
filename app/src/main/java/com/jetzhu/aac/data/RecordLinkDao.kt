package com.jetzhu.aac.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/** 记录间链接的访问。端点 = (kind, id),见 [RecordLinkEntity]。 */
@Dao
interface RecordLinkDao {

    /** 主键是整条边 → 重复插入直接忽略(幂等)。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(link: RecordLinkEntity)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(links: List<RecordLinkEntity>)

    @Query(
        """
        DELETE FROM record_links
        WHERE fromKind = :fromKind AND fromId = :fromId AND relation = :relation
          AND toKind = :toKind AND toId = :toId
        """
    )
    suspend fun delete(fromKind: String, fromId: String, relation: String, toKind: String, toId: String)

    /** 从某记录出发的所有边。 */
    @Query("SELECT * FROM record_links WHERE fromKind = :kind AND fromId = :id ORDER BY createdAt ASC")
    suspend fun linksFrom(kind: String, id: String): List<RecordLinkEntity>

    /** 指向某记录的所有边(反向链接:"哪些页面引用了这条笔记")。 */
    @Query("SELECT * FROM record_links WHERE toKind = :kind AND toId = :id ORDER BY createdAt ASC")
    suspend fun linksTo(kind: String, id: String): List<RecordLinkEntity>

    /** 删掉某记录某种关系的全部出边(重新生成一页时先清旧链接)。 */
    @Query("DELETE FROM record_links WHERE fromKind = :kind AND fromId = :id AND relation = :relation")
    suspend fun deleteFrom(kind: String, id: String, relation: String)

    /** 删掉与某记录有关的全部边(记录被删除时)。 */
    @Query(
        """
        DELETE FROM record_links
        WHERE (fromKind = :kind AND fromId = :id) OR (toKind = :kind AND toId = :id)
        """
    )
    suspend fun deleteAllFor(kind: String, id: String)
}
