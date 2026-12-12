package com.jetzhu.aac.ask

import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.TranscriptWithTime
import com.jetzhu.aac.records.NoteItemKind
import com.jetzhu.aac.records.PageKind
import com.jetzhu.aac.records.RecordKind
import com.jetzhu.aac.records.RecordStore
import com.jetzhu.aac.records.SearchRequest
import com.jetzhu.aac.records.SearchText
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 交给模型的一条材料。[handle] 是这次对话里的短编号(S12、I3、N2、D1),回答用它引用出处;
 * 代码检查引用的编号是不是真的给过模型(QA-4a)。
 */
data class Excerpt(
    val handle: String,
    val kind: Kind,
    /** 这条材料在时间轴上的位置(绝对 epoch ms) */
    val startMs: Long,
    val endMs: Long,
    val text: String,
    /** 条目:类型(见 [NoteItemKind]);笔记:标题;日摘要:日期;原话:null */
    val label: String?,
    /** 源记录:转写段 id / 条目的检索 refId / 笔记 id / 页面 id */
    val ref: String,
    /** 条目:负责人、截止日期、完成没有(给人看);其它为 null */
    val extra: String? = null,
) {
    enum class Kind(val prefix: Char) {
        /** 转写的原话(b 层,唯一的"证据") */
        SENTENCE('S'),
        /** 笔记里的一条条目(模型写的,可能有误) */
        ITEM('I'),
        /** 一条笔记(模型写的摘要) */
        NOTE('N'),
        /** 一天的摘要页面 */
        DAY('D'),
        /** AAC 以前在对话里说的话(CONV-7):只说明 AAC 当时这样说过,不说明事情就是这样 */
        ASSISTANT('A'),
    }
}

/**
 * 一次对话里给过模型的全部材料。同一条源记录只编一个号;编号在整个对话里不变,追问时旧答案里的引用仍然能打开。
 */
class Ledger {
    private val byHandle = LinkedHashMap<String, Excerpt>()
    private val byRef = HashMap<String, String>()
    private val counters = IntArray(Excerpt.Kind.entries.size)

    /** 收下一条材料;已经有了就返回原来那条(带原来的编号)。 */
    fun add(kind: Excerpt.Kind, startMs: Long, endMs: Long, text: String, label: String?, ref: String, extra: String? = null): Excerpt {
        val key = "${kind.name}:$ref"
        byRef[key]?.let { return byHandle.getValue(it) }
        val handle = "${kind.prefix}${++counters[kind.ordinal]}"
        val e = Excerpt(handle, kind, startMs, endMs, text, label, ref, extra)
        byHandle[handle] = e
        byRef[key] = handle
        return e
    }

    operator fun get(handle: String): Excerpt? = byHandle[handle.uppercase()]
    val size: Int get() = byHandle.size
}

/**
 * 回答问题时模型能用的工具。**全部只读**(SAFE-2):只查手机上的记录,不改任何东西,也不往外发任何东西。
 * 每个工具把查到的东西记进 [Ledger] 并返回编号;怎么展示给模型由 [AskPrompts] 决定。
 *
 * @param zone 显示时间、解释日期用的时区(手机当前的时区)
 */
open class AskTools(
    private val db: AacDatabase,
    private val store: RecordStore,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
) {
    /** 一次工具调用的结果。[excerpts] 是这次查到的(含以前就给过的);[note] 是给模型的一句说明(多少条、是否不全)。 */
    data class Result(val excerpts: List<Excerpt>, val note: String)

    private val transcriptDao = db.transcriptDao()
    private val noteDao = db.noteDao()

    /**
     * 全文检索。转写命中带上前后各 [CONTEXT_SENTENCES] 句,模型能看到这句话是在什么上下文里说的。
     * @param mode 模型给的关键词用 [SearchText.Mode.ANY](空格分开的几个词任一出现即可,按匹配程度排);
     *             直接拿整句问题去搜用 [SearchText.Mode.LOOSE]
     */
    open suspend fun search(
        ledger: Ledger, query: String, fromMs: Long, toMs: Long,
        limit: Int = SEARCH_LIMIT, mode: SearchText.Mode = SearchText.Mode.ANY,
    ): Result {
        val outcome = store.searchWithInfo(SearchRequest(query, mode, RecordKind.FOR_ANSWERS, fromMs, toMs, limit))
        val out = ArrayList<Excerpt>()
        for (hit in outcome.hits) {
            when (hit.kind) {
                RecordKind.SEGMENT -> out += sentencesAround(ledger, hit.timeMs, CONTEXT_SENTENCES, CONTEXT_WINDOW_MS)
                RecordKind.ITEM -> itemExcerpt(ledger, hit.refId)?.let { out += it }
                RecordKind.NOTE -> noteExcerpt(ledger, hit.refId)?.let { out += it }
                RecordKind.ASSISTANT -> assistantExcerpt(ledger, hit.refId)?.let { out += it }
                RecordKind.PAGE -> store.pageById(hit.refId)?.takeIf { it.kind == PageKind.DAY }?.let { p ->
                    out += ledger.add(
                        Excerpt.Kind.DAY, p.startMs ?: hit.timeMs, p.endMs ?: hit.timeMs,
                        p.body.take(DAY_PREVIEW_CHARS), p.pageKey, p.id,
                    )
                }
            }
        }
        val distinct = out.distinctBy { it.handle }
        val note = buildString {
            append("找到 ${outcome.hits.size} 处")
            if (outcome.truncated) append(";命中太多,只排了最新的一部分,缩小日期范围再查会更全")
        }
        return Result(distinct, note)
    }

    /** 一段时间里的笔记(标题 + 摘要),按时间先后,最多 [limit] 条。 */
    open suspend fun listNotes(ledger: Ledger, fromMs: Long, toMs: Long, limit: Int = NOTES_LIMIT): Result {
        val notes = store.notesBetween(fromMs, toMs)
        val shown = notes.take(limit).mapNotNull { noteExcerpt(ledger, it.note.id) }
        val more = notes.size - shown.size
        return Result(shown, "有 ${notes.size} 条笔记" + if (more > 0) ",只列了前 ${shown.size} 条" else "")
    }

    /** 一段时间里某类条目(待办 / 决定 / 人物 / 事实);[kind] 为 null = 全部类型。 */
    open suspend fun listItems(ledger: Ledger, kind: String?, fromMs: Long, toMs: Long, limit: Int = ITEMS_LIMIT): Result {
        val kinds = if (kind == null) listOf(NoteItemKind.ACTION, NoteItemKind.DECISION, NoteItemKind.PERSON, NoteItemKind.FACT)
            else listOf(kind)
        val items = kinds.flatMap { noteDao.listItemsByKind(it, fromMs, toMs) }.sortedBy { it.atMs ?: 0L }
        val shown = items.take(limit).mapNotNull { itemExcerpt(ledger, RecordKind.itemRef(it.noteId, it.id)) }
        val more = items.size - shown.size
        return Result(shown, "有 ${items.size} 条" + if (more > 0) ",只列了前 ${shown.size} 条" else "")
    }

    /**
     * 读原话:[handle] 所指的那一刻前后的转写。原话就读它前后几句;条目读它出自的那句前后;
     * 笔记读它整段时间里的转写(太长只读开头和结尾);日摘要给全文。
     */
    open suspend fun read(ledger: Ledger, handle: String): Result? {
        val e = ledger[handle] ?: return null
        val got = when (e.kind) {
            Excerpt.Kind.SENTENCE, Excerpt.Kind.ITEM -> sentencesAround(ledger, e.startMs, READ_SENTENCES, READ_WINDOW_MS)
            Excerpt.Kind.NOTE -> {
                val all = sentences(e.startMs, e.endMs + 1)
                val picked = if (all.size <= NOTE_READ_MAX) all else all.take(NOTE_READ_MAX / 2) + all.takeLast(NOTE_READ_MAX / 2)
                picked.map { sentence(ledger, it) }
            }
            Excerpt.Kind.ASSISTANT -> {
                // AAC 那一刻说的话,连同它回答的那句话前后的原话
                val t = db.assistantTurnDao().getById(e.ref) ?: return null
                val asked = t.replyToStartMs?.let { sentencesAround(ledger, it, READ_SENTENCES, READ_WINDOW_MS) }.orEmpty()
                asked + listOfNotNull(assistantExcerpt(ledger, t.id))
            }
            Excerpt.Kind.DAY -> {
                val page = store.pageById(e.ref) ?: return null
                listOf(ledger.add(Excerpt.Kind.DAY, e.startMs, e.endMs, page.body.take(DAY_FULL_CHARS), page.pageKey, page.id))
                    .also { return Result(it, "日摘要全文") }
            }
        }
        return Result(got, "原话 ${got.size} 句")
    }

    /** 某一天的日摘要;没有就列出那天的笔记。 */
    open suspend fun readDay(ledger: Ledger, date: LocalDate): Result {
        localDigest(ledger, date)?.let { return it }
        val (s, e) = TimeResolver.toMillis(date, date, zone())
        return listNotes(ledger, s, e).let { it.copy(note = "这天没有日摘要;" + it.note) }
    }

    /** 手机上这天的日摘要;没有为 null。 */
    protected suspend fun localDigest(ledger: Ledger, date: LocalDate): Result? {
        val page = store.page(PageKind.DAY, date.toString())?.takeIf { it.deletedAt == null } ?: return null
        val (s, e) = TimeResolver.toMillis(date, date, zone())
        return Result(listOf(ledger.add(Excerpt.Kind.DAY, page.startMs ?: s, page.endMs ?: e, page.body.take(DAY_FULL_CHARS), page.pageKey, page.id)), "日摘要")
    }

    // ------------------------------------------------------------------ 取原文

    private suspend fun sentences(fromMs: Long, toMs: Long): List<TranscriptWithTime> =
        transcriptDao.listBetween(fromMs, toMs).filter { best(it).isNotBlank() }

    private fun best(s: TranscriptWithTime): String = s.qwenText?.takeIf { it.isNotBlank() } ?: s.text

    private fun sentence(ledger: Ledger, s: TranscriptWithTime): Excerpt =
        ledger.add(Excerpt.Kind.SENTENCE, s.absoluteStartMs, s.absoluteStartMs + s.durationMs, best(s).trim(), null, s.id.toString())

    /** [atMs] 那一刻的那句话,加上前后各 [n] 句(只在前后 [windowMs] 之内找)。 */
    private suspend fun sentencesAround(ledger: Ledger, atMs: Long, n: Int, windowMs: Long): List<Excerpt> {
        val near = sentences(atMs - windowMs, atMs + windowMs)
        if (near.isEmpty()) return emptyList()
        val center = near.indexOfFirst { it.absoluteStartMs >= atMs }.let { if (it < 0) near.lastIndex else it }
        val from = (center - n).coerceAtLeast(0)
        val to = (center + n).coerceAtMost(near.lastIndex)
        return near.subList(from, to + 1).map { sentence(ledger, it) }
    }

    private suspend fun assistantExcerpt(ledger: Ledger, id: String): Excerpt? {
        val t = db.assistantTurnDao().getById(id) ?: return null
        return ledger.add(Excerpt.Kind.ASSISTANT, t.startMs, t.endMs, t.text, "AAC", t.id)
    }

    private suspend fun noteExcerpt(ledger: Ledger, noteId: String): Excerpt? {
        val n = store.note(noteId) ?: return null
        return ledger.add(Excerpt.Kind.NOTE, n.note.startMs, n.note.endMs, n.note.summary, n.note.title, n.note.id)
    }

    private suspend fun itemExcerpt(ledger: Ledger, itemRef: String): Excerpt? {
        val itemId = itemRef.substringAfter('/')
        val item = noteDao.listLiveItemsByIds(listOf(itemId)).firstOrNull() ?: return null
        val at = item.atMs ?: store.note(item.noteId)?.note?.startMs ?: return null
        val extra = listOfNotNull(
            item.owner?.takeIf { it.isNotBlank() }?.let { "负责人 $it" },
            item.due?.takeIf { it.isNotBlank() }?.let { "截止 $it" },
            if (item.kind == NoteItemKind.ACTION && item.done) "已完成" else null,
        ).joinToString(",").ifEmpty { null }
        return ledger.add(Excerpt.Kind.ITEM, at, at, item.text, item.kind, itemRef, extra)
    }

    /** 给模型和人看的时间:"12-08 周二 09:02" */
    fun stamp(ms: Long, zh: Boolean = true): String {
        val t = Instant.ofEpochMilli(ms).atZone(zone())
        val d = t.toLocalDate()
        return t.format(MD) + " " + (if (zh) TimeResolver.cnWeekday(d) else TimeResolver.enWeekday(d)) + " " + t.format(HM)
    }

    fun zone(): ZoneId = zone.invoke()

    /** 这次回答查了哪些记录(界面上说明;STO-6)。 */
    enum class Coverage {
        /** 没有电脑归档:只有手机上的记录 */
        PHONE,
        /** 电脑上的全部记录,加上手机上还没交给电脑的 */
        PC_AND_PHONE,
        /** 有电脑归档,但这次连不上:只查了手机上有的 */
        PHONE_PC_UNREACHABLE,
    }

    open fun coverage(): Coverage = Coverage.PHONE

    companion object {
        const val SEARCH_LIMIT = 8
        const val NOTES_LIMIT = 15
        const val ITEMS_LIMIT = 30
        const val CONTEXT_SENTENCES = 2
        const val CONTEXT_WINDOW_MS = 3 * 60_000L
        const val READ_SENTENCES = 8
        const val READ_WINDOW_MS = 10 * 60_000L
        const val NOTE_READ_MAX = 40
        const val DAY_PREVIEW_CHARS = 600
        const val DAY_FULL_CHARS = 3000
        private val MD = DateTimeFormatter.ofPattern("MM-dd")
        private val HM = DateTimeFormatter.ofPattern("HH:mm")
    }
}
