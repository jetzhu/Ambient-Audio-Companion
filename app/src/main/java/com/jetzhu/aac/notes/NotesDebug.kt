package com.jetzhu.aac.notes

import android.content.Context
import android.os.Build
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.RecordingEntity
import com.jetzhu.aac.data.TranscriptSegmentEntity
import com.jetzhu.aac.records.DayClock
import java.time.ZoneId
import java.util.TimeZone

/**
 * 调试动作用的小工具(只在 debug 包里、由 MainActivity 的 aac_action 调用):
 * 在模拟器上造一天的转写、看某一天的状况。返回的文字是给日志的:**不含转写和笔记的内容**。
 */
object NotesDebug {
    /** 造数据只许在模拟器上:真手机里是真的录音和转写,不往里掺假的。 */
    fun isEmulator(): Boolean =
        Build.FINGERPRINT.contains("generic") || Build.FINGERPRINT.contains("emulator") ||
            Build.HARDWARE == "goldfish" || Build.HARDWARE == "ranchu" || Build.PRODUCT.startsWith("sdk_")

    private val MEETING = listOf(
        "好,人到齐了,我们开始说第三季度的预算。",
        "Alice,你是财务总监,先说一下现在的上限是多少。",
        "今年的上限是两百万,市场投放那一块超了大概三十万。",
        "那市场投放就先砍掉,等第四季度再看。",
        "可以,我同意砍掉市场投放,研发那边的预算不动。",
        "Bob 负责把新的预算表格做出来,下周五之前发给财务。",
        "没问题,我周三先给一个初稿。",
        "另外提醒一下,供应商的合同月底到期,要不要续还没定。",
    )
    private val WEEKEND = listOf(
        "周末要不要一起去爬山?天气预报说周六是晴天。",
        "可以啊,周六早上八点在地铁站出口碰头怎么样。",
        "行,我来订山下那家餐馆的午饭,四个人的位子。",
        "记得带水和防晒,上次小陈就是忘了带水。",
        "好,那我今晚在群里发一下集合的时间和地点。",
    )

    /**
     * 造两场已经说完的谈话(50 分钟前、20 分钟前)和一句零碎的话(10 分钟前)。
     * @return 给日志的一句话;不是模拟器时什么都不做
     */
    suspend fun seed(context: Context): String {
        if (!isEmulator()) return "只在模拟器上造数据,这台不是模拟器,什么都没做"
        val db = AacDatabase.get(context.applicationContext)
        val now = System.currentTimeMillis()
        val zone = TimeZone.getDefault().id
        var segments = 0
        suspend fun talk(startMs: Long, lines: List<String>) {
            val id = "seed-notes-$startMs"
            val length = lines.size * 20_000L
            db.recordingDao().insert(
                RecordingEntity(
                    id = id, startTime = startMs, endTime = startMs + length, durationMs = length,
                    filePath = "", fileSizeBytes = 0, sampleRate = 16_000, bitrateBps = 32_000, timeZone = zone,
                )
            )
            lines.forEachIndexed { i, text ->
                db.transcriptDao().insert(
                    TranscriptSegmentEntity(recordingId = id, text = text, startMs = i * 20_000L, endMs = i * 20_000L + 12_000)
                )
                segments++
            }
        }
        talk(now - 50 * 60_000L, MEETING)
        talk(now - 20 * 60_000L, WEEKEND)
        talk(now - 10 * 60_000L, listOf("喂?"))
        return "造了 3 段录音、$segments 句转写,属于 ${DayClock.dayKey(now - 50 * 60_000L, ZoneId.systemDefault())} 到 " +
            "${DayClock.dayKey(now, ZoneId.systemDefault())}"
    }

    /** 某一天的状况:几段、各是什么状态、几条笔记、有没有日摘要。 */
    suspend fun describe(context: Context, dayKey: String): String {
        val plan = NotesRunner.plan(context, dayKey)
        val states = plan.sections.groupingBy { it.state }.eachCount().entries.joinToString(" ") { "${it.key}=${it.value}" }
        val items = plan.notes.sumOf { it.sortedItems.size }
        return "$dayKey 时区=${plan.zone} 过完=${plan.dayOver} 段=${plan.sections.size} [$states] 笔记=${plan.notes.size} 条目=$items " +
            "日摘要=${if (plan.digest != null) "有(${plan.digest.body.length} 字)" else "无"} 摘要落后=${plan.digestStale} " +
            "写不了的原因=${NotesRunner.blocker(context)} 用的模型=${NotesRunner.chain(context)}"
    }
}
