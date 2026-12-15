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

    // ---------------------------------------------------------------- 时间线往回翻(装一段时间窗,窗口两头都含)
    //
    // 绝对时间 = recordings.startTime + segments.startMs 是算出来的,没法直接建索引。不改表(不加列、不加索引、
    // 不升库版本),换个写法让 SQLite 走现有的 index_recordings_startTime:
    //   一句话的绝对时间 >= low  ⇒  它那片录音的 startTime >= low - (所有段里最大的 startMs)
    //   一句话的绝对时间 <= high ⇒  它那片录音的 startTime <= high - (所有段里最小的 startMs)
    // 两个 MIN/MAX 走 index_transcript_segments_startMs,是常数时间。这两个条件只是"必要条件"(不会漏掉一句),
    // 真正的筛选还是后面那个 BETWEEN。录音一片最长 15 分钟左右,所以多看的只是窗口两头各一片录音。
    // EXPLAIN QUERY PLAN(5 万句造的数据):SEARCH r USING INDEX index_recordings_startTime → SEARCH ts USING INDEX
    // recordingId;老的 observeRecentWithTime 是 SCAN r 全表 + 排序。
    // 两头的哨兵值用 [com.jetzhu.aac.ui.screen.TimelinePaging.START]/[LIVE](Long 的四分之一),减掉 startMs 也不会溢出。

    /**
     * 时间线用:绝对时间在 [lowMs, highMs] 里(两头都含)的转写段,新的在前;同一时刻的按 id 倒序(顺序固定)。
     * 是 Flow:窗口里的段被改(重转、翻译不在库里)、被删(忘掉一段)、新来的段,都会重新发一次。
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
        WHERE r.startTime >= :lowMs - (SELECT IFNULL(MAX(startMs), 0) FROM transcript_segments)
          AND r.startTime <= :highMs - (SELECT IFNULL(MIN(startMs), 0) FROM transcript_segments)
          AND (r.startTime + ts.startMs) BETWEEN :lowMs AND :highMs
        ORDER BY absoluteStartMs DESC, ts.id DESC
        """
    )
    fun observeRange(lowMs: Long, highMs: Long): Flow<List<TranscriptWithTime>>

    /** 同 [observeRange],查一次(测试和调试动作用)。 */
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
        WHERE r.startTime >= :lowMs - (SELECT IFNULL(MAX(startMs), 0) FROM transcript_segments)
          AND r.startTime <= :highMs - (SELECT IFNULL(MIN(startMs), 0) FROM transcript_segments)
          AND (r.startTime + ts.startMs) BETWEEN :lowMs AND :highMs
        ORDER BY absoluteStartMs DESC, ts.id DESC
        """
    )
    suspend fun listRange(lowMs: Long, highMs: Long): List<TranscriptWithTime>

    /** 绝对时间在 [fromMs, beforeMs) 里的段的绝对时间,新的在前,最多 [limit] 个。只要时间,不取文字(翻页定界用)。 */
    @Query(
        """
        SELECT (r.startTime + ts.startMs) AS t
        FROM transcript_segments ts
        JOIN recordings r ON ts.recordingId = r.id
        WHERE r.startTime >= :fromMs - (SELECT IFNULL(MAX(startMs), 0) FROM transcript_segments)
          AND r.startTime < :beforeMs - (SELECT IFNULL(MIN(startMs), 0) FROM transcript_segments)
          AND (r.startTime + ts.startMs) >= :fromMs AND (r.startTime + ts.startMs) < :beforeMs
        ORDER BY t DESC
        LIMIT :limit
        """
    )
    suspend fun startsBefore(fromMs: Long, beforeMs: Long, limit: Int): List<Long>

    /** 绝对时间在 (afterMs, toMs] 里的段的绝对时间,老的在前,最多 [limit] 个。 */
    @Query(
        """
        SELECT (r.startTime + ts.startMs) AS t
        FROM transcript_segments ts
        JOIN recordings r ON ts.recordingId = r.id
        WHERE r.startTime > :afterMs - (SELECT IFNULL(MAX(startMs), 0) FROM transcript_segments)
          AND r.startTime <= :toMs - (SELECT IFNULL(MIN(startMs), 0) FROM transcript_segments)
          AND (r.startTime + ts.startMs) > :afterMs AND (r.startTime + ts.startMs) <= :toMs
        ORDER BY t ASC
        LIMIT :limit
        """
    )
    suspend fun startsAfter(afterMs: Long, toMs: Long, limit: Int): List<Long>

    /**
     * 所有段的绝对时间一定落在 [earliestMs, latestMs] 里(用录音的最早/最晚开始 + 段的最小/最大 startMs 估的,
     * 四个都走索引,常数时间)。翻页时窗口往外扩到这里就是"到头了"。没有段时两个都是 null。
     */
    @Query(
        """
        SELECT
            (SELECT MIN(startTime) FROM recordings) + (SELECT MIN(startMs) FROM transcript_segments) AS earliestMs,
            (SELECT MAX(startTime) FROM recordings) + (SELECT MAX(startMs) FROM transcript_segments) AS latestMs
        """
    )
    suspend fun timeBounds(): TimeBounds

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

    /** 写入重转结果。[engine] = 哪条路转的(REC-10),见 [TranscriptSegmentEntity.qwenEngine]。 */
    @Query("UPDATE transcript_segments SET qwenText = :text, qwenAt = :at, qwenEngine = :engine WHERE id = :id")
    suspend fun updateQwenText(id: Long, text: String, at: Long, engine: String? = null)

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

    /**
     * 写笔记用:绝对时间窗内的转写段,带上所属录音的时区(算"哪一天"用)和重转状态,按时间正序。
     * 没有文字的占位段也在里面 —— 分段只看时间,不看有没有字(见 [com.jetzhu.aac.notes.Sectioner])。
     */
    @Query(
        """
        SELECT
            ts.id AS id,
            ts.text AS text,
            ts.qwenText AS qwenText,
            ts.qwenAt AS qwenAt,
            ts.needsQwen AS needsQwen,
            ts.audioRms AS audioRms,
            (r.startTime + ts.startMs) AS absoluteStartMs,
            (r.startTime + ts.endMs) AS absoluteEndMs,
            r.timeZone AS timeZone
        FROM transcript_segments ts
        JOIN recordings r ON ts.recordingId = r.id
        WHERE (r.startTime + ts.startMs) >= :startMs AND (r.startTime + ts.startMs) < :endMs
        ORDER BY absoluteStartMs ASC, ts.id ASC
        """
    )
    suspend fun listForNotes(startMs: Long, endMs: Long): List<SegmentForNotes>
}
