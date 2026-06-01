package com.jetzhu.aac.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface RecordingDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(recording: RecordingEntity)

    @Query("UPDATE recordings SET transcribedAt = :ts WHERE id = :id")
    suspend fun markTranscribed(id: String, ts: Long)

    /**
     * 切片持久化时补全占位行(openNewSlice 先插的)。**必须 UPDATE 不能 INSERT-REPLACE** —
     * REPLACE 会 DELETE 旧行触发 transcript_segments 的 CASCADE,把实时转写段删光。
     */
    @Query(
        """UPDATE recordings
           SET endTime = :endTime, durationMs = :durationMs,
               filePath = :filePath, fileSizeBytes = :fileSizeBytes
           WHERE id = :id"""
    )
    suspend fun finalizeSlice(
        id: String,
        endTime: Long,
        durationMs: Long,
        filePath: String,
        fileSizeBytes: Long,
    )

    @Query("SELECT * FROM recordings WHERE id = :id")
    suspend fun getById(id: String): RecordingEntity?

    /** 按开始时间倒序(最新在前)— UI 时间线用 */
    @Query("SELECT * FROM recordings ORDER BY startTime DESC")
    fun observeAll(): Flow<List<RecordingEntity>>

    /** 拉一次,用于服务/调试 */
    @Query("SELECT * FROM recordings ORDER BY startTime DESC")
    suspend fun listAll(): List<RecordingEntity>

    /** 尚未转写的(Step 3 转写队列用) */
    @Query("SELECT * FROM recordings WHERE transcribedAt IS NULL ORDER BY startTime ASC")
    suspend fun listPendingTranscription(): List<RecordingEntity>

    /**
     * Step 3.5 转写队列订阅。
     * - DESC:新切片先转
     * - maxDurationMs:跳过过长切片(玩具版默认 5 分钟以内自动转,
     *   15 分钟历史切片留着手动 trigger,避免一启动就吃 4 小时 CPU)
     */
    @Query(
        """SELECT * FROM recordings
           WHERE transcribedAt IS NULL AND durationMs <= :maxDurationMs
           ORDER BY startTime DESC"""
    )
    fun observePending(maxDurationMs: Long): Flow<List<RecordingEntity>>

    @Query("SELECT COUNT(*) FROM recordings")
    suspend fun count(): Int

    @Query("DELETE FROM recordings WHERE id = :id")
    suspend fun deleteById(id: String)
}
