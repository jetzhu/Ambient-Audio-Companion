package com.jetzhu.aac.records

import androidx.room.withTransaction
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.NoteWithItems
import com.jetzhu.aac.data.PageEntity
import com.jetzhu.aac.data.StoreMetaEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 维护检索索引(search_docs + search_fts)。索引是派生数据,坏了/丢了 [rebuild] 即可。
 *
 * 转写段的索引是**事后追赶**的,不在录音/转写的写入路径上:
 * - 录音服务照旧只写 transcript_segments,不为索引多做任何事(录音时手机只做轻活,Q-1);
 * - [catchUp] 靠两个游标找出"还没建索引的新段"和"重转后文本变了的段",补上。
 *   搜索前会自动调一次,所以结果总是新的。
 * - 转写段被删(现在没有代码会删;将来手机按存储预算清理时会)之后,索引里会留下孤儿条目:
 *   搜索时会被丢弃并触发 [pruneOrphans];删除方也应主动调一次。
 *
 * 笔记 / 页面由 [RecordStore] 在写入的同一个事务里直接更新索引。
 */
class SearchIndexer(
    private val db: AacDatabase,
    private val now: () -> Long = System::currentTimeMillis,
) {

    private val dao = db.searchDao()
    private val mutex = Mutex()

    /**
     * 把转写段索引追到最新。可随时重复调用;没有新东西时只是两次小查询。
     * @return 本次处理的转写段数
     */
    suspend fun catchUp(batchSize: Int = DEFAULT_BATCH): Int = mutex.withLock {
        var processed = 0

        // 1) 新段:id 大于游标的
        var lastId = dao.getMeta(KEY_LAST_SEG_ID)?.toLongOrNull() ?: 0L
        while (true) {
            val batch = dao.segmentsAfterId(lastId, batchSize)
            if (batch.isEmpty()) break
            val newLastId = batch.last().id
            db.withTransaction {
                for (s in batch) {
                    dao.upsertDoc(RecordKind.SEGMENT, s.id.toString(), s.timeMs, SearchText.toIndexText(s.text))
                }
                dao.putMeta(StoreMetaEntity(KEY_LAST_SEG_ID, newLastId.toString()))
            }
            lastId = newLastId
            processed += batch.size
        }

        // 2) 重转过的段:文本变了,按 (qwenAt, id) 游标重建。
        //    qwenAt 是写入方的墙上时钟,不保证严格递增(同一毫秒批量写、写事务晚提交、对时回拨)。
        //    所以**存盘的游标**不越过 horizon = 现在 - 余量:最近这段时间内重转的段,
        //    下次追赶会再处理一遍(幂等,量很小),换来不漏。本次循环内仍处理到最新。
        val horizon = now() - RETRANSCRIBE_MARGIN_MS
        var savedAt = dao.getMeta(KEY_LAST_QWEN_AT)?.toLongOrNull() ?: 0L
        var lastAt = savedAt
        var lastAtId = dao.getMeta(KEY_LAST_QWEN_ID)?.toLongOrNull() ?: 0L
        while (true) {
            val batch = dao.segmentsRetranscribedAfter(lastAt, lastAtId, batchSize)
            if (batch.isEmpty()) break
            val tail = batch.last()
            val tailAt = tail.qwenAt ?: lastAt
            db.withTransaction {
                for (s in batch) {
                    dao.upsertDoc(RecordKind.SEGMENT, s.id.toString(), s.timeMs, SearchText.toIndexText(s.text))
                }
                if (tailAt <= horizon) {
                    dao.putMeta(StoreMetaEntity(KEY_LAST_QWEN_AT, tailAt.toString()))
                    dao.putMeta(StoreMetaEntity(KEY_LAST_QWEN_ID, tail.id.toString()))
                } else if (horizon > savedAt) {
                    // 已越过 horizon:qwenAt <= horizon 的都处理完了,游标就停在 horizon
                    dao.putMeta(StoreMetaEntity(KEY_LAST_QWEN_AT, horizon.toString()))
                    dao.putMeta(StoreMetaEntity(KEY_LAST_QWEN_ID, Long.MAX_VALUE.toString()))
                }
            }
            savedAt = if (tailAt <= horizon) tailAt else maxOf(savedAt, horizon)
            lastAt = tailAt
            lastAtId = tail.id
            processed += batch.size
        }
        ensureItemDocs()
        processed
    }

    /**
     * 笔记进索引:标题 + 摘要 + 各条目文本作为一篇;另外每条条目单独一篇([RecordKind.ITEM]),
     * 时间是条目出自的那句话的时间(没有就用笔记的开始时间)。调用方应已在事务内。
     */
    suspend fun indexNote(n: NoteWithItems) {
        dao.deleteDocsWithRefPrefix(RecordKind.ITEM, itemPrefix(n.note.id))
        for (item in n.sortedItems) {
            val text = item.text + (item.owner?.let { " $it" } ?: "")
            dao.upsertDoc(
                RecordKind.ITEM, RecordKind.itemRef(n.note.id, item.id), item.atMs ?: n.note.startMs,
                SearchText.toIndexText(text),
            )
        }
        val text = buildString {
            append(n.note.title).append('\n').append(n.note.summary)
            for (item in n.sortedItems) {      // 用户删掉的条目不进索引
                append('\n').append(item.text)
                item.owner?.let { append(' ').append(it) }
            }
        }
        dao.upsertDoc(RecordKind.NOTE, n.note.id, n.note.startMs, SearchText.toIndexText(text))
    }

    suspend fun removeNote(noteId: String) {
        dao.deleteDoc(RecordKind.NOTE, noteId)
        dao.deleteDocsWithRefPrefix(RecordKind.ITEM, itemPrefix(noteId))
    }

    private fun itemPrefix(noteId: String) = "$noteId/"

    /**
     * 条目单独进索引是 2026-12-09 加的:之前写的笔记,条目还没有自己的索引条目。追赶时补一次(只做一次,记在 store_meta)。
     * 在 [mutex] 里调用。
     */
    private suspend fun ensureItemDocs() {
        if (dao.getMeta(KEY_ITEMS_INDEXED) != null) return
        val noteDao = db.noteDao()
        var offset = 0
        while (true) {
            val ids = noteDao.page(PAGE_SIZE, offset).map { it.id }
            if (ids.isEmpty()) break
            db.withTransaction { noteDao.listWithItemsByIds(ids).forEach { indexNote(it) } }
            offset += ids.size
        }
        dao.putMeta(StoreMetaEntity(KEY_ITEMS_INDEXED, now().toString()))
    }

    /** 页面进索引:标题 + 正文。时间取页面覆盖时间段的开始,没有就用更新时间。 */
    suspend fun indexPage(p: PageEntity) {
        val text = p.title + "\n" + p.body
        dao.upsertDoc(RecordKind.PAGE, p.id, p.startMs ?: p.updatedAt, SearchText.toIndexText(text))
    }

    suspend fun removePage(pageId: String) = dao.deleteDoc(RecordKind.PAGE, pageId)

    /** AAC 说的话进索引(单独一类,CONV-7;找到时标着"AAC 说")。调用方应已在事务内。 */
    suspend fun indexAssistant(t: com.jetzhu.aac.data.AssistantTurnEntity) =
        dao.upsertDoc(RecordKind.ASSISTANT, t.id, t.startMs, SearchText.toIndexText(t.text))

    suspend fun removeAssistant(id: String) = dao.deleteDoc(RecordKind.ASSISTANT, id)

    /**
     * 和 [catchUp] 互斥地做一件事。删转写段的一方(忘掉一段)用它:
     * 否则追赶可能刚读到一句话、还没写进索引,那句话就被删了,索引里反而留下一条没有主的条目。
     * [block] 里不要再调 [catchUp] / [pruneOrphans] / [rebuild](同一把锁,会卡死)。
     */
    suspend fun <T> exclusively(block: suspend () -> T): T = mutex.withLock { block() }

    /** 清掉源转写段已不存在的索引条目(录音被删之后)。 */
    suspend fun pruneOrphans(): Int = mutex.withLock { dao.pruneOrphanSegments(RecordKind.SEGMENT) }

    /** 从源表整个重建索引(索引损坏、分词规则变更后用)。 */
    suspend fun rebuild() {
        mutex.withLock {
            db.withTransaction {
                dao.clearIndex()
                dao.deleteMetaWithPrefix(META_PREFIX)
            }
        }
        catchUp()
        val noteDao = db.noteDao()
        var offset = 0
        while (true) {
            val ids = noteDao.page(PAGE_SIZE, offset).map { it.id }
            if (ids.isEmpty()) break
            db.withTransaction { noteDao.listWithItemsByIds(ids).forEach { indexNote(it) } }
            offset += ids.size
        }
        db.withTransaction { db.assistantTurnDao().listAll().forEach { indexAssistant(it) } }
        val pageDao = db.pageDao()
        offset = 0
        while (true) {
            val pages = pageDao.page(PAGE_SIZE, offset)
            if (pages.isEmpty()) break
            db.withTransaction { pages.forEach { indexPage(it) } }
            offset += pages.size
        }
    }

    private companion object {
        const val DEFAULT_BATCH = 500
        const val PAGE_SIZE = 200

        /** 重转游标的安全余量,见 [catchUp]。 */
        const val RETRANSCRIBE_MARGIN_MS = 10_000L
        const val META_PREFIX = "index."
        const val KEY_LAST_SEG_ID = "index.segment.lastId"
        const val KEY_LAST_QWEN_AT = "index.segment.lastQwenAt"
        const val KEY_LAST_QWEN_ID = "index.segment.lastQwenId"
        const val KEY_ITEMS_INDEXED = "index.items.v1"
    }
}
