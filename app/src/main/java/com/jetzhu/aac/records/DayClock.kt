package com.jetzhu.aac.records

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * "这句话算哪一天"(REC-11)。
 *
 * - **一天从凌晨 4 点到第二天凌晨 4 点。** 半夜还在聊的那场谈话算在前一天,不会被零点切成两半。
 * - **按录的时候手机所在的时区算**(录音上记着,见 [com.jetzhu.aac.data.RecordingEntity.timeZone])。
 *   出差跨了时区,旧录音仍归在当时当地的那一天;所以"某一天"在绝对时间上可以比 24 小时长或短。
 *
 * 一天的标识(dayKey)是当地日期 "yyyy-MM-dd",也是日页面的自然键。
 */
object DayClock {
    const val DAY_START_HOUR = 4

    /** 时区名字 → 时区;空的、认不出来的用 [fallback]。 */
    fun zone(id: String?, fallback: ZoneId = ZoneId.systemDefault()): ZoneId =
        if (id.isNullOrBlank()) fallback else try {
            ZoneId.of(id)
        } catch (e: DateTimeException) {
            fallback
        }

    /** [ms] 这一刻在 [zone] 里算哪一天。按当地钟面往回拨 4 小时再取日期(夏令时换钟的那天边界仍是当地 4 点)。 */
    fun dayKey(ms: Long, zone: ZoneId): String =
        Instant.ofEpochMilli(ms).atZone(zone).toLocalDateTime().minusHours(DAY_START_HOUR.toLong()).toLocalDate().toString()

    /** 某一天在 [zone] 里的绝对时间范围 [起, 止)。 */
    fun range(dayKey: String, zone: ZoneId): Pair<Long, Long> {
        val day = LocalDate.parse(dayKey)
        val start = day.atTime(DAY_START_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
        val end = day.plusDays(1).atTime(DAY_START_HOUR, 0).atZone(zone).toInstant().toEpochMilli()
        return start to end
    }

    /**
     * 不管在哪个时区,这一天最早可能从什么时候开始、最晚可能到什么时候结束 [起, 止)。
     * 查库时先按这个范围取,再逐条按各自的时区判断属不属于这一天。
     */
    fun widest(dayKey: String): Pair<Long, Long> {
        val day = LocalDate.parse(dayKey)
        val start = day.atTime(DAY_START_HOUR, 0).toInstant(ZoneOffset.ofHours(14)).toEpochMilli()
        val end = day.plusDays(1).atTime(DAY_START_HOUR, 0).toInstant(ZoneOffset.ofHours(-12)).toEpochMilli()
        return start to end
    }

    fun shift(dayKey: String, days: Long): String = LocalDate.parse(dayKey).plusDays(days).toString()

    fun isValid(dayKey: String): Boolean = try {
        LocalDate.parse(dayKey); true
    } catch (e: DateTimeException) {
        false
    }
}
