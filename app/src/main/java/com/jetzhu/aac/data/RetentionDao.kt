package com.jetzhu.aac.data

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Transaction

/** 过了保留期、音频文件还在的采集,连同"能不能删"所需的事实。 */
data class AudioCandidate(
    val id: String,
    val startTime: Long,
    val endTime: Long,
    val filePath: String,
    val fileSizeBytes: Long,
    /** PC 确认已保存音频的时间;未确认为 null */
    val audioConfirmedAt: Long?,
    /** 完全没有文字的占位段数:手机没转出来,重转也还没补上 —— 音频是这些内容的唯一副本 */
    val noText: Int,
    /** 有手机转写、还在等高质量重转的段数 */
    val improvable: Int,
)

/** 按时间从旧到新的采集,连同"文字能不能从手机清掉"所需的事实。 */
data class TextCandidate(
    val id: String,
    val startTime: Long,
    val endTime: Long,
    val filePath: String,
    val textConfirmedAt: Long?,
    /** 这条采集的转写最近一次被重转的时间 */
    val lastRetranscribedAt: Long?,
)

data class AudioTotals(val count: Int, val bytes: Long)

/** 保留与清理用的查询。规则在 [com.jetzhu.aac.records.RetentionManager],这里只是 SQL。 */
@Dao
abstract class RetentionDao {

    // ---- PC 确认账本 ----

    @Query("SELECT * FROM capture_archive WHERE captureId = :captureId")
    abstract suspend fun getMark(captureId: String): CaptureArchiveEntity?

    @Query("INSERT OR IGNORE INTO capture_archive(captureId) VALUES (:captureId)")
    protected abstract suspend fun ensureMark(captureId: String)

    @Query("UPDATE capture_archive SET audioConfirmedAt = :at WHERE captureId = :captureId")
    protected abstract suspend fun setAudioConfirmed(captureId: String, at: Long)

    @Query("UPDATE capture_archive SET textConfirmedAt = :at WHERE captureId = :captureId")
    protected abstract suspend fun setTextConfirmed(captureId: String, at: Long)

    /** PC 确认已保存这条采集的音频。 */
    @Transaction
    open suspend fun markAudioConfirmed(captureId: String, at: Long) {
        ensureMark(captureId)
        setAudioConfirmed(captureId, at)
    }

    /**
     * PC 确认已保存这条采集的转写。[at] 应取手机**发出**这份转写时的本机时间,
     * 这样发出之后才发生的重转(qwenAt > at)不会被误当成已确认。
     */
    @Transaction
    open suspend fun markTextConfirmed(captureId: String, at: Long) {
        ensureMark(captureId)
        setTextConfirmed(captureId, at)
    }

    /** 电脑上已经没有这条采集了(它那边的归档重建过):文字要重交。 */
    @Query("UPDATE capture_archive SET textConfirmedAt = NULL, audioConfirmedAt = NULL WHERE captureId = :captureId")
    abstract suspend fun clearTextConfirmed(captureId: String)

    @Query("DELETE FROM capture_archive WHERE captureId = :captureId")
    abstract suspend fun deleteMark(captureId: String)

    // ---- 音频 ----

    /**
     * 结束时间早于 [cutoff]、音频文件还在的采集,按 (startTime, id) 正序翻页。
     * 两个计数合起来 = TranscriptSegmentDao.listPendingQwenReprocess 的待重转条件,改一处要改两处。
     * 区别只在手机上有没有文字:noText 没有,improvable 有。
     */
    @Query(
        """
        SELECT r.id AS id, r.startTime AS startTime, r.endTime AS endTime,
               r.filePath AS filePath, r.fileSizeBytes AS fileSizeBytes,
               a.audioConfirmedAt AS audioConfirmedAt,
               (SELECT COUNT(*) FROM transcript_segments ts
                 WHERE ts.recordingId = r.id AND ts.qwenText IS NULL AND ts.needsQwen = 1
                   AND TRIM(ts.text) = '') AS noText,
               (SELECT COUNT(*) FROM transcript_segments ts
                 WHERE ts.recordingId = r.id AND ts.qwenText IS NULL
                   AND (
                     (ts.needsQwen = 1 AND TRIM(ts.text) != '')
                     OR ((ts.needsQwen IS NULL OR ts.needsQwen != 1)
                         AND LENGTH(ts.text) >= :minChars
                         AND (ts.audioRms IS NULL OR ts.audioRms >= :minRms))
                   )) AS improvable
        FROM recordings r
        LEFT JOIN capture_archive a ON a.captureId = r.id
        WHERE r.filePath != '' AND r.endTime < :cutoff
          AND (r.startTime > :afterStart OR (r.startTime = :afterStart AND r.id > :afterId))
        ORDER BY r.startTime ASC, r.id ASC
        LIMIT :limit
        """
    )
    abstract suspend fun audioCandidates(
        cutoff: Long,
        afterStart: Long,
        afterId: String,
        limit: Int,
        minChars: Int = 5,
        minRms: Float = 0.02f,
    ): List<AudioCandidate>

    /** 音频文件已删:清掉路径和大小,行和转写都留着。 */
    @Query("UPDATE recordings SET filePath = '', fileSizeBytes = 0 WHERE id = :id")
    abstract suspend fun clearAudio(id: String)

    @Query("SELECT COUNT(*) AS count, COALESCE(SUM(fileSizeBytes), 0) AS bytes FROM recordings WHERE filePath != ''")
    abstract suspend fun audioTotals(): AudioTotals

    // ---- 文字 ----

    /** 最旧的若干条采集。清理只能从最旧的一条连续往后做。 */
    @Query(
        """
        SELECT r.id AS id, r.startTime AS startTime, r.endTime AS endTime, r.filePath AS filePath,
               a.textConfirmedAt AS textConfirmedAt,
               (SELECT MAX(ts.qwenAt) FROM transcript_segments ts WHERE ts.recordingId = r.id) AS lastRetranscribedAt
        FROM recordings r
        LEFT JOIN capture_archive a ON a.captureId = r.id
        ORDER BY r.startTime ASC, r.id ASC
        LIMIT :limit
        """
    )
    abstract suspend fun oldestCaptures(limit: Int): List<TextCandidate>

    /** 删掉一条采集的行;它的转写段随外键 CASCADE 一起删。索引条目要调用方先删。 */
    @Query("DELETE FROM recordings WHERE id = :id")
    abstract suspend fun deleteCapture(id: String)

    /** 结束于 [through] 之前、PC 已确认当前版本的笔记(含墓碑)。 */
    @Query(
        """
        SELECT id FROM notes
        WHERE endMs <= :through AND syncedAt IS NOT NULL AND syncedAt >= updatedAt
        LIMIT :limit
        """
    )
    abstract suspend fun prunableNoteIds(through: Long, limit: Int): List<String>

    /** 条目随外键 CASCADE 一起删。 */
    @Query("DELETE FROM notes WHERE id = :id")
    abstract suspend fun deleteNoteRow(id: String)

    /** 结束于 [through] 之前、PC 已确认当前版本的**按天**页面。人物 / 项目页不按时间清。 */
    @Query(
        """
        SELECT id FROM pages
        WHERE kind = :dayKind AND endMs IS NOT NULL AND endMs <= :through
          AND syncedAt IS NOT NULL AND syncedAt >= updatedAt
        LIMIT :limit
        """
    )
    abstract suspend fun prunableDayPageIds(dayKind: String, through: Long, limit: Int): List<String>

    @Query("DELETE FROM pages WHERE id = :id")
    abstract suspend fun deletePageRow(id: String)
}
