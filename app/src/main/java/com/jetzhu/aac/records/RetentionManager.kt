package com.jetzhu.aac.records

import androidx.room.withTransaction
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.StoreMetaEntity
import com.jetzhu.aac.data.TextCandidate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 保留策略:由设置算出的纯数据(见 RetentionRunner.policy),便于测试。 */
data class RetentionPolicy(
    /** 音频**至少**保留多少天:没到这个天数的一律不删,哪怕 PC 已经存好。null = 永不自动删除 */
    val audioMinDays: Int?,
    /**
     * 音频**最多**保留多少天:到了就删,哪怕 PC 还没确认保存、或还在等更好的重转。
     * null = 不设上限(一直等)。比 [audioMinDays] 小时按 [audioMinDays] 算。
     */
    val audioMaxDays: Int?,
    /** 手机上文字记录(转写 + 笔记 + 页面 + 检索索引)的空间上限,字节 */
    val textBudgetBytes: Long,
    /** 是否配对了 PC。有:只删 PC 已确认保存的;没有:手机是唯一副本,文字永不自动删 */
    val hasPc: Boolean,
    /** 是否配置了高质量重转。是:还在等重转的录音先不删音频(REC-4) */
    val waitForBestTranscript: Boolean,
    /** 此时间之前不**自动**删音频(刚升级到带清理的版本时的缓冲期);手动清理不受限 */
    val audioGraceUntilMs: Long = 0L,
)

data class AudioPruneResult(
    /** 删掉(或预演时:将会删掉)音频的录音段数 */
    val deleted: Int = 0,
    val freedBytes: Long = 0,
    /** 过了保留期但 PC 还没确认保存,先留着的段数 */
    val waitingForPc: Int = 0,
    /** 过了保留期但还有内容没转写完,先留着的段数 */
    val waitingForTranscript: Int = 0,
    /** 文件删不掉的段数 */
    val failed: Int = 0,
    /** 还在缓冲期内,这次什么都没做 */
    val inGrace: Boolean = false,
    val dryRun: Boolean = false,
    /** [deleted] 里,配了 PC 但 PC 还没确认保存、因为到了最长保留期而删掉的段数(这些音频从此哪里都没有了) */
    val deletedWithoutPcCopy: Int = 0,
    /** [deleted] 里,还有内容完全没有文字、因为到了最长保留期而删掉的段数(那部分内容从此没有任何记录) */
    val deletedWithoutText: Int = 0,
)

data class TextPruneResult(
    val state: State,
    val usageBefore: Long,
    val usageAfter: Long,
    val budget: Long,
    val capturesRemoved: Int = 0,
    val notesRemoved: Int = 0,
    val pagesRemoved: Int = 0,
    /** 没能清到预算以内时,卡在哪 */
    val blocker: Blocker? = null,
) {
    enum class State {
        /** 没超预算,什么都没做 */
        WITHIN_BUDGET,

        /** 清掉了一些最旧的记录(它们仍在 PC 上) */
        PRUNED,

        /** 超了预算但一条都不能清,原因见 [blocker] */
        OVER_BUDGET,
    }

    enum class Blocker {
        /** 没有配对 PC:手机是唯一副本,文字不自动删,只提醒 */
        PHONE_ONLY,

        /** 最旧的记录 PC 还没确认保存 */
        NOT_CONFIRMED_BY_PC,

        /** 最旧的记录在 PC 确认之后又被重转过,新版本还没确认 */
        CHANGED_SINCE_CONFIRMED,

        /** 最旧的记录的音频还在手机上(先等音频清理) */
        AUDIO_STILL_ON_PHONE,

        /** 剩下的都是最近的记录,不清 */
        TOO_RECENT,
    }
}

/**
 * 手机上的保留与清理(CAP-7、STO-2、STO-3、STO-3a、REC-3、REC-4)。只在这里删东西。
 *
 * **音频**有两个期限(都是设置,见 [RetentionPolicy]),删的只是加密音频文件,转写留着(REC-3):
 * - 没到**最短保留期**:一律不删。
 * - 过了最短保留期:PC 已确认保存(没配 PC 则不需要)、且转写已经是配置下最好的,才删(STO-2、REC-4)。
 * - 过了**最长保留期**:什么都不等,直接删(jet 2026-12-07:手机上的转写就是记录)。
 *   正常情况下每段话手机上都有文字;万一有内容完全没有文字(没有 scout 的云端实时模式、旧数据),
 *   到期一样删,结果里的 [AudioPruneResult.deletedWithoutText] 记下有多少,预演和确认框会告诉用户。
 *
 * **文字**:平时不删。超过空间预算时,从**最旧**的采集开始连续往后清,清到预算的 90% 以下;
 * 只清 PC 已确认保存的(没有 PC = 不清,只提醒)。清掉的仍可从 PC 取。
 * 清到哪个时间点记在 store_meta([KEY_TEXT_PRUNED_THROUGH]),问答据此知道"更早的记录不在手机上"(STO-6)。
 *
 * @param deleteFile 删一个音频文件(相对路径)。返回 true = 文件已不存在(删掉了,或本来就没有)。
 */
class RetentionManager(
    private val db: AacDatabase,
    private val deleteFile: (relativePath: String) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    /** 一个事务里最多处理多少条采集(可注入,便于测试) */
    private val batchSize: Int = 200,
) {
    private val dao = db.retentionDao()
    private val searchDao = db.searchDao()
    private val linkDao = db.recordLinkDao()

    // ------------------------------------------------------------------ 音频

    /**
     * 清理过期音频。
     * @param manual 用户手动触发:不受缓冲期限制
     * @param dryRun 只统计、不删(给设置页预览用)
     */
    suspend fun pruneAudio(policy: RetentionPolicy, manual: Boolean = false, dryRun: Boolean = false): AudioPruneResult {
        val days = policy.audioMinDays ?: return AudioPruneResult(dryRun = dryRun)
        val t = now()
        if (!manual && !dryRun && t < policy.audioGraceUntilMs) return AudioPruneResult(inGrace = true)
        val cutoff = t - days * DAY_MS
        // 结束时间早于它的,已经到了最长保留期;没设上限时谁都到不了
        val maxCutoff = policy.audioMaxDays?.let { t - maxOf(it, days) * DAY_MS } ?: Long.MIN_VALUE

        var deleted = 0
        var deletedWithoutPcCopy = 0
        var deletedWithoutText = 0
        var freed = 0L
        var waitingPc = 0
        var waitingTranscript = 0
        var failed = 0
        // 跳过的行还在候选集里,所以按 (startTime, id) 游标翻页,而不是每次重查前 N 条
        var afterStart = Long.MIN_VALUE
        var afterId = ""
        while (true) {
            val batch = dao.audioCandidates(cutoff, afterStart, afterId, batchSize)
            if (batch.isEmpty()) break
            for (c in batch) {
                val pastMax = c.endTime < maxCutoff
                val noPcCopy = policy.hasPc && c.audioConfirmedAt == null
                when {
                    // 最长保留期之前:完全没有文字的内容一定等(音频是唯一副本),不管有没有配置重转
                    c.noText > 0 && !pastMax -> waitingTranscript++
                    policy.waitForBestTranscript && c.improvable > 0 && !pastMax -> waitingTranscript++
                    noPcCopy && !pastMax -> waitingPc++
                    dryRun -> {
                        deleted++
                        freed += c.fileSizeBytes
                        if (noPcCopy) deletedWithoutPcCopy++
                        if (c.noText > 0) deletedWithoutText++
                    }
                    // 先删文件再清路径:中途崩溃只会留下"路径指向已不存在的文件",下次会补清;
                    // 反过来会留下没人引用的文件,永远占着空间
                    deleteFile(c.filePath) -> {
                        dao.clearAudio(c.id)
                        deleted++
                        freed += c.fileSizeBytes
                        if (noPcCopy) deletedWithoutPcCopy++
                        if (c.noText > 0) deletedWithoutText++
                    }
                    else -> failed++
                }
            }
            afterStart = batch.last().startTime
            afterId = batch.last().id
        }
        return AudioPruneResult(
            deleted, freed, waitingPc, waitingTranscript, failed,
            inGrace = false, dryRun = dryRun,
            deletedWithoutPcCopy = deletedWithoutPcCopy, deletedWithoutText = deletedWithoutText,
        )
    }

    // ------------------------------------------------------------------ 文字

    /** 文字记录现在占多少字节:数据库里在用的页(不含已释放、待复用的页)。 */
    suspend fun textUsageBytes(): Long = withContext(Dispatchers.IO) {
        val sdb = db.openHelper.writableDatabase
        fun pragma(name: String): Long = sdb.query("PRAGMA $name").use { c -> if (c.moveToFirst()) c.getLong(0) else 0L }
        (pragma("page_count") - pragma("freelist_count")).coerceAtLeast(0L) * pragma("page_size")
    }

    /** 手机上的文字清到了哪个时间点(epoch ms);没清过为 null。早于它的记录只在 PC 上。 */
    suspend fun textPrunedThroughMs(): Long? = searchDao.getMeta(KEY_TEXT_PRUNED_THROUGH)?.toLongOrNull()

    /** 现在超没超预算、能不能清 —— 不删任何东西。 */
    suspend fun textStatus(policy: RetentionPolicy): TextPruneResult {
        val usage = textUsageBytes()
        if (usage <= policy.textBudgetBytes) return within(usage, policy)
        if (!policy.hasPc) return over(usage, policy, TextPruneResult.Blocker.PHONE_ONLY)
        val oldest = dao.oldestCaptures(1).firstOrNull()
        val blocker = oldest?.let { blockerFor(it) }
        return if (oldest != null && blocker == null) {
            // 能清,但这里不清
            TextPruneResult(TextPruneResult.State.OVER_BUDGET, usage, usage, policy.textBudgetBytes)
        } else {
            over(usage, policy, blocker ?: TextPruneResult.Blocker.TOO_RECENT)
        }
    }

    /**
     * 超预算时清最旧的文字记录。会重写检索索引(重活):自动运行时只应在充电时调用。
     */
    suspend fun pruneText(policy: RetentionPolicy): TextPruneResult {
        val before = textUsageBytes()
        if (before <= policy.textBudgetBytes) return within(before, policy)
        if (!policy.hasPc) return over(before, policy, TextPruneResult.Blocker.PHONE_ONLY)

        val target = policy.textBudgetBytes / 10 * 9
        var capturesRemoved = 0
        var notesRemoved = 0
        var pagesRemoved = 0
        var blocker: TextPruneResult.Blocker? = null
        var usage = before

        // 索引里删掉的条目要等整理(optimize)之后才真正释放空间,所以不能"删一批量一次"——
        // 那样会删过头。做法:按"平均每条采集占多少"估出这一轮该清多少条,清完整理一次再量;
        // 还不够就再来一轮。整理要重写整个索引,轮数有上限。
        var rounds = 0
        while (usage > target && blocker == null && rounds < MAX_ROUNDS) {
            val total = db.recordingDao().count()
            if (total == 0) break
            val perCapture = (usage / total).coerceAtLeast(1L)
            val wanted = ((usage - target) / perCapture + 1).coerceAtMost(total.toLong()).toInt()

            var removedThisRound = 0
            while (removedThisRound < wanted && blocker == null) {
                val batch = dao.oldestCaptures(minOf(batchSize, wanted - removedThisRound))
                if (batch.isEmpty()) break
                var removedInBatch = 0
                db.withTransaction {
                    var through = Long.MIN_VALUE
                    for (c in batch) {
                        val why = blockerFor(c)
                        if (why != null) {
                            blocker = why
                            break
                        }
                        searchDao.deleteSegmentDocsOfRecording(RecordKind.SEGMENT, c.id)
                        dao.deleteCapture(c.id)
                        dao.deleteMark(c.id)
                        through = maxOf(through, c.endTime)
                        removedInBatch++
                    }
                    if (removedInBatch > 0) {
                        val (n, p) = pruneNotesAndPagesThrough(through)
                        notesRemoved += n
                        pagesRemoved += p
                        val prev = textPrunedThroughMs() ?: Long.MIN_VALUE
                        searchDao.putMeta(StoreMetaEntity(KEY_TEXT_PRUNED_THROUGH, maxOf(prev, through).toString()))
                    }
                }
                if (removedInBatch == 0) break
                removedThisRound += removedInBatch
            }
            if (removedThisRound == 0) break
            capturesRemoved += removedThisRound
            withContext(Dispatchers.IO) {
                db.openHelper.writableDatabase.execSQL("INSERT INTO search_fts(search_fts) VALUES('optimize')")
            }
            usage = textUsageBytes()
            rounds++
        }

        if (capturesRemoved == 0) {
            return over(before, policy, blocker ?: TextPruneResult.Blocker.TOO_RECENT)
        }
        val after = usage
        return TextPruneResult(
            state = TextPruneResult.State.PRUNED,
            usageBefore = before,
            usageAfter = after,
            budget = policy.textBudgetBytes,
            capturesRemoved = capturesRemoved,
            notesRemoved = notesRemoved,
            pagesRemoved = pagesRemoved,
            blocker = if (after > policy.textBudgetBytes) blocker else null,
        )
    }

    /** 这条采集的文字现在能不能从手机清掉;能清返回 null。 */
    private fun blockerFor(c: TextCandidate): TextPruneResult.Blocker? = when {
        c.startTime > now() - MIN_TEXT_AGE_MS -> TextPruneResult.Blocker.TOO_RECENT
        c.filePath.isNotEmpty() -> TextPruneResult.Blocker.AUDIO_STILL_ON_PHONE
        c.textConfirmedAt == null -> TextPruneResult.Blocker.NOT_CONFIRMED_BY_PC
        c.lastRetranscribedAt != null && c.lastRetranscribedAt > c.textConfirmedAt ->
            TextPruneResult.Blocker.CHANGED_SINCE_CONFIRMED
        else -> null
    }

    /** 清掉结束于 [through] 之前、PC 已确认的笔记和按天页面。调用方已在事务内。 */
    private suspend fun pruneNotesAndPagesThrough(through: Long): Pair<Int, Int> {
        var notes = 0
        while (true) {
            val ids = dao.prunableNoteIds(through, batchSize)
            if (ids.isEmpty()) break
            for (id in ids) {
                linkDao.deleteAllFor(RecordKind.NOTE, id)
                searchDao.deleteDoc(RecordKind.NOTE, id)
                dao.deleteNoteRow(id)
            }
            notes += ids.size
        }
        var pages = 0
        while (true) {
            val ids = dao.prunableDayPageIds(PageKind.DAY, through, batchSize)
            if (ids.isEmpty()) break
            for (id in ids) {
                linkDao.deleteAllFor(RecordKind.PAGE, id)
                searchDao.deleteDoc(RecordKind.PAGE, id)
                dao.deletePageRow(id)
            }
            pages += ids.size
        }
        // AAC 说的话:和笔记一样,电脑确认过的才清(CONV-7)
        while (true) {
            val ids = db.assistantTurnDao().prunableIds(through, batchSize)
            if (ids.isEmpty()) break
            for (id in ids) searchDao.deleteDoc(RecordKind.ASSISTANT, id)
            db.assistantTurnDao().deleteIds(ids)
        }
        // 写笔记的记账(哪些段问过模型但没有笔记):转写都清掉了,这些行也没用了
        db.noteSectionDao().deleteThrough(through)
        return notes to pages
    }

    private fun within(usage: Long, policy: RetentionPolicy) =
        TextPruneResult(TextPruneResult.State.WITHIN_BUDGET, usage, usage, policy.textBudgetBytes)

    private fun over(usage: Long, policy: RetentionPolicy, blocker: TextPruneResult.Blocker) =
        TextPruneResult(TextPruneResult.State.OVER_BUDGET, usage, usage, policy.textBudgetBytes, blocker = blocker)

    companion object {
        const val DAY_MS = 24L * 60 * 60 * 1000

        /** 不管预算多紧,这么近的文字记录不从手机清。 */
        const val MIN_TEXT_AGE_MS = 30 * DAY_MS

        /** store_meta 键:手机上的文字清到了哪个时间点。 */
        const val KEY_TEXT_PRUNED_THROUGH = "prune.textThroughMs"

        /** 一次文字清理最多做几轮"清一批 → 整理索引 → 重新量"。 */
        private const val MAX_ROUNDS = 6
    }
}
