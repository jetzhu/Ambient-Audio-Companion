package com.jetzhu.aac.ask

import java.time.LocalDate

/**
 * 回答问题用的提示词。改了规则要改 [VERSION](连同 protocol/prompts/ 下的文件名);下面几段短的提醒电脑端 ask.py 里有一份一样的,要一起改。
 *
 * 和模型的约定:模型每一轮只回一个 JSON 对象 —— 要么调用一个工具,要么给出答案。
 * 不用各家自己的"工具调用"接口:这样任何一个能聊天的模型(自己的、云端的)都能用同一套,
 * 工具的执行、轮数和材料多少的上限都在代码里(QA-2)。
 */
object AskPrompts {
    const val VERSION = "ask-3"

    /** 回答问题的系统提示:两端共用的文件 protocol/prompts/aac-ask-N.txt(打包进 APK 的 Java 资源;电脑端 ask.py 读同一份) */
    val SYSTEM: String by lazy {
        (AskPrompts::class.java.getResourceAsStream("/aac-$VERSION.txt") ?: error("提示词文件不在包里:aac-$VERSION.txt"))
            .use { it.readBytes().toString(Charsets.UTF_8) }.trim()
    }

    /** 第一轮之后每一轮附在后面的提醒 */
    fun roundFooter(toolsLeft: Int, zh: Boolean): String = buildString {
        if (toolsLeft > 0) append("还可以调用 $toolsLeft 次工具。材料够了就直接回答。")
        else append("工具次数用完了。现在根据已有的材料回答,只回复 {\"answer\": …, \"found\": …}。")
        append(if (zh) "回答用中文。" else "Write the answer in English.")
        append("只回复一个 JSON 对象。")
    }

    /** 格式不对时的提醒 */
    const val FORMAT_REMINDER = "上一条回复不是一个合法的 JSON 对象。只回复一个 JSON 对象,比如 {\"tool\": \"search\", \"query\": \"…\"} 或 {\"answer\": \"…\", \"found\": true}。"

    /** 问题里的时间说法(代码算好的),给模型看 */
    fun timeBlock(spans: List<TimeResolver.Span>, today: LocalDate, zh: Boolean): String = buildString {
        append("今天是 ").append(today).append(' ').append(TimeResolver.cnWeekday(today))
        append("(一天从凌晨 4 点算起;一周从周一算起)。\n")
        append("最近两周:")
        append((13 downTo 0).joinToString(" ") { d -> today.minusDays(d.toLong()).let { "${it.monthValue}/${it.dayOfMonth}${TimeResolver.cnWeekday(it).drop(1)}" } })
        append('\n')
        if (spans.isNotEmpty()) {
            append("问题里的时间已经算好,用这些日期,不要自己推算:\n")
            for (s in spans) {
                append("- 「").append(s.phrase).append("」= ").append(s.from)
                if (s.to != s.from) append(" 到 ").append(s.to)
                append('\n')
            }
        }
        if (!zh) append("(The question is in English; answer in English.)\n")
    }
}
