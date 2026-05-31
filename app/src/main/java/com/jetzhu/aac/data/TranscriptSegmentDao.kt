package com.jetzhu.aac.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TranscriptSegmentDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(segments: List<TranscriptSegmentEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(segment: TranscriptSegmentEntity): Long

    @Query("SELECT * FROM transcript_segments WHERE recordingId = :recordingId ORDER BY startMs ASC")
    suspend fun listByRecording(recordingId: String): List<TranscriptSegmentEntity>

    /**
     * 跨所有录音的片段,按**绝对时间**倒序(最新在前)。
     * UI 时间线用。
     */
    @Query(
        """
        SELECT ts.* FROM transcript_segments ts
        JOIN recordings r ON ts.recordingId = r.id
        ORDER BY (r.startTime + ts.startMs) DESC
        """
    )
    fun observeAllByTime(): Flow<List<TranscriptSegmentEntity>>

    @Query("SELECT COUNT(*) FROM transcript_segments")
    fun observeCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM transcript_segments")
    suspend fun count(): Int

    @Query("DELETE FROM transcript_segments WHERE recordingId = :recordingId")
    suspend fun deleteByRecording(recordingId: String)

    /**
     * UI 时间线用 — 转写片段 + 录音绝对时间,按真实发生时间倒序。
     * limit 控制内存,后续 paginate 再说。
     */
    @Query(
        """
        SELECT
            ts.id AS id,
            ts.text AS text,
            (r.startTime + ts.startMs) AS absoluteStartMs,
            (ts.endMs - ts.startMs) AS durationMs,
            ts.language AS language,
            ts.recordingId AS recordingId,
            ts.qwenText AS qwenText,
            ts.qwenAt AS qwenAt,
            ts.needsQwen AS needsQwen
        FROM transcript_segments ts
        JOIN recordings r ON ts.recordingId = r.id
        ORDER BY absoluteStartMs DESC
        LIMIT :limit
        """
    )
    fun observeRecentWithTime(limit: Int = 200): Flow<List<TranscriptWithTime>>

    /**
     * 找待 Qwen 重转的段。qwenText 为 null,且满足其一:
     * - needsQwen=1(非英文占位段):无条件优先,绕过长度/RMS 过滤(占位 text 是空的)。
     * - 普通英文段:文本长度 ≥ minChars 且 audioRms ≥ minRms(过滤无意义短段/近静音)。
     *
     * 排序:needsQwen 段排最前(非英文先转,原生语言质量收益最大),其余按文本长度倒序。
     */
    @Query(
        """
        SELECT * FROM transcript_segments
        WHERE qwenText IS NULL
          AND (
            needsQwen = 1
            OR (LENGTH(text) >= :minChars AND (audioRms IS NULL OR audioRms >= :minRms))
          )
        ORDER BY (needsQwen = 1) DESC, LENGTH(text) DESC
        LIMIT :limit
        """
    )
    suspend fun listPendingQwenReprocess(
        minChars: Int = 5,
        minRms: Float = 0.02f,
        limit: Int = 50,
    ): List<TranscriptSegmentEntity>

    @Query("UPDATE transcript_segments SET qwenText = :text, qwenAt = :at WHERE id = :id")
    suspend fun updateQwenText(id: Long, text: String, at: Long)

    @Query("SELECT COUNT(*) FROM transcript_segments WHERE qwenText IS NOT NULL")
    suspend fun countQwenReprocessed(): Int

    @Query(
        """
        SELECT COUNT(*) FROM transcript_segments
        WHERE qwenText IS NULL
          AND (
            needsQwen = 1
            OR (LENGTH(text) >= :minChars AND (audioRms IS NULL OR audioRms >= :minRms))
          )
        """
    )
    suspend fun countPendingQwenReprocess(minChars: Int = 5, minRms: Float = 0.02f): Int

    /**
     * Step 4 RAG 检索:绝对时间窗内的转写片段,**按时间正序**(便于 LLM 理解时间线)。
     */
    @Query(
        """
        SELECT
            ts.id AS id,
            ts.text AS text,
            (r.startTime + ts.startMs) AS absoluteStartMs,
            (ts.endMs - ts.startMs) AS durationMs,
            ts.language AS language,
            ts.recordingId AS recordingId,
            ts.qwenText AS qwenText,
            ts.qwenAt AS qwenAt,
            ts.needsQwen AS needsQwen
        FROM transcript_segments ts
        JOIN recordings r ON ts.recordingId = r.id
        WHERE (r.startTime + ts.startMs) BETWEEN :startMs AND :endMs
        ORDER BY absoluteStartMs ASC
        """
    )
    suspend fun listBetween(startMs: Long, endMs: Long): List<TranscriptWithTime>
}
