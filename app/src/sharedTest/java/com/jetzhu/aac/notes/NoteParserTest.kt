package com.jetzhu.aac.notes

import com.jetzhu.aac.records.NoteItemKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 读模型的答复。模型的输出不可信:这里测的是"格式不对时宁可少收,绝不崩"。纯计算。 */
class NoteParserTest {
    /** 给模型看的三行转写的开始时间 */
    private val lines = listOf(1_000L, 2_000L, 3_000L)

    private fun note(answer: String) = NoteParser.parseNote(answer, lines) as NoteDraft.Note

    @Test
    fun a_well_formed_answer_becomes_a_note() {
        val n = note(
            """{"title": "和 Alice 的预算会", "summary": "讨论了第三季度的预算。Alice 说上限是 200 万。", "language": "zh",
                "items": [
                  {"kind": "person", "text": "Alice,财务总监", "line": 1},
                  {"kind": "decision", "text": "砍掉市场投放", "line": 2},
                  {"kind": "action", "text": "把新表格发给财务", "line": 3, "owner": "jet", "due": "2026-12-11"},
                  {"kind": "fact", "text": "Alice 说预算上限是 200 万", "line": 2}
                ]}"""
        )
        assertEquals("和 Alice 的预算会", n.title)
        assertEquals("zh", n.language)
        assertEquals(listOf(NoteItemKind.PERSON, NoteItemKind.DECISION, NoteItemKind.ACTION, NoteItemKind.FACT), n.items.map { it.kind })
        assertEquals("行号换成那一行的时间", listOf(1_000L, 2_000L, 3_000L, 2_000L), n.items.map { it.atMs })
        assertEquals("jet", n.items[2].owner)
        assertEquals("2026-12-11", n.items[2].due)
    }

    @Test
    fun text_around_the_json_and_code_fences_are_tolerated() {
        val n = note("好的,下面是笔记:\n```json\n{\"title\": \"T\", \"summary\": \"S {带括号} 的摘要\", \"items\": []}\n```\n希望有帮助。")
        assertEquals("T", n.title)
        assertEquals("S {带括号} 的摘要", n.summary)
        assertNull(n.language)
        assertEquals(0, n.items.size)
        // 前面先出现一段不是 JSON 的花括号也不碍事
        assertEquals("T2", note("说明 {不是 json} 然后 {\"title\": \"T2\", \"summary\": \"S\"}").title)
    }

    @Test
    fun skip_means_nothing_worth_noting() {
        assertEquals(NoteDraft.Nothing("全是电视的声音"), NoteParser.parseNote("""{"skip": "全是电视的声音"}""", lines))
        // skip 是 null / 空串时按正常笔记读
        assertEquals("T", note("""{"skip": null, "title": "T", "summary": "S"}""").title)
        assertEquals("T", note("""{"skip": "", "title": "T", "summary": "S"}""").title)
    }

    @Test
    fun answers_that_are_not_what_was_asked_for_are_unreadable() {
        for (bad in listOf(
            "", "对不起,我不能处理这个请求。", "{", "{\"title\": \"只有标题\"}", "{\"summary\": \"只有摘要\"}",
            "{\"title\": \"  \", \"summary\": \"S\"}", "{\"title\": 12, \"summary\": \"S\"}", "[1, 2, 3]",
            "{\"title\": \"T\", \"summary\": \"S\"", "{title: T, summary:}",
        )) {
            assertTrue("应该读不懂: $bad", NoteParser.parseNote(bad, lines) is NoteDraft.Unreadable)
        }
    }

    @Test
    fun doubtful_items_and_fields_are_dropped_not_guessed() {
        val n = note(
            """{"title": "T", "summary": "S", "language": "klingon", "items": [
                {"kind": "action", "text": "行号不存在", "line": 99, "due": "下周五", "owner": ""},
                {"kind": "action", "text": "行号是字符串", "line": "2", "due": "2026-02-30"},
                {"kind": "ACTION", "text": "大写的类型也认", "line": 0},
                {"kind": "todo", "text": "不认识的类型"},
                {"kind": "fact", "text": "   "},
                {"kind": "fact"},
                {"kind": "person", "text": "别的类型不带负责人和期限", "owner": "x", "due": "2026-12-11"},
                {"kind": "fact", "text": "重复的"}, {"kind": "fact", "text": "重复的"},
                "不是对象", 42, null
              ]}"""
        )
        assertNull("不认识的语言留空", n.language)
        assertEquals(listOf("行号不存在", "行号是字符串", "大写的类型也认", "别的类型不带负责人和期限", "重复的"), n.items.map { it.text })
        assertEquals(listOf(null, 2_000L, null, null, null), n.items.map { it.atMs })
        assertEquals("不是确定的日期就不填", listOf<String?>(null, null, null, null, null), n.items.map { it.due })
        assertEquals(listOf<String?>(null, null, null, null, null), n.items.map { it.owner })
    }

    @Test
    fun items_that_is_not_a_list_means_no_items() {
        assertEquals(0, note("""{"title": "T", "summary": "S", "items": "没有"}""").items.size)
        assertEquals(0, note("""{"title": "T", "summary": "S", "items": null}""").items.size)
    }

    @Test
    fun overlong_output_is_cut_to_size() {
        val long = "长".repeat(5_000)
        val items = (1..100).joinToString(",") { """{"kind": "fact", "text": "第 $it 条 $long"}""" }
        val n = note("""{"title": "$long", "summary": "$long", "items": [$items]}""")
        assertEquals(NoteParser.MAX_TITLE, n.title.length)
        assertEquals(NoteParser.MAX_SUMMARY, n.summary.length)
        assertEquals(NoteParser.MAX_ITEMS, n.items.size)
        assertTrue(n.items.all { it.text.length <= NoteParser.MAX_ITEM_TEXT })
    }

    /** 读出来的结果写成和电脑 parse_note 一样的 JSON,好和共用的例子比 */
    private fun asJson(d: NoteDraft): JsonElement {
        fun s(v: String?): JsonElement = v?.let(::JsonPrimitive) ?: JsonNull
        return when (d) {
            is NoteDraft.Nothing -> JsonObject(mapOf("kind" to s("nothing"), "reason" to s(d.reason)))
            is NoteDraft.Unreadable -> JsonObject(mapOf("kind" to s("unreadable"), "why" to s(d.why)))
            is NoteDraft.Note -> JsonObject(mapOf(
                "kind" to s("note"), "title" to s(d.title), "summary" to s(d.summary), "language" to s(d.language),
                "items" to JsonArray(d.items.map {
                    JsonObject(mapOf("kind" to s(it.kind), "text" to s(it.text), "atMs" to (it.atMs?.let(::JsonPrimitive) ?: JsonNull),
                        "owner" to s(it.owner), "due" to s(it.due)))
                }),
            ))
        }
    }

    /** 两端共用的例子(protocol/testdata/note-replies.json,电脑的 notewriter_test.py 读同一份):模型在字符串里用英文双引号引原话 */
    @Test
    fun shared_reply_vectors_read_the_same_as_on_the_pc() {
        val text = (javaClass.getResourceAsStream("/note-replies.json") ?: error("note-replies.json 不在测试资源里"))
            .use { it.readBytes().toString(Charsets.UTF_8) }
        val doc = Json.parseToJsonElement(text).jsonObject
        val times = doc.getValue("lines").jsonArray.map { it.jsonPrimitive.long }
        val cases = doc.getValue("cases").jsonArray
        assertTrue(cases.size >= 10)
        for (c in cases) {
            val o = c.jsonObject
            val name = o.getValue("name").jsonPrimitive.content
            assertEquals(name, o.getValue("expect"), asJson(NoteParser.parseNote(o.getValue("answer").jsonPrimitive.content, times)))
        }
    }

    @Test
    fun the_prompt_asks_for_corner_brackets_not_ascii_quotes() {
        assertEquals("note-4", NotePrompts.NOTE_VERSION)
        assertTrue(NotePrompts.NOTE_SYSTEM.contains("一律用「」") && NotePrompts.NOTE_SYSTEM.contains("不要用英文双引号"))
    }

    @Test
    fun deep_nesting_and_long_runs_of_braces_do_not_hang_or_crash() {
        assertTrue(NoteParser.parseNote("{\"a\":".repeat(5_000), lines) is NoteDraft.Unreadable)
        assertEquals("T", note("{".repeat(5_000) + "{\"title\": \"T\", \"summary\": \"S\"}").title)
    }

    @Test
    fun a_digest_is_the_body_text_without_fences() {
        assertEquals("今天开了预算会。\n## 做了什么\n- 09:30 预算会", NoteParser.parseDigest("\n今天开了预算会。\n## 做了什么\n- 09:30 预算会\n"))
        assertEquals("正文", NoteParser.parseDigest("```markdown\n正文\n```"))
        assertNull(NoteParser.parseDigest("   \n "))
        assertNull(NoteParser.parseDigest("```\n```"))
        assertEquals(NoteParser.MAX_DIGEST, NoteParser.parseDigest("字".repeat(20_000))!!.length)
    }
}
