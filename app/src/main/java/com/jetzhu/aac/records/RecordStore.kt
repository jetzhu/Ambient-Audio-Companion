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

/**
 * 一条待写入的笔记条目(不带 id;写入时生成)。kind 见 [NoteItemKind]。
 * [key] 是条目在笔记里的稳定标识(见 [NoteItemEntity.itemKey]);不给就按类型 + 证据时间(没有时间就按文字)算一个。
 */
data class NoteItemInput(
    val kind: String,
    val text: String,
    val atMs: Long? = null,
    val owner: String? = null,
    val due: String? = null,
    val done: Boolean = false,
    val key: String? = null,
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
    val promptVersion: String? = null,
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
    val promptVersion: String? = null,
)

/** 写入结果。生成器必须看这个结果 —— 被跳过不是错误,是规则。 */
sealed interface SaveResult {
    val id: String

    data class Saved(override val id: String) : SaveResult

    /**
     * 没写:这条记录用户改过(REC-5)或删过,生成器不得覆盖 / 复活;
     * 或者这段时间用户要求忘掉了(FGT-1),生成器不得再为它写任何东西([id] 这时可能是空串)。
     */
    data class Skipped(override val id: String, val reason: Reason) : SaveResult

    enum class Reason { USER_EDITED, DELETED, FORGOTTEN }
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
    /** 笔记 / 页面的标题;条目是它的类型(见 [NoteItemKind]);转写段为 null */
    val title: String?,
    /** 转写段原文 / 笔记摘要 / 页面正文 / 条目文字 */
    val text: String,
)

/**
 * 一次检索的结果。[truncated] = 命中太多,只有最新的 [RecordStore.CANDIDATE_CAP] 条参与了排序:
 * 更早的相关记录可能没排进来,应该缩小时间范围再查。
 */
data class SearchOutcome(val hits: List<SearchHit>, val truncated: Boolean, val matched: Int)

data class StoreStats(val notes: Int, val pages: Int, val indexedDocs: Int, val indexedSegments: Int)

/**
 * 手机端记录库:四层记录里 c 层(笔记)、d 层(页面)、记录间链接,以及对 b/c/d 三层的全文检索。
 * 模型定义见 protocol/records.md。a 层(录音)和 b 层(转写)仍由录音服务直接写各自的表。
 *
 * 所有写入都应走这里,而不是直接用 DAO —— 这里负责的规则:
 * - **不覆盖用户的修改**(REC-5):生成器写一条用户改过 / 删过的记录,会得到 [SaveResult.Skipped]。
 *   用户只动了笔记里的某一条(勾完成、改字、删掉)时,被保护的是那一条:笔记可以重新生成,那一条照用户的来(REC-5a)。
 * - **一段时间只有一条生成的笔记**(NOTE-2a):新生成的笔记换掉和它时间重叠的旧的生成笔记;
 *   和用户改过 / 删过的笔记重叠时不写。
 * - **删除 = 墓碑**:内容清空,只留 id 和时间,让删除将来能同步到 PC,且不会被重新生成复活。
 * - **忘掉的时间段里不再生成**(FGT-1):生成的笔记和用户忘掉的一段时间有重叠时不写。忘掉本身在 [Forgetter]。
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
    private val forgetDao = db.forgetDao()

    val indexer = SearchIndexer(db, now)

    // ------------------------------------------------------------------ AAC 说的话(CONV-7)

    private val turnDao = db.assistantTurnDao()

    /**
     * 记下(或更新)AAC 在对话里说的一条话。说话的时间、它回答的那一轮、给模型看过的任何一段记录碰到忘掉的时间段,
     * 就不写(检查和写入在同一个事务里,FGT-1);已经写过的那一行这时也删掉。返回写了没有。
     */
    suspend fun saveAssistantTurn(t: com.jetzhu.aac.data.AssistantTurnEntity): Boolean = db.withTransaction {
        if (touchesForgotten(t)) {
            turnDao.deleteIds(listOf(t.id))
            indexer.removeAssistant(t.id)
            return@withTransaction false
        }
        val old = turnDao.getById(t.id)
        turnDao.upsert(t.copy(createdAt = old?.createdAt ?: t.createdAt, syncedAt = old?.syncedAt))
        indexer.indexAssistant(t)
        true
    }

    private suspend fun touchesForgotten(t: com.jetzhu.aac.data.AssistantTurnEntity): Boolean {
        if (forgetDao.overlaps(t.startMs, t.endMs)) return true
        val rs = t.replyToStartMs; val re = t.replyToEndMs
        if (rs != null && re != null && forgetDao.overlaps(rs, re)) return true
        return assistantSpans(t.sources).any { (a, b) -> forgetDao.overlaps(a, b) }
    }

    /** AAC 说的话:和这段时间有交集的 */
    /** AAC 一句都没念出来就被停了:这一轮不算它说过(删掉已经存的那一行和它的索引) */
    suspend fun dropAssistantTurn(id: String) {
        db.withTransaction { turnDao.deleteIds(listOf(id)) }
        indexer.removeAssistant(id)
    }

    suspend fun assistantTurnsBetween(fromMs: Long, toMs: Long) = turnDao.listBetween(fromMs, toMs)

    fun observeAssistantTurnsBetween(fromMs: Long, toMs: Long) = turnDao.observeBetween(fromMs, toMs)

    // ------------------------------------------------------------------ 笔记

    /**
     * 生成器(LLM)写笔记。规则:
     * - 给了 [NoteInput.id] 而那条笔记用户改过 / 删过:不动,返回 [SaveResult.Skipped]。
     * - 时间段和别的笔记重叠(NOTE-2a):对方是用户改过 / 删过的 → 不写,返回 Skipped;
     *   对方是以前生成的 → 换掉它(时间段完全一样的那条沿用它的 id,其余的真删,不留墓碑 —— 墓碑表示"用户不要了")。
     * - 被换掉的笔记里用户动过的条目(勾了完成、改了字、删掉的)接到新的一版上,见 [mergeItems]。
     */
    suspend fun saveGeneratedNote(input: NoteInput): SaveResult = saveNote(input, byUser = false)

    /** 用户手写或修改笔记:标记 userEdited,此后生成器不再覆盖;也会恢复被删的同 id 笔记。 */
    suspend fun saveUserNote(input: NoteInput): SaveResult = saveNote(input, byUser = true)

    private suspend fun saveNote(input: NoteInput, byUser: Boolean): SaveResult {
        require(input.endMs >= input.startMs) { "笔记时间段非法: ${input.startMs}..${input.endMs}" }
        return db.withTransaction {
            var existing = input.id?.let { noteDao.getById(it) }
            if (!byUser) blockedBy(existing)?.let { return@withTransaction it }
            // 用户忘掉的时间段(FGT-1):生成器不为它写。检查和写入在同一个事务里,
            // 所以"模型的答复回来得比忘掉晚"也挡得住(那份答复是照已经删掉的转写写的)。
            if (!byUser && forgetDao.overlaps(input.startMs, input.endMs)) {
                return@withTransaction SaveResult.Skipped(existing?.id ?: input.id.orEmpty(), SaveResult.Reason.FORGOTTEN)
            }
            // 生成的笔记:看这段时间里已经有什么
            val replaced = ArrayList<NoteEntity>()
            if (!byUser) {
                val overlapping = noteDao.listOverlappingAll(input.startMs, input.endMs).filter { it.id != existing?.id }
                overlapping.firstNotNullOfOrNull { blockedBy(it) }?.let { return@withTransaction it }
                if (existing == null) {
                    existing = overlapping.firstOrNull { it.startMs == input.startMs && it.endMs == input.endMs }
                }
                replaced += overlapping.filter { it.id != existing?.id }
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
                promptVersion = if (byUser) existing?.promptVersion ?: input.promptVersion else input.promptVersion,
                // 用户改过的就不再是"可被 PC 版替换"的临时稿
                provisional = if (byUser) false else input.provisional,
                userEdited = byUser,
                createdAt = existing?.createdAt ?: t,
                updatedAt = t,
                deletedAt = null,
                syncedAt = existing?.syncedAt,
            )
            // 用户整条重写时条目照用户给的来;生成器写时把用户动过的条目接回去
            val old = if (byUser) emptyList() else (listOfNotNull(existing) + replaced).flatMap { noteDao.listItems(it.id) }
            val items = mergeItems(id, input.items, old)
            noteDao.upsert(note)
            noteDao.deleteItems(id)
            for (gone in replaced) {
                linkDao.deleteAllFor(RecordKind.NOTE, gone.id)
                indexer.removeNote(gone.id)
                noteDao.deleteRow(gone.id)
            }
            if (items.isNotEmpty()) noteDao.insertItems(items)
            indexer.indexNote(NoteWithItems(note, items))
            SaveResult.Saved(id)
        }
    }

    /** 生成器能不能动这条笔记:用户删过 / 改过的不能。能动(或者没有这条)返回 null。 */
    private fun blockedBy(note: NoteEntity?): SaveResult.Skipped? = when {
        note == null -> null
        note.deletedAt != null -> SaveResult.Skipped(note.id, SaveResult.Reason.DELETED)
        note.userEdited -> SaveResult.Skipped(note.id, SaveResult.Reason.USER_EDITED)
        else -> null
    }

    /**
     * 把新的一组条目和旧的合起来(REC-5a)。旧条目里只有**用户动过的**有发言权:
     * - 新条目和某条用户动过的旧条目是同一条(标识相同;或者类型相同、文字相同)→ 用旧的那条(用户的字、用户勾的状态);
     *   旧的那条是用户删掉的 → 新条目不要了。
     * - 用户动过、新的一版里却没有对应条目的 → 留着,排在后面(用户的修改不能因为重新生成而消失)。
     * - 用户删掉的条目留下的标记行一直跟着笔记,排在最后,不显示。
     * 没被用户动过的旧条目直接由新的一组取代。
     */
    private fun mergeItems(noteId: String, fresh: List<NoteItemInput>, old: List<NoteItemEntity>): List<NoteItemEntity> {
        val touched = old.filter { it.userEdited || it.dismissed }
        val used = HashSet<String>()
        val keys = HashSet<String>()
        val shown = ArrayList<NoteItemEntity>()
        val markers = ArrayList<NoteItemEntity>()
        fun uniqueKey(wanted: String): String {
            var key = wanted
            var n = 2
            while (!keys.add(key)) key = "$wanted~${n++}"
            return key
        }
        for (item in fresh) {
            val wanted = item.key?.takeIf { it.isNotBlank() } ?: itemKeyOf(item.kind, item.text, item.atMs)
            val mine = touched.firstOrNull { it.id !in used && it.itemKey.isNotEmpty() && it.itemKey == wanted }
                ?: touched.firstOrNull {
                    it.id !in used && !it.dismissed && it.kind == item.kind && sameText(it.text, item.text)
                }
            if (mine != null) {
                used += mine.id
                if (mine.dismissed) markers += mine else shown += mine.copy(atMs = mine.atMs ?: item.atMs)
                continue
            }
            shown += NoteItemEntity(
                id = newId(), noteId = noteId, kind = item.kind, position = 0, text = item.text,
                atMs = item.atMs, owner = item.owner, due = item.due, done = item.done, itemKey = wanted,
            )
        }
        for (mine in touched) if (mine.id !in used) (if (mine.dismissed) markers else shown).add(mine)
        return (shown + markers).mapIndexed { i, it ->
            it.copy(noteId = noteId, position = i, itemKey = uniqueKey(it.itemKey.ifEmpty { itemKeyOf(it.kind, it.text, it.atMs) }))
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

    /**
     * 勾 / 取消待办。这是用户的改动,但只保护这一条:笔记以后重新生成,这一条的完成状态还在(REC-5a)。
     */
    suspend fun setItemDone(itemId: String, done: Boolean) = db.withTransaction {
        noteDao.setItemDone(itemId, done)
        noteDao.touchByItem(itemId, now())
    }

    /** 用户改一条条目的字。之后重新生成笔记,这一条用用户的字。空白的字不收。 */
    suspend fun editItemText(itemId: String, text: String) {
        val clean = text.trim()
        require(clean.isNotEmpty()) { "条目不能是空的;要去掉这一条请用 dismissItem" }
        db.withTransaction {
            val item = noteDao.getItem(itemId) ?: return@withTransaction
            noteDao.setItemText(itemId, clean)
            noteDao.touchByItem(itemId, now())
            noteDao.getWithItems(item.noteId)?.let { indexer.indexNote(it) }
        }
    }

    /**
     * 用户删掉一条条目:内容清空,留一行标记(只剩条目标识)。之后重新生成笔记,同一条不会再冒出来。
     */
    suspend fun dismissItem(itemId: String) = db.withTransaction {
        val item = noteDao.getItem(itemId) ?: return@withTransaction
        noteDao.dismissItem(itemId)
        noteDao.touchByItem(itemId, now())
        noteDao.getWithItems(item.noteId)?.let { indexer.indexNote(it) }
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

    /**
     * 把一条笔记**彻底拿掉**:行、条目、链接、索引都删,不留墓碑。给 [Forgetter] 用(调用方已在事务内)。
     * 和 [deleteNote] 不是一回事:那是"用户不要这条笔记了"(留墓碑,转写不动);
     * 这里是"这段时间整个忘掉了",挡住重新生成的是忘掉的时间段本身,不是墓碑。
     */
    internal suspend fun purgeNote(id: String) {
        linkDao.deleteAllFor(RecordKind.NOTE, id)
        indexer.removeNote(id)
        noteDao.deleteRow(id)
    }

    /** 把一个页面彻底拿掉(行、链接、索引),不留墓碑:它引用的内容被忘掉了,要照剩下的重写。调用方已在事务内。 */
    internal suspend fun purgePage(id: String) {
        linkDao.deleteAllFor(RecordKind.PAGE, id)
        indexer.removePage(id)
        pageDao.deleteRow(id)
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
                promptVersion = if (byUser) existing?.promptVersion ?: input.promptVersion else input.promptVersion,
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

    // ------------------------------------------------------------------ 电脑写的(NOTE-11、NOTE-12)

    /**
     * 收下「我的电脑」写的一条笔记(经 /v1/sync/pull 取回的,sync-protocol.md §4c)。规则和电脑上一样:
     * - 手机上同一条更新(本地改了还没交)、或者用户改过 / 删过它 → 不收(那份修改会交给电脑,电脑照规则换掉自己的);
     * - 和它重叠的笔记里有用户改过 / 删过的 → 不收,理由同上;
     * - 落在忘掉的时间段里 → 不收;
     * - 否则换掉重叠的生成的笔记(手机自己写的、包括临时稿),不留墓碑;收下的记为已同步(不再交回电脑)。
     * @return 收下了没有
     */
    suspend fun applyPcNote(n: NoteEntity, items: List<NoteItemEntity>): Boolean = db.withTransaction {
        val local = noteDao.getById(n.id)
        if (local != null && (local.updatedAt > n.updatedAt || local.userEdited || local.deletedAt != null)) return@withTransaction false
        if (forgetDao.overlaps(n.startMs, n.endMs)) return@withTransaction false
        val others = noteDao.listOverlappingAll(n.startMs, n.endMs).filter { it.id != n.id }
        if (others.any { it.userEdited || it.deletedAt != null }) return@withTransaction false
        for (gone in others) purgeNote(gone.id)
        val note = n.copy(syncedAt = n.updatedAt)
        noteDao.upsert(note)
        noteDao.deleteItems(n.id)
        val fixed = items.map { it.copy(noteId = n.id) }
        if (fixed.isNotEmpty()) noteDao.insertItems(fixed)
        indexer.indexNote(NoteWithItems(note, fixed))
        true
    }

    /** 收下电脑写的一页(按自然键认;本地改过 / 删过 / 更新的不收)。[contains] = 这一页汇总的笔记。 */
    suspend fun applyPcPage(p: PageEntity, contains: List<String>): Boolean = db.withTransaction {
        val local = pageDao.getByKey(p.kind, p.pageKey)
        if (local != null && (local.updatedAt > p.updatedAt || local.userEdited || local.deletedAt != null)) return@withTransaction false
        if (local != null && local.id != p.id) purgePage(local.id)
        val page = p.copy(syncedAt = p.updatedAt)
        pageDao.upsert(page)
        indexer.indexPage(page)
        linkDao.deleteFrom(RecordKind.PAGE, p.id, LinkRelation.CONTAINS)
        val t = now()
        linkDao.insertAll(contains.distinct().map { RecordLinkEntity(RecordKind.PAGE, p.id, LinkRelation.CONTAINS, RecordKind.NOTE, it, t) })
        true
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
     * 在手机持有的转写 / 笔记 / 页面 / 笔记条目里全文检索,按相关度排序(同分新的在前)。
     * 搜之前会先把转写段索引追到最新。
     */
    suspend fun search(req: SearchRequest): List<SearchHit> = searchWithInfo(req).hits

    /**
     * 同 [search],另外告诉调用方结果全不全。
     * 时间范围内的每一条命中都参与打分,不只是最新的几条;只有命中超过 [CANDIDATE_CAP] 条时
     * 才只排最新的那些,这时 [SearchOutcome.truncated] 为真,调用方应缩小时间范围。
     */
    suspend fun searchWithInfo(req: SearchRequest): SearchOutcome {
        if (req.limit <= 0 || req.kinds.isEmpty()) return SearchOutcome(emptyList(), false, 0)
        val match = SearchText.toMatchQuery(req.query, req.mode) ?: return SearchOutcome(emptyList(), false, 0)
        indexer.catchUp()
        val candidates = searchDao.match(match, req.fromMs, req.toMs, req.kinds, CANDIDATE_CAP + 1)
        val truncated = candidates.size > CANDIDATE_CAP
        val top = candidates.take(CANDIDATE_CAP)
            .map { it to SearchText.score(it.info) }
            .sortedWith(compareByDescending<Pair<FtsHit, Double>> { it.second }
                .thenByDescending { it.first.timeMs })
            .take(req.limit)
        if (top.isEmpty()) return SearchOutcome(emptyList(), truncated, candidates.size.coerceAtMost(CANDIDATE_CAP))

        // 原文回源表取(索引里只有分词后的文本)
        val segIds = top.filter { it.first.kind == RecordKind.SEGMENT }.mapNotNull { it.first.refId.toLongOrNull() }
        val noteIds = top.filter { it.first.kind == RecordKind.NOTE }.map { it.first.refId }
        val pageIds = top.filter { it.first.kind == RecordKind.PAGE }.map { it.first.refId }
        val itemIds = top.filter { it.first.kind == RecordKind.ITEM }.map { it.first.refId.substringAfter('/') }
        val items = if (itemIds.isEmpty()) emptyMap() else noteDao.listLiveItemsByIds(itemIds).associateBy { RecordKind.itemRef(it.noteId, it.id) }
        val segs = if (segIds.isEmpty()) emptyMap() else searchDao.segmentTexts(segIds).associateBy { it.id.toString() }
        val notes = if (noteIds.isEmpty()) emptyMap() else noteDao.listWithItemsByIds(noteIds).associateBy { it.note.id }
        val pages = if (pageIds.isEmpty()) emptyMap() else pageDao.listByIds(pageIds).associateBy { it.id }
        val turns = top.filter { it.first.kind == RecordKind.ASSISTANT }.mapNotNull { turnDao.getById(it.first.refId) }.associateBy { it.id }

        // 源转写段已被删、索引里还留着:清一次孤儿条目(全表扫描,只在真的遇到时才做)
        if (segIds.any { it.toString() !in segs }) indexer.pruneOrphans()

        // 源记录已不在(索引滞后于删除)的命中直接丢弃
        val hits = top.mapNotNull { (hit, score) ->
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
                RecordKind.ITEM -> items[hit.refId]?.let {
                    SearchHit(hit.kind, hit.refId, hit.timeMs, score, title = it.kind, text = it.text)
                }
                RecordKind.ASSISTANT -> turns[hit.refId]?.let {
                    SearchHit(hit.kind, hit.refId, it.startMs, score, title = "AAC", text = it.text)
                }
                else -> null
            }
        }
        return SearchOutcome(hits, truncated, candidates.size.coerceAtMost(CANDIDATE_CAP))
    }

    suspend fun stats(): StoreStats = StoreStats(
        notes = noteDao.count(),
        pages = pageDao.count(),
        indexedDocs = searchDao.docCount(),
        indexedSegments = searchDao.docCountOfKind(RecordKind.SEGMENT),
    )

    companion object {
        /**
         * 一次检索最多取多少条命中进入打分。每条只是几个整数和一小段 matchinfo,五万条在手机上也只是几 MB、一两秒;
         * 再多就说明查询太宽(几乎每句话都命中),排出来也没有意义,让调用方缩小时间范围。
         */
        const val CANDIDATE_CAP = 50_000

        /**
         * 条目的默认标识:有证据时间的用"类型@时间"(同一段转写重新生成时,模型多半还是指着同一句话);
         * 没有的用"类型#文字的指纹"。只要求在一条笔记里唯一、同样的输入算出同样的结果。
         */
        /** AAC 说的话的 sources(JSON [[start,end],…])→ 区间;读不了的当没有 */
        fun assistantSpans(json: String): List<Pair<Long, Long>> = try {
            kotlinx.serialization.json.Json.parseToJsonElement(json).let { it as kotlinx.serialization.json.JsonArray }.mapNotNull { e ->
                val arr = e as? kotlinx.serialization.json.JsonArray ?: return@mapNotNull null
                val a = (arr.getOrNull(0) as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
                val b = (arr.getOrNull(1) as? kotlinx.serialization.json.JsonPrimitive)?.content?.toLongOrNull()
                if (a != null && b != null) a to b else null
            }
        } catch (_: Exception) { emptyList() }

        fun assistantSpansJson(spans: List<Pair<Long, Long>>): String = spans.joinToString(",", "[", "]") { "[${it.first},${it.second}]" }

        internal fun itemKeyOf(kind: String, text: String, atMs: Long?): String =
            if (atMs != null) "$kind@$atMs" else "$kind#" + Integer.toHexString(plain(text).hashCode())

        /** 两段文字去掉空白、标点和大小写之后是不是一样 */
        internal fun sameText(a: String, b: String): Boolean = plain(a).let { it.isNotEmpty() && it == plain(b) }

        private fun plain(text: String): String = text.filter { it.isLetterOrDigit() }.lowercase()

        @Volatile
        private var INSTANCE: RecordStore? = null

        fun get(context: Context): RecordStore =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: RecordStore(AacDatabase.get(context)).also { INSTANCE = it }
            }
    }
}
