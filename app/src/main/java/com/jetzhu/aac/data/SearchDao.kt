package com.jetzhu.aac.data

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction

/** 一次 FTS 命中:定位信息 + matchinfo 原始字节(打分在 Kotlin 侧做,见 SearchText.score)。 */
class FtsHit(
    val docId: Long,
    val kind: String,
    val refId: String,
    val timeMs: Long,
    /** `matchinfo(search_fts, 'pcnx')` 的 BLOB:本机字节序的 32 位无符号整数数组 */
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB)
    val info: ByteArray,
)

/** 喂给索引器的转写段:id + 最佳文本 + 绝对时间。 */
data class SegmentForIndex(
    val id: Long,
    /** 高质量重转文本优先,否则实时文本;可能为空(占位段) */
    val text: String,
    val timeMs: Long,
    val qwenAt: Long?,
)

/** 取回命中的转写段原文用。 */
data class SegmentText(
    val id: Long,
    val text: String,
    val timeMs: Long,
    val endMs: Long,
)

/**
 * 检索索引访问(search_docs + search_fts + store_meta)。
 *
 * 抽象类而不是接口:[upsertDoc] / [deleteDoc] 要在一个事务里同时动两张表。
 */
@Dao
abstract class SearchDao {

    // ---- 文档表 ----

    @Insert
    protected abstract suspend fun insertDoc(doc: SearchDocEntity): Long

    @Query("SELECT docId FROM search_docs WHERE kind = :kind AND refId = :refId")
    protected abstract suspend fun findDocId(kind: String, refId: String): Long?

    @Query("UPDATE search_docs SET timeMs = :timeMs WHERE docId = :docId")
    protected abstract suspend fun updateDocTime(docId: Long, timeMs: Long)

    @Query("DELETE FROM search_docs WHERE docId = :docId")
    protected abstract suspend fun deleteDocRow(docId: Long)

    // ---- FTS 表 ----

    @Query("INSERT INTO search_fts(rowid, body) VALUES (:docId, :body)")
    protected abstract suspend fun insertFts(docId: Long, body: String)

    @Query("DELETE FROM search_fts WHERE rowid = :docId")
    protected abstract suspend fun deleteFts(docId: Long)

    /**
     * 写入 / 更新一条记录的索引。[body] 必须是 SearchText.toIndexText 处理后的 token 串。
     * body 为空 → 等同删除(空文档不进索引)。
     */
    @Transaction
    open suspend fun upsertDoc(kind: String, refId: String, timeMs: Long, body: String) {
        val existing = findDocId(kind, refId)
        if (body.isBlank()) {
            if (existing != null) {
                deleteFts(existing)
                deleteDocRow(existing)
            }
            return
        }
        if (existing != null) {
            deleteFts(existing)
            updateDocTime(existing, timeMs)
            insertFts(existing, body)
        } else {
            val docId = insertDoc(SearchDocEntity(kind = kind, refId = refId, timeMs = timeMs))
            insertFts(docId, body)
        }
    }

    @Transaction
    open suspend fun deleteDoc(kind: String, refId: String) {
        val existing = findDocId(kind, refId) ?: return
        deleteFts(existing)
        deleteDocRow(existing)
    }

    /** 删掉 refId 以 [prefix] 开头的某类条目(一条笔记的全部条目:prefix = "笔记id/")。返回删掉的条数。 */
    @Transaction
    open suspend fun deleteDocsWithRefPrefix(kind: String, prefix: String): Int {
        val docIds = listDocIdsWithRefPrefix(kind, prefix)
        for (docId in docIds) {
            deleteFts(docId)
            deleteDocRow(docId)
        }
        return docIds.size
    }

    // substr 而不是 LIKE:refId 里可能有 LIKE 的通配符 "_"
    @Query("SELECT docId FROM search_docs WHERE kind = :kind AND substr(refId, 1, length(:prefix)) = :prefix")
    protected abstract suspend fun listDocIdsWithRefPrefix(kind: String, prefix: String): List<Long>

    /** 清掉源记录已不存在的转写段索引(录音被删后 CASCADE 掉的段)。返回清掉的条数。 */
    @Transaction
    open suspend fun pruneOrphanSegments(segmentKind: String): Int {
        val orphans = listOrphanSegmentDocIds(segmentKind)
        for (docId in orphans) {
            deleteFts(docId)
            deleteDocRow(docId)
        }
        return orphans.size
    }

    @Query(
        """
        SELECT docId FROM search_docs
        WHERE kind = :segmentKind
          AND CAST(refId AS INTEGER) NOT IN (SELECT id FROM transcript_segments)
        """
    )
    protected abstract suspend fun listOrphanSegmentDocIds(segmentKind: String): List<Long>

    /** 删掉某条采集的全部转写段的索引条目(在删采集之前调用)。返回删掉的条数。 */
    @Transaction
    open suspend fun deleteSegmentDocsOfRecording(segmentKind: String, recordingId: String): Int {
        val docIds = listSegmentDocIdsOfRecording(segmentKind, recordingId)
        for (docId in docIds) {
            deleteFts(docId)
            deleteDocRow(docId)
        }
        return docIds.size
    }

    @Query(
        """
        SELECT docId FROM search_docs
        WHERE kind = :segmentKind
          AND refId IN (SELECT CAST(id AS TEXT) FROM transcript_segments WHERE recordingId = :recordingId)
        """
    )
    protected abstract suspend fun listSegmentDocIdsOfRecording(segmentKind: String, recordingId: String): List<Long>

    /**
     * 删掉一段时间里的全部转写段的索引条目(忘掉一段时,在删转写段之前调用)。返回删掉的条数。
     * "落在这段时间里"的条件和 [ForgetDao] 的一致。
     */
    @Transaction
    open suspend fun deleteSegmentDocsBetween(segmentKind: String, startMs: Long, endMs: Long): Int {
        val docIds = listSegmentDocIdsBetween(segmentKind, startMs, endMs)
        for (docId in docIds) {
            deleteFts(docId)
            deleteDocRow(docId)
        }
        return docIds.size
    }

    @Query(
        """
        SELECT docId FROM search_docs
        WHERE kind = :segmentKind
          AND refId IN (
            SELECT CAST(ts.id AS TEXT) FROM transcript_segments ts
            JOIN recordings r ON r.id = ts.recordingId
            WHERE (r.startTime + ts.startMs) < :endMs
              AND MAX(r.startTime + ts.endMs, r.startTime + ts.startMs + 1) > :startMs
          )
        """
    )
    protected abstract suspend fun listSegmentDocIdsBetween(segmentKind: String, startMs: Long, endMs: Long): List<Long>

    /** 整个索引清空(重建前)。 */
    @Transaction
    open suspend fun clearIndex() {
        clearFts()
        clearDocs()
    }

    @Query("DELETE FROM search_fts")
    protected abstract suspend fun clearFts()

    @Query("DELETE FROM search_docs")
    protected abstract suspend fun clearDocs()

    @Query("SELECT COUNT(*) FROM search_docs")
    abstract suspend fun docCount(): Int

    @Query("SELECT COUNT(*) FROM search_docs WHERE kind = :kind")
    abstract suspend fun docCountOfKind(kind: String): Int

    // ---- 查询 ----

    /**
     * 全文检索。[match] 是 SearchText.toMatchQuery 生成的 FTS 表达式(**不要**直接传用户输入)。
     * 取时间范围内、指定类型的命中,新的在前,最多 [cap] 条;打分排序在 Kotlin 侧。
     */
    @Query(
        """
        SELECT d.docId AS docId, d.kind AS kind, d.refId AS refId, d.timeMs AS timeMs,
               matchinfo(search_fts, 'pcnx') AS info
        FROM search_fts
        JOIN search_docs d ON d.docId = search_fts.rowid
        WHERE search_fts MATCH :match
          AND d.timeMs BETWEEN :fromMs AND :toMs
          AND d.kind IN (:kinds)
        ORDER BY d.timeMs DESC
        LIMIT :cap
        """
    )
    abstract suspend fun match(
        match: String,
        fromMs: Long,
        toMs: Long,
        kinds: List<String>,
        cap: Int,
    ): List<FtsHit>

    // ---- 转写段:喂索引 + 取原文 ----

    /** id 大于游标的转写段(新段),按 id 正序。 */
    @Query(
        """
        SELECT ts.id AS id,
               COALESCE(NULLIF(ts.qwenText, ''), ts.text) AS text,
               (r.startTime + ts.startMs) AS timeMs,
               ts.qwenAt AS qwenAt
        FROM transcript_segments ts
        JOIN recordings r ON ts.recordingId = r.id
        WHERE ts.id > :afterId
        ORDER BY ts.id ASC
        LIMIT :limit
        """
    )
    abstract suspend fun segmentsAfterId(afterId: Long, limit: Int): List<SegmentForIndex>

    /**
     * 游标之后被重转过的转写段(文本变了,要重建索引)。按 (qwenAt, id) 正序翻页 —
     * 同一毫秒可能有多段,所以游标是一对值。
     */
    @Query(
        """
        SELECT ts.id AS id,
               COALESCE(NULLIF(ts.qwenText, ''), ts.text) AS text,
               (r.startTime + ts.startMs) AS timeMs,
               ts.qwenAt AS qwenAt
        FROM transcript_segments ts
        JOIN recordings r ON ts.recordingId = r.id
        WHERE ts.qwenAt IS NOT NULL
          AND (ts.qwenAt > :afterAt OR (ts.qwenAt = :afterAt AND ts.id > :afterId))
        ORDER BY ts.qwenAt ASC, ts.id ASC
        LIMIT :limit
        """
    )
    abstract suspend fun segmentsRetranscribedAfter(afterAt: Long, afterId: Long, limit: Int): List<SegmentForIndex>

    @Query(
        """
        SELECT ts.id AS id,
               COALESCE(NULLIF(ts.qwenText, ''), ts.text) AS text,
               (r.startTime + ts.startMs) AS timeMs,
               (r.startTime + ts.endMs) AS endMs
        FROM transcript_segments ts
        JOIN recordings r ON ts.recordingId = r.id
        WHERE ts.id IN (:ids)
        """
    )
    abstract suspend fun segmentTexts(ids: List<Long>): List<SegmentText>

    // ---- 存储层状态(键值) ----

    @Query("SELECT value FROM store_meta WHERE name = :name")
    abstract suspend fun getMeta(name: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun putMeta(entry: StoreMetaEntity)

    @Query("DELETE FROM store_meta WHERE name LIKE :prefix || '%'")
    abstract suspend fun deleteMetaWithPrefix(prefix: String)

    @Query("DELETE FROM store_meta WHERE name = :name")
    abstract suspend fun deleteMeta(name: String)

    /** 名字以 [prefix] 开头的键,按名字正序。 */
    @Query("SELECT name FROM store_meta WHERE name LIKE :prefix || '%' ORDER BY name ASC LIMIT :limit")
    abstract suspend fun listMetaNames(prefix: String, limit: Int): List<String>
}
