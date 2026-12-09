package com.jetzhu.aac.notes

import java.time.ZoneId

/** 一行转写(一句话),时间是绝对时间。 */
data class TranscriptLine(
    val startMs: Long,
    val endMs: Long,
    /** 要用的文字:有重转结果用重转的,否则用实时转写的。还没转出字的占位段是空串 */
    val text: String,
    /** 这行文字的新鲜度:重转过就是重转的时间,否则 0 */
    val stamp: Long,
    /** 还在等高质量重转(之后文字会变好) */
    val awaitingRepass: Boolean,
    /** 录这句话时手机所在的时区 */
    val zone: ZoneId,
)

/** 一段连贯的内容:一次对话、一场会议、一段活动。一段对应一条笔记。 */
data class Section(
    val lines: List<TranscriptLine>,
    /** 这一段结束了没有。还在进行的一段(刚说完话不久)不写笔记 */
    val closed: Boolean,
) {
    val startMs: Long get() = lines.first().startMs

    /** 至少比开始晚 1 毫秒:笔记认段靠时间范围,范围不能是空的 */
    val endMs: Long get() = maxOf(lines.maxOf { it.endMs }, startMs + 1)

    /** 有字的那些行 */
    val spoken: List<TranscriptLine> get() = lines.filter { it.text.isNotBlank() }

    /** 这一段转写的新鲜度(笔记的 sourceStamp):其中最晚的一次重转时间 */
    val stamp: Long get() = lines.maxOf { it.stamp }

    val awaitingRepass: Boolean get() = lines.any { it.awaitingRepass }
}

/**
 * 把一天的转写切成一段一段(NOTE-2、NOTE-2a)。
 *
 * 规则只看**时间**,不看文字,所以是可重复的:同一天的转写不管切几次、什么时候切,已经结束的段都一样
 * (重转只改文字不改时间;新的话只会接在后面)。笔记认段靠的就是这个时间范围。
 * - 两句话之间隔了 [GAP_MS] 以上没人说话 → 前一段结束。
 * - 一段从头到尾超过 [MAX_SPAN_MS] → 在超出的那句话前面切开(一场很长的会变成几段)。
 * - 一天的边界(凌晨 4 点)也是段的边界:传进来的就是一天之内的行。
 * - 用户忘掉的时间段(FGT-1)也是段的边界:它前面的话和后面的话不算同一段。这样没有哪一段(哪一条笔记)
 *   会横跨一段忘掉的时间,"和忘掉的时间有重叠的笔记不写"这条规则才不会误伤。
 */
object Sectioner {
    /** 多久没人说话算一段结束 */
    const val GAP_MS = 5 * 60_000L

    /** 一段最长多久 */
    const val MAX_SPAN_MS = 30 * 60_000L

    /** 太短的段不值得去问模型:有字的行数和总字数的下限 */
    const val MIN_LINES = 2
    const val MIN_CHARS = 40

    /**
     * @param lines 一天之内的转写行,按开始时间正序
     * @param now 现在几点:最后一段要等安静了 [GAP_MS] 才算结束
     * @param dayOver 这一天已经过完了(最后一段不用再等)
     * @param forgottenEnds 用户忘掉的各段时间的结束时刻(哪一段的都行,顺序无所谓)
     */
    fun cut(lines: List<TranscriptLine>, now: Long, dayOver: Boolean, forgottenEnds: List<Long> = emptyList()): List<Section> {
        if (lines.isEmpty()) return emptyList()
        // 一行话前面已经结束了几段忘掉的时间:这个数变了,说明中间隔着一段忘掉的时间
        fun behind(line: TranscriptLine) = forgottenEnds.count { it <= line.startMs }
        val groups = ArrayList<MutableList<TranscriptLine>>()
        var current = ArrayList<TranscriptLine>()
        var currentEnd = Long.MIN_VALUE
        for (line in lines) {
            val quiet = current.isNotEmpty() && line.startMs - currentEnd >= GAP_MS
            val tooLong = current.isNotEmpty() && line.endMs - current.first().startMs > MAX_SPAN_MS
            val acrossForgotten = current.isNotEmpty() && forgottenEnds.isNotEmpty() && behind(line) != behind(current.last())
            if (quiet || tooLong || acrossForgotten) {
                groups += current
                current = ArrayList()
                currentEnd = Long.MIN_VALUE
            }
            current += line
            currentEnd = maxOf(currentEnd, line.endMs)
        }
        groups += current
        return groups.mapIndexed { i, group ->
            val last = i == groups.lastIndex
            Section(group, closed = !last || dayOver || now - group.maxOf { it.endMs } >= GAP_MS)
        }
    }

    /** 这一段的话够不够写一条笔记。只言片语(一声咳嗽、一句"喂")不去问模型。 */
    fun worthANote(section: Section): Boolean {
        val spoken = section.spoken
        return spoken.size >= MIN_LINES && spoken.sumOf { it.text.trim().length } >= MIN_CHARS
    }
}
