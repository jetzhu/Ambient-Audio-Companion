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
    /** 严格的 JSON(不收没加引号的键),和电脑上 Python 的 json 收的一样;没加引号的值另由 [strictValues] 挡掉 */
    private val json = Json

    /** 严格 JSON 里不加引号的值只能是这些(kotlinx 严格模式下也照收别的字,如 `预算会`、`NaN`,要自己挡) */
    private val JSON_NUMBER = Regex("""-?(0|[1-9]\d*)(\.\d+)?([eE][-+]?\d+)?""")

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

    /** 修补时最多从几个 '{' 起试(答复只有几 KB;防止故意造的一长串 '{' 把它拖成平方级)。同电脑 REPAIR_MAX_STARTS */
    private const val REPAIR_MAX_STARTS = 16

    /** 修补时括号套得比这还深就不修了(笔记只有三层)。同电脑 REPAIR_MAX_DEPTH */
    private const val REPAIR_MAX_DEPTH = 32

    /**
     * 答复里的那个 JSON 对象(模型常在前后加话、或者包一层代码块)。和电脑 notewriter._first_object 同一个算法:
     * 1. 照严格的 JSON(不收 NaN、Infinity,也不收没加引号的键和值),从每个 '{' 起试,取第一个读得出的对象(和以前一样);
     * 2. 它本身不像一条答复(没有 title 也没有 skip)、前面还有 '{'(说明外面那层没读出来)时,从这些 '{' 起修补
     *    ([repairFrom])再读:修好的对象像一条答复、并且真把它包在里面(在它的 '}' 后面还有自己的 '}')就用外面这个 ——
     *    不然外层一坏就会读到里面的一个条目,报"没有 title"。本来就像一条答复的,不去修前面的;
     * 3. 严格的一个都没有:从每个 '{' 起修补,取第一个读得出的。
     * 修补最多从 [REPAIR_MAX_STARTS] 个 '{' 起试,括号最多套 [REPAIR_MAX_DEPTH] 层。
     */
    private fun firstObject(answer: String): JsonObject? {
        val starts = ArrayList<Int>()
        var start = answer.indexOf('{')
        while (start >= 0) {
            val end = matchingBrace(answer, start)
            val strict = if (end > start) parseObject(answer.substring(start, end + 1)) else null
            if (strict != null) {
                if (looksLikeNote(strict)) return strict
                for (s in starts.take(REPAIR_MAX_STARTS)) {
                    val outer = repairedObject(answer, s) ?: continue
                    if (outer.second > end + 1 && looksLikeNote(outer.first)) return outer.first
                }
                return strict
            }
            starts.add(start)
            start = answer.indexOf('{', start + 1)
        }
        for (s in starts.take(REPAIR_MAX_STARTS)) {
            repairedObject(answer, s)?.let { return it.first }
        }
        return null
    }

    /** 有 title 或 skip 的对象才像一条完整的答复(条目没有这两个字段)。同电脑 _looks_like_note */
    private fun looksLikeNote(obj: JsonObject): Boolean = text(obj["title"]) != null || text(obj["skip"]) != null

    /** 不加引号的值都是严格 JSON 认的(true、false、null、数字);数组和对象逐层看 */
    private fun strictValues(el: JsonElement): Boolean = when (el) {
        is JsonObject -> el.values.all(::strictValues)
        is JsonArray -> el.all(::strictValues)
        is JsonPrimitive -> el.isString || el.content == "true" || el.content == "false" || el.content == "null" ||
            JSON_NUMBER.matches(el.content)
    }

    private fun parseObject(text: String): JsonObject? = try {
        (json.parseToJsonElement(text) as? JsonObject)?.takeIf(::strictValues)
    } catch (e: Exception) {
        null
    } catch (e: StackOverflowError) {
        null
    }

    /** 修补后读出的对象,和它在答复里配对的 '}' 之后的位置。 */
    private fun repairedObject(answer: String, start: Int): Pair<JsonObject, Int>? {
        val (fixed, end) = repairFrom(answer, start) ?: return null
        return parseObject(fixed)?.let { it to end }
    }

    /**
     * 从 [start] 处的 '{' 起修补一遍(和电脑 notewriter._repair_from 一样),返回(修好的文字, 配对的 '}' 之后的位置);没配上返回 null。
     *
     * 模型常在字符串里用英文双引号引原话(如 "如"好冷"、"吃饭"")。在字符串里碰到 '"' 时,只有后面第一个不是空白的字符是
     * , : } ] 或者到头了才算字符串结束,否则当成字符串里的一个字、转义成 \";字符串里的控制字符(换行等)也转义。
     * 字符串外面原样照抄。合法的 JSON 修补前后一字不差(合法 JSON 里字符串结束的引号后面只能是这几个字符)。
     * 引号紧挨着逗号这类(如 "他说"好",然后走了")修不回来:那样的答复照旧读不懂。
     */
    private fun repairFrom(answer: String, start: Int): Pair<String, Int>? {
        val out = StringBuilder()
        var depth = 0
        var inString = false
        val n = answer.length
        var i = start
        while (i < n) {
            val c = answer[i]
            if (inString) {
                when {
                    c == '\\' -> {
                        out.append(answer, i, minOf(i + 2, n))
                        i += 2
                        continue
                    }
                    c == '"' -> {
                        var j = i + 1
                        while (j < n && answer[j] in " \t\r\n") j++
                        if (j == n || answer[j] in ",:}]") {
                            inString = false
                            out.append(c)
                        } else {
                            out.append("\\\"")
                        }
                    }
                    c < ' ' -> out.append(
                        when (c) {
                            '\n' -> "\\n"
                            '\r' -> "\\r"
                            '\t' -> "\\t"
                            else -> "\\u" + c.code.toString(16).padStart(4, '0')
                        }
                    )
                    else -> out.append(c)
                }
            } else {
                out.append(c)
                when (c) {
                    '"' -> inString = true
                    '{', '[' -> if (++depth > REPAIR_MAX_DEPTH) return null
                    '}', ']' -> if (--depth == 0) return out.toString() to i + 1
                }
            }
            i++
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
