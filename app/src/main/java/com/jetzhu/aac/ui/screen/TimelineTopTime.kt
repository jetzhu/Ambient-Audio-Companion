package com.jetzhu.aac.ui.screen

import java.time.LocalDate
import java.time.ZoneId

/**
 * 时间线顶上浮着的"现在看的是什么时候"(2026-12-15):列表最上面那一行是哪天几点。
 * @param ms 要显示的时刻(已经截到整分钟);[dayOnly] 时是那天 0 点,只显示日期
 */
internal data class TopTime(val ms: Long, val dayOnly: Boolean)

internal object TimelineTopTime {
    /** [sourceIndex] 的结果:没有可显示的(列表空着) */
    const val NONE = -1

    /** 日期条/时间条/"记录从这里开始"后面最多隔几行就是句子(见 TimelineRows.build:Start、日期条、时间条各最多一个) */
    private const val MAX_SKIP = 4

    /**
     * 列表最上面那一行([topIndex],LazyColumn 的 firstVisibleItemIndex)的时间取自哪一行。
     * 行的排法:[rows] 后面跟着实时行(有 [hasInterim] 时,序号 = rows.size)。
     * - 句子、AAC 的话:就是它自己。
     * - 日期条、时间条、"记录从这里开始":往下找第一个句子 / AAC 的话(时间条的时刻本来就是下一句的)。
     *   找不到(不该出现)时:下面是实时行就用实时行;否则用碰到的时间条,再不行用日期条(只显示日期)。
     * - 实时行:返回 rows.size,时间用"现在"。
     * - 空列表(只有"还没有转写"那一项):[NONE]。
     * 只看前后几行,不分配对象 —— 滚动时每帧都可能调。
     */
    fun sourceIndex(rows: List<TranscriptRow>, topIndex: Int, hasInterim: Boolean): Int {
        if (topIndex < 0) return NONE
        if (topIndex >= rows.size) return if (hasInterim && topIndex == rows.size) rows.size else NONE
        var marker = NONE
        var header = NONE
        val end = minOf(rows.size, topIndex + MAX_SKIP)
        var i = topIndex
        while (i < end) {
            when (rows[i]) {
                is TranscriptRow.Seg, is TranscriptRow.Aac -> return i
                is TranscriptRow.Marker -> if (marker == NONE) marker = i
                is TranscriptRow.DayHeader -> if (header == NONE) header = i
                TranscriptRow.Start -> {}
            }
            i++
        }
        return when {
            end == rows.size && hasInterim -> rows.size
            marker != NONE -> marker
            else -> header
        }
    }

    /** [sourceIndex] 找到的那一行的时刻(毫秒,没截整),日期条返回那天 0 点;[NONE] 返回 Long.MIN_VALUE */
    fun msOf(rows: List<TranscriptRow>, src: Int, nowMs: Long, zone: ZoneId): Long = when {
        src == NONE -> Long.MIN_VALUE
        src >= rows.size -> nowMs
        else -> when (val r = rows[src]) {
            is TranscriptRow.Seg -> r.ts.absoluteStartMs
            is TranscriptRow.Aac -> r.turn.startMs
            is TranscriptRow.Marker -> r.ms
            is TranscriptRow.DayHeader -> r.day.atStartOfDay(zone).toInstant().toEpochMilli()
            TranscriptRow.Start -> Long.MIN_VALUE
        }
    }

    /** 截到整分钟(标签只到分钟;同一分钟里换了行不算变) */
    fun floorMinute(ms: Long): Long = Math.floorDiv(ms, 60_000L) * 60_000L

    /** 一次算出 [TopTime](给测试和不在乎分配的地方用);null = 没有可显示的 */
    fun of(rows: List<TranscriptRow>, topIndex: Int, hasInterim: Boolean, nowMs: Long, zone: ZoneId): TopTime? {
        val src = sourceIndex(rows, topIndex, hasInterim)
        val ms = msOf(rows, src, nowMs, zone)
        if (ms == Long.MIN_VALUE) return null
        return TopTime(floorMinute(ms), src < rows.size && rows[src] is TranscriptRow.DayHeader)
    }

    /**
     * 标签上的字:"今天 14:32"、"昨天 09:05"、"12月13日 周六 20:41";英文 "Today 2:32 PM"、"Sat, Dec 13 8:41 PM";
     * 不是今年的带年份(日期部分就是日期条上的字,见 [DayLabels])。[time] 是跟系统 12/24 小时制、按 [zone] 的时间格式。
     */
    fun label(top: TopTime, zone: ZoneId, today: LocalDate, days: DayLabels, time: (Long) -> String): String {
        val day = dayPart(top, zone, today, days)
        val t = timePart(top, time)
        return if (t == null) day else "$day $t"
    }

    /** 标签的日期那一截 */
    fun dayPart(top: TopTime, zone: ZoneId, today: LocalDate, days: DayLabels): String =
        days.label(TimelineRows.dayOf(top.ms, zone), today)

    /** 标签的几点几分那一截(只显示日期时 null) */
    fun timePart(top: TopTime, time: (Long) -> String): String? = if (top.dayOnly) null else time(top.ms)

    /**
     * 标签上真正排的字:日期和时间各自里面的空格换成不断行的空格,两截之间留普通空格 ——
     * 一行放不下(字号大、屏幕窄)时只在日期和时间之间折到第二行,不会把日期截成"…"、也不会把"11:59 PM"拆开
     */
    fun pillText(day: String, time: String?): String {
        val d = day.replace(' ', NBSP)
        return if (time == null) d else d + " " + time.replace(' ', NBSP)
    }

    private const val NBSP = ' '

    /**
     * 列表上真正"看得见"的最上面一行:可见的行里第一个下边沿在 [coveredPx] 以下的(顶上的标签盖住了列表最上面一截,
     * 只剩几个像素露在标签底下、或者只剩行后面的空隙的那一行不算)。
     * [count] 是可见的行数,[bottomAt] 给第 i 个可见行的下边沿(从列表顶上量,像素)。都不够低(不该出现)时取最后一个。
     * 返回的是可见行里的序号(不是列表里的);[count] 为 0 时 -1。inline:滚动时每帧调也不分配对象
     */
    inline fun readableTop(count: Int, coveredPx: Int, bottomAt: (Int) -> Int): Int {
        for (i in 0 until count) if (bottomAt(i) > coveredPx) return i
        return count - 1
    }
}

/**
 * 滚动时每帧都可能重算顶上的时间:结果和上一次一样(同一分钟、同一种)就还给上一次那个对象,
 * 只有变了才分配新的 —— 每帧不产生垃圾,derivedStateOf 也不会叫标签重组。
 */
internal class TopTimeMemo {
    private var last: TopTime? = null

    fun update(rows: List<TranscriptRow>, topIndex: Int, hasInterim: Boolean, nowMs: Long, zone: ZoneId): TopTime? {
        val src = TimelineTopTime.sourceIndex(rows, topIndex, hasInterim)
        if (src == TimelineTopTime.NONE) { last = null; return null }
        val raw = TimelineTopTime.msOf(rows, src, nowMs, zone)
        if (raw == Long.MIN_VALUE) { last = null; return null }
        val dayOnly = src < rows.size && rows[src] is TranscriptRow.DayHeader
        val ms = TimelineTopTime.floorMinute(raw)
        val prev = last
        if (prev != null && prev.ms == ms && prev.dayOnly == dayOnly) return prev
        return TopTime(ms, dayOnly).also { last = it }
    }

    /** 列表还没按现在的数据排好(那一两帧 firstVisibleItemIndex 还是老数据的):继续用上一次的 */
    fun keep(): TopTime? = last
}
