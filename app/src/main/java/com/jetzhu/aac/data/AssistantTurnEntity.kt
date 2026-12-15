package com.jetzhu.aac.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * AAC 在对话里说的话(CONV-7、CONV-15;protocol/records.md §3a)。v9 起。
 *
 * 不是从声音里认出来的,所以不放进转写表:永远不被重转、不被"改好";哪个读转写的地方没照顾到它,
 * 结果只是那里看不到 AAC 的话,而不会把它当成有人说的话。
 *
 * - 用户说的那一轮就是转写,这里只记它的起止时间([replyToStartMs]、[replyToEndMs]),没有文字。
 * - [sources] 是这一轮给模型看过的记录各是哪段时间(合并成区间,JSON `[[start,end],…]`),只有时间。忘掉一段时靠它。
 * - 写入一律走 [com.jetzhu.aac.records.RecordStore.saveAssistantTurn](它挡忘掉的时间段)。
 */
@Entity(
    tableName = "assistant_turns",
    indices = [Index("startMs"), Index("threadId"), Index("updatedAt")],
)
data class AssistantTurnEntity(
    @PrimaryKey val id: String,
    /** 同一条线(共用上文的那几轮) */
    val threadId: String,
    /** 这条线里的第几轮,从 1 起 */
    val seq: Int,
    /** AAC 播出来的起止时刻(没念、只显示的:显示的那一刻) */
    val startMs: Long,
    val endMs: Long,
    /** 它回答的那一轮用户的话的起止时刻;没有文字 */
    val replyToStartMs: Long?,
    val replyToEndMs: Long?,
    /** 真的播出来(或显示出来)的文字;被打断的只到打断处 */
    val text: String,
    /** zh / en / mixed */
    val language: String?,
    /** 念出来了(true)还是只显示了 */
    val spoken: Boolean,
    val interrupted: Boolean,
    val lookedUp: Boolean,
    /** 给模型看过的记录的时间区间,JSON:[[startMs,endMs],…] */
    val sources: String,
    /** 哪个模型写的(服务商/模型);过场话、提示为 null */
    val generator: String?,
    /** 本来选的是哪个模型(它没应答才换的);没换过为 null */
    val fallbackFrom: String?,
    val promptVersion: String?,
    val createdAt: Long,
    val updatedAt: Long,
    /** 只在手机上:电脑确认的那一版的 updatedAt */
    val syncedAt: Long? = null,
)

@Dao
interface AssistantTurnDao {
    @Upsert
    suspend fun upsert(t: AssistantTurnEntity)

    @Query("SELECT * FROM assistant_turns WHERE id = :id")
    suspend fun getById(id: String): AssistantTurnEntity?

    /** 时间线:和这段时间有交集的,按开始时刻 */
    @Query("SELECT * FROM assistant_turns WHERE endMs >= :fromMs AND startMs <= :toMs ORDER BY startMs")
    suspend fun listBetween(fromMs: Long, toMs: Long): List<AssistantTurnEntity>

    @Query("SELECT * FROM assistant_turns WHERE endMs >= :fromMs AND startMs <= :toMs ORDER BY startMs")
    fun observeBetween(fromMs: Long, toMs: Long): Flow<List<AssistantTurnEntity>>

    /** 时间线翻页估行数用:开始时刻在 [fromMs, toMs) 里的 AAC 的话的开始时刻(只要时间) */
    @Query("SELECT startMs FROM assistant_turns WHERE startMs >= :fromMs AND startMs < :toMs")
    suspend fun startsBetween(fromMs: Long, toMs: Long): List<Long>

    @Query("SELECT * FROM assistant_turns ORDER BY startMs")
    suspend fun listAll(): List<AssistantTurnEntity>

    @Query("SELECT * FROM assistant_turns WHERE threadId = :threadId ORDER BY seq")
    suspend fun listThread(threadId: String): List<AssistantTurnEntity>

    /** 还没交给电脑的(或者交了以后又改了的) */
    @Query("SELECT * FROM assistant_turns WHERE syncedAt IS NULL OR syncedAt < updatedAt ORDER BY startMs LIMIT :limit")
    suspend fun listUnsynced(limit: Int): List<AssistantTurnEntity>

    @Query("UPDATE assistant_turns SET syncedAt = :version WHERE id = :id AND updatedAt = :version")
    suspend fun markSynced(id: String, version: Long)

    @Query("DELETE FROM assistant_turns WHERE id IN (:ids)")
    suspend fun deleteIds(ids: List<String>)

    @Query("DELETE FROM assistant_turns")
    suspend fun deleteAll()

    @Query("SELECT COUNT(*) FROM assistant_turns WHERE syncedAt IS NULL OR syncedAt < updatedAt")
    suspend fun countUnsynced(): Int

    /** 电脑上的归档抹掉以后:都当没交过 */
    @Query("UPDATE assistant_turns SET syncedAt = NULL")
    suspend fun clearSynced()

    @Query("SELECT COUNT(*) FROM assistant_turns")
    suspend fun count(): Int

    /** 文字空间超了预算时能清的:说完在 [through] 之前、电脑已经确认过这一版的 */
    @Query("SELECT id FROM assistant_turns WHERE endMs <= :through AND syncedAt IS NOT NULL AND syncedAt >= updatedAt LIMIT :limit")
    suspend fun prunableIds(through: Long, limit: Int): List<String>
}
