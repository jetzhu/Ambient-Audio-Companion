package com.jetzhu.aac.records

import androidx.room.withTransaction
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.ForgottenSpanEntity
import com.jetzhu.aac.data.NoteEntity
import com.jetzhu.aac.data.StoreMetaEntity
import java.time.ZoneId
import java.util.TreeSet
import java.util.UUID

/** 忘掉一段之前先看一眼:会删掉多少。不删任何东西。 */
data class ForgetPreview(
    val startMs: Long,
    val endMs: Long,
    /** 会删掉几句转写 */
    val segments: Int,
    /** 会删掉几条笔记 */
    val notes: Int,
    /** 会拿掉几个页面(每日摘要),之后照剩下的笔记重写 */
    val pages: Int,
    /** 会删掉几片音频(整片删) */
    val audioFiles: Int,
    val audioBytes: Long,
    /** 这几片音频里,落在这一段**外面**的有多长(毫秒)。它们跟着整片一起删,文字留着 */
    val extraAudioMs: Long,
    /** 这一段外面、还没转出文字的话有几句:音频一删,这几句就什么都不剩了 */
    val untranscribedOutside: Int,
    /** 会连带删掉几条 AAC 在对话里说的话(CONV-15) */
    val aacTurns: Int = 0,
) {
    val isEmpty: Boolean get() = segments == 0 && notes == 0 && audioFiles == 0 && aacTurns == 0
}

data class ForgetResult(
    /** 留下的记号的 id */
    val id: String,
    val startMs: Long,
    val endMs: Long,
    val segments: Int,
    val notes: Int,
    val pages: Int,
    val audioFiles: Int,
    val audioBytes: Long,
    /** 没删掉的音频文件有几个(记号留着"没清干净",之后 [Forgetter.finishPending] 再试) */
    val audioFailed: Int,
    /** 涉及哪几天(那几天的笔记和摘要要重新看一遍) */
    val days: List<String>,
    /** 删掉了几条 AAC 说的话 */
    val aacTurns: Int = 0,
) {
    val complete: Boolean get() = audioFailed == 0
}

/**
 * 忘掉一段时间(FGT-1;规则见 protocol/records.md §5a)。用户说"把刚才这一小时忘掉",这里做的是:
 *
 * 1. **留一个记号**(forgotten_spans 里一行,只有起止时间)。从这一刻起,落在这段时间里的转写段不再写入、
 *    生成器不再为它写笔记;以后删除靠它传到电脑(FGT-2,第 4 步)。
 * 2. **删文字**,和记号在同一个事务里:这段时间里的转写段和它们的索引条目;和这段时间有重叠的笔记(整条,不留墓碑 ——
 *    挡住重新生成的是记号,不是墓碑;笔记里没被忘掉的那部分,之后照剩下的转写重写);引用了这些笔记的页面
 *    (每日摘要:整页拿掉,等模型照剩下的笔记重写);写笔记的记账。
 * 3. **删音频**:和这段时间有交集的音频切片**整片删**(切片是加密的整文件,不在里面挖洞)。
 *    所以切片里落在这段时间外面的音频也没了,那部分的文字留着。文件删不掉时记号留着"没清干净",下次再试。
 *
 * 不能撤销。已经发给云端模型的内容、用户导出去的文件,这里够不着。
 *
 * 和别的几种"删"不是一回事(FGT-3):删一条笔记([RecordStore.deleteNote])只动那条笔记,转写还在;
 * 保留期清理([RetentionManager])是自动的,只清手机这一份;抹掉手机上的全部记录是 [PhoneEraser]。
 *
 * @param deleteFile 删一个音频文件(相对路径)。返回 true = 文件已不存在(删掉了,或本来就没有)。
 */
class Forgetter(
    private val db: AacDatabase,
    private val store: RecordStore,
    private val deleteFile: (relativePath: String) -> Boolean,
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val deviceZone: () -> ZoneId = ZoneId::systemDefault,
) {
    private val dao = db.forgetDao()
    private val noteDao = db.noteDao()
    private val pageDao = db.pageDao()
    private val linkDao = db.recordLinkDao()
    private val searchDao = db.searchDao()
    private val retentionDao = db.retentionDao()
    private val turnDao = db.assistantTurnDao()

    /**
     * 把要忘掉的时间段收拾成能用的:结束时间不能在将来(忘掉的是已经发生的;将来的事用暂停),开始必须早于结束。
     * @return null = 这不是一段可以忘掉的时间
     */
    fun normalize(startMs: Long, endMs: Long): Pair<Long, Long>? {
        val end = minOf(endMs, now())
        return if (startMs < end) startMs to end else null
    }

    /** 看一眼会删掉多少,不删任何东西。 */
    suspend fun preview(startMs: Long, endMs: Long): ForgetPreview {
        val (s, e) = normalize(startMs, endMs) ?: return ForgetPreview(startMs, endMs, 0, 0, 0, 0, 0, 0, 0)
        val turns = turnDao.listAll()
        val doomed = turns.filter { it.id in assistantTurnsToForget(turns, s, e) }
        val notes = (liveNotesIn(s, e) + doomed.flatMap { liveNotesIn(it.startMs, it.endMs) }).distinctBy { it.id }
        val audio = dao.audioOverlapping(s, e)
        return ForgetPreview(
            startMs = s,
            endMs = e,
            segments = dao.countSegments(s, e),
            notes = notes.size,
            pages = pagesDrawingOn(notes).size,
            audioFiles = audio.size,
            audioBytes = audio.sumOf { it.fileSizeBytes },
            extraAudioMs = audio.sumOf { a ->
                val inside = (minOf(e, a.endTime) - maxOf(s, a.startTime)).coerceAtLeast(0L)
                ((a.endTime - a.startTime) - inside).coerceAtLeast(0L)
            },
            untranscribedOutside = dao.countUntranscribedOutside(s, e),
            aacTurns = doomed.size,
        )
    }

    /**
     * 忘掉 [[startMs], [endMs]) 这段时间。
     * @param liveCaptureId 正在录的那一片的采集 id(有的话):它的行不能删,还有话要往上挂
     * @throws IllegalArgumentException 时间段不成立(整个在将来,或者开始不早于结束)
     */
    suspend fun forget(startMs: Long, endMs: Long, liveCaptureId: String? = null): ForgetResult {
        val (s, e) = normalize(startMs, endMs) ?: throw IllegalArgumentException("要忘掉的时间段不成立: $startMs..$endMs")
        val id = newId()
        // 和索引追赶互斥:不然它可能把一句刚读到的话写进索引,而那句话这边正好删了
        val text = store.indexer.exclusively {
            db.withTransaction {
                dao.insert(ForgottenSpanEntity(id = id, startMs = s, endMs = e, createdAt = now()))
                removeText(s, e, liveCaptureId)
            }
        }
        val audio = removeAudio(s, e, liveCaptureId)
        if (audio.failed == 0) dao.markApplied(id, now())
        return ForgetResult(
            id = id, startMs = s, endMs = e,
            segments = text.segments, notes = text.notes, pages = text.pages,
            audioFiles = audio.deleted, audioBytes = audio.bytes, audioFailed = audio.failed,
            days = text.days,
            aacTurns = text.aacTurns,
        )
    }

    /**
     * 把上次没清干净的补上:音频文件当时没删掉的(I/O 出错),或者删到一半进程被杀的。
     * 启动时、每次忘掉之后各调一次;没有要补的时只是一次小查询。
     * @return 这次清干净了几个记号
     */
    suspend fun finishPending(liveCaptureId: String? = null): Int {
        var done = 0
        for (span in dao.listUnapplied()) {
            // 文字和记号是同一个事务删的,这里只可能剩音频;转写再删一遍是为了万一(幂等,正常一句都删不到)
            store.indexer.exclusively {
                db.withTransaction { removeText(span.startMs, span.endMs, liveCaptureId) }
            }
            if (removeAudio(span.startMs, span.endMs, liveCaptureId).failed == 0) {
                dao.markApplied(span.id, now())
                done++
            }
        }
        return done
    }

    // ------------------------------------------------------------------ 内部

    private data class TextRemoved(val segments: Int, val notes: Int, val pages: Int, val days: List<String>, val aacTurns: Int = 0)

    private data class AudioRemoved(val deleted: Int, val bytes: Long, val failed: Int)

    /** 删这段时间里的文字。调用方已在事务内。 */
    private suspend fun removeText(s: Long, e: Long, liveCaptureId: String?): TextRemoved {
        val fallback = deviceZone()
        // 涉及哪几天:那几天剩下的转写要重新切段、重写笔记和摘要
        val days = TreeSet<String>()
        for (m in dao.segmentMoments(s, e)) days += DayClock.dayKey(m.atMs, DayClock.zone(m.timeZone, fallback))
        // 删完之后可能成了空壳的采集:有话被删掉的,和时间上碰到这一段的
        val captures = LinkedHashSet<String>().apply {
            addAll(dao.captureIdsOfSegments(s, e))
            addAll(dao.captureIdsTouching(s, e))
        }

        searchDao.deleteSegmentDocsBetween(RecordKind.SEGMENT, s, e)
        val segments = dao.deleteSegments(s, e)

        // AAC 说的话(CONV-15,第 9.6 节的五条):连带它们说话那段时间的笔记一起删、重写
        val turns = turnDao.listAll()
        val doomedIds = assistantTurnsToForget(turns, s, e)
        val doomed = turns.filter { it.id in doomedIds }
        if (doomedIds.isNotEmpty()) {
            for (id in doomedIds) searchDao.deleteDoc(RecordKind.ASSISTANT, id)
            turnDao.deleteIds(doomedIds.toList())
        }
        for (t in doomed) days += DayClock.dayKey(t.startMs, DayClock.zone(dao.timeZoneAt(t.startMs), fallback))

        val notes = (liveNotesIn(s, e) + doomed.flatMap { liveNotesIn(it.startMs, it.endMs) }).distinctBy { it.id }
        val pages = pagesDrawingOn(notes)
        for (n in notes) days += dayOf(n, fallback)
        for (pageId in pages) {
            val page = pageDao.getById(pageId) ?: continue
            store.purgePage(pageId)
            // 日摘要:连"照哪些笔记写的"也清掉,这一天的摘要从此算没写过
            if (page.kind == PageKind.DAY) searchDao.deleteMeta(MetaKeys.dayDigest(page.pageKey))
        }
        for (n in notes) store.purgeNote(n.id)
        dao.deleteSections(s, e)

        val t = now().toString()
        for (day in days) searchDao.putMeta(StoreMetaEntity(MetaKeys.dayRedo(day), t))

        // 本来就没有音频、现在话也删光了的采集:行也删掉
        for (id in captures) dropIfEmpty(id, liveCaptureId)
        return TextRemoved(segments, notes.size, pages.size, days.toList(), doomed.size)
    }

    /** 删和这段时间有交集的音频切片(整片)。先删文件再改库:中途被杀只会留下"路径指着已经没有的文件",下次补清。 */
    private suspend fun removeAudio(s: Long, e: Long, liveCaptureId: String?): AudioRemoved {
        var deleted = 0
        var bytes = 0L
        var failed = 0
        for (a in dao.audioOverlapping(s, e)) {
            if (!deleteFile(a.filePath)) {
                failed++
                continue
            }
            db.withTransaction {
                retentionDao.clearAudio(a.id)
                dropIfEmpty(a.id, liveCaptureId)
            }
            deleted++
            bytes += a.fileSizeBytes
        }
        return AudioRemoved(deleted, bytes, failed)
    }

    /** 采集既没有音频也没有转写了,就把行删掉。正在录的那一片不删。 */
    private suspend fun dropIfEmpty(captureId: String, liveCaptureId: String?) {
        if (captureId == liveCaptureId) return
        if (dao.deleteCaptureIfEmpty(captureId) > 0) retentionDao.deleteMark(captureId)
    }

    /** 和这段时间真有重叠的笔记(不含墓碑:墓碑里已经没有内容了)。用户改过的也算 —— 它写的就是这段时间里的事。 */
    private suspend fun liveNotesIn(s: Long, e: Long): List<NoteEntity> =
        noteDao.listOverlappingAll(s, e).filter { it.deletedAt == null }

    /**
     * 哪些页面是照这些笔记写的:和它们有链接的页面(每日摘要 —contains→ 笔记;以后的人物页是 笔记 —mentions→ 页面),
     * 加上这些笔记所在那几天的日页面(万一链接没写上)。已经是墓碑的不算。
     */
    private suspend fun pagesDrawingOn(notes: List<NoteEntity>): List<String> {
        if (notes.isEmpty()) return emptyList()
        val fallback = deviceZone()
        val ids = LinkedHashSet<String>()
        for (n in notes) {
            linkDao.linksTo(RecordKind.NOTE, n.id).filter { it.fromKind == RecordKind.PAGE }.forEach { ids += it.fromId }
            linkDao.linksFrom(RecordKind.NOTE, n.id).filter { it.toKind == RecordKind.PAGE }.forEach { ids += it.toId }
            pageDao.getByKey(PageKind.DAY, dayOf(n, fallback))?.let { ids += it.id }
        }
        return ids.filter { pageDao.getById(it)?.deletedAt == null }
    }

    companion object {
        /**
         * 忘掉 [s, e) 时要删的 AAC 的话(protocol/records.md §5a;设计第 9.6 节)。满足任何一条就删:
         * 1. 它说话的时间和这一段重叠;2. 它回答的那一轮用户的话和这一段重叠;3. 给模型看过的记录碰到这一段;
         * 4. 同一条线里排在被删的某一条后面的;5. 给模型看过的记录碰到**被删的某一条说话的时间**(一直查到没有新的)。
         * 宁可多删。
         */
        fun assistantTurnsToForget(all: List<com.jetzhu.aac.data.AssistantTurnEntity>, s: Long, e: Long): Set<String> {
            // 和转写段同一个算法:开始在结束之前,并且说进了这一段(没有长度的,开始在这一段里)
            fun hit(a: Long, b: Long, x: Long, y: Long) = a < y && (b > x || a >= x)
            val spans = all.associate { it.id to RecordStore.assistantSpans(it.sources) }
            val out = LinkedHashSet<String>()
            for (t in all) {
                val r1 = hit(t.startMs, t.endMs, s, e)
                val rs = t.replyToStartMs; val re = t.replyToEndMs
                val r2 = rs != null && re != null && hit(rs, re, s, e)
                val r3 = spans[t.id].orEmpty().any { (a, b) -> hit(a, b, s, e) }
                if (r1 || r2 || r3) out += t.id
            }
            while (true) {
                val before = out.size
                val gone = all.filter { it.id in out }
                // 4:同一条线里后面的
                val firstSeq = HashMap<String, Int>()
                for (g in gone) firstSeq[g.threadId] = minOf(firstSeq[g.threadId] ?: Int.MAX_VALUE, g.seq)
                for (t in all) if (t.id !in out && (firstSeq[t.threadId] ?: Int.MAX_VALUE) < t.seq) out += t.id
                // 5:引用了被删的那一条说话的时间
                for (t in all) if (t.id !in out && gone.any { g -> spans[t.id].orEmpty().any { (a, b) -> hit(a, b, g.startMs, g.endMs + 1) } }) out += t.id
                if (out.size == before) return out
            }
        }
    }

    /** 这条笔记算哪一天:按它开始那一刻录音时的时区(和写笔记时的算法一致)。 */
    private suspend fun dayOf(note: NoteEntity, fallback: ZoneId): String =
        DayClock.dayKey(note.startMs, DayClock.zone(dao.timeZoneAt(note.startMs), fallback))
}
