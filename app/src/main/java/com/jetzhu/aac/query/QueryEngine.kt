package com.jetzhu.aac.query

import com.jetzhu.aac.data.TranscriptWithTime
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 玩具版 RAG:把时间窗内的转写片段全部拼进 system prompt。
 * 不做 FTS5、不做 vector embedding — Claude Sonnet 4.6 有 200K context,
 * 日常 24h 转写 ~50K tokens 内,直接整段喂。
 * FTS5 / 向量 RAG 进 backlog,等真出现 context window 不够再上。
 */
object QueryEngine {

    enum class TimeWindow(val label: String, val labelRes: Int) {
        TODAY("今天", com.jetzhu.aac.R.string.tw_today),
        YESTERDAY("昨天", com.jetzhu.aac.R.string.tw_yesterday),
        WEEK("最近 7 天", com.jetzhu.aac.R.string.tw_week),
        ALL("全部", com.jetzhu.aac.R.string.tw_all),
    }

    /** 返回 [startMs, endMs] 闭区间 */
    fun computeWindow(tw: TimeWindow, now: Long = System.currentTimeMillis()): Pair<Long, Long> {
        val cal = Calendar.getInstance().apply {
            timeInMillis = now
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val todayStart = cal.timeInMillis
        return when (tw) {
            TimeWindow.TODAY -> todayStart to now
            TimeWindow.YESTERDAY -> (todayStart - DAY_MS) to todayStart
            TimeWindow.WEEK -> (todayStart - 7 * DAY_MS) to now
            TimeWindow.ALL -> 0L to now
        }
    }

    fun buildSystemPrompt(
        segments: List<TranscriptWithTime>,
        windowLabel: String,
    ): String {
        val df = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
        // 跳过"非英文待 Qwen"占位段(text 空且未重转)— 别给 Claude 喂空行。
        // Qwen 转完后 qwenText 有值,这些段会自动重新纳入。
        val usable = segments.filter { !it.qwenText.isNullOrBlank() || it.text.isNotBlank() }
        return buildString {
            appendLine("你是用户的私人音频回顾助手。用户打开了一个 App,后台持续录音 + 端侧 Whisper 转写,")
            appendLine("你的任务是基于这些转写记录如实回答用户的问题。")
            appendLine()
            appendLine("规则:")
            appendLine("1. 严格基于下方转写内容回答,不要编造未出现的人名/地点/事件。")
            appendLine("2. 转写可能有错别字、断句不准、人声漏识别;也常出现 Whisper 字幕 hallucination(\"字幕:XXX\"、")
            appendLine("   \"感谢观看\"、\"明镜与点点\" 之类),你应当忽略这类明显非真实对话的片段。")
            appendLine("3. 回答用中文,简洁,直接给结论,需要时附上时间戳引用。")
            appendLine("4. 如果转写记录里找不到与问题相关的内容,坦白说\"没找到\"。")
            appendLine()
            appendLine("以下是【$windowLabel】的转写记录(共 ${usable.size} 段,按时间正序):")
            appendLine("---")
            for (s in usable) {
                val time = df.format(Date(s.absoluteStartMs))
                append("[")
                append(time)
                append("] ")
                // 优先用 Qwen 离线重转的文本(错字率远低于 Whisper base-q5_1);
                // 未重转的段回退到 Whisper 原文。
                appendLine(s.qwenText?.takeIf { it.isNotBlank() } ?: s.text)
            }
            appendLine("---")
        }
    }

    private const val DAY_MS = 24L * 60 * 60 * 1000
}
