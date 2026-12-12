package com.jetzhu.aac.ask

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.time.LocalDate

/**
 * 执行模型要的只读工具、把材料排成给模型看的样子。问答([AskEngine])和对话那条线([ThreadEngine])共用。
 */
internal class ToolDesk(private val tools: AskTools, private val now: () -> Long) {

    /** 执行一次工具调用。参数不对返回 null。 */
    suspend fun run(ledger: Ledger, tool: String, obj: JsonObject, range: Pair<Long, Long>?): Pair<AskTools.Result, String>? {
        val zone = tools.zone()
        fun dates(): Pair<Long, Long>? {
            val f = obj.str("from")?.let { parseDate(it) ?: return null }
            val t = obj.str("to")?.let { parseDate(it) ?: return null }
            if (f == null && t == null) return 0L to Long.MAX_VALUE
            val from = f ?: LocalDate.of(2000, 1, 1)
            val to = t ?: TimeResolver.today(now(), zone)
            if (to.isBefore(from)) return null
            return TimeResolver.toMillis(from, to, zone)
        }
        return when (tool) {
            "search" -> {
                val q = obj.str("query")?.takeIf { it.isNotBlank() } ?: return null
                val (f, t) = dates() ?: return null
                tools.search(ledger, q, f, t) to "检索「$q」"
            }
            "list_notes" -> {
                val given = obj.str("from") != null || obj.str("to") != null
                val (f, t) = if (given) dates() ?: return null
                    else range ?: TimeResolver.today(now(), zone).let { TimeResolver.toMillis(it.minusDays(6), it, zone) }
                tools.listNotes(ledger, f, t) to "列笔记"
            }
            "list_items" -> {
                val kind = obj.str("kind")?.lowercase()?.takeIf { it in ITEM_KINDS }
                val (f, t) = dates() ?: return null
                tools.listItems(ledger, kind, f, t) to "列条目"
            }
            "read" -> {
                val h = obj.str("handle")?.trim()?.removePrefix("[")?.removeSuffix("]") ?: return null
                (tools.read(ledger, h) ?: return null) to "读 $h 前后的原话"
            }
            "read_day" -> {
                val d = obj.str("date")?.let { parseDate(it) } ?: return null
                tools.readDay(ledger, d) to "读 $d 的日摘要"
            }
            else -> null
        }
    }


    /** 一条材料给模型看的样子 */
    fun render(e: Excerpt): String {
        val at = tools.stamp(e.startMs)
        return when (e.kind) {
            Excerpt.Kind.SENTENCE -> "[${e.handle}] $at 原话:${e.text}"
            Excerpt.Kind.ITEM -> "[${e.handle}] $at ${AskEngine.itemKindName(e.label)}(笔记):${e.text}" + (e.extra?.let { "($it)" } ?: "")
            Excerpt.Kind.NOTE -> "[${e.handle}] $at–${tools.stamp(e.endMs).takeLast(5)} 笔记《${e.label}》:${e.text}"
            Excerpt.Kind.DAY -> "[${e.handle}] ${e.label} 日摘要:${e.text}"
            Excerpt.Kind.ASSISTANT -> "[${e.handle}] $at AAC 当时说(AAC 自己以前的回答,不是记录里有人说的):${e.text}"
        }
    }


    private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun parseDate(s: String): LocalDate? = runCatching { LocalDate.parse(s.trim().take(10)) }.getOrNull()

    companion object {
        val ITEM_KINDS = setOf("action", "decision", "person", "fact")
    }
}
