package com.jetzhu.aac.ui.screen

import com.jetzhu.aac.data.AssistantTurnEntity
import com.jetzhu.aac.data.TranscriptWithTime
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 转写流的显示行:日期条、时间条、语音段、AAC 说的话、"记录从这里开始"。[key] 是 LazyColumn 的 key。 */
internal sealed interface TranscriptRow {
    val key: String

    /** 一天的开头(手机现在的时区):今天 / 昨天 / 12月13日 周六 */
    data class DayHeader(val day: LocalDate) : TranscriptRow {
        override val key get() = "d$day"
    }
    data class Marker(val ms: Long) : TranscriptRow {
        override val key get() = "m$ms"
    }
    data class Seg(val ts: TranscriptWithTime) : TranscriptRow {
        override val key get() = "s${ts.id}"
    }
    data class Aac(val turn: AssistantTurnEntity) : TranscriptRow {
        override val key get() = "a${turn.id}"
    }
    /** 最老的一句前面:前面没有记录了 */
    data object Start : TranscriptRow {
        override val key get() = "__start__"
    }
}

internal object TimelineRows {
    /** 两句之间隔了这么久就插一个时间条 */
    const val GAP_MS = 5 * 60_000L

    fun dayOf(ms: Long, zone: ZoneId): LocalDate = Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()

    /**
     * newestFirst(窗口里的段,新的在前)+ AAC 的话 → 旧到新的显示行。
     * - 换了一天(按 [zone],手机现在的时区)插一个日期条,后面跟一个时间条;同一天里隔了 [GAP_MS] 以上插一个时间条。
     * - 窗口最上面那句前面:只有 [fromStart](前面确实没有了)才插"记录从这里开始" + 日期条 + 时间条。
     *   没到头时不插 —— 往前再装一页时,新的行全都插在**它上面**,屏幕上看着的那几行(都是有固定 key 的句子)
     *   一个都不挪,阅读位置不跳。要是最上面有日期条/时间条,装完它会挪走或消失;用户刚好停在最顶上时,
     *   LazyColumn 跟着它的 key 走(或者找不到 key 按序号走),屏幕就跳到新一页的开头去了。
     * 同一时刻的转写排在 AAC 的话前面(稳定排序,和以前一样)。
     */
    fun build(
        newestFirst: List<TranscriptWithTime>,
        aac: List<AssistantTurnEntity>,
        zone: ZoneId,
        fromStart: Boolean,
    ): List<TranscriptRow> {
        val timed = ArrayList<Pair<Long, TranscriptRow>>(newestFirst.size + aac.size)
        for (ts in newestFirst.asReversed()) timed += ts.absoluteStartMs to TranscriptRow.Seg(ts)
        for (t in aac) timed += t.startMs to TranscriptRow.Aac(t)
        timed.sortBy { it.first }   // 稳定排序:同一时刻转写在前
        val out = ArrayList<TranscriptRow>(timed.size + 16)
        if (fromStart && timed.isNotEmpty()) out.add(TranscriptRow.Start)
        var prevMs = Long.MIN_VALUE
        var prevDay: LocalDate? = null
        for ((ms, row) in timed) {
            val day = dayOf(ms, zone)
            when {
                prevDay == null -> if (fromStart) {
                    out.add(TranscriptRow.DayHeader(day))
                    out.add(TranscriptRow.Marker(ms))
                }
                day != prevDay -> {
                    out.add(TranscriptRow.DayHeader(day))
                    out.add(TranscriptRow.Marker(ms))
                }
                ms - prevMs > GAP_MS -> out.add(TranscriptRow.Marker(ms))
            }
            out.add(row)
            prevMs = ms
            prevDay = day
        }
        return out
    }
}

/**
 * 日期条上的字。[todayWord]/[yesterdayWord] 和两个日期格式来自字符串资源(中文:今天 / 昨天 / "M月d日 EEE" →
 * 12月13日 周六;英文:Today / Yesterday / "EEE, MMM d" → Sat, Dec 13),不是今年的带上年份。
 * [locale] 跟字符串资源走(不跟系统):系统是别的语言、App 退回中文字符串时,星期几也写中文。
 */
internal class DayLabels(
    private val todayWord: String,
    private val yesterdayWord: String,
    sameYearPattern: String,
    otherYearPattern: String,
    locale: Locale,
) {
    private val sameYear = DateTimeFormatter.ofPattern(sameYearPattern, locale)
    private val otherYear = DateTimeFormatter.ofPattern(otherYearPattern, locale)

    fun label(day: LocalDate, today: LocalDate): String = when {
        day == today -> todayWord
        day == today.minusDays(1) -> yesterdayWord
        day.year == today.year -> sameYear.format(day)
        else -> otherYear.format(day)
    }
}

/**
 * 日期条和时间条用的"现在":今天是哪天、手机在哪个时区、12 还是 24 小时制。变了界面就重建行、换时间格式。
 * 不能只靠"睡到午夜再醒":协程的 delay 走开机后的单调时钟,手机深睡时不走 —— 睡一夜醒来还以为是昨天。
 * 所以界面回到前台、收到日期/时间/时区变了的广播、前台时每 [CHECK_MS] 都按墙上时钟重读一次([at] 相同就不换)。
 */
internal data class TimelineClock(val today: LocalDate, val zone: ZoneId, val is24: Boolean) {
    companion object {
        /** 在前台时多久按墙上时钟核一次(只比较,不变就不重建) */
        const val CHECK_MS = 30_000L

        fun at(nowMs: Long, zone: ZoneId, is24: Boolean) = TimelineClock(TimelineRows.dayOf(nowMs, zone), zone, is24)
    }
}
