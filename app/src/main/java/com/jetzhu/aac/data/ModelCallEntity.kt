package com.jetzhu.aac.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/**
 * 一次模型调用的记账(COST-1):什么时候、为了什么、发给了谁、发了多少、发的是哪段时间的记录。
 * **不存内容**:没有问题、没有转写、没有回答,只有长度和时间。让用户看得到什么离开了手机。
 * 只在手机上,不同步;留 [ModelCallDao.KEEP_DAYS] 天。
 */
@Entity(tableName = "model_calls", indices = [Index("atMs")])
data class ModelCallEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    /** 调用开始的时间 */
    val atMs: Long,
    /** 用途:ask / note / digest / translate / test / other */
    val task: String,
    /** 链上的哪一档(LOCAL、LOCAL_2、CLAUDE、GEMINI、OPENROUTER) */
    val provider: String,
    /** 模型名(给人看;不含地址和 key) */
    val model: String?,
    /** 发出去的字数(系统提示 + 用户消息) */
    val sentChars: Int,
    /** 收回来的字数;失败为 0 */
    val replyChars: Int,
    /** 发出去的内容来自哪段时间的记录(绝对 epoch ms);不是用户记录(如测试、翻译单句)时为 null */
    val dataFromMs: Long?,
    val dataToMs: Long?,
    val ok: Boolean,
    val elapsedMs: Long,
)

/** 按一档模型汇总 */
data class ModelCallSummary(
    val provider: String,
    val calls: Int,
    val failures: Int,
    val sentChars: Long,
    val replyChars: Long,
)

@Dao
interface ModelCallDao {
    @Insert
    suspend fun insert(call: ModelCallEntity)

    @Query("DELETE FROM model_calls WHERE atMs < :beforeMs")
    suspend fun deleteBefore(beforeMs: Long): Int

    @Query("DELETE FROM model_calls")
    suspend fun deleteAll()

    @Query(
        """SELECT provider, COUNT(*) AS calls, SUM(CASE WHEN ok THEN 0 ELSE 1 END) AS failures,
                  SUM(sentChars) AS sentChars, SUM(replyChars) AS replyChars
           FROM model_calls WHERE atMs >= :fromMs GROUP BY provider ORDER BY sentChars DESC"""
    )
    fun observeSummary(fromMs: Long): Flow<List<ModelCallSummary>>

    @Query("SELECT * FROM model_calls ORDER BY atMs DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<ModelCallEntity>>

    @Query("SELECT * FROM model_calls ORDER BY atMs DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<ModelCallEntity>

    @Query("SELECT COUNT(*) FROM model_calls")
    suspend fun count(): Int

    companion object {
        const val KEEP_DAYS = 90
    }
}
