package com.jetzhu.aac.data

import androidx.room.Dao
import androidx.room.Query

/** 同步要交的一条采集(一行 = 一个切片)。 */
data class SyncCapture(
    val id: String,
    val startTime: Long,
    val endTime: Long,
    val durationMs: Long,
    val filePath: String,
    val fileSizeBytes: Long,
    val sampleRate: Int,
    val bitrateBps: Int,
    val timeZone: String?,
)

/**
 * 同步(构建顺序第 4 步第 2 段;protocol/sync-protocol.md §4a):挑出还没交给电脑、或者交了之后又变了的东西,
 * 电脑回执以后记下来。回执的账在 `capture_archive`(采集)、`forgotten_spans.syncedAt`、`notes/pages.syncedAt`。
 */
@Dao
interface SyncDao {

    /**
     * 文字还没交、或者交了之后又重转过的采集,从旧到新。正在录的那一片和刚结束不久的不交(迟到的实时段还会写进来)。
     */
    @Query(
        """
        SELECT r.id, r.startTime, r.endTime, r.durationMs, r.filePath, r.fileSizeBytes, r.sampleRate, r.bitrateBps, r.timeZone
        FROM recordings r LEFT JOIN capture_archive a ON a.captureId = r.id
        WHERE r.endTime < :settledBefore AND r.id != :currentId
          AND (a.textConfirmedAt IS NULL
               OR EXISTS (SELECT 1 FROM transcript_segments s WHERE s.recordingId = r.id AND s.qwenAt > a.textConfirmedAt))
        ORDER BY r.startTime ASC LIMIT :limit
        """
    )
    suspend fun capturesNeedingText(settledBefore: Long, currentId: String, limit: Int): List<SyncCapture>

    /**
     * 问答分界(QA-9):电脑还没确认收下文字的采集里,最早的开始时间。在它之前的,电脑都有(手机为了存储预算删掉的也在);
     * 从它起问手机自己。null = 全都确认过了。
     */
    @Query(
        """
        SELECT MIN(r.startTime) FROM recordings r LEFT JOIN capture_archive a ON a.captureId = r.id
        WHERE a.textConfirmedAt IS NULL
        """
    )
    suspend fun oldestUnconfirmedStart(): Long?

    /** 文字已经交了、音频还在手机上、电脑还没确认收齐音频的采集,从旧到新。 */
    @Query(
        """
        SELECT r.id, r.startTime, r.endTime, r.durationMs, r.filePath, r.fileSizeBytes, r.sampleRate, r.bitrateBps, r.timeZone
        FROM recordings r JOIN capture_archive a ON a.captureId = r.id
        WHERE r.filePath != '' AND r.id != :currentId AND a.textConfirmedAt IS NOT NULL AND a.audioConfirmedAt IS NULL
        ORDER BY r.startTime ASC LIMIT :limit
        """
    )
    suspend fun capturesNeedingAudio(currentId: String, limit: Int): List<SyncCapture>

    @Query("SELECT * FROM transcript_segments WHERE recordingId = :recordingId ORDER BY startMs ASC, id ASC")
    suspend fun segmentsOf(recordingId: String): List<TranscriptSegmentEntity>

    @Query("SELECT COUNT(*) FROM recordings r LEFT JOIN capture_archive a ON a.captureId = r.id WHERE a.textConfirmedAt IS NULL")
    suspend fun countTextPending(): Int

    @Query(
        """SELECT COUNT(*) FROM recordings r JOIN capture_archive a ON a.captureId = r.id
           WHERE r.filePath != '' AND a.audioConfirmedAt IS NULL"""
    )
    suspend fun countAudioPending(): Int

    /** 还没交的文字有多少字、多少句(估算移动数据用量用) */
    @Query(
        """
        SELECT COALESCE(SUM(LENGTH(COALESCE(s.qwenText, s.text))), 0) AS chars, COUNT(s.id) AS segments
        FROM transcript_segments s JOIN recordings r ON r.id = s.recordingId
        LEFT JOIN capture_archive a ON a.captureId = r.id
        WHERE a.textConfirmedAt IS NULL OR s.qwenAt > a.textConfirmedAt
        """
    )
    suspend fun pendingTextSize(): PendingText

    @Query("SELECT COALESCE(SUM(fileSizeBytes), 0) FROM recordings r JOIN capture_archive a ON a.captureId = r.id WHERE r.filePath != '' AND a.audioConfirmedAt IS NULL")
    suspend fun pendingAudioBytes(): Long

    // ---- 忘掉的时间段 ----

    @Query("SELECT * FROM forgotten_spans WHERE syncedAt IS NULL ORDER BY createdAt ASC LIMIT :limit")
    suspend fun unsyncedForgotten(limit: Int): List<ForgottenSpanEntity>

    @Query("UPDATE forgotten_spans SET syncedAt = :at WHERE id IN (:ids)")
    suspend fun markForgottenSynced(ids: List<String>, at: Long)

    // ---- 笔记、页面、链接 ----

    @Query("SELECT * FROM notes WHERE syncedAt IS NULL OR syncedAt < updatedAt ORDER BY updatedAt ASC LIMIT :limit")
    suspend fun unsyncedNotes(limit: Int): List<NoteEntity>

    @Query("SELECT * FROM note_items WHERE noteId IN (:noteIds) ORDER BY noteId, position")
    suspend fun itemsOf(noteIds: List<String>): List<NoteItemEntity>

    @Query("SELECT * FROM pages WHERE syncedAt IS NULL OR syncedAt < updatedAt ORDER BY updatedAt ASC LIMIT :limit")
    suspend fun unsyncedPages(limit: Int): List<PageEntity>

    @Query("SELECT * FROM record_links WHERE fromKind = :kind AND fromId IN (:ids)")
    suspend fun linksFrom(kind: String, ids: List<String>): List<RecordLinkEntity>

    /** 只在这一条没再变过时记"已同步到这一版"(交出去以后又改了的,下次再交)。 */
    @Query("UPDATE notes SET syncedAt = :updatedAt WHERE id = :id AND updatedAt = :updatedAt")
    suspend fun markNoteSynced(id: String, updatedAt: Long)

    @Query("UPDATE pages SET syncedAt = :updatedAt WHERE id = :id AND updatedAt = :updatedAt")
    suspend fun markPageSynced(id: String, updatedAt: Long)

    @Query("SELECT COUNT(*) FROM notes WHERE syncedAt IS NULL OR syncedAt < updatedAt")
    suspend fun countNotesPending(): Int

    /** 这部手机上还有内容(音频或转写)的最早一条录音的开始时间;没有为 null。「抹掉电脑上的归档」用它说哪天以前的只在电脑上。 */
    @Query(
        """
        SELECT MIN(r.startTime) FROM recordings r
        WHERE r.filePath != '' OR EXISTS (SELECT 1 FROM transcript_segments s WHERE s.recordingId = r.id)
        """
    )
    suspend fun oldestLocalRecordStart(): Long?

    // ---- 电脑上的归档抹掉以后(HH-12):交过了的记号都作废 ----

    @Query("UPDATE capture_archive SET textConfirmedAt = NULL, audioConfirmedAt = NULL")
    suspend fun clearCaptureConfirmations()

    @Query("UPDATE notes SET syncedAt = NULL")
    suspend fun clearNotesSynced()

    @Query("UPDATE pages SET syncedAt = NULL")
    suspend fun clearPagesSynced()
}

data class PendingText(val chars: Long, val segments: Int)
