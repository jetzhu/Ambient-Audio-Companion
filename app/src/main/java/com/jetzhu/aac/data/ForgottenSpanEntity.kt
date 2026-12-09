package com.jetzhu.aac.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * 用户要求忘掉的一段时间(FGT-1;protocol/records.md §5a)。
 *
 * 这一行就是"忘掉了"的记号,**只有时间,没有任何内容**。它有三个用处:
 * - 挡住重新生成:落在 [[startMs], [endMs]) 里的转写段不再写入,和它有重叠的笔记生成器不写;
 * - 让删除能传到电脑(FGT-2,随构建顺序第 4 步做):电脑照同一段时间删;
 * - 让用户看得到哪些时间被忘掉了。
 *
 * 区间是**半开**的:含开始那一毫秒,不含结束那一毫秒。写入和删除的规则在
 * [com.jetzhu.aac.records.Forgetter];不要直接用 DAO 往里写。
 */
@Entity(
    tableName = "forgotten_spans",
    indices = [
        Index("startMs"),
        Index("endMs"),
    ]
)
data class ForgottenSpanEntity(
    /** UUID,两端通用 */
    @PrimaryKey
    val id: String,

    /** 这一段的开始(绝对 epoch ms,含) */
    val startMs: Long,

    /** 这一段的结束(绝对 epoch ms,不含) */
    val endMs: Long,

    /** 用户是什么时候要求忘掉的 */
    val createdAt: Long,

    /**
     * 手机上这一段清干净了的时间。文字(转写、笔记、页面、索引)和这一行在同一个事务里删,所以这一行在 = 文字已经没了;
     * 这里记的是**音频文件**也都删掉了。null = 还有文件没删掉(删的时候出错、或者中途被杀),下次再试。
     * 只在手机上有意义,不同步。
     */
    val appliedAt: Long? = null,

    /** 电脑确认它那边也删了的时间(FGT-2);null = 还没有。现在没有代码写它(电脑端还不存东西) */
    val syncedAt: Long? = null,
)

/** 和某一段时间有交集、音频文件还在的采集。 */
data class CaptureAudio(
    val id: String,
    val startTime: Long,
    val endTime: Long,
    val filePath: String,
    val fileSizeBytes: Long,
)

/** 一句转写在什么时候、录的时候手机在哪个时区(算"哪一天"用)。 */
data class SegmentMoment(val atMs: Long, val timeZone: String?)

/**
 * 忘掉一段用的查询。规则在 [com.jetzhu.aac.records.Forgetter],这里只是 SQL。
 *
 * 一句转写 [a, b] 算不算落在 [S, E) 里:`a < E 并且 max(b, a + 1) > S`
 * —— 开始在这一段里的算;开始得早、但说到这一段里面去了的也算;正好在 E 开始的不算。
 * 下面几条查询用的是同一个条件,改一处要改全部(还有 [ForgetDao.overlaps],录音服务用它挡迟到的转写段)。
 */
@Dao
interface ForgetDao {

    // ---- 记号 ----

    @Insert
    suspend fun insert(span: ForgottenSpanEntity)

    @Query("SELECT * FROM forgotten_spans WHERE id = :id")
    suspend fun getById(id: String): ForgottenSpanEntity?

    @Query("SELECT * FROM forgotten_spans ORDER BY startMs ASC, createdAt ASC")
    suspend fun listAll(): List<ForgottenSpanEntity>

    /** 和 [[startMs], [endMs]) 真有重叠的记号(首尾相接的不算),按开始时间正序。 */
    @Query("SELECT * FROM forgotten_spans WHERE startMs < :endMs AND endMs > :startMs ORDER BY startMs ASC, createdAt ASC")
    suspend fun listOverlapping(startMs: Long, endMs: Long): List<ForgottenSpanEntity>

    @Query("SELECT * FROM forgotten_spans WHERE startMs < :endMs AND endMs > :startMs ORDER BY startMs ASC, createdAt ASC")
    fun observeOverlapping(startMs: Long, endMs: Long): Flow<List<ForgottenSpanEntity>>

    /** [[startMs], [endMs]) 和任何一段忘掉的时间有没有重叠。 */
    @Query("SELECT EXISTS(SELECT 1 FROM forgotten_spans WHERE startMs < :endMs AND endMs > :startMs)")
    suspend fun overlaps(startMs: Long, endMs: Long): Boolean

    @Query("SELECT COUNT(*) FROM forgotten_spans")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM forgotten_spans")
    fun observeCount(): Flow<Int>

    /** 音频还没删干净的记号。 */
    @Query("SELECT * FROM forgotten_spans WHERE appliedAt IS NULL ORDER BY createdAt ASC")
    suspend fun listUnapplied(): List<ForgottenSpanEntity>

    @Query("UPDATE forgotten_spans SET appliedAt = :at WHERE id = :id")
    suspend fun markApplied(id: String, at: Long)

    // ---- 转写 ----

    @Query(
        """
        SELECT COUNT(*) FROM transcript_segments ts
        JOIN recordings r ON r.id = ts.recordingId
        WHERE (r.startTime + ts.startMs) < :endMs
          AND MAX(r.startTime + ts.endMs, r.startTime + ts.startMs + 1) > :startMs
        """
    )
    suspend fun countSegments(startMs: Long, endMs: Long): Int

    /** 这一段里的每句转写各在什么时候(用来算涉及哪几天)。 */
    @Query(
        """
        SELECT (r.startTime + ts.startMs) AS atMs, r.timeZone AS timeZone FROM transcript_segments ts
        JOIN recordings r ON r.id = ts.recordingId
        WHERE (r.startTime + ts.startMs) < :endMs
          AND MAX(r.startTime + ts.endMs, r.startTime + ts.startMs + 1) > :startMs
        """
    )
    suspend fun segmentMoments(startMs: Long, endMs: Long): List<SegmentMoment>

    /** 这一段里的转写属于哪几条采集。 */
    @Query(
        """
        SELECT DISTINCT ts.recordingId FROM transcript_segments ts
        JOIN recordings r ON r.id = ts.recordingId
        WHERE (r.startTime + ts.startMs) < :endMs
          AND MAX(r.startTime + ts.endMs, r.startTime + ts.startMs + 1) > :startMs
        """
    )
    suspend fun captureIdsOfSegments(startMs: Long, endMs: Long): List<String>

    /** 删掉这一段里的转写。索引条目要调用方先删(SearchDao.deleteSegmentDocsBetween)。返回删掉的句数。 */
    @Query(
        """
        DELETE FROM transcript_segments WHERE id IN (
            SELECT ts.id FROM transcript_segments ts
            JOIN recordings r ON r.id = ts.recordingId
            WHERE (r.startTime + ts.startMs) < :endMs
              AND MAX(r.startTime + ts.endMs, r.startTime + ts.startMs + 1) > :startMs
        )
        """
    )
    suspend fun deleteSegments(startMs: Long, endMs: Long): Int

    // ---- 采集(音频) ----

    /** 音频文件还在、时间和这一段有交集的采集。音频是整片删的(见 Forgetter)。 */
    @Query(
        """
        SELECT id, startTime, endTime, filePath, fileSizeBytes FROM recordings
        WHERE filePath != '' AND startTime < :endMs AND endTime > :startMs
        ORDER BY startTime ASC
        """
    )
    suspend fun audioOverlapping(startMs: Long, endMs: Long): List<CaptureAudio>

    /**
     * 时间上碰到这一段的采集:开始在这一段里的,或者开始得早、结束在这一段里面或者之后的。
     * (只留文字的采集没有可靠的结束时间,所以"开始在这一段里"单独算一条。)
     */
    @Query(
        """
        SELECT id FROM recordings
        WHERE startTime < :endMs AND (startTime >= :startMs OR endTime > :startMs)
        """
    )
    suspend fun captureIdsTouching(startMs: Long, endMs: Long): List<String>

    /**
     * 采集上那些"音频在的话就没有文字"的话里,落在这一段**外面**的有几句
     * (整片删音频时,这几句话就什么都不剩了)。条件同 RetentionDao.audioCandidates 的 noText。
     */
    @Query(
        """
        SELECT COUNT(*) FROM transcript_segments ts
        JOIN recordings r ON r.id = ts.recordingId
        WHERE r.filePath != '' AND r.startTime < :endMs AND r.endTime > :startMs
          AND ts.qwenText IS NULL AND ts.needsQwen = 1 AND TRIM(ts.text) = ''
          AND NOT ((r.startTime + ts.startMs) < :endMs
                   AND MAX(r.startTime + ts.endMs, r.startTime + ts.startMs + 1) > :startMs)
        """
    )
    suspend fun countUntranscribedOutside(startMs: Long, endMs: Long): Int

    /** 一条采集既没有音频也没有转写了:删掉这一行。有一样还在就不动。返回删了没有。 */
    @Query(
        """
        DELETE FROM recordings
        WHERE id = :id AND filePath = ''
          AND NOT EXISTS (SELECT 1 FROM transcript_segments ts WHERE ts.recordingId = :id)
        """
    )
    suspend fun deleteCaptureIfEmpty(id: String): Int

    /** [atMs] 这一刻(或者之前最近)在录的那条采集的时区。 */
    @Query("SELECT timeZone FROM recordings WHERE startTime <= :atMs ORDER BY startTime DESC LIMIT 1")
    suspend fun timeZoneAt(atMs: Long): String?

    // ---- 写笔记的记账 ----

    @Query("DELETE FROM note_sections WHERE startMs < :endMs AND endMs > :startMs")
    suspend fun deleteSections(startMs: Long, endMs: Long): Int

    // ---- 抹掉这部手机上的记录(HH-12)用:整张表清空 ----

    @Query("SELECT filePath FROM recordings WHERE filePath != ''")
    suspend fun allAudioPaths(): List<String>

    @Query("DELETE FROM recordings")
    suspend fun deleteAllCaptures(): Int

    /** 墓碑留着:里面没有内容,以后要靠它把"这条删了"传给电脑。 */
    @Query("DELETE FROM notes WHERE deletedAt IS NULL")
    suspend fun deleteAllNotes(): Int

    @Query("DELETE FROM pages WHERE deletedAt IS NULL")
    suspend fun deleteAllPages(): Int

    @Query("DELETE FROM record_links")
    suspend fun deleteAllLinks()

    @Query("DELETE FROM note_sections")
    suspend fun deleteAllSections()

    @Query("DELETE FROM capture_archive")
    suspend fun deleteAllMarks()

    @Query("DELETE FROM store_meta")
    suspend fun deleteAllMeta()
}
