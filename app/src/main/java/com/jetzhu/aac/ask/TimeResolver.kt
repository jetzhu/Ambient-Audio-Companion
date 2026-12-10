package com.jetzhu.aac.ask

import com.jetzhu.aac.records.DayClock
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * 问题里的时间说法 → 具体的日期范围(QA-1:"上周二"、"三月份"、"last Tuesday" 由代码算,不让模型猜)。
 * **纯 Kotlin,不依赖 Android**,可直接单测。
 *
 * - "今天"按 [DayClock] 算:一天从凌晨 4 点开始,所以凌晨 2 点问"今天"指的还是前一天。
 * - 一周从周一开始。单说"周二" = 最近的一个周二(今天是周二就是今天);"上周二" = 上一周里的周二。
 * - 单说"三月" = 今年三月;今年三月还没到就是去年三月。"3 月 5 日"同理。
 * - 说的是将来的(明天、下周)不算:记录里不会有将来的事。
 *
 * 认不出来的说法不管:模型还能自己给日期范围,只是没有这里算得准。
 */
object TimeResolver {

    /** 一个认出来的时间说法:[phrase] 是问题里的原话,[from]..[to] 是包含两端的日期(按 [DayClock] 的"一天")。 */
    data class Span(val phrase: String, val from: LocalDate, val to: LocalDate)

    /** 认出问题里的全部时间说法,按在问题里出现的先后。同一处只认最长的那个说法。 */
    fun resolve(question: String, nowMs: Long, zone: ZoneId): List<Span> {
        val today = LocalDate.parse(DayClock.dayKey(nowMs, zone))
        val found = ArrayList<Pair<IntRange, Span>>()
        for (rule in rules) {
            for (m in rule.regex.findAll(question)) {
                val span = rule.make(m, today) ?: continue
                if (span.from.isAfter(today)) continue
                val clipped = if (span.to.isAfter(today)) span.copy(to = today) else span
                found += m.range to clipped.copy(phrase = m.value.trim())
            }
        }
        // 重叠的只留最长的(“上周二”里不再单独认“周二”)
        val kept = ArrayList<Pair<IntRange, Span>>()
        for (c in found.sortedWith(compareByDescending<Pair<IntRange, Span>> { it.first.last - it.first.first }.thenBy { it.first.first })) {
            if (kept.none { it.first.first <= c.first.last && c.first.first <= it.first.last }) kept += c
        }
        return kept.sortedBy { it.first.first }.map { it.second }
    }

    /** 几个说法合起来覆盖的范围(最早的开始 .. 最晚的结束);一个都没有返回 null。 */
    fun union(spans: List<Span>): Pair<LocalDate, LocalDate>? =
        if (spans.isEmpty()) null else spans.minOf { it.from } to spans.maxOf { it.to }

    /** [from]..[to] 这几天在 [zone] 里的绝对时间范围 [起, 止)。 */
    fun toMillis(from: LocalDate, to: LocalDate, zone: ZoneId): Pair<Long, Long> =
        DayClock.range(from.toString(), zone).first to DayClock.range(to.toString(), zone).second

    /** 今天(按 [DayClock])是哪一天。 */
    fun today(nowMs: Long, zone: ZoneId): LocalDate = LocalDate.parse(DayClock.dayKey(nowMs, zone))

    // ------------------------------------------------------------------ 规则

    private class Rule(val regex: Regex, val make: (MatchResult, LocalDate) -> Span?)

    private fun span(from: LocalDate, to: LocalDate = from) = Span("", from, to)

    private fun weekStart(d: LocalDate): LocalDate = d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    /** 最近的一个星期几(今天就是的话是今天) */
    private fun lastWeekday(today: LocalDate, dow: DayOfWeek): LocalDate = today.with(TemporalAdjusters.previousOrSame(dow))

    /** 今年的某月;还没到就是去年的 */
    private fun pastMonth(today: LocalDate, month: Int): YearMonth? {
        if (month !in 1..12) return null
        val ym = YearMonth.of(today.year, month)
        return if (ym.isAfter(YearMonth.from(today))) ym.minusYears(1) else ym
    }

    /** 今年的某月某日;还没到就是去年的 */
    private fun pastDate(today: LocalDate, month: Int, day: Int, year: Int? = null): LocalDate? {
        if (month !in 1..12 || day !in 1..31) return null
        val y = year ?: today.year
        val d = runCatching { LocalDate.of(y, month, day) }.getOrNull() ?: return null
        return if (year == null && d.isAfter(today)) runCatching { LocalDate.of(y - 1, month, day) }.getOrNull() else d
    }

    private fun month(ym: YearMonth) = span(ym.atDay(1), ym.atEndOfMonth())

    private const val CN_NUM = "[零〇一二两三四五六七八九十0-9]{1,4}"
    private const val CN_DOW = "[一二三四五六日天1-7]"

    /** "三" → 3,"十二" → 12,"二十五" → 25,"12" → 12。认不出返回 null。 */
    internal fun cnNumber(s: String): Int? {
        s.toIntOrNull()?.let { return it }
        val digits = mapOf('零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9)
        if (s.isEmpty()) return null
        val ten = s.indexOf('十')
        if (ten < 0) return if (s.length == 1) digits[s[0]] else null
        val tens = if (ten == 0) 1 else digits[s[0]] ?: return null
        val ones = if (ten == s.length - 1) 0 else digits[s[ten + 1]] ?: return null
        if (s.length > ten + 2) return null
        return tens * 10 + ones
    }

    private fun cnDow(c: String): DayOfWeek? = when (c) {
        "一", "1" -> DayOfWeek.MONDAY
        "二", "2" -> DayOfWeek.TUESDAY
        "三", "3" -> DayOfWeek.WEDNESDAY
        "四", "4" -> DayOfWeek.THURSDAY
        "五", "5" -> DayOfWeek.FRIDAY
        "六", "6" -> DayOfWeek.SATURDAY
        "日", "天", "7" -> DayOfWeek.SUNDAY
        else -> null
    }

    private val EN_DOW = mapOf(
        "monday" to DayOfWeek.MONDAY, "tuesday" to DayOfWeek.TUESDAY, "wednesday" to DayOfWeek.WEDNESDAY,
        "thursday" to DayOfWeek.THURSDAY, "friday" to DayOfWeek.FRIDAY, "saturday" to DayOfWeek.SATURDAY,
        "sunday" to DayOfWeek.SUNDAY,
        // 只收不会和普通英文词撞上的缩写(不收 sun / sat / wed / mon)
        "tue" to DayOfWeek.TUESDAY, "tues" to DayOfWeek.TUESDAY,
        "thu" to DayOfWeek.THURSDAY, "thur" to DayOfWeek.THURSDAY, "thurs" to DayOfWeek.THURSDAY,
        "fri" to DayOfWeek.FRIDAY,
    )
    private const val EN_DOW_RE = "monday|tuesday|wednesday|thursday|friday|saturday|sunday|tues?|thur?s?|fri"

    private val EN_MONTH = listOf("january", "february", "march", "april", "may", "june", "july", "august",
        "september", "october", "november", "december")
    private fun enMonth(s: String): Int? {
        val l = s.lowercase()
        val i = EN_MONTH.indexOfFirst { it == l || (l.length >= 3 && it.startsWith(l)) }
        return if (i < 0) null else i + 1
    }
    private const val EN_MONTH_RE = "january|february|march|april|may|june|july|august|september|october|november|december|" +
        "jan|feb|mar|apr|jun|jul|aug|sept?|oct|nov|dec"

    private val EN_NUM = mapOf("one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5, "six" to 6, "seven" to 7,
        "eight" to 8, "nine" to 9, "ten" to 10, "a" to 1, "a couple of" to 2, "a few" to 3)
    private fun enNumber(s: String): Int? = s.toIntOrNull() ?: EN_NUM[s.lowercase()]
    private const val EN_NUM_RE = "\\d{1,3}|one|two|three|four|five|six|seven|eight|nine|ten|a couple of|a few"

    private fun ci(p: String) = Regex(p, RegexOption.IGNORE_CASE)

    private val rules: List<Rule> = listOf(
        // ---------------- 中文
        Rule(Regex("今天|今日|今儿")) { _, t -> span(t) },
        Rule(Regex("大前天")) { _, t -> span(t.minusDays(3)) },
        Rule(Regex("(?<!大)前天")) { _, t -> span(t.minusDays(2)) },
        Rule(Regex("昨天|昨日|昨儿|昨晚")) { _, t -> span(t.minusDays(1)) },
        Rule(Regex("今晚|今早|今天早上|今天上午|今天下午|今天晚上")) { _, t -> span(t) },
        Rule(Regex("(这|本|这个)(周|星期|礼拜)(?!$CN_DOW)")) { _, t -> span(weekStart(t), t) },
        Rule(Regex("上上(个)?(周|星期|礼拜)(?!$CN_DOW)")) { _, t -> weekStart(t).minusWeeks(2).let { span(it, it.plusDays(6)) } },
        Rule(Regex("(?<!上)上(个)?(周|星期|礼拜)(?!$CN_DOW)")) { _, t -> weekStart(t).minusWeeks(1).let { span(it, it.plusDays(6)) } },
        Rule(Regex("(上上|上|这|本)?(个)?(周|星期|礼拜)($CN_DOW)")) { m, t ->
            val dow = cnDow(m.groupValues[4]) ?: return@Rule null
            when (m.groupValues[1]) {
                "上上" -> span(weekStart(t).minusWeeks(2).with(TemporalAdjusters.nextOrSame(dow)))
                "上" -> span(weekStart(t).minusWeeks(1).with(TemporalAdjusters.nextOrSame(dow)))
                "这", "本" -> span(weekStart(t).with(TemporalAdjusters.nextOrSame(dow)))
                else -> span(lastWeekday(t, dow))
            }
        },
        Rule(Regex("(这|本)(个)?月")) { _, t -> span(t.withDayOfMonth(1), t) },
        Rule(Regex("上(个)?月(?![0-9零一二两三四五六七八九十]{1,3}[日号])")) { _, t -> month(YearMonth.from(t).minusMonths(1)) },
        Rule(Regex("今年")) { _, t -> span(t.withDayOfYear(1), t) },
        Rule(Regex("去年")) { _, t -> span(LocalDate.of(t.year - 1, 1, 1), LocalDate.of(t.year - 1, 12, 31)) },
        Rule(Regex("($CN_NUM)\\s*(天|日)(之)?前")) { m, t -> cnNumber(m.groupValues[1])?.let { span(t.minusDays(it.toLong())) } },
        Rule(Regex("($CN_NUM)\\s*(个)?(周|星期|礼拜)(之)?前")) { m, t ->
            cnNumber(m.groupValues[1])?.let { n -> weekStart(t).minusWeeks(n.toLong()).let { span(it, it.plusDays(6)) } }
        },
        Rule(Regex("(最近|过去|近|这)\\s*($CN_NUM)\\s*(天|日)")) { m, t ->
            cnNumber(m.groupValues[2])?.takeIf { it in 1..3660 }?.let { span(t.minusDays(it - 1L), t) }
        },
        Rule(Regex("(最近|过去|近)\\s*($CN_NUM)?\\s*(个)?(周|星期|礼拜)")) { m, t ->
            val n = if (m.groupValues[2].isEmpty()) 1 else cnNumber(m.groupValues[2]) ?: return@Rule null
            span(t.minusDays(7L * n - 1), t)
        },
        Rule(Regex("(最近|过去|近)\\s*($CN_NUM)?\\s*个月")) { m, t ->
            val n = if (m.groupValues[2].isEmpty()) 1 else cnNumber(m.groupValues[2]) ?: return@Rule null
            span(t.minusMonths(n.toLong()).plusDays(1), t)
        },
        Rule(Regex("((\\d{4})\\s*年\\s*)?($CN_NUM)\\s*月\\s*($CN_NUM)\\s*(日|号)")) { m, t ->
            val y = m.groupValues[2].toIntOrNull()
            val mo = cnNumber(m.groupValues[3]) ?: return@Rule null
            val d = cnNumber(m.groupValues[4]) ?: return@Rule null
            pastDate(t, mo, d, y)?.let { span(it) }
        },
        Rule(Regex("(从|自从|自)?((\\d{4})\\s*年\\s*)?($CN_NUM)\\s*月(份)?(以来|开始|起)?(?!\\s*[0-9零一二两三四五六七八九十]{1,3}\\s*[日号])")) { m, t ->
            val mo = cnNumber(m.groupValues[4]) ?: return@Rule null
            val y = m.groupValues[3].toIntOrNull()
            val ym = (if (y != null) runCatching { YearMonth.of(y, mo) }.getOrNull() else pastMonth(t, mo)) ?: return@Rule null
            // "三月以来" / "从三月开始" = 三月一日到今天
            if (m.groupValues[1].isNotEmpty() || m.groupValues[6].isNotEmpty()) span(ym.atDay(1), t) else month(ym)
        },
        // 单说"5 号" / "5 日" / "五号"(汉字数字只认"号":"一日三餐"的"一日"不是日期)
        Rule(Regex("(?<![0-9零一二两三四五六七八九十月])(\\d{1,2}\\s*(号|日)|[零一二两三四五六七八九十]{1,3}号)(?![子期本记码楼线])")) { m, t ->
            // 单说"5 号":这个月的 5 号,还没到就是上个月的
            val d = cnNumber(m.groupValues[1].trimEnd('号', '日').trim())?.takeIf { it in 1..31 } ?: return@Rule null
            val thisMonth = runCatching { t.withDayOfMonth(d) }.getOrNull()
            val date = if (thisMonth != null && !thisMonth.isAfter(t)) thisMonth
                else runCatching { t.minusMonths(1).withDayOfMonth(d) }.getOrNull()
            date?.let { span(it) }
        },
        // ---------------- English
        Rule(ci("\\b(the\\s+)?day\\s+before\\s+yesterday\\b")) { _, t -> span(t.minusDays(2)) },
        Rule(ci("\\btoday\\b|\\btonight\\b|\\bthis\\s+(morning|afternoon|evening)\\b")) { _, t -> span(t) },
        Rule(ci("\\byesterday\\b|\\blast\\s+night\\b")) { _, t -> span(t.minusDays(1)) },
        Rule(ci("\\bthis\\s+week\\b")) { _, t -> span(weekStart(t), t) },
        Rule(ci("\\blast\\s+week\\b|\\bthe\\s+previous\\s+week\\b")) { _, t -> weekStart(t).minusWeeks(1).let { span(it, it.plusDays(6)) } },
        Rule(ci("\\bthis\\s+month\\b")) { _, t -> span(t.withDayOfMonth(1), t) },
        Rule(ci("\\blast\\s+month\\b")) { _, t -> month(YearMonth.from(t).minusMonths(1)) },
        Rule(ci("\\bthis\\s+year\\b")) { _, t -> span(t.withDayOfYear(1), t) },
        Rule(ci("\\blast\\s+year\\b")) { _, t -> span(LocalDate.of(t.year - 1, 1, 1), LocalDate.of(t.year - 1, 12, 31)) },
        Rule(ci("\\b($EN_NUM_RE)\\s+days?\\s+ago\\b")) { m, t -> enNumber(m.groupValues[1])?.let { span(t.minusDays(it.toLong())) } },
        Rule(ci("\\b($EN_NUM_RE)\\s+weeks?\\s+ago\\b")) { m, t ->
            enNumber(m.groupValues[1])?.let { n -> weekStart(t).minusWeeks(n.toLong()).let { span(it, it.plusDays(6)) } }
        },
        Rule(ci("\\b(?:in\\s+)?the\\s+(?:last|past)\\s+($EN_NUM_RE)?\\s*days?\\b|\\b(?:last|past)\\s+($EN_NUM_RE)\\s+days?\\b")) { m, t ->
            val raw = m.groupValues[1].ifEmpty { m.groupValues[2] }
            val n = if (raw.isEmpty()) 1 else enNumber(raw) ?: return@Rule null
            span(t.minusDays(n - 1L), t)
        },
        Rule(ci("\\b(?:in\\s+)?the\\s+(?:last|past)\\s+($EN_NUM_RE)?\\s*weeks?\\b|\\b(?:last|past)\\s+($EN_NUM_RE)\\s+weeks\\b")) { m, t ->
            val raw = m.groupValues[1].ifEmpty { m.groupValues[2] }
            val n = if (raw.isEmpty()) 1 else enNumber(raw) ?: return@Rule null
            span(t.minusDays(7L * n - 1), t)
        },
        Rule(ci("\\b(?:in\\s+)?the\\s+(?:last|past)\\s+($EN_NUM_RE)?\\s*months?\\b")) { m, t ->
            val n = if (m.groupValues[1].isEmpty()) 1 else enNumber(m.groupValues[1]) ?: return@Rule null
            span(t.minusMonths(n.toLong()).plusDays(1), t)
        },
        Rule(ci("\\b(last|this)?\\s*($EN_DOW_RE)\\b")) { m, t ->
            val dow = EN_DOW[m.groupValues[2].lowercase()] ?: return@Rule null
            when (m.groupValues[1].lowercase()) {
                "last" -> {
                    // "last Tuesday":最近一个已经过去的周二(不含今天)
                    span(t.minusDays(1).with(TemporalAdjusters.previousOrSame(dow)))
                }
                "this" -> span(weekStart(t).with(TemporalAdjusters.nextOrSame(dow)))
                else -> span(lastWeekday(t, dow))
            }
        },
        Rule(ci("\\b(\\d{4})-(\\d{1,2})-(\\d{1,2})\\b")) { m, t ->
            pastDate(t, m.groupValues[2].toInt(), m.groupValues[3].toInt(), m.groupValues[1].toInt())?.let { span(it) }
        },
        Rule(ci("\\b($EN_MONTH_RE)\\.?\\s+(\\d{1,2})(st|nd|rd|th)?\\b(,?\\s*(\\d{4}))?")) { m, t ->
            val mo = enMonth(m.groupValues[1]) ?: return@Rule null
            pastDate(t, mo, m.groupValues[2].toInt(), m.groupValues[5].toIntOrNull())?.let { span(it) }
        },
        Rule(ci("\\b(\\d{1,2})(st|nd|rd|th)?\\s+(of\\s+)?($EN_MONTH_RE)\\b")) { m, t ->
            val mo = enMonth(m.groupValues[4]) ?: return@Rule null
            pastDate(t, mo, m.groupValues[1].toInt())?.let { span(it) }
        },
        Rule(ci("\\b(in|during|since|from)\\s+($EN_MONTH_RE)\\b(\\s+(\\d{4}))?")) { m, t ->
            val mo = enMonth(m.groupValues[2]) ?: return@Rule null
            val y = m.groupValues[4].toIntOrNull()
            val ym = if (y != null) runCatching { YearMonth.of(y, mo) }.getOrNull() else pastMonth(t, mo)
            ym ?: return@Rule null
            // "since March" = 三月一日到今天;"in March" = 整个三月
            if (m.groupValues[1].lowercase() in setOf("since", "from")) span(ym.atDay(1), t) else month(ym)
        },
    )

    /** 给模型看的星期几(中文):"周一".."周日" */
    fun cnWeekday(d: LocalDate): String = "周" + "一二三四五六日"[d.dayOfWeek.value - 1]

    /** 给模型看的星期几(英文):"Mon".."Sun" */
    fun enWeekday(d: LocalDate): String = d.dayOfWeek.name.take(3).lowercase().replaceFirstChar { it.uppercase() }

    @Suppress("unused")
    private fun instant(ms: Long) = Instant.ofEpochMilli(ms)
}
