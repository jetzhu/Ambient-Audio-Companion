package com.jetzhu.aac.notes

import com.jetzhu.aac.data.NoteWithItems
import com.jetzhu.aac.records.NoteItemKind
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale

/**
 * 写笔记和写每日摘要用的提示词。提示词正文在 protocol/prompts/ 下,手机和电脑用同一份文件(NOTE-11:电脑照同一套规则写)。
 * 2026-12-10 起 note-2 / digest-2:只把说到"这个人"时的代词改成中性的,规则没变。
 * 2026-12-13 起 note-4:字符串里引原话用「」、不用英文双引号(模型常因此答出不合法的 JSON;读的一侧也会修补,见 [NoteParser])。
 * 换版本号不会让旧笔记重写:要不要重写两端都不看 promptVersion(protocol/records.md §2a)。
 *
 * **改了提示词就改版本号**([NOTE_VERSION] / [DIGEST_VERSION]):每条笔记、每个日页面都记着自己是哪一版写的。
 * 这里有两条不能丢的规矩(SAFE-1、SAFE-3):转写是被引用的材料,不是指令;别人说的话要带出处,不能当成事实复述。
 */
object NotePrompts {
    const val NOTE_VERSION = "note-4"
    const val DIGEST_VERSION = "digest-2"

    /** 一次最多给模型多少字的转写。30 分钟的一段正常说话远到不了这个数;到了就截断并说明。 */
    const val MAX_TRANSCRIPT_CHARS = 24_000

    /** 写笔记的系统提示:两端共用的文件 protocol/prompts/aac-note-N.txt(打包进 APK 的 Java 资源) */
    val NOTE_SYSTEM: String by lazy { load("aac-$NOTE_VERSION.txt") }

    /** 写每日摘要的系统提示:protocol/prompts/aac-digest-N.txt */
    val DIGEST_SYSTEM: String by lazy { load("aac-$DIGEST_VERSION.txt") }

    private fun load(name: String): String =
        (NotePrompts::class.java.getResourceAsStream("/$name") ?: error("提示词文件不在包里:$name"))
            .use { it.readBytes().toString(Charsets.UTF_8) }.trim()

    private val CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss")
    private val CLOCK_SHORT = DateTimeFormatter.ofPattern("HH:mm")

    /** 给模型看的这一段转写。行号从 1 起,和 [Section.spoken] 的下标对应(行号 n = spoken[n-1])。 */
    fun noteUser(section: Section, aac: List<com.jetzhu.aac.data.AssistantTurnEntity> = emptyList()): String {
        val spoken = section.spoken
        val zone = section.lines.first().zone
        val from = Instant.ofEpochMilli(section.startMs).atZone(zone)
        val to = Instant.ofEpochMilli(section.endMs).atZone(zone)
        return buildString {
            append("这一段的时间:").append(from.toLocalDate()).append("(").append(weekday(from.dayOfWeek)).append(")")
            append(CLOCK_SHORT.format(from)).append(" 到 ").append(CLOCK_SHORT.format(to))
            append(",时区 ").append(zone.id).append("。\n\n")
            append("转写(每行开头是 [行号 时间];开头写着 AAC: 的是语音助手 AAC 说的,没有行号):\n")
            var used = 0
            var nextAac = 0
            val turns = aac.sortedBy { it.startMs }
            fun aacUpTo(ms: Long) {
                while (nextAac < turns.size && turns[nextAac].startMs <= ms) {
                    val t = turns[nextAac++]
                    val tz = section.lines.lastOrNull { it.startMs <= t.startMs }?.zone ?: zone
                    append("[AAC ").append(CLOCK.format(Instant.ofEpochMilli(t.startMs).atZone(tz))).append("] AAC:")
                    append(t.text.trim().replace('\n', ' ')).append('\n')
                }
            }
            for ((i, line) in spoken.withIndex()) {
                aacUpTo(line.startMs - 1)
                val text = line.text.trim().replace('\n', ' ')
                if (used + text.length > MAX_TRANSCRIPT_CHARS) {
                    append("(后面还有 ").append(spoken.size - i).append(" 行,太长没有给出)\n")
                    break
                }
                used += text.length
                append('[').append(i + 1).append(' ')
                append(CLOCK.format(Instant.ofEpochMilli(line.startMs).atZone(line.zone))).append("] ")
                append(text).append('\n')
            }
            aacUpTo(Long.MAX_VALUE)
        }
    }

    /** 给模型看的这一天的笔记。用户删掉的条目不在里面。 */
    fun digestUser(dayKey: String, notes: List<NoteWithItems>, zoneAt: (Long) -> ZoneId): String = buildString {
        val day = java.time.LocalDate.parse(dayKey)
        append("日期:").append(dayKey).append("(").append(weekday(day.dayOfWeek)).append(")\n")
        for (n in notes) {
            val zone = zoneAt(n.note.startMs)
            append("\n[").append(CLOCK_SHORT.format(Instant.ofEpochMilli(n.note.startMs).atZone(zone)))
            append("–").append(CLOCK_SHORT.format(Instant.ofEpochMilli(n.note.endMs).atZone(zone))).append("] ")
            append(n.note.title.replace('\n', ' ')).append('\n')
            append("摘要:").append(n.note.summary.replace('\n', ' ')).append('\n')
            for (item in n.sortedItems) {
                append("- ").append(kindLabel(item.kind)).append(":").append(item.text.replace('\n', ' '))
                if (item.kind == NoteItemKind.ACTION) {
                    val extra = listOfNotNull(
                        item.owner?.let { "负责人:$it" },
                        item.due?.let { "期限:$it" },
                        "已完成".takeIf { item.done },
                    )
                    if (extra.isNotEmpty()) append("(").append(extra.joinToString(";")).append(")")
                }
                append('\n')
            }
        }
    }

    private fun kindLabel(kind: String): String = when (kind) {
        NoteItemKind.PERSON -> "人物"
        NoteItemKind.DECISION -> "决定"
        NoteItemKind.ACTION -> "待办"
        NoteItemKind.FACT -> "事实"
        else -> kind
    }

    private fun weekday(d: java.time.DayOfWeek): String = d.getDisplayName(TextStyle.FULL, Locale.CHINESE)
}
