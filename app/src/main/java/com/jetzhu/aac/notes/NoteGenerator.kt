package com.jetzhu.aac.notes

import com.jetzhu.aac.query.CallTag
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.NoteEntity
import com.jetzhu.aac.data.NoteSectionEntity
import com.jetzhu.aac.data.NoteWithItems
import com.jetzhu.aac.data.PageEntity
import com.jetzhu.aac.data.SegmentForNotes
import com.jetzhu.aac.data.StoreMetaEntity
import com.jetzhu.aac.records.DayClock
import com.jetzhu.aac.records.LinkRelation
import com.jetzhu.aac.records.MetaKeys
import com.jetzhu.aac.records.NoteInput
import com.jetzhu.aac.records.PageInput
import com.jetzhu.aac.records.PageKind
import com.jetzhu.aac.records.RecordKind
import com.jetzhu.aac.records.RecordRef
import com.jetzhu.aac.records.RecordStore
import com.jetzhu.aac.records.SaveResult
import androidx.room.withTransaction
import java.security.MessageDigest
import java.time.ZoneId

/** 模型的一次答复,和它是谁答的(记到笔记的 generator 上)。 */
data class LlmAnswer(val text: String, val source: String)

/** 一段转写现在的状态。 */
enum class SectionState {
    /** 还在进行(刚说完话不久),等它结束 */
    OPEN,

    /** 话太少,不值得写 */
    SHORT,

    /** 有笔记,不用动 */
    NOTED,

    /** 这段时间里有用户改过或者删过的笔记:生成器不碰(REC-5、NOTE-2a) */
    KEPT,

    /** 模型看过了,认为没有值得记的内容 */
    EMPTY,

    /** 上次没写成,过一阵再试 */
    WAITING,

    /** 该写了:没写过;或者转写后来变好了;或者上次没写成、到了再试的时候 */
    TODO,

    /** 「我的电脑」替这个人写笔记,这段转写电脑已经有了:由电脑写,写好后同步回来(NOTE-11、NOTE-12) */
    ON_PC,
}

data class SectionStatus(
    val section: Section,
    val state: SectionState,
    /** [SectionState.WAITING] 时:上次为什么没写成 */
    val detail: String? = null,
)

/** 某一天的全貌:转写切成了哪些段、各是什么状态、已经有哪些笔记、日摘要在不在。 */
class DayPlan(
    val dayKey: String,
    /** 显示这一天的时间用的时区:当天第一句话录的时候的时区;没有转写就是手机现在的时区 */
    val zone: ZoneId,
    /** 这一天已经过完了(当地过了第二天凌晨 4 点) */
    val dayOver: Boolean,
    val sections: List<SectionStatus>,
    /** 属于这一天的笔记(不含删掉的),按时间正序 */
    val notes: List<NoteWithItems>,
    val digest: PageEntity?,
    /** 日摘要落后于笔记了(笔记有增减或者重写过) */
    val digestStale: Boolean,
    /** 某一刻录音时的时区(显示笔记的时间用) */
    val zoneAt: (Long) -> ZoneId,
    /** 这一天里用户忘掉的时间段(开始, 结束),按时间正序,重叠的已经并在一起。只有时间,给界面写一句"这段时间忘掉了" */
    val forgotten: List<Pair<Long, Long>> = emptyList(),
) {
    val todo: Int get() = sections.count { it.state == SectionState.TODO }
    val waiting: Int get() = sections.count { it.state == SectionState.WAITING }
    val hasSpeech: Boolean get() = sections.any { it.section.spoken.isNotEmpty() }
}

enum class DigestResult { NOT_DUE, NO_NOTES, WRITTEN, KEPT, FAILED }

enum class DigestMode {
    NEVER,

    /** 自动:这一天的段都写完了才汇总;当天还没过完时隔一阵才重写一次 */
    IF_DUE,

    /** 用户点的:笔记有变化就重写 */
    FORCE,
}

data class DayReport(
    val dayKey: String,
    val written: Int,
    val empty: Int,
    val failed: Int,
    val kept: Int,
    val digest: DigestResult,
    /** 这一轮之后还有几段该写而没写 */
    val remaining: Int,
    /** 中途停下的原因(模型连不上之类);正常跑完为 null。不含转写内容 */
    val stoppedBy: String?,
) {
    /** 问了几次模型 */
    val calls: Int get() = written + empty + failed + kept + if (digest == DigestResult.WRITTEN || digest == DigestResult.KEPT || digest == DigestResult.FAILED) 1 else 0
}

/**
 * 把转写写成笔记(c 层),再把一天的笔记汇总成每日摘要(d 层的日页面)。构建顺序第 2 步,NOTE-1 到 NOTE-4。
 *
 * 一轮做什么([run]):
 * 1. 取这一天的转写,切成段([Sectioner]);
 * 2. 逐段看状态([SectionState]),该写的段各问一次模型,读答复([NoteParser]),经 [RecordStore] 写入;
 * 3. 段都写完了,把当天的笔记交给模型汇总成日摘要。
 *
 * 规矩:
 * - **笔记认段靠时间范围。** 同一段再写一次是更新同一条笔记;分法变了,新笔记换掉重叠的旧笔记(RecordStore 负责)。
 * - **用户改过 / 删过的那段时间不碰**,连模型都不问。
 * - **用户忘掉的时间段(FGT-1)是段的边界**,那段时间里也已经没有转写了。问模型要花几秒到几十秒,
 *   这期间用户可能正好忘掉了这一段:答复回来之后先看一眼,碰到忘掉的时间就扔掉,不写(日摘要同理)。
 * - **转写变好了才重写**:高质量重转之后([Section.stamp] 比笔记的 sourceStamp 新),并且这一段不再有等着重转的话,
 *   或者已经等了 [REFRESH_WAIT_MS]。每段正常最多问两次模型。
 * - **失败不硬撞**:模型连不上时这一轮就此停下;没写成的段记下来,下次隔一阵再试。
 * - 日志里只有数目和原因,**没有转写和笔记的内容**。
 *
 * 这个类不读设置、不碰网络:用哪个模型、什么时候跑,由 [NotesRunner] 接线。所以可以整个在单元测试里跑。
 *
 * @param ask 问一次模型(系统提示,用户消息)
 * @param repassConfigured 有没有配高质量重转(配了,普通的话也会被重转,文字还会变好)
 * @param leaveToPc 「我的电脑」替这个人写笔记时(NOTE-12):电脑已经有了的转写到哪一刻为止(在这之前结束的段留给电脑写);
 *   电脑不写笔记时为 null。不为 null 时手机只给电脑还没有的那段时间写**临时稿**,也不写日摘要(电脑写的会同步回来)
 */
class NoteGenerator(
    private val db: AacDatabase,
    private val store: RecordStore,
    private val ask: suspend (system: String, user: String, tag: CallTag) -> AacResult<LlmAnswer>,
    private val now: () -> Long = System::currentTimeMillis,
    private val deviceZone: () -> ZoneId = ZoneId::systemDefault,
    private val repassConfigured: () -> Boolean = { false },
    private val leaveToPc: suspend () -> Long? = { null },
) {
    private val sectionDao = db.noteSectionDao()
    private val metaDao = db.searchDao()
    private val forgetDao = db.forgetDao()

    /**
     * 看一眼这一天:不问模型、不改任何东西。
     * @param manual 用户点的:上次失败的段不用等,现在就算该写
     */
    suspend fun plan(dayKey: String, manual: Boolean = false): DayPlan {
        val (wideStart, wideEnd) = DayClock.widest(dayKey)
        val fallback = deviceZone()
        val repass = repassConfigured()
        // 先按"这一天在任何时区可能覆盖的范围"取,再逐行按各自录音时的时区判断属不属于这一天
        val all = db.transcriptDao().listForNotes(wideStart, wideEnd).map { it.toLine(fallback, repass) }
        val mine = all.filter { DayClock.dayKey(it.startMs, it.zone) == dayKey }
        val zoneAt: (Long) -> ZoneId = { t ->
            // 这一刻(或者之前最近)的那句话录的时候的时区
            val at = all.binarySearchBy(t) { it.startMs }.let { if (it >= 0) it else -it - 2 }
            (all.getOrNull(at) ?: all.firstOrNull())?.zone ?: fallback
        }
        val t = now()
        val dayOver = DayClock.dayKey(t, mine.lastOrNull()?.zone ?: fallback) > dayKey
        // 用户忘掉的时间段:前后的话不并成一段
        val forgotten = forgetDao.listOverlapping(wideStart, wideEnd)
        val sections = Sectioner.cut(mine, t, dayOver, forgottenEnds = forgotten.map { it.endMs })
        val existing = db.noteDao().listOverlappingAll(wideStart, wideEnd)
        val books = sectionDao.listBetween(wideStart, wideEnd).associateBy { it.startMs to it.endMs }
        val notes = store.notesBetween(wideStart, wideEnd)
            .filter { DayClock.dayKey(it.note.startMs, zoneAt(it.note.startMs)) == dayKey }
        val zone = mine.firstOrNull()?.zone ?: fallback
        val (dayStart, dayEnd) = DayClock.range(dayKey, zone)
        val pcUntil = leaveToPc()
        return DayPlan(
            dayKey = dayKey,
            zone = zone,
            dayOver = dayOver,
            sections = sections.map { status(it, existing, books[it.startMs to it.endMs], t, manual, pcUntil) },
            notes = notes,
            digest = store.page(PageKind.DAY, dayKey),
            // 电脑替这个人写日摘要时,手机不记它的指纹,也不重写:新不新由电脑管
            digestStale = pcUntil == null && notes.isNotEmpty() && digestMark(dayKey)?.first != fingerprint(notes),
            zoneAt = zoneAt,
            forgotten = mergeSpans(forgotten.filter { it.startMs < dayEnd && it.endMs > dayStart }.map { it.startMs to it.endMs }),
        )
    }

    /** 把有重叠、首尾相接的时间段并成一段(给界面看的:忘掉过两次的同一段时间只写一次)。 */
    private fun mergeSpans(spans: List<Pair<Long, Long>>): List<Pair<Long, Long>> {
        val out = ArrayList<Pair<Long, Long>>()
        for (s in spans.sortedBy { it.first }) {
            val last = out.lastOrNull()
            if (last != null && s.first <= last.second) out[out.size - 1] = last.first to maxOf(last.second, s.second) else out.add(s)
        }
        return out
    }

    private fun status(
        s: Section, existing: List<NoteEntity>, book: NoteSectionEntity?, t: Long, manual: Boolean, pcUntil: Long?,
    ): SectionStatus {
        if (!s.closed) return SectionStatus(s, SectionState.OPEN)
        val over = existing.filter { it.startMs < s.endMs && it.endMs > s.startMs }
        if (over.any { it.deletedAt != null || it.userEdited }) return SectionStatus(s, SectionState.KEPT)
        if (!Sectioner.worthANote(s)) return SectionStatus(s, SectionState.SHORT)
        // 电脑替这个人写笔记,这段转写电脑已经有了:留给电脑(已经有的笔记,包括手机先写的临时稿,由电脑那一版换掉)
        if (pcUntil != null && s.endMs <= pcUntil) return SectionStatus(s, if (over.isEmpty()) SectionState.ON_PC else SectionState.NOTED)
        // 文字还会变好的段先不急着重写:等重转完,最多等 REFRESH_WAIT_MS
        val settled = !s.awaitingRepass || t - s.endMs >= REFRESH_WAIT_MS
        val exact = over.singleOrNull()?.takeIf { it.startMs == s.startMs && it.endMs == s.endMs }
        if (exact != null) {
            val improved = s.stamp > exact.sourceStamp && settled
            return SectionStatus(s, if (improved) SectionState.TODO else SectionState.NOTED)
        }
        if (over.isNotEmpty()) return SectionStatus(s, SectionState.TODO)      // 以前按别的分法写的:换掉
        when (book?.outcome) {
            NoteSectionEntity.OUTCOME_EMPTY ->
                if (!(s.stamp > book.sourceStamp && settled)) return SectionStatus(s, SectionState.EMPTY)
            NoteSectionEntity.OUTCOME_FAILED ->
                if (!manual && t < book.triedAt + retryDelay(book.attempts)) {
                    return SectionStatus(s, SectionState.WAITING, book.detail)
                }
        }
        return SectionStatus(s, SectionState.TODO)
    }

    /**
     * 给这一天写笔记:该写的段各问一次模型,然后看要不要写日摘要。
     * @param limit 这一轮最多问几段(自动跑时用,免得一次跑太久)
     * @param onProgress (已经处理了几段, 这一轮一共几段)
     */
    suspend fun run(
        dayKey: String,
        limit: Int = Int.MAX_VALUE,
        digest: DigestMode = DigestMode.IF_DUE,
        manual: Boolean = false,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): DayReport {
        // 在读这一天的转写**之前**记下"记录被抹掉过几次":下面每一段的文字都是这时候读出来放在内存里的,
        // 之后记录要是被抹掉了,这些文字就不能再发给模型,照它们写的答复也不能存
        val epoch = eraseEpoch()
        // 电脑替这个人写笔记时:手机写的只是临时稿,日摘要由电脑写
        val provisional = leaveToPc() != null
        val todo = plan(dayKey, manual).sections.filter { it.state == SectionState.TODO }.take(limit)
        var written = 0
        var empty = 0
        var failed = 0
        var kept = 0
        var unreadable = 0
        var stoppedBy: String? = null
        for ((i, item) in todo.withIndex()) {
            onProgress(i, todo.size)
            when (val outcome = writeNote(item.section, epoch, provisional)) {
                Outcome.Written -> written++
                Outcome.Empty -> empty++
                Outcome.Kept -> kept++
                is Outcome.Unreadable -> {
                    failed++
                    // 一两段读不懂可能是那段内容的问题;连着读不懂多半是这个模型不听话,别再花钱了
                    if (++unreadable >= MAX_UNREADABLE) {
                        stoppedBy = "模型的答复连着 $unreadable 次不是约定的格式(${outcome.why})"
                        break
                    }
                }
                is Outcome.CallFailed -> {
                    failed++
                    stoppedBy = outcome.message
                    break
                }
            }
        }
        onProgress(todo.size, todo.size)
        // 同样,在读这一天的笔记之前记下"忘掉过几段":摘要是照这时候读到的笔记写的
        val forgottenBefore = forgetDao.count()
        val after = plan(dayKey, manual)
        val digestResult = if (stoppedBy != null || provisional) DigestResult.NOT_DUE else writeDigest(after, digest, epoch, forgottenBefore)
        val report = DayReport(dayKey, written, empty, failed, kept, digestResult, after.todo, stoppedBy)
        // 忘掉一段之后记下的"这一天要重新看一遍":笔记和摘要都跟上了,就清掉这个记号
        val caughtUp = stoppedBy == null && after.todo == 0 && after.waiting == 0 && (provisional || when (digestResult) {
            DigestResult.FAILED -> false
            DigestResult.NOT_DUE -> !after.digestStale
            else -> true
        })
        if (caughtUp) metaDao.deleteMeta(MetaKeys.dayRedo(dayKey))
        if (report.calls > 0) Logger.i(TAG, "笔记 $dayKey: $report")
        return report
    }

    private sealed interface Outcome {
        data object Written : Outcome
        data object Empty : Outcome
        data object Kept : Outcome
        data class Unreadable(val why: String) : Outcome
        data class CallFailed(val message: String) : Outcome
    }

    /** 这部手机上的记录被整个抹掉过几次(见 [MetaKeys.ERASE_EPOCH])。 */
    private suspend fun eraseEpoch(): String = metaDao.getMeta(MetaKeys.ERASE_EPOCH) ?: "0"

    /** 这一段的文字读出来之后,用户把它(或者其中一部分)忘掉了,或者把手机上的记录整个抹掉了。 */
    private suspend fun gone(section: Section, epoch: String): Boolean =
        forgetDao.overlaps(section.startMs, section.endMs) || eraseEpoch() != epoch

    /**
     * @param epoch 读这一段的文字之前的 [eraseEpoch]
     * @param provisional 写成临时稿(电脑替这个人写笔记,只是电脑暂时还没有这段转写)
     */
    private suspend fun writeNote(section: Section, epoch: String, provisional: Boolean): Outcome {
        // 已经删掉的话不再发给模型(这一轮开始之后才删的:这一段的文字还在内存里)
        if (gone(section, epoch)) return Outcome.Kept
        // AAC 在这一段里说的话(回答这一段里的话的,或者说在这一段时间里的):不编行号,条目不从它出
        val aac = db.assistantTurnDao().listBetween(section.startMs, section.endMs + AAC_TAIL_MS).filter { t ->
            t.startMs <= section.endMs || (t.replyToStartMs ?: Long.MIN_VALUE) in section.startMs..section.endMs
        }
        val asked = ask(NotePrompts.NOTE_SYSTEM, NotePrompts.noteUser(section, aac), CallTag(CallTag.NOTE, section.startMs, section.endMs))
        // 问模型的这段时间里删的:答复是照已经删掉的转写写的,扔掉,也不记账。写入时在事务里还会再挡一次。
        if (gone(section, epoch)) return Outcome.Kept
        val answer = when (val r = asked) {
            is AacResult.Success -> r.value
            is AacResult.Failure -> {
                val why = r.error.message.take(200)
                book(section, NoteSectionEntity.OUTCOME_FAILED, why)
                return Outcome.CallFailed(why)
            }
        }
        return when (val draft = NoteParser.parseNote(answer.text, section.spoken.map { it.startMs })) {
            is NoteDraft.Unreadable -> {
                book(section, NoteSectionEntity.OUTCOME_FAILED, draft.why)
                Outcome.Unreadable(draft.why)
            }
            is NoteDraft.Nothing -> {
                book(section, NoteSectionEntity.OUTCOME_EMPTY, null)
                Outcome.Empty
            }
            is NoteDraft.Note -> db.withTransaction {
                // 和"抹掉"的事务谁先谁后都不会留下照旧转写写的笔记(忘掉的时间段由 RecordStore 在同一个事务里查)
                if (eraseEpoch() != epoch) return@withTransaction Outcome.Kept
                val saved = store.saveGeneratedNote(
                    NoteInput(
                        startMs = section.startMs,
                        endMs = section.endMs,
                        title = draft.title,
                        summary = draft.summary,
                        language = draft.language,
                        items = draft.items,
                        sourceStamp = section.stamp,
                        generator = answer.source,
                        promptVersion = NotePrompts.NOTE_VERSION,
                        provisional = provisional,
                    )
                )
                sectionDao.delete(section.startMs, section.endMs)
                if (saved is SaveResult.Saved) Outcome.Written else Outcome.Kept
            }
        }
    }

    /** 记一笔"这一段问过了,没有笔记"。失败的累计次数,下次隔得更久。 */
    private suspend fun book(section: Section, outcome: String, detail: String?) {
        val before = sectionDao.listBetween(section.startMs, section.startMs + 1).firstOrNull { it.endMs == section.endMs }
        val attempts = if (outcome == NoteSectionEntity.OUTCOME_FAILED) {
            (before?.takeIf { it.outcome == NoteSectionEntity.OUTCOME_FAILED }?.attempts ?: 0) + 1
        } else 0
        sectionDao.upsert(
            NoteSectionEntity(
                startMs = section.startMs,
                endMs = section.endMs,
                outcome = outcome,
                sourceStamp = section.stamp,
                promptVersion = NotePrompts.NOTE_VERSION,
                attempts = attempts,
                triedAt = now(),
                detail = detail,
            )
        )
    }

    /** 每日摘要(NOTE-4):把这一天的笔记交给模型汇总,写成日页面,并把页面链接到这些笔记(REC-1)。 */
    private suspend fun writeDigest(plan: DayPlan, mode: DigestMode, epoch: String, forgottenBefore: Int): DigestResult {
        if (mode == DigestMode.NEVER) return DigestResult.NOT_DUE
        val notes = plan.notes
        if (notes.isEmpty()) return DigestResult.NO_NOTES
        val mark = digestMark(plan.dayKey)
        val print = fingerprint(notes)
        if (mark?.first == print) return DigestResult.NOT_DUE                  // 已经是照这些笔记写的
        if (mode == DigestMode.IF_DUE) {
            if (plan.todo > 0) return DigestResult.NOT_DUE                     // 还有段没写,写完再汇总
            // 当天还没过完:笔记一条条冒出来,不必每条都重写一次摘要
            if (!plan.dayOver && now() - (mark?.second ?: 0L) < DIGEST_MIN_INTERVAL_MS) return DigestResult.NOT_DUE
        }
        // [forgottenBefore] / [epoch] 是读这些笔记之前记下的"忘掉过几段"、"抹掉过几次"。现在变了,说明这期间用户又忘掉了
        // 一段(或者抹掉了记录):这些笔记可能已经删了,不发给模型;答复回来时变了,那份摘要扔掉,下一轮照剩下的重写
        if (forgetDao.count() != forgottenBefore || eraseEpoch() != epoch) return DigestResult.NOT_DUE
        val tag = CallTag.covering(CallTag.DIGEST, notes.map { it.note.startMs to it.note.endMs })
        val answer = when (val r = ask(NotePrompts.DIGEST_SYSTEM, NotePrompts.digestUser(plan.dayKey, notes, plan.zoneAt), tag)) {
            is AacResult.Success -> r.value
            is AacResult.Failure -> return DigestResult.FAILED
        }
        val body = NoteParser.parseDigest(answer.text) ?: return DigestResult.FAILED
        // 检查和写入在同一个事务里:和"忘掉"的事务谁先谁后都不会留下照旧内容写的摘要
        return db.withTransaction {
            if (forgetDao.count() != forgottenBefore || eraseEpoch() != epoch) return@withTransaction DigestResult.NOT_DUE
            val saved = store.saveGeneratedPage(
                PageInput(
                    kind = PageKind.DAY,
                    key = plan.dayKey,
                    title = plan.dayKey,
                    body = body,
                    startMs = notes.first().note.startMs,
                    endMs = notes.maxOf { it.note.endMs },
                    generator = answer.source,
                    promptVersion = NotePrompts.DIGEST_VERSION,
                )
            )
            // 被用户改过 / 删过的日页面写不进去:也记下指纹,免得每一轮都白问一次
            metaDao.putMeta(StoreMetaEntity(digestMetaKey(plan.dayKey), "$print@${now()}"))
            if (saved !is SaveResult.Saved) return@withTransaction DigestResult.KEPT
            store.setLinks(
                RecordRef(RecordKind.PAGE, saved.id),
                LinkRelation.CONTAINS,
                notes.map { RecordRef(RecordKind.NOTE, it.note.id) },
            )
            DigestResult.WRITTEN
        }
    }

    /** 上一次写日摘要时的(笔记指纹, 时间);没写过为 null。 */
    private suspend fun digestMark(dayKey: String): Pair<String, Long>? =
        metaDao.getMeta(digestMetaKey(dayKey))?.let { it.substringBefore('@') to (it.substringAfter('@', "").toLongOrNull() ?: 0L) }

    private fun SegmentForNotes.toLine(fallback: ZoneId, repass: Boolean): TranscriptLine {
        val better = qwenText?.takeIf { it.isNotBlank() }
        // 还会被重转的:占位段(needsQwen);配了高质量重转时,够长、不是近乎静音的普通段(和重转队列的条件一致)
        val queued = needsQwen == true ||
            (repass && text.length >= REPASS_MIN_CHARS && (audioRms == null || audioRms >= REPASS_MIN_RMS))
        return TranscriptLine(
            startMs = absoluteStartMs,
            endMs = maxOf(absoluteEndMs, absoluteStartMs),
            text = better ?: text,
            stamp = if (better != null) qwenAt ?: 0L else 0L,
            awaitingRepass = qwenAt == null && queued,
            zone = DayClock.zone(timeZone, fallback),
        )
    }

    companion object {
        /** 回答在一段结尾之后才说完:这么久之内、回答的是这一段里的话的,也算这一段的 */
        const val AAC_TAIL_MS = 120_000L

        private const val TAG = "Notes"

        /** 一段里还有话等着重转时,最多等多久就不等了、照现有的文字重写 */
        const val REFRESH_WAIT_MS = 24 * 60 * 60_000L

        /** 当天的日摘要最多多久重写一次(当天过完之后不受这个限制) */
        const val DIGEST_MIN_INTERVAL_MS = 3 * 60 * 60_000L

        /** 一轮里模型的答复连着几次读不懂就停 */
        const val MAX_UNREADABLE = 3

        /** 和重转队列一致的门槛(TranscriptSegmentDao.listPendingQwenReprocess) */
        private const val REPASS_MIN_CHARS = 5
        private const val REPASS_MIN_RMS = 0.02f

        /** 没写成的段隔多久再试:10 分钟起,每失败一次加 10 分钟,最多 2 小时 */
        fun retryDelay(attempts: Int): Long = attempts.coerceIn(1, 12) * 10 * 60_000L

        internal fun digestMetaKey(dayKey: String) = MetaKeys.dayDigest(dayKey)

        /** 日摘要是照哪些笔记、哪一版内容写的。勾待办不改变它(那不值得重写摘要);笔记增减、重写会改变它。 */
        internal fun fingerprint(notes: List<NoteWithItems>): String {
            val md = MessageDigest.getInstance("SHA-256")
            for (n in notes) {
                md.update("${n.note.id}\u0000${n.note.sourceStamp}\u0000${n.note.title}\u0000${n.note.summary}\u0001".toByteArray())
            }
            return md.digest().take(12).joinToString("") { "%02x".format(it) }
        }
    }
}
