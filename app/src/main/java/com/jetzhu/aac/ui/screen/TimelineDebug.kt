package com.jetzhu.aac.ui.screen

import android.content.Context
import androidx.room.withTransaction
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.RecordingEntity
import com.jetzhu.aac.data.TranscriptSegmentEntity
import com.jetzhu.aac.notes.NotesDebug
import kotlinx.coroutines.flow.first
import java.time.Instant
import java.time.ZoneId
import java.util.TimeZone

/**
 * 时间线往回翻的调试动作(只在 debug 包里、由 MainActivity 的 aac_action 调用;造数据只在模拟器上)。
 * 返回给日志的文字只有句数、时间和用时,没有内容。
 */
internal object TimelineDebug {
    private val LINES = listOf(
        "好,我们接着说下午的安排。", "这个方案我觉得还可以再改一改。", "Let me check the numbers again.",
        "周五之前要把初稿发出来。", "那就先这样定了,有问题再说。", "Sounds good, I'll send it over tonight.",
        "你看一下这个表格第二列是不是算错了。", "我等会儿去楼下拿个快递。", "明天早上九点开会,别迟到。",
        "The weather is supposed to be nice tomorrow.",
    )

    /**
     * 造 [days] 天的转写(从 [days] 天前的 20:00 到 5 分钟前,每 [everySec] 秒一句,夜里 2 点到 7 点不录),
     * 每片录音 15 分钟,每 40 片里有一片的头三句同一时刻(测并列)。跨了好几个午夜。
     */
    suspend fun seed(context: Context, days: Int, everySec: Int): String {
        if (!NotesDebug.isEmulator()) return "只在模拟器上造数据,这台不是模拟器,什么都没做"
        val db = AacDatabase.get(context.applicationContext)
        val zone = ZoneId.systemDefault()
        val now = System.currentTimeMillis()
        val start = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().minusDays(days.toLong()).atTime(20, 0)
            .atZone(zone).toInstant().toEpochMilli()
        val sliceMs = 15 * 60_000L
        val stepMs = everySec * 1_000L
        var t = start
        var slices = 0
        var sentences = 0
        db.withTransaction {
            while (t + sliceMs < now - 5 * 60_000L) {
                val hour = Instant.ofEpochMilli(t).atZone(zone).hour
                if (hour in 2..6) { t += sliceMs; continue }
                val id = "seed-timeline-$everySec-$t"
                db.recordingDao().insert(
                    RecordingEntity(id = id, startTime = t, endTime = t + sliceMs, durationMs = sliceMs, filePath = "",
                        fileSizeBytes = 0, sampleRate = 16_000, bitrateBps = 32_000, timeZone = TimeZone.getDefault().id)
                )
                val segs = ArrayList<TranscriptSegmentEntity>()
                var s = 0L
                var i = 0
                while (s < sliceMs) {
                    val at = if (slices % 40 == 0 && i < 3) 0L else s   // 并列:同一时刻三句
                    segs += TranscriptSegmentEntity(recordingId = id, text = "#${sentences + i} " + LINES[(sentences + i) % LINES.size],
                        startMs = at, endMs = at + stepMs / 2, engine = "seed")
                    s += stepMs
                    i++
                }
                db.transcriptDao().insertAll(segs)
                sentences += segs.size
                slices++
                t += sliceMs
            }
        }
        return "造了 $slices 片录音、$sentences 句,从 $days 天前 20:00 到 5 分钟前,每 $everySec 秒一句"
    }

    /** 量一下时间线的几个查询各用多久(窗口 200 / 1000 / 3000 句 / 全部),再看查询计划。只有句数和毫秒。 */
    suspend fun bench(context: Context): String {
        val db = AacDatabase.get(context.applicationContext)
        val dao = db.transcriptDao()
        val out = StringBuilder()
        val total = dao.count()
        out.append("共 $total 句;")
        fun ms(t0: Long) = (System.nanoTime() - t0) / 1_000_000
        var t0 = System.nanoTime()
        dao.observeRecentWithTime(200).first()
        out.append(" 老的最新200句查询 ${ms(t0)} ms;")
        val b = dao.timeBounds()
        val e = b.earliestMs ?: return out.append(" 没有数据").toString()
        val l = b.latestMs!!
        for (n in listOf(200, 1000, 3000, total)) {
            t0 = System.nanoTime()
            val starts = TimelinePaging.pageBefore(TimelinePaging.LIVE, n, e, l, dao::startsBefore)
            val findMs = ms(t0)
            val low = TimelinePaging.lowAfterOlder(starts, n)
            t0 = System.nanoTime()
            val rows = dao.listRange(low, TimelinePaging.LIVE)
            out.append(" 窗口${rows.size}句: 定界 $findMs ms 取 ${ms(t0)} ms;")
        }
        val plan = StringBuilder()
        db.openHelper.readableDatabase.query(
            "EXPLAIN QUERY PLAN SELECT ts.id FROM transcript_segments ts JOIN recordings r ON ts.recordingId = r.id " +
                "WHERE r.startTime >= ? - (SELECT IFNULL(MAX(startMs), 0) FROM transcript_segments) " +
                "AND r.startTime <= ? - (SELECT IFNULL(MIN(startMs), 0) FROM transcript_segments) " +
                "AND (r.startTime + ts.startMs) BETWEEN ? AND ? ORDER BY (r.startTime + ts.startMs) DESC, ts.id DESC",
            arrayOf<Any>(l - 3_600_000L, TimelinePaging.LIVE, l - 3_600_000L, TimelinePaging.LIVE),
        ).use { c -> while (c.moveToNext()) plan.append(c.getString(3)).append(" | ") }
        out.append(" 计划: ").append(plan)
        return out.toString()
    }
}
