package com.jetzhu.aac.records

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.RecordingEntity
import com.jetzhu.aac.data.TranscriptSegmentEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * 记录库的规则 + 检索,跑在 Robolectric 的真实 SQLite 上(含 FTS4),不需要手机。
 * application 换成空的 Application:AacApplication.onCreate 会起一堆和这里无关的东西。
 */
@RunWith(AndroidJUnit4::class)
class RecordStoreTest {

    private lateinit var db: AacDatabase
    private lateinit var store: RecordStore

    /** 可控时钟:2027-01-15 08:00 UTC 起 */
    private var clock = 1_800_000_000_000L
    private var idSeq = 0

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        db = Room.inMemoryDatabaseBuilder(ctx, AacDatabase::class.java).build()
        store = RecordStore(db, now = { clock }, newId = { "id-${++idSeq}" })
    }

    @After
    fun tearDown() {
        db.close()
    }

    // ---------------------------------------------------------------- helpers

    private val t0 = 1_799_990_000_000L // 录音开始时间

    private suspend fun addRecording(id: String, startTime: Long = t0) {
        db.recordingDao().insert(
            RecordingEntity(
                id = id,
                startTime = startTime,
                endTime = startTime + 600_000,
                durationMs = 600_000,
                filePath = "",
                fileSizeBytes = 0,
                sampleRate = 16_000,
                bitrateBps = 64_000,
            )
        )
    }

    /** @return 段 id */
    private suspend fun addSegment(recordingId: String, text: String, offsetMs: Long = 0): Long =
        db.transcriptDao().insert(
            TranscriptSegmentEntity(recordingId = recordingId, text = text, startMs = offsetMs, endMs = offsetMs + 2_000)
        )

    private fun noteInput(
        title: String = "和 Alice 的预算会",
        summary: String = "讨论了第三季度的预算,决定砍掉市场投放。",
        id: String? = null,
        startMs: Long = t0,
        endMs: Long = t0 + 600_000,
        items: List<NoteItemInput> = listOf(
            NoteItemInput(NoteItemKind.PERSON, "Alice"),
            NoteItemInput(NoteItemKind.DECISION, "砍掉市场投放", atMs = t0 + 120_000),
            NoteItemInput(NoteItemKind.ACTION, "周五前把新表格发给财务", atMs = t0 + 300_000, owner = "jet", due = "2027-01-22"),
        ),
        provisional: Boolean = false,
    ) = NoteInput(
        id = id, startMs = startMs, endMs = endMs, title = title, summary = summary, language = "zh",
        items = items, sourceStamp = clock, generator = "test-model", provisional = provisional,
    )

    private suspend fun search(
        query: String,
        mode: SearchText.Mode = SearchText.Mode.ALL,
        kinds: List<String> = RecordKind.SEARCHABLE,
        fromMs: Long = 0L,
        toMs: Long = Long.MAX_VALUE,
        limit: Int = 20,
    ) = store.search(SearchRequest(query, mode, kinds, fromMs, toMs, limit))

    private suspend fun ids(query: String, mode: SearchText.Mode = SearchText.Mode.ALL) =
        search(query, mode).map { it.kind + ":" + it.refId }

    // ---------------------------------------------------------------- 笔记

    @Test
    fun generated_note_round_trips_with_items_in_order_and_is_searchable() = runBlocking {
        val id = (store.saveGeneratedNote(noteInput()) as SaveResult.Saved).id

        val loaded = store.note(id)!!
        assertEquals("和 Alice 的预算会", loaded.note.title)
        assertEquals(t0, loaded.note.startMs)
        assertEquals("test-model", loaded.note.generator)
        assertFalse(loaded.note.userEdited)
        assertEquals(clock, loaded.note.createdAt)
        assertEquals(
            listOf(NoteItemKind.PERSON, NoteItemKind.DECISION, NoteItemKind.ACTION),
            loaded.sortedItems.map { it.kind },
        )
        val action = loaded.sortedItems[2]
        assertEquals("jet", action.owner)
        assertEquals("2027-01-22", action.due)
        assertEquals(t0 + 300_000, action.atMs)

        // 标题 / 摘要 / 条目文本 / 负责人 都能搜到
        assertEquals(listOf("note:$id"), ids("预算"))
        assertEquals(listOf("note:$id"), ids("alice"))
        assertEquals(listOf("note:$id"), ids("财务 表格"))
        assertEquals(listOf("note:$id"), ids("jet"))
        val hit = search("市场投放").single()
        assertEquals("和 Alice 的预算会", hit.title)
        assertEquals(t0, hit.timeMs)
        assertTrue(hit.score > 0)
    }

    @Test
    fun regenerating_a_note_replaces_its_items_and_its_index_entry() = runBlocking {
        val id = (store.saveGeneratedNote(noteInput()) as SaveResult.Saved).id
        clock += 60_000
        val again = store.saveGeneratedNote(
            noteInput(
                id = id,
                title = "预算会(更新)",
                summary = "改为保留市场投放,砍掉差旅。",
                items = listOf(NoteItemInput(NoteItemKind.DECISION, "砍掉差旅")),
            )
        )
        assertEquals(SaveResult.Saved(id), again)

        val loaded = store.note(id)!!
        assertEquals(1, loaded.items.size)
        assertEquals("砍掉差旅", loaded.items.single().text)
        assertEquals(clock - 60_000, loaded.note.createdAt)
        assertEquals(clock, loaded.note.updatedAt)

        assertEquals(listOf("note:$id"), ids("差旅"))
        assertEquals(emptyList<String>(), ids("财务")) // 旧条目的词不该还能搜到
        assertEquals(1, store.stats().notes)
        // 索引里:笔记一篇 + 它现在唯一的一条条目(条目单独进索引,旧版本的条目已经清掉)
        assertEquals(2, store.stats().indexedDocs)
        assertEquals(1, db.searchDao().docCountOfKind(RecordKind.ITEM))
    }

    @Test
    fun generator_cannot_overwrite_a_note_the_user_edited() = runBlocking {
        val id = (store.saveGeneratedNote(noteInput(provisional = true)) as SaveResult.Saved).id
        assertTrue(store.note(id)!!.note.provisional)

        store.saveUserNote(noteInput(id = id, title = "我改的标题", summary = "我自己写的摘要", items = emptyList()))
        val edited = store.note(id)!!
        assertTrue(edited.note.userEdited)
        assertFalse("用户改过就不再是临时稿", edited.note.provisional)
        assertEquals("保留最初的生成者", "test-model", edited.note.generator)

        val result = store.saveGeneratedNote(noteInput(id = id, title = "模型又生成了一版"))
        assertEquals(SaveResult.Skipped(id, SaveResult.Reason.USER_EDITED), result)
        assertEquals("我改的标题", store.note(id)!!.note.title)
        assertEquals(listOf("note:$id"), ids("我自己写的摘要"))
        assertEquals(emptyList<String>(), ids("模型又生成"))
    }

    // ---- 用户只动了一条条目:保护的是那一条,不是整条笔记(REC-5a)

    @Test
    fun ticking_an_action_item_survives_regeneration_without_freezing_the_note() = runBlocking {
        val id = (store.saveGeneratedNote(noteInput()) as SaveResult.Saved).id
        val action = store.note(id)!!.items.single { it.kind == NoteItemKind.ACTION }
        clock += 5_000
        store.setItemDone(action.id, true)

        var loaded = store.note(id)!!
        assertTrue(loaded.items.single { it.kind == NoteItemKind.ACTION }.done)
        assertFalse("勾一条待办不该把整条笔记冻住", loaded.note.userEdited)
        assertEquals("同步靠 updatedAt 发现变化", clock, loaded.note.updatedAt)

        // 转写变好了,模型重写了一版:标题、摘要换新的,勾过的那条还是完成的
        clock += 60_000
        val again = store.saveGeneratedNote(
            noteInput(
                title = "预算会(重写)",
                items = listOf(
                    NoteItemInput(NoteItemKind.DECISION, "砍掉市场投放和差旅", atMs = t0 + 120_000),
                    NoteItemInput(NoteItemKind.ACTION, "周五前把新的表格发给财务部", atMs = t0 + 300_000, owner = "jet"),
                ),
            )
        )
        assertEquals("同一段时间的笔记还是同一条", SaveResult.Saved(id), again)
        loaded = store.note(id)!!
        assertEquals("预算会(重写)", loaded.note.title)
        assertEquals("砍掉市场投放和差旅", loaded.sortedItems[0].text)
        val kept = loaded.sortedItems[1]
        assertTrue(kept.done)
        assertTrue(kept.userEdited)
        assertEquals("用户动过的那条以用户看到并确认的那一版为准", "周五前把新表格发给财务", kept.text)
        assertEquals(2, loaded.sortedItems.size)
    }

    @Test
    fun an_item_the_user_touched_stays_even_if_the_new_version_drops_it() = runBlocking {
        val id = (store.saveGeneratedNote(noteInput()) as SaveResult.Saved).id
        store.setItemDone(store.note(id)!!.items.single { it.kind == NoteItemKind.ACTION }.id, true)

        store.saveGeneratedNote(noteInput(items = listOf(NoteItemInput(NoteItemKind.FACT, "预算上限 200 万"))))

        val items = store.note(id)!!.sortedItems
        assertEquals(listOf("预算上限 200 万", "周五前把新表格发给财务"), items.map { it.text })
        assertTrue(items[1].done)
    }

    @Test
    fun an_item_the_user_removed_does_not_come_back() = runBlocking {
        val id = (store.saveGeneratedNote(
            noteInput(
                items = listOf(
                    NoteItemInput(NoteItemKind.PERSON, "Alice"),
                    NoteItemInput(NoteItemKind.DECISION, "换掉现在的供应商", atMs = t0 + 120_000),
                    NoteItemInput(NoteItemKind.ACTION, "周五前把新表格发给财务", atMs = t0 + 300_000),
                ),
            )
        ) as SaveResult.Saved).id
        val decision = store.note(id)!!.items.single { it.kind == NoteItemKind.DECISION }
        assertEquals(listOf("note:$id"), ids("供应商"))
        clock += 1_000
        store.dismissItem(decision.id)

        var loaded = store.note(id)!!
        assertEquals(listOf(NoteItemKind.PERSON, NoteItemKind.ACTION), loaded.sortedItems.map { it.kind })
        assertFalse(loaded.note.userEdited)
        assertEquals(emptyList<String>(), ids("供应商"))
        assertEquals("摘要里的词还在", listOf("note:$id"), ids("第三季度"))
        assertEquals(emptyList<String>(), store.itemsByKind(NoteItemKind.DECISION, 0, Long.MAX_VALUE).map { it.text })
        val marker = db.noteDao().listItems(id).single { it.dismissed }
        assertEquals("内容清掉了,只留标识", "", marker.text)
        assertEquals(decision.itemKey, marker.itemKey)

        // 重新生成:模型又提了同一条(指着同一句话),不能再冒出来;换了说法但指着同一句话也一样
        store.saveGeneratedNote(
            noteInput(items = listOf(NoteItemInput(NoteItemKind.DECISION, "决定换掉供应商", atMs = t0 + 120_000)))
        )
        loaded = store.note(id)!!
        assertEquals(emptyList<String>(), loaded.sortedItems.filter { it.kind == NoteItemKind.DECISION }.map { it.text })
        assertEquals(1, db.noteDao().listItems(id).count { it.dismissed })
        assertEquals(emptyList<String>(), ids("供应商"))
    }

    @Test
    fun an_item_the_user_reworded_keeps_the_users_words() = runBlocking {
        val id = (store.saveGeneratedNote(noteInput()) as SaveResult.Saved).id
        val person = store.note(id)!!.items.single { it.kind == NoteItemKind.PERSON }
        store.editItemText(person.id, "  Alice Wang(财务总监)  ")

        assertEquals("Alice Wang(财务总监)", store.note(id)!!.sortedItems[0].text)
        assertEquals(listOf("note:$id"), ids("总监"))

        // 模型重写时还是只写 "Alice":条目的标识没变,认得出是同一条 → 用用户改的字,不会多出一条
        store.saveGeneratedNote(noteInput())
        val people = store.note(id)!!.sortedItems.filter { it.kind == NoteItemKind.PERSON }.map { it.text }
        assertEquals(listOf("Alice Wang(财务总监)"), people)
        assertEquals(listOf("note:$id"), ids("总监"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun an_item_cannot_be_reworded_to_nothing() {
        runBlocking {
            val id = (store.saveGeneratedNote(noteInput()) as SaveResult.Saved).id
            store.editItemText(store.note(id)!!.items.first().id, "   ")
        }
    }

    // ---- 一段时间只有一条生成的笔记(NOTE-2a)

    @Test
    fun a_generated_note_replaces_the_generated_notes_it_overlaps() = runBlocking {
        val a = (store.saveGeneratedNote(
            noteInput(title = "上半场", summary = "关键词 alpha", startMs = 1_000, endMs = 2_000,
                items = listOf(NoteItemInput(NoteItemKind.ACTION, "给 Bob 回电话", atMs = 1_500)))
        ) as SaveResult.Saved).id
        val b = (store.saveGeneratedNote(
            noteInput(title = "下半场", summary = "关键词 beta", startMs = 2_000, endMs = 3_000, items = emptyList())
        ) as SaveResult.Saved).id
        assertTrue("只是首尾相接的两条互不影响", a != b && store.note(a) != null)
        store.setItemDone(store.note(a)!!.items.single().id, true)
        val pageId = (store.saveGeneratedPage(PageInput(PageKind.DAY, "2027-01-15", "那天", "…")) as SaveResult.Saved).id
        store.setLinks(RecordRef(RecordKind.PAGE, pageId), LinkRelation.CONTAINS, listOf(RecordRef(RecordKind.NOTE, a), RecordRef(RecordKind.NOTE, b)))

        // 分法变了:这回是一整段
        val whole = (store.saveGeneratedNote(
            noteInput(title = "整场", summary = "关键词 gamma", startMs = 1_000, endMs = 3_000,
                items = listOf(NoteItemInput(NoteItemKind.FACT, "合同金额 12 万")))
        ) as SaveResult.Saved).id

        assertEquals(listOf(whole), store.notesBetween(0, 10_000).map { it.note.id })
        assertNull("被换掉的是真删,不留墓碑(墓碑表示用户不要了)", db.noteDao().getById(a))
        assertNull(db.noteDao().getById(b))
        assertEquals(emptyList<String>(), ids("alpha"))
        assertEquals(emptyList<String>(), ids("beta"))
        assertEquals(listOf("note:$whole"), ids("gamma"))
        assertEquals(emptyList<Any>(), store.linksFrom(RecordRef(RecordKind.PAGE, pageId)))
        // 用户在旧笔记里勾过的那条跟到了新笔记上
        val items = store.note(whole)!!.sortedItems
        assertEquals(listOf("合同金额 12 万", "给 Bob 回电话"), items.map { it.text })
        assertTrue(items[1].done)
        assertEquals(1, store.stats().notes)
    }

    @Test
    fun the_generator_leaves_a_span_alone_when_the_user_edited_or_deleted_a_note_there() = runBlocking {
        val mine = (store.saveUserNote(noteInput(title = "我写的", startMs = 1_000, endMs = 2_000)) as SaveResult.Saved).id
        val gone = (store.saveGeneratedNote(noteInput(title = "不要的", startMs = 5_000, endMs = 6_000)) as SaveResult.Saved).id
        store.deleteNote(gone)

        assertEquals(
            SaveResult.Skipped(mine, SaveResult.Reason.USER_EDITED),
            store.saveGeneratedNote(noteInput(title = "模型想写", startMs = 1_500, endMs = 2_500)),
        )
        assertEquals(
            SaveResult.Skipped(gone, SaveResult.Reason.DELETED),
            store.saveGeneratedNote(noteInput(title = "模型想写", startMs = 5_000, endMs = 6_000)),
        )
        assertEquals(listOf("我写的"), store.notesBetween(0, 10_000).map { it.note.title })
        // 紧挨着、不重叠的地方照常能写
        assertTrue(store.saveGeneratedNote(noteInput(title = "旁边的", startMs = 2_000, endMs = 3_000)) is SaveResult.Saved)
    }

    @Test
    fun deleted_note_leaves_an_empty_tombstone_that_generators_cannot_revive() = runBlocking {
        val id = (store.saveGeneratedNote(noteInput()) as SaveResult.Saved).id
        val pageId = (store.saveGeneratedPage(PageInput(PageKind.DAY, "2027-01-15", "1 月 15 日", "…")) as SaveResult.Saved).id
        store.link(RecordRef(RecordKind.PAGE, pageId), LinkRelation.CONTAINS, RecordRef(RecordKind.NOTE, id))

        clock += 1_000
        store.deleteNote(id)

        assertNull(store.note(id))
        assertEquals(emptyList<String>(), ids("预算"))
        assertEquals(0, store.stats().notes)
        assertEquals(emptyList<Any>(), store.linksTo(RecordRef(RecordKind.NOTE, id)))
        assertEquals(emptyList<Any>(), store.notesBetween(0, Long.MAX_VALUE))

        // 墓碑:内容清空,id / 时间段 / 删除时间还在
        val tomb = db.noteDao().getById(id)!!
        assertEquals("", tomb.title)
        assertEquals("", tomb.summary)
        assertEquals(clock, tomb.deletedAt)
        assertEquals(t0, tomb.startMs)

        assertEquals(SaveResult.Skipped(id, SaveResult.Reason.DELETED), store.saveGeneratedNote(noteInput(id = id)))
        assertNull(store.note(id))

        // 用户自己可以把它写回来
        assertEquals(SaveResult.Saved(id), store.saveUserNote(noteInput(id = id, title = "恢复")))
        assertEquals("恢复", store.note(id)!!.note.title)
        store.deleteNote("no-such-id") // 删不存在的不报错
    }

    @Test
    fun notesBetween_returns_notes_overlapping_the_range_in_time_order() = runBlocking {
        val a = (store.saveGeneratedNote(noteInput(title = "A", startMs = 1_000, endMs = 2_000)) as SaveResult.Saved).id
        val b = (store.saveGeneratedNote(noteInput(title = "B", startMs = 3_000, endMs = 4_000)) as SaveResult.Saved).id
        val c = (store.saveGeneratedNote(noteInput(title = "C", startMs = 5_000, endMs = 6_000)) as SaveResult.Saved).id

        assertEquals(listOf(a, b, c), store.notesBetween(0, 10_000).map { it.note.id })
        assertEquals(listOf(b), store.notesBetween(2_500, 4_500).map { it.note.id })
        assertEquals("边界相接也算有交集", listOf(a, b), store.notesBetween(2_000, 3_000).map { it.note.id })
        assertEquals(emptyList<String>(), store.notesBetween(7_000, 8_000).map { it.note.id })
    }

    @Test
    fun items_can_be_listed_by_kind_across_notes() = runBlocking {
        store.saveGeneratedNote(
            noteInput(
                title = "A", startMs = 1_000, endMs = 2_000,
                items = listOf(
                    NoteItemInput(NoteItemKind.ACTION, "给 Bob 回电话", atMs = 1_500),
                    NoteItemInput(NoteItemKind.FACT, "合同金额 12 万"),
                ),
            )
        )
        store.saveGeneratedNote(
            noteInput(
                title = "B", startMs = 5_000, endMs = 6_000,
                // 没有证据时间的条目按笔记开始时间算
                items = listOf(NoteItemInput(NoteItemKind.ACTION, "订周五的会议室")),
            )
        )
        assertEquals(
            listOf("给 Bob 回电话", "订周五的会议室"),
            store.itemsByKind(NoteItemKind.ACTION, 0, 10_000).map { it.text },
        )
        assertEquals(listOf("订周五的会议室"), store.itemsByKind(NoteItemKind.ACTION, 4_000, 10_000).map { it.text })
        assertEquals(listOf("合同金额 12 万"), store.itemsByKind(NoteItemKind.FACT, 0, 10_000).map { it.text })
    }

    @Test(expected = IllegalArgumentException::class)
    fun note_with_end_before_start_is_rejected() {
        runBlocking { store.saveGeneratedNote(noteInput(startMs = 2_000, endMs = 1_000)) }
    }

    // ---------------------------------------------------------------- 页面

    @Test
    fun a_page_natural_key_maps_to_exactly_one_row() = runBlocking {
        val first = store.saveGeneratedPage(
            PageInput(PageKind.PERSON, "alice", "Alice", "财务负责人。", startMs = t0, generator = "m1", provisional = true)
        ) as SaveResult.Saved
        clock += 1_000
        val second = store.saveGeneratedPage(
            PageInput(PageKind.PERSON, "alice", "Alice", "财务负责人,负责第三季度预算。", startMs = t0, generator = "m2")
        ) as SaveResult.Saved

        assertEquals(first.id, second.id)
        assertEquals(1, store.stats().pages)
        val page = store.page(PageKind.PERSON, "alice")!!
        assertEquals("财务负责人,负责第三季度预算。", page.body)
        assertEquals("m2", page.generator)
        assertFalse(page.provisional)
        assertEquals(clock - 1_000, page.createdAt)
        assertEquals(page, store.pageById(first.id))

        // 同 key 不同 kind 是另一页
        val project = store.saveGeneratedPage(PageInput(PageKind.PROJECT, "alice", "Alice 项目", "…")) as SaveResult.Saved
        assertTrue(project.id != first.id)
        assertEquals(listOf(first.id), store.pagesOfKind(PageKind.PERSON).map { it.id })

        val hit = search("第三季度", kinds = listOf(RecordKind.PAGE)).single()
        assertEquals(first.id, hit.refId)
        assertEquals("Alice", hit.title)
    }

    @Test
    fun page_edits_and_deletes_follow_the_same_rules_as_notes() = runBlocking {
        val id = (store.saveGeneratedPage(PageInput(PageKind.DAY, "2027-01-15", "1 月 15 日", "上午开了预算会。")) as SaveResult.Saved).id

        store.saveUserPage(PageInput(PageKind.DAY, "2027-01-15", "1 月 15 日", "我补充:下午去了医院。"))
        assertEquals(
            SaveResult.Skipped(id, SaveResult.Reason.USER_EDITED),
            store.saveGeneratedPage(PageInput(PageKind.DAY, "2027-01-15", "1 月 15 日", "模型重写的一版。")),
        )
        assertEquals("我补充:下午去了医院。", store.page(PageKind.DAY, "2027-01-15")!!.body)

        store.deletePage(id)
        assertNull(store.page(PageKind.DAY, "2027-01-15"))
        assertNull(store.pageById(id))
        assertEquals(emptyList<String>(), ids("医院"))
        assertEquals("", db.pageDao().getById(id)!!.body)
        assertEquals(
            SaveResult.Skipped(id, SaveResult.Reason.DELETED),
            store.saveGeneratedPage(PageInput(PageKind.DAY, "2027-01-15", "1 月 15 日", "又生成了。")),
        )

        // 用户写回来:复用同一个 id(自然键上有唯一索引)
        assertEquals(SaveResult.Saved(id), store.saveUserPage(PageInput(PageKind.DAY, "2027-01-15", "1 月 15 日", "重写。")))
        assertEquals("重写。", store.page(PageKind.DAY, "2027-01-15")!!.body)
    }

    // ---------------------------------------------------------------- 链接

    @Test
    fun links_are_idempotent_and_navigable_both_ways_and_replaceable() = runBlocking {
        val day = RecordRef(RecordKind.PAGE, "day-1")
        val n1 = RecordRef(RecordKind.NOTE, "n1")
        val n2 = RecordRef(RecordKind.NOTE, "n2")
        val n3 = RecordRef(RecordKind.NOTE, "n3")
        val alice = RecordRef(RecordKind.PAGE, "alice")

        store.link(day, LinkRelation.CONTAINS, n1)
        store.link(day, LinkRelation.CONTAINS, n1) // 重复无害
        store.link(day, LinkRelation.CONTAINS, n2)
        store.link(n1, LinkRelation.MENTIONS, alice)
        store.link(day, LinkRelation.RELATED, alice)

        assertEquals(3, store.linksFrom(day).size)
        assertEquals(listOf("day-1"), store.linksTo(n1).map { it.fromId })
        assertEquals(setOf("n1", "day-1"), store.linksTo(alice).map { it.fromId }.toSet())

        // 整组替换只动这一种关系
        store.setLinks(day, LinkRelation.CONTAINS, listOf(n2, n3, n3))
        assertEquals(
            setOf("contains>n2", "contains>n3", "related>alice"),
            store.linksFrom(day).map { it.relation + ">" + it.toId }.toSet(),
        )

        store.unlink(day, LinkRelation.RELATED, alice)
        assertEquals(listOf("n1"), store.linksTo(alice).map { it.fromId })
    }

    // ---------------------------------------------------------------- 转写检索

    @Test
    fun transcript_segments_are_indexed_on_demand_and_found_by_chinese_phrase() = runBlocking {
        addRecording("r1")
        val s1 = addSegment("r1", "今天和Alice讨论了第三季度的预算", offsetMs = 10_000)
        addSegment("r1", "预留的时间不够,计算一下", offsetMs = 20_000) // 有"预"有"算"但不相邻
        addSegment("r1", "", offsetMs = 30_000) // 空段不进索引
        assertEquals("写转写不触发索引", 0, store.stats().indexedDocs)

        val hits = search("预算")
        assertEquals(listOf("$s1"), hits.map { it.refId })
        assertEquals(RecordKind.SEGMENT, hits[0].kind)
        assertEquals("今天和Alice讨论了第三季度的预算", hits[0].text)
        assertEquals(t0 + 10_000, hits[0].timeMs)
        assertNull(hits[0].title)
        assertEquals(2, store.stats().indexedSegments)

        // 单字也能搜;两个词都要出现
        assertEquals(2, search("预").size)
        assertEquals(listOf("$s1"), search("预算 alice").map { it.refId })
        assertEquals(emptyList<SearchHit>(), search("预算 Bob"))

        // 之后新写入的段,下次搜索自动补上
        val s4 = addSegment("r1", "明年的预算还没定", offsetMs = 40_000)
        assertEquals(setOf("$s1", "$s4"), search("预算").map { it.refId }.toSet())
        assertEquals(0, store.indexer.catchUp())
    }

    @Test
    fun english_is_case_insensitive_and_stemmed() = runBlocking {
        addRecording("r1")
        val s1 = addSegment("r1", "We had two Meetings about the Q3 budget.")
        val s2 = addSegment("r1", "nothing relevant here")
        assertEquals(listOf("$s1"), search("meeting").map { it.refId })
        assertEquals(listOf("$s1"), search("MEETINGS q3").map { it.refId })
        assertEquals(listOf("$s2"), search("Relevant").map { it.refId })
    }

    @Test
    fun long_numbers_match_exactly() = runBlocking {
        addRecording("r1")
        val s1 = addSegment("r1", "我的电话是13812345678,订单号 A20270115008")
        addSegment("r1", "他的电话是13899995678")
        assertEquals(listOf("$s1"), search("13812345678").map { it.refId })
        assertEquals(listOf("$s1"), search("A20270115008").map { it.refId })
        assertEquals(emptyList<SearchHit>(), search("13800005678"))
    }

    @Test
    fun time_range_and_kind_filters_apply() = runBlocking {
        addRecording("r1", startTime = 1_000_000)
        addRecording("r2", startTime = 9_000_000)
        val early = addSegment("r1", "预算初稿")
        val late = addSegment("r2", "预算终稿")
        val noteId = (store.saveGeneratedNote(noteInput(startMs = 9_000_000, endMs = 9_100_000)) as SaveResult.Saved).id

        assertEquals(setOf("segment:$early", "segment:$late", "note:$noteId"), ids("预算").toSet())
        assertEquals(listOf("$early"), search("预算", toMs = 5_000_000).map { it.refId })
        assertEquals(setOf("$late", noteId), search("预算", fromMs = 5_000_000).map { it.refId }.toSet())
        assertEquals(listOf(noteId), search("预算", kinds = listOf(RecordKind.NOTE)).map { it.refId })
        assertEquals(
            setOf("$early", "$late"),
            search("预算", kinds = listOf(RecordKind.SEGMENT)).map { it.refId }.toSet(),
        )
        assertEquals(emptyList<SearchHit>(), search("预算", kinds = emptyList()))
        assertEquals(1, search("预算", limit = 1).size)
        assertEquals(emptyList<SearchHit>(), search("预算", limit = 0))
    }

    @Test
    fun retranscribed_text_replaces_the_realtime_text_in_the_index() = runBlocking {
        addRecording("r1")
        val s1 = addSegment("r1", "我们讨论了鱼算") // 实时转写听错了
        assertEquals(listOf("$s1"), search("鱼算").map { it.refId })

        db.transcriptDao().updateQwenText(s1, "我们讨论了预算", at = clock)
        val hits = search("预算")
        assertEquals(listOf("$s1"), hits.map { it.refId })
        assertEquals("取回的是重转后的文本", "我们讨论了预算", hits[0].text)
        assertEquals(emptyList<SearchHit>(), search("鱼算"))
        assertEquals(1, store.stats().indexedSegments)

        // 游标留了安全余量:余量内会重复处理(幂等),过了余量就不再处理
        assertEquals(1, store.indexer.catchUp())
        clock += 60_000
        assertEquals(1, store.indexer.catchUp())
        assertEquals(0, store.indexer.catchUp())
        assertEquals(listOf("$s1"), search("预算").map { it.refId })
    }

    @Test
    fun retranscriptions_written_in_the_same_millisecond_out_of_id_order_are_not_missed() = runBlocking {
        addRecording("r1")
        val s1 = addSegment("r1", "甲 原文")
        val s2 = addSegment("r1", "乙 原文")
        search("原文")

        db.transcriptDao().updateQwenText(s2, "乙 重转", at = clock)
        assertEquals(listOf("$s2"), search("重转").map { it.refId })
        // 同一毫秒、id 更小的一段后写入
        db.transcriptDao().updateQwenText(s1, "甲 重转", at = clock)
        assertEquals(setOf("$s1", "$s2"), search("重转").map { it.refId }.toSet())
        assertEquals(emptyList<SearchHit>(), search("原文"))
    }

    @Test
    fun placeholder_segment_becomes_searchable_once_it_is_transcribed() = runBlocking {
        addRecording("r1")
        val s1 = addSegment("r1", "") // 非英文占位段,等离线重转
        assertEquals(emptyList<SearchHit>(), search("预算"))
        db.transcriptDao().updateQwenText(s1, "预算下周再说", at = clock)
        assertEquals(listOf("$s1"), search("预算").map { it.refId })
    }

    @Test
    fun segments_of_a_deleted_recording_vanish_from_results_and_the_index_heals_itself() = runBlocking {
        addRecording("r1")
        addRecording("r2")
        addSegment("r1", "预算一")
        val kept = addSegment("r2", "预算二")
        assertEquals(2, search("预算").size)

        db.recordingDao().deleteById("r1") // CASCADE 删掉它的转写段
        assertEquals(listOf("$kept"), search("预算").map { it.refId })
        assertEquals("孤儿条目已被清掉", 1, store.stats().indexedSegments)
    }

    @Test
    fun results_are_ranked_by_relevance_then_recency() = runBlocking {
        addRecording("r1")
        // "会议"很常见,"预算"很少见
        repeat(8) { addSegment("r1", "例行会议第${it}次", offsetMs = it * 1_000L) }
        val onlyCommon = addSegment("r1", "又一个会议", offsetMs = 50_000)
        val onlyRare = addSegment("r1", "预算表", offsetMs = 60_000)
        val both = addSegment("r1", "预算会议", offsetMs = 70_000)

        val hits = search("预算 会议", mode = SearchText.Mode.ANY, limit = 3)
        assertEquals("$both", hits[0].refId)
        assertEquals("$onlyRare", hits[1].refId)
        assertEquals("同分时新的在前", "$onlyCommon", hits[2].refId)
        assertTrue(hits[0].score > hits[1].score && hits[1].score > hits[2].score)
    }

    @Test
    fun loose_mode_finds_relevant_records_from_a_whole_question() = runBlocking {
        addRecording("r1")
        val s1 = addSegment("r1", "第三季度的预算定在五十万")
        addSegment("r1", "午饭吃了面条")
        val noteId = (store.saveGeneratedNote(noteInput()) as SaveResult.Saved).id

        // 整句当 ALL 查不到任何东西;LOOSE 可以
        assertEquals(emptyList<SearchHit>(), search("上周和Alice讨论的预算是多少"))
        val hits = search("上周和Alice讨论的预算是多少", mode = SearchText.Mode.LOOSE)
        assertEquals(setOf("$s1", noteId), hits.map { it.refId }.toSet())
        assertEquals("同时命中 alice / 讨论 / 预算 的笔记排前面", noteId, hits[0].refId)
    }

    @Test
    fun fts_syntax_in_queries_is_harmless() = runBlocking {
        addRecording("r1")
        addSegment("r1", "foo bar baz")
        val nasty = listOf(
            "\"", "*", "foo\"", "\"foo", "foo*", "-foo", "NEAR", "foo NEAR/2 bar", "(foo OR bar) AND NOT baz",
            "body:foo", "'; DROP TABLE notes; --", "OR", "AND", "NOT", "foo OR", "^foo", "😀", "\u0000",
        )
        for (q in nasty) {
            for (mode in SearchText.Mode.values()) {
                search(q, mode) // 不抛异常即可
            }
        }
        assertEquals(1, search("foo").size)
        // OR 没有变成运算符:三个词都要出现,所以搜不到(若被当成运算符,这条会命中)
        assertEquals(emptyList<SearchHit>(), search("foo\" OR nothing"))
        assertEquals(1, search("foo nothing", SearchText.Mode.ANY).size)
        assertEquals("表还在", 0, db.noteDao().count())
    }

    // ---------------------------------------------------------------- 重建

    @Test
    fun rebuild_recreates_the_index_from_the_source_tables() = runBlocking {
        addRecording("r1")
        val s1 = addSegment("r1", "预算讨论 with Alice")
        val s2 = addSegment("r1", "听错的文本")
        db.transcriptDao().updateQwenText(s2, "重转后的预算文本", at = clock - 60_000)
        val noteId = (store.saveGeneratedNote(noteInput()) as SaveResult.Saved).id
        val deletedNote = (store.saveGeneratedNote(
            noteInput(title = "要删的预算笔记", startMs = t0 + 700_000, endMs = t0 + 800_000)
        ) as SaveResult.Saved).id
        store.deleteNote(deletedNote)
        val pageId = (store.saveGeneratedPage(PageInput(PageKind.PERSON, "alice", "Alice", "管预算的人")) as SaveResult.Saved).id

        val expected = setOf("segment:$s1", "segment:$s2", "note:$noteId", "page:$pageId")
        assertEquals(expected, ids("预算").toSet())
        val statsBefore = store.stats()

        // 模拟索引丢失
        db.searchDao().clearIndex()
        assertEquals(0, store.stats().indexedDocs)

        store.indexer.rebuild()
        assertEquals(statsBefore, store.stats())
        assertEquals(expected, ids("预算").toSet())
        assertEquals(setOf("segment:$s1", "note:$noteId", "page:$pageId"), ids("alice").toSet())
        assertEquals(emptyList<String>(), ids("听错"))
        assertNotNull(store.note(noteId))
    }
}
