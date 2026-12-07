package com.jetzhu.aac.records

import android.content.Context
import androidx.room.withTransaction
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.FtsHit
import com.jetzhu.aac.data.NoteEntity
import com.jetzhu.aac.data.NoteItemEntity
import com.jetzhu.aac.data.NoteWithItems
import com.jetzhu.aac.data.PageEntity
import com.jetzhu.aac.data.RecordLinkEntity
import java.util.UUID

/** 一条待写入的笔记条目(不带 id;写入时生成)。kind 见 [NoteItemKind]。 */
data class NoteItemInput(
    val kind: String,
    val text: String,
    val atMs: Long? = null,
    val owner: String? = null,
    val due: String? = null,
    val done: Boolean = false,
)

/** 一条待写入的笔记。[id] 为 null = 新建;给了 id = 写这一条(更新或按指定 id 新建)。 */
data class NoteInput(
    val id: String? = null,
    val startMs: Long,
    val endMs: Long,
    val title: String,
    val summary: String,
    val language: String? = null,
    val items: List<NoteItemInput> = emptyList(),
    /** 见 [NoteEntity.sourceStamp] */
    val sourceStamp: Long = 0L,
    val generator: String? = null,
    val provisional: Boolean = false,
)

/** 一个待写入的页面。([kind], [key]) 是自然键:同键即同一页。kind 见 [PageKind]。 */
data class PageInput(
    val kind: String,
    val key: String,
    val title: String,
    val body: String,
    val startMs: Long? = null,
    val endMs: Long? = null,
    val generator: String? = null,
    val provisional: Boolean = false,
)

/** 写入结果。生成器必须看这个结果 —— 被跳过不是错误,是规则。 */
sealed interface SaveResult {
    val id: String

    data class Saved(override val id: String) : SaveResult

    /** 没写:这条记录用户改过(REC-5)或删过,生成器不得覆盖 / 复活。 */
    data class Skipped(override val id: String, val reason: Reason) : SaveResult

    enum class Reason { USER_EDITED, DELETED }
}

/** 检索请求。[query] 是用户或模型给的原始文本,由 [SearchText] 负责变成安全的 FTS 表达式。 */
data class SearchRequest(
    val query: String,
    val mode: SearchText.Mode = SearchText.Mode.ALL,
    val kinds: List<String> = RecordKind.SEARCHABLE,
    val fromMs: Long = 0L,
    val toMs: Long = Long.MAX_VALUE,
    val limit: Int = 20,
)

/** 一条检索结果,原文已从源表取回。 */
data class SearchHit(
    val kind: String,
    val refId: String,
    /** 记录在时间轴上的位置(绝对 epoch ms) */
    val timeMs: Long,
    val score: Double,
    /** 笔记 / 页面的标题;转写段为 null */
    val title: String?,
    /** 转写段原文 / 笔记摘要 / 页面正文 */
    val text: String,
)

data class StoreStats(val notes: Int, val pages: Int, val indexedDocs: Int, val indexedSegments: Int)

/**
 * 手机端记录库:四层记录里 c 层(笔记)、d 层(页面)、记录间链接,以及对 b/c/d 三层的全文检索。
 * 模型定义见 protocol/records.md。a 层(录音)和 b 层(转写)仍由录音服务直接写各自的表。
 *
 * 所有写入都应走这里,而不是直接用 DAO —— 这里负责的规则:
 * - **不覆盖用户的修改**(REC-5):生成器写一条用户改过 / 删过的记录,会得到 [SaveResult.Skipped]。
 * - **删除 = 墓碑**:内容清空,只留 id 和时间,让删除将来能同步到 PC,且不会被重新生成复活。
 * - **索引同事务更新**:记录和它的检索索引要么都写了,要么都没写。
 *
 * @param now   当前时间(可注入,便于测试)
 * @param newId 生成 UUID(可注入,便于测试)
 */
class RecordStore(
    private val db: AacDatabase,
    private val now: () -> Long = System::currentTimeMillis,
    private val newId: () -> String = { UUID.randomUUID().toString() },
) {
    private val noteDao = db.noteDao()
    private val pageDao = db.pageDao()
    private val linkDao = db.recordLinkDao()
    private val searchDao = db.searchDao()

    val indexer = SearchIndexer(db, now)

    // ------------------------------------------------------------------ 笔记

    /** 生成器(LLM)写笔记。用户改过 / 删过的不动,返回 [SaveResult.Skipped]。 */
    suspend fun saveGeneratedNote(input: NoteInput): SaveResult = saveNote(input, byUser = false)

    /** 用户手写或修改笔记:标记 userEdited,此后生成器不再覆盖;也会恢复被删的同 id 笔记。 */
    suspend fun saveUserNote(input: NoteInput): SaveResult = saveNote(input, byUser = true)

    private suspend fun saveNote(input: NoteInput, byUser: Boolean): SaveResult {
        require(input.endMs >= input.startMs) { "笔记时间段非法: ${input.startMs}..${input.endMs}" }
        return db.withTransaction {
            val existing = input.id?.let { noteDao.getById(it) }
            if (!byUser && existing != null) {
                if (existing.deletedAt != null) {
                    return@withTransaction SaveResult.Skipped(existing.id, SaveResult.Reason.DELETED)
                }
                if (existing.userEdited) {
                    return@withTransaction SaveResult.Skipped(existing.id, SaveResult.Reason.USER_EDITED)
                }
            }
            val t = now()
            val id = existing?.id ?: input.id ?: newId()
            val note = NoteEntity(
                id = id,
                startMs = input.startMs,
                endMs = input.endMs,
                title = input.title,
                summary = input.summary,
                language = input.language,
                sourceStamp = input.sourceStamp,
                // 用户改一条生成的笔记:保留"最初是谁生成的"
                generator = if (byUser) existing?.generator ?: input.generator else input.generator,
                // 用户改过的就不再是"可被 PC 版替换"的临时稿
                provisional = if (byUser) false else input.provisional,
                userEdited = byUser,
                createdAt = existing?.createdAt ?: t,
                updatedAt = t,
                deletedAt = null,
                syncedAt = existing?.syncedAt,
            )
            val items = input.items.mapIndexed { i, it ->
                NoteItemEntity(
                    id = newId(),
                    noteId = id,
                    kind = it.kind,
                    position = i,
                    text = it.text,
                    atMs = it.atMs,
                    owner = it.owner,
                    due = it.due,
                    done = it.done,
                )
            }
            noteDao.upsert(note)
            noteDao.deleteItems(id)
            if (items.isNotEmpty()) noteDao.insertItems(items)
            indexer.indexNote(NoteWithItems(note, items))
            SaveResult.Saved(id)
        }
    }

    suspend fun note(id: String): NoteWithItems? = noteDao.getWithItems(id)

    /** 与时间段有交集的笔记,按时间正序。 */
    suspend fun notesBetween(startMs: Long, endMs: Long): List<NoteWithItems> =
        noteDao.listOverlapping(startMs, endMs)

    fun observeNotesBetween(startMs: Long, endMs: Long) = noteDao.observeOverlapping(startMs, endMs)

    /** 跨笔记取某类条目,如某段时间内的全部待办([NoteItemKind.ACTION])。 */
    suspend fun itemsByKind(kind: String, startMs: Long, endMs: Long): List<NoteItemEntity> =
        noteDao.listItemsByKind(kind, startMs, endMs)

    /** 勾 / 取消待办。这是用户的改动:所属笔记从此不被生成器覆盖。 */
    suspend fun setItemDone(itemId: String, done: Boolean) = db.withTransaction {
        noteDao.setItemDone(itemId, done)
        noteDao.touchByItem(itemId, now())
    }

    /**
     * 删除笔记:内容和条目真的清掉,链接和索引一并删,只留墓碑(id + 时间段 + 删除时间)。
     * 墓碑保留时间段,生成器可据此避免为同一段重新生成。
     */
    suspend fun deleteNote(id: String) = db.withTransaction {
        noteDao.getById(id) ?: return@withTransaction
        noteDao.deleteItems(id)
        linkDao.deleteAllFor(RecordKind.NOTE, id)
        noteDao.tombstone(id, now())
        indexer.removeNote(id)
    }

    // ------------------------------------------------------------------ 页面

    /** 生成器写页面。按 (kind, key) 找已有页;用户改过 / 删过的不动。 */
    suspend fun saveGeneratedPage(input: PageInput): SaveResult = savePage(input, byUser = false)

    /** 用户手写或修改页面;也会恢复被删的同键页面。 */
    suspend fun saveUserPage(input: PageInput): SaveResult = savePage(input, byUser = true)

    private suspend fun savePage(input: PageInput, byUser: Boolean): SaveResult {
        require(input.kind.isNotBlank() && input.key.isNotBlank()) { "页面 kind / key 不能为空" }
        return db.withTransaction {
            // (kind, pageKey) 有唯一索引:必须复用已有行的 id,否则换 id 写同键会冲突
            val existing = pageDao.getByKey(input.kind, input.key)
            if (!byUser && existing != null) {
                if (existing.deletedAt != null) {
                    return@withTransaction SaveResult.Skipped(existing.id, SaveResult.Reason.DELETED)
                }
                if (existing.userEdited) {
                    return@withTransaction SaveResult.Skipped(existing.id, SaveResult.Reason.USER_EDITED)
                }
            }
            val t = now()
            val page = PageEntity(
                id = existing?.id ?: newId(),
                kind = input.kind,
                pageKey = input.key,
                title = input.title,
                body = input.body,
                startMs = input.startMs,
                endMs = input.endMs,
                generator = if (byUser) existing?.generator ?: input.generator else input.generator,
                provisional = if (byUser) false else input.provisional,
                userEdited = byUser,
                createdAt = existing?.createdAt ?: t,
                updatedAt = t,
                deletedAt = null,
                syncedAt = existing?.syncedAt,
            )
            pageDao.upsert(page)
            indexer.indexPage(page)
            SaveResult.Saved(page.id)
        }
    }

    /** 按自然键取页面(已删除的返回 null)。 */
    suspend fun page(kind: String, key: String): PageEntity? =
        pageDao.getByKey(kind, key)?.takeIf { it.deletedAt == null }

    suspend fun pageById(id: String): PageEntity? = pageDao.getById(id)?.takeIf { it.deletedAt == null }

    suspend fun pagesOfKind(kind: String, limit: Int = 200): List<PageEntity> = pageDao.listByKind(kind, limit)

    fun observePagesOfKind(kind: String, limit: Int = 200) = pageDao.observeByKind(kind, limit)

    /** 删除页面:内容清空、链接和索引删除,留墓碑(保留自然键,生成器不会重建它)。 */
    suspend fun deletePage(id: String) = db.withTransaction {
        pageDao.getById(id) ?: return@withTransaction
        linkDao.deleteAllFor(RecordKind.PAGE, id)
        pageDao.tombstone(id, now())
        indexer.removePage(id)
    }

    // ------------------------------------------------------------------ 链接

    suspend fun link(from: RecordRef, relation: String, to: RecordRef) =
        linkDao.insert(RecordLinkEntity(from.kind, from.id, relation, to.kind, to.id, now()))

    suspend fun unlink(from: RecordRef, relation: String, to: RecordRef) =
        linkDao.delete(from.kind, from.id, relation, to.kind, to.id)

    /** 把 [from] 的某种关系的出边整组替换成 [to](重新生成页面时用)。 */
    suspend fun setLinks(from: RecordRef, relation: String, to: List<RecordRef>) = db.withTransaction {
        linkDao.deleteFrom(from.kind, from.id, relation)
        val t = now()
        linkDao.insertAll(to.distinct().map { RecordLinkEntity(from.kind, from.id, relation, it.kind, it.id, t) })
    }

    suspend fun linksFrom(ref: RecordRef): List<RecordLinkEntity> = linkDao.linksFrom(ref.kind, ref.id)

    /** 反向链接:哪些记录指向 [ref]。 */
    suspend fun linksTo(ref: RecordRef): List<RecordLinkEntity> = linkDao.linksTo(ref.kind, ref.id)

    // ------------------------------------------------------------------ 检索

    /**
     * 在手机持有的转写 / 笔记 / 页面里全文检索,按相关度排序(同分新的在前)。
     * 搜之前会先把转写段索引追到最新。
     *
     * 已知局限:先按时间取最近 [CANDIDATE_CAP] 条命中再打分。宽松查询命中极多时,
     * 更早的相关记录可能排不进候选 —— 调用方应尽量给时间范围。
     */
    suspend fun search(req: SearchRequest): List<SearchHit> {
        if (req.limit <= 0 || req.kinds.isEmpty()) return emptyList()
        val match = SearchText.toMatchQuery(req.query, req.mode) ?: return emptyList()
        indexer.catchUp()
        val top = searchDao.match(match, req.fromMs, req.toMs, req.kinds, CANDIDATE_CAP)
            .map { it to SearchText.score(it.info) }
            .sortedWith(compareByDescending<Pair<FtsHit, Double>> { it.second }
                .thenByDescending { it.first.timeMs })
            .take(req.limit)
        if (top.isEmpty()) return emptyList()

        // 原文回源表取(索引里只有分词后的文本)
        val segIds = top.filter { it.first.kind == RecordKind.SEGMENT }.mapNotNull { it.first.refId.toLongOrNull() }
        val noteIds = top.filter { it.first.kind == RecordKind.NOTE }.map { it.first.refId }
        val pageIds = top.filter { it.first.kind == RecordKind.PAGE }.map { it.first.refId }
        val segs = if (segIds.isEmpty()) emptyMap() else searchDao.segmentTexts(segIds).associateBy { it.id.toString() }
        val notes = if (noteIds.isEmpty()) emptyMap() else noteDao.listWithItemsByIds(noteIds).associateBy { it.note.id }
        val pages = if (pageIds.isEmpty()) emptyMap() else pageDao.listByIds(pageIds).associateBy { it.id }

        // 源转写段已被删、索引里还留着:清一次孤儿条目(全表扫描,只在真的遇到时才做)
        if (segIds.any { it.toString() !in segs }) indexer.pruneOrphans()

        // 源记录已不在(索引滞后于删除)的命中直接丢弃
        return top.mapNotNull { (hit, score) ->
            when (hit.kind) {
                RecordKind.SEGMENT -> segs[hit.refId]?.let {
                    SearchHit(hit.kind, hit.refId, it.timeMs, score, title = null, text = it.text)
                }
                RecordKind.NOTE -> notes[hit.refId]?.let {
                    SearchHit(hit.kind, hit.refId, it.note.startMs, score, title = it.note.title, text = it.note.summary)
                }
                RecordKind.PAGE -> pages[hit.refId]?.let {
                    SearchHit(hit.kind, hit.refId, hit.timeMs, score, title = it.title, text = it.body)
                }
                else -> null
            }
        }
    }

    suspend fun stats(): StoreStats = StoreStats(
        notes = noteDao.count(),
        pages = pageDao.count(),
        indexedDocs = searchDao.docCount(),
        indexedSegments = searchDao.docCountOfKind(RecordKind.SEGMENT),
    )

    companion object {
        /** 一次检索最多取多少条命中进入打分。 */
        const val CANDIDATE_CAP = 5000

        @Volatile
        private var INSTANCE: RecordStore? = null

        fun get(context: Context): RecordStore =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: RecordStore(AacDatabase.get(context)).also { INSTANCE = it }
            }
    }
}
