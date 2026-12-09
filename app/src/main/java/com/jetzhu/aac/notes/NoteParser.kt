package com.jetzhu.aac.notes

import com.jetzhu.aac.records.NoteItemInput
import com.jetzhu.aac.records.NoteItemKind
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate
import java.time.format.DateTimeParseException

/** 模型对一段转写的答复,读出来之后的三种结果。 */
sealed interface NoteDraft {
    data class Note(
        val title: String,
        val summary: String,
        val language: String?,
        val items: List<NoteItemInput>,
    ) : NoteDraft

    /** 模型认为这一段没有值得记的内容 */
    data class Nothing(val reason: String) : NoteDraft

    /** 答复看不懂(不是说好的格式)。[why] 给日志看,不含答复原文 */
    data class Unreadable(val why: String) : NoteDraft
}

/**
 * 把模型的答复读成笔记。模型的输出**不可信**:格式可能不对、可能夹着别的字、可能给出不存在的行号。
 * 这里的原则是宁可少收:读不懂的整条不要,拿不准的字段留空,绝不因为格式问题崩溃。
 */
object NoteParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private val KINDS = setOf(NoteItemKind.PERSON, NoteItemKind.DECISION, NoteItemKind.ACTION, NoteItemKind.FACT)
    private val LANGUAGES = setOf("zh", "en", "mixed")
    private val ISO_DATE = Regex("""\d{4}-\d{2}-\d{2}""")

    const val MAX_TITLE = 80
    const val MAX_SUMMARY = 1_200
    const val MAX_ITEM_TEXT = 300
    const val MAX_OWNER = 40
    const val MAX_ITEMS = 40
    const val MAX_DIGEST = 6_000

    /**
     * @param lineTimes 给模型看的每一行转写的开始时间(行号 n → lineTimes[n-1]);条目的证据时间由行号换算
     */
    fun parseNote(answer: String, lineTimes: List<Long>): NoteDraft {
        val obj = firstObject(answer) ?: return NoteDraft.Unreadable("答复里没有 JSON 对象")
        text(obj["skip"])?.let { return NoteDraft.Nothing(it.take(200)) }
        val title = text(obj["title"]) ?: return NoteDraft.Unreadable("没有 title")
        val summary = text(obj["summary"]) ?: return NoteDraft.Unreadable("没有 summary")
        val seen = HashSet<String>()
        val items = (obj["items"] as? JsonArray).orEmpty().mapNotNull { el ->
            val item = el as? JsonObject ?: return@mapNotNull null
            val kind = text(item["kind"])?.lowercase()?.takeIf { it in KINDS } ?: return@mapNotNull null
            val itemText = text(item["text"])?.take(MAX_ITEM_TEXT) ?: return@mapNotNull null
            if (!seen.add("$kind\u0000$itemText")) return@mapNotNull null      // 一模一样的只留一条
            val isAction = kind == NoteItemKind.ACTION
            NoteItemInput(
                kind = kind,
                text = itemText,
                atMs = int(item["line"])?.let { lineTimes.getOrNull(it - 1) },
                owner = if (isAction) text(item["owner"])?.take(MAX_OWNER) else null,
                due = if (isAction) text(item["due"])?.takeIf(::isDate) else null,
            )
        }.take(MAX_ITEMS)
        return NoteDraft.Note(
            title = title.replace('\n', ' ').take(MAX_TITLE),
            summary = summary.take(MAX_SUMMARY),
            language = text(obj["language"])?.lowercase()?.takeIf { it in LANGUAGES },
            items = items,
        )
    }

    /** 每日摘要的答复是正文本身:去掉可能包在外面的代码块标记,空的不要。 */
    fun parseDigest(answer: String): String? {
        var body = answer.trim()
        if (body.startsWith("```")) {
            body = body.substringAfter('\n', "").trimEnd()
            if (body.endsWith("```")) body = body.dropLast(3)
        }
        return body.trim().take(MAX_DIGEST).takeIf { it.isNotBlank() }
    }

    /** 答复里第一个完整的 JSON 对象(模型常在前后加话、或者包一层代码块)。 */
    private fun firstObject(answer: String): JsonObject? {
        var start = answer.indexOf('{')
        while (start >= 0) {
            val end = matchingBrace(answer, start)
            if (end > start) {
                val parsed = try {
                    json.parseToJsonElement(answer.substring(start, end + 1)) as? JsonObject
                } catch (e: Exception) {
                    null
                }
                if (parsed != null) return parsed
            }
            start = answer.indexOf('{', start + 1)
        }
        return null
    }

    /** 和 [open] 处的 '{' 配对的 '}' 的位置(跳过字符串里的括号);没有配上返回 -1。 */
    private fun matchingBrace(s: String, open: Int): Int {
        var depth = 0
        var inString = false
        var i = open
        while (i < s.length) {
            val c = s[i]
            if (inString) {
                if (c == '\\') i++ else if (c == '"') inString = false
            } else when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> if (--depth == 0) return i
            }
            i++
        }
        return -1
    }

    /** 非空的字符串值;null、空串、不是字符串的都算没有。 */
    private fun text(el: JsonElement?): String? {
        if (el == null || el is JsonNull) return null
        val p = el as? JsonPrimitive ?: return null
        if (!p.isString) return null
        return p.content.trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    /** 整数值:数字,或者写成字符串的数字。 */
    private fun int(el: JsonElement?): Int? {
        val p = el as? JsonPrimitive ?: return null
        if (p is JsonNull) return null
        return p.content.trim().toIntOrNull()
    }

    private fun isDate(s: String): Boolean = ISO_DATE.matches(s) && try {
        LocalDate.parse(s); true
    } catch (e: DateTimeParseException) {
        false
    }
}
