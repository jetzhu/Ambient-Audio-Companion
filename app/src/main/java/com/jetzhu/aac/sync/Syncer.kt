package com.jetzhu.aac.sync

import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.NoteEntity
import com.jetzhu.aac.data.NoteItemEntity
import com.jetzhu.aac.data.PageEntity
import com.jetzhu.aac.data.RecordLinkEntity
import com.jetzhu.aac.data.StoreMetaEntity
import com.jetzhu.aac.data.SyncCapture
import com.jetzhu.aac.data.TranscriptSegmentEntity
import com.jetzhu.aac.records.LinkRelation
import com.jetzhu.aac.records.MetaKeys
import com.jetzhu.aac.records.RecordStore
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/** 电脑 hello 的应答里手机要用的。 */
data class SyncHello(
    val computerId: String, val computer: String, val person: String, val maxChunk: Int, val batch: Int,
    /** 电脑替这个人写笔记(NOTE-11):手机只给电脑还没有的那段时间写临时稿 */
    val pcWritesNotes: Boolean = false,
    /** 电脑上有这个人的归档(HH-12:只处理不留、或者抹掉了以后为 false;老版本的电脑不说,算 true) */
    val kept: Boolean = true,
    /** 这台电脑上有几个成员(多于 1 个时先要看过"家里共用电脑"的说明);老版本的电脑不说,算 1 */
    val members: Int = 1,
    /** 电脑上这个人的归档有多少(只有数字);没有归档为 null */
    val stats: PcArchiveStats? = null,
    /** 电脑上的模型其实是外面的服务(AAC_COMPANION_MODEL_REMOTE);老版本的电脑不说,算 false */
    val modelRemote: Boolean = false,
)

/** 电脑上一个人的归档有多少(hello 和抹掉的应答里带的,只有数字)。 */
data class PcArchiveStats(
    val captures: Int, val segments: Int, val notes: Int, val audio: Int, val audioBytes: Long,
    val firstMs: Long?, val lastMs: Long?,
) {
    fun toJson(): JSONObject = JSONObject().put("captures", captures).put("segments", segments).put("notes", notes)
        .put("audio", audio).put("audioBytes", audioBytes).put("firstMs", firstMs ?: JSONObject.NULL).put("lastMs", lastMs ?: JSONObject.NULL)

    companion object {
        fun from(o: JSONObject?): PcArchiveStats? = o?.let {
            PcArchiveStats(
                it.optInt("captures"), it.optInt("segments"), it.optInt("notes"), it.optInt("audio"), it.optLong("audioBytes"),
                if (it.isNull("firstMs")) null else it.optLong("firstMs"), if (it.isNull("lastMs")) null else it.optLong("lastMs"),
            )
        }
    }
}

/** 给这台电脑多少(HH-12)。不连电脑是第三档,不在这里。 */
object ArchiveLevel {
    /** 整份归档(默认):转写、笔记、音频都存在电脑上 */
    const val FULL = "full"
    /** 只处理不留:电脑替你转写、答问题,但不再存你新交的东西;已经存着的原样留着 */
    const val PROCESSING = "processing"
}

/** 一次同步做了什么(只有数量,不含内容)。 */
data class SyncReport(
    var forgotten: Int = 0,
    var captures: Int = 0,
    var segments: Int = 0,
    var notes: Int = 0,
    var pages: Int = 0,
    /** AAC 在对话里说的话(CONV-7) */
    var aacTurns: Int = 0,
    var audio: Int = 0,
    var audioBytes: Long = 0,
    /** 这次走的是中继:音频不传(中继每天有限额,文字很小照传) */
    var audioSkippedRelay: Boolean = false,
    /** 文字有没交的,因为现在是按流量计费的网络(设置里没打开"用移动数据同步文字") */
    var textHeld: Boolean = false,
    /** 音频有没交的,等不按流量计费的网络(Wi-Fi) */
    var audioHeld: Boolean = false,
    /** 这一轮音频传到了上限([Syncer] 的 audioBudgetBytes),还有没传的:接着排一轮,别等半小时一次的定时 */
    var audioMore: Boolean = false,
    /** 这次的应答里有走中继的 */
    var relayed: Boolean = false,
    /** 从电脑取回、收下的笔记和页面(电脑写的,§4c) */
    var pulledNotes: Int = 0,
    var pulledPages: Int = 0,
    /** 这部手机选的是"只处理不留"(HH-12):只交了忘掉的记号 */
    var notArchiving: Boolean = false,
    /** 中途出错停下的原因;null = 做完了 */
    var stoppedBy: String? = null,
)

/** 「抹掉我在电脑上的归档」的结果:电脑上本来有没有、抹掉以前有多少。 */
data class PcEraseResult(val existed: Boolean, val stats: PcArchiveStats?)

/**
 * 一次同步的步骤(protocol/sync-protocol.md §4a)。顺序有讲究:
 * 1. 先交忘掉的时间段 —— 电脑先删,之后交过去的东西里落在这些时间段的它不收;
 * 2. 采集和转写段(文字小,先交;电脑回执后手机记 `textConfirmedAt` = 读出这一版**之前**的时刻,之后再重转的下次重交);
 * 3. 笔记、页面、链接(按 updatedAt 记"同步到了哪一版");
 * 4. 取回电脑写的笔记和日摘要(§4c,按电脑给的序号接着取;文字,和第 2、3 步一样看网络);
 * 5. 音频,一块一块传,断了从电脑说的位置接着传。走中继时不传。
 *
 * 能交什么由 [allowance] 说了算([SyncPolicy]:按流量计费的网络上不交音频,文字看设置);忘掉的时间段总是交。
 * 每传一块音频之前都再问一次:中途从 Wi-Fi 换到移动数据,就停在这一块,下次接着传。
 *
 * 不碰 Android:路由、音频怎么读、现在几点都由外面给,好在 JVM 上测。
 */
class Syncer(
    private val db: AacDatabase,
    private val transport: SyncTransport,
    /** 读出一条采集的音频原文(解密后);读不到返回 null */
    private val readAudio: suspend (SyncCapture) -> ByteArray?,
    private val now: () -> Long = System::currentTimeMillis,
    /** 正在录的那一片:不交 */
    private val currentCaptureId: () -> String? = { null },
    /** 这一轮音频最多传多少字节(别的留给下一轮) */
    private val audioBudgetBytes: Long = AUDIO_BUDGET_BYTES,
    /** 刚结束这么久之内的采集先不交:迟到的实时段还会写进来 */
    private val settleMs: Long = SETTLE_MS,
    /** 这一刻允许交什么(看现在的网络和设置) */
    private val allowance: () -> SyncAllowance = { SyncAllowance.ALL },
    /** 这个人的选择,在 hello 里交给电脑(HH-6),如 notesRemoteAllowed、archive(HH-12 的档) */
    private val settings: () -> JSONObject? = { null },
    private val store: RecordStore = RecordStore(db),
    /** 给电脑多少(HH-12):只处理不留时只交忘掉的记号 */
    private val level: () -> String = { ArchiveLevel.FULL },
    /** 这台电脑有几个成员时,还没看过"家里共用电脑"的说明([members] > 1 且返回 false):只交忘掉的记号 */
    private val householdOk: (members: Int) -> Boolean = { true },
) {
    /** 最近一次应答是不是走的中继:是就不开始传音频(不然第一块已经从中继过去了) */
    private var lastRelayed = false
    private var helloRelayed = false
    private val dao = db.syncDao()
    private val retention = db.retentionDao()

    suspend fun hello(): Result<SyncHello> = try {
        val body = JSONObject().apply { settings()?.let { put("settings", it) } }
        val r = transport.post("/v1/sync/hello", JSON, body.toString().toByteArray(), 30_000)
        helloRelayed = r.relayed
        when (r.status) {
            200 -> {
                val o = JSONObject(r.text)
                if (o.optInt("archive") != 1) Result.failure(SyncError("no_archive"))
                else Result.success(
                    SyncHello(o.getString("id"), o.optString("computer"), o.optString("person"),
                        o.optInt("max_chunk", 1024 * 1024).coerceIn(64 * 1024, 1024 * 1024), o.optInt("batch", 200),
                        pcWritesNotes = o.optJSONObject("notes")?.optBoolean("pc", false) == true,
                        modelRemote = o.optJSONObject("model")?.optBoolean("remote", false) == true,
                        kept = o.optBoolean("kept", true), members = o.optInt("members", 1).coerceAtLeast(1),
                        stats = PcArchiveStats.from(o.optJSONObject("stats"))),
                )
            }
            401 -> Result.failure(SyncError("unauthorized"))
            404, 403 -> Result.failure(SyncError("no_archive"))       // 电脑上的前门是旧版,或者直连服务还没转给前门
            else -> Result.failure(SyncError("http_${r.status}"))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(SyncError("unreachable", e))
    }

    suspend fun run(hello: SyncHello): SyncReport {
        val report = SyncReport()
        this.report = report
        lastRelayed = helloRelayed
        try {
            pushForgotten(report)
            when {
                level() != ArchiveLevel.FULL -> { report.notArchiving = true; return report }
                !householdOk(hello.members) -> { report.stoppedBy = "household_consent"; return report }
                // 电脑说它没有归档(比如刚抹掉、又没改回整份归档):不交,免得交到一半被拒
                !hello.kept -> { report.stoppedBy = "no_archive"; return report }
            }
            if (allowance().text) {
                pushCaptures(report, hello.batch.coerceAtMost(50))
                // AAC 说的话排在转写后面、笔记前面:电脑写笔记时才看得到它
                pushAssistantTurns(report, hello.batch.coerceAtMost(50))
                pushRecords(report, hello.batch.coerceAtMost(50))
                pullRecords(report, hello)
            } else if (dao.countTextPending() > 0 || dao.countNotesPending() > 0 || db.assistantTurnDao().countUnsynced() > 0) {
                report.textHeld = true
            }
            when {
                dao.countAudioPending() == 0 -> {}
                !allowance().audio -> report.audioHeld = true
                lastRelayed -> report.audioSkippedRelay = true
                else -> pushAudio(report, hello.maxChunk)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: SyncError) {
            report.stoppedBy = e.code
        } catch (e: java.io.IOException) {
            report.stoppedBy = "unreachable"                     // 中途断了(换网络、电脑关了):下次从回执过的地方接着来
        } catch (e: Exception) {
            Logger.w(TAG, "同步中途出错:${e.javaClass.simpleName}")
            report.stoppedBy = "error"
        }
        return report
    }

    /**
     * HH-12「抹掉我在家里电脑上的归档」:要连着电脑才做,电脑答了才算 —— 连不上就失败,不排队等以后。
     * 成功后由调用的人把档改成"只处理不留"、清掉同步的记号([resetAfterPcErase])。
     */
    suspend fun erasePcArchive(): Result<PcEraseResult> = try {
        val r = transport.post("/v1/archive/erase", JSON, JSONObject().put("confirm", "erase-my-archive").toString().toByteArray(), 120_000)
        when (r.status) {
            200 -> JSONObject(r.text).let { Result.success(PcEraseResult(it.optBoolean("existed"), PcArchiveStats.from(it.optJSONObject("stats")))) }
            401 -> Result.failure(SyncError("unauthorized"))
            404 -> Result.failure(SyncError("old_computer"))          // 电脑上的前门是旧版,没有这一项
            else -> Result.failure(SyncError("http_${r.status}"))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(SyncError("unreachable", e))
    }

    /**
     * 电脑上的归档抹掉以后:手机上"交过了"的记号都作废(那份已经没了),取回的位置从头来(新的归档序号从头编)。
     * 档已经是"只处理不留",所以不会马上又交过去;以后改回整份归档,手机上还有的会重新交。忘掉的记号不动。
     */
    suspend fun resetAfterPcErase(computerId: String) {
        dao.clearCaptureConfirmations()
        dao.clearNotesSynced()
        dao.clearPagesSynced()
        db.assistantTurnDao().clearSynced()
        db.searchDao().deleteMeta(MetaKeys.pullCursor(computerId))
    }

    // ---- 1. 忘掉的时间段 ----

    private suspend fun pushForgotten(report: SyncReport) {
        repeat(MAX_ROUNDS) {
            val spans = dao.unsyncedForgotten(100)
            if (spans.isEmpty()) return
            val arr = JSONArray()
            spans.forEach { arr.put(JSONObject().put("id", it.id).put("startMs", it.startMs).put("endMs", it.endMs).put("createdAt", it.createdAt)) }
            val o = postJson("/v1/sync/forget", JSONObject().put("spans", arr))
            val applied = o.getJSONArray("applied").let { a -> List(a.length()) { a.getString(it) } }
            if (applied.isEmpty()) return
            dao.markForgottenSynced(applied, now())
            report.forgotten += applied.size
        }
    }

    // ---- 2. 采集和转写段 ----

    private suspend fun pushCaptures(report: SyncReport, batch: Int) {
        repeat(MAX_ROUNDS) {
            val readAt = now()
            val caps = dao.capturesNeedingText(readAt - settleMs, currentCaptureId().orEmpty(), batch)
            if (caps.isEmpty()) return
            val arr = JSONArray()
            var size = 0
            var nSeg = 0
            val sent = ArrayList<SyncCapture>()
            for (c in caps) {
                val segs = dao.segmentsOf(c.id)
                val o = captureJson(c, segs)
                val len = o.toString().length
                if (sent.isNotEmpty() && size + len > MAX_JSON_CHARS) break
                arr.put(o); size += len; nSeg += segs.size; sent += c
            }
            val res = postJson("/v1/sync/captures", JSONObject().put("captures", arr)).getJSONArray("results")
            var confirmed = 0
            for (i in 0 until res.length()) {
                val r = res.getJSONObject(i)
                val id = r.getString("id")
                if (sent.none { it.id == id }) continue
                if (r.optString("text") in setOf("ok", "forgotten")) {
                    retention.markTextConfirmed(id, readAt)
                    confirmed++
                }
                // 电脑已经有这段音频,或者它落在忘掉的时间里(不会再要):不用再传
                if (r.optString("audio") in setOf("have", "forgotten")) retention.markAudioConfirmed(id, now())
            }
            report.captures += confirmed
            report.segments += nSeg
            if (confirmed == 0) throw SyncError("captures_not_confirmed")
        }
    }

    // ---- 3. 笔记、页面、链接 ----

    /**
     * AAC 说的话(CONV-7;sync-protocol.md §4b)。走 /v1/sync/records,只带 assistantTurns 这一组。
     * 老版本的前门不认识这一组、应答里没有它:当没交成,下次再交,不算出错。
     */
    private suspend fun pushAssistantTurns(report: SyncReport, batch: Int) {
        val turns = db.assistantTurnDao()
        repeat(MAX_ROUNDS) {
            val list = turns.listUnsynced(batch)
            if (list.isEmpty()) return
            val body = JSONObject().put("notes", JSONArray()).put("pages", JSONArray()).put("links", JSONArray())
                .put("assistantTurns", JSONArray().apply { list.forEach { put(turnJson(it)) } })
            val o = postJson("/v1/sync/records", body)
            val r = o.optJSONArray("assistantTurns") ?: return
            for (i in 0 until r.length()) r.getJSONObject(i).let { turns.markSynced(it.getString("id"), it.getLong("updatedAt")) }
            report.aacTurns += r.length()
            if (r.length() == 0 || list.size < batch) return
        }
    }

    private suspend fun pushRecords(report: SyncReport, batch: Int) {
        repeat(MAX_ROUNDS) {
            val notes = dao.unsyncedNotes(batch)
            val pages = dao.unsyncedPages(batch)
            if (notes.isEmpty() && pages.isEmpty()) return
            val items = if (notes.isEmpty()) emptyList() else dao.itemsOf(notes.map { it.id })
            val links = (if (notes.isEmpty()) emptyList() else dao.linksFrom("note", notes.map { it.id })) +
                (if (pages.isEmpty()) emptyList() else dao.linksFrom("page", pages.map { it.id }))
            val body = JSONObject()
                .put("notes", JSONArray().apply { notes.forEach { n -> put(noteJson(n, items.filter { it.noteId == n.id })) } })
                .put("pages", JSONArray().apply { pages.forEach { put(pageJson(it)) } })
                .put("links", JSONArray().apply { links.forEach { put(linkJson(it)) } })
            val o = postJson("/v1/sync/records", body)
            val rn = o.getJSONArray("notes")
            for (i in 0 until rn.length()) rn.getJSONObject(i).let { dao.markNoteSynced(it.getString("id"), it.getLong("updatedAt")) }
            val rp = o.getJSONArray("pages")
            for (i in 0 until rp.length()) rp.getJSONObject(i).let { dao.markPageSynced(it.getString("id"), it.getLong("updatedAt")) }
            report.notes += rn.length()
            report.pages += rp.length()
            if (rn.length() + rp.length() == 0) throw SyncError("records_not_confirmed")
            // 交出去以后又改了的,这一轮不再追(下一轮再交),免得一直改一直交
            if (notes.size < batch && pages.size < batch) return
        }
    }

    // ---- 4. 取回电脑写的(§4c) ----

    private suspend fun pullRecords(report: SyncReport, hello: SyncHello) {
        val metaKey = MetaKeys.pullCursor(hello.computerId)
        val meta = db.searchDao()
        var since = meta.getMeta(metaKey)?.toLongOrNull() ?: 0L
        repeat(MAX_ROUNDS) {
            val r = transport.post("/v1/sync/pull", JSON, JSONObject().put("since", since).put("limit", 50).toString().toByteArray(), 120_000)
            note(r)
            when (r.status) {
                200 -> Unit
                404 -> return                                            // 电脑上的前门是旧版:没有这一步
                401 -> throw SyncError("unauthorized")
                429 -> throw SyncError("busy")
                else -> throw SyncError("http_${r.status}")
            }
            val o = JSONObject(r.text)
            val links = o.optJSONArray("links") ?: JSONArray()
            val notes = o.optJSONArray("notes") ?: JSONArray()
            for (i in 0 until notes.length()) {
                val (n, items) = noteFrom(notes.getJSONObject(i)) ?: continue
                if (store.applyPcNote(n, items)) report.pulledNotes++
            }
            val pages = o.optJSONArray("pages") ?: JSONArray()
            for (i in 0 until pages.length()) {
                val p = pageFrom(pages.getJSONObject(i)) ?: continue
                val contains = (0 until links.length()).map { links.getJSONObject(it) }
                    .filter { it.optString("fromId") == p.id && it.optString("relation") == LinkRelation.CONTAINS }
                    .map { it.optString("toId") }
                if (store.applyPcPage(p, contains)) report.pulledPages++
            }
            val next = o.optLong("next", since)
            if (next > since) {
                since = next
                meta.putMeta(StoreMetaEntity(metaKey, since.toString()))
            }
            if (!o.optBoolean("more", false)) return
        }
    }

    // ---- 5. 音频 ----

    private suspend fun pushAudio(report: SyncReport, maxChunk: Int) {
        var budget = audioBudgetBytes
        while (true) {
            if (budget <= 0) {
                // 这一轮的量用完了:还有没传的就说一声,调用的接着排下一轮
                report.audioMore = dao.capturesNeedingAudio(currentCaptureId().orEmpty(), 1).isNotEmpty()
                return
            }
            val caps = dao.capturesNeedingAudio(currentCaptureId().orEmpty(), 5)
            if (caps.isEmpty()) return
            var progressed = false
            for (c in caps) {
                if (budget <= 0) break
                val audio = readAudio(c)
                if (audio == null) {
                    Logger.w(TAG, "音频读不出来,跳过这一段")
                    continue
                }
                when (val r = uploadAudio(c.id, audio, maxChunk)) {
                    Upload.DONE, Upload.FORGOTTEN -> {
                        retention.markAudioConfirmed(c.id, now())
                        if (r == Upload.DONE) { report.audio++; report.audioBytes += audio.size }
                        progressed = true
                    }
                    Upload.RELAYED -> { report.audioSkippedRelay = true; return }
                    Upload.HELD -> { report.audioHeld = true; return }
                    Upload.UNKNOWN -> {
                        // 电脑上没有这条采集了(比如它那边的归档被重建):下一轮先重交文字
                        retention.clearTextConfirmed(c.id)
                        progressed = true
                    }
                }
                budget -= audio.size
            }
            if (!progressed) return
        }
    }

    private enum class Upload { DONE, FORGOTTEN, RELAYED, UNKNOWN, HELD }

    private suspend fun uploadAudio(id: String, audio: ByteArray, maxChunk: Int): Upload {
        val sha = MessageDigest.getInstance("SHA-256").digest(audio).joinToString("") { "%02x".format(it) }
        var offset = 0
        var restarts = 0
        while (true) {
            if (!allowance().audio) return Upload.HELD          // 换到了按流量计费的网络:停在这一块
            val end = minOf(audio.size, offset + maxChunk)
            val q = "/v1/sync/audio?capture=$id&offset=$offset&total=${audio.size}&sha256=$sha"
            val r = transport.post(q, OCTET, audio.copyOfRange(offset, end), 120_000)
            note(r)
            if (r.relayed) return Upload.RELAYED
            when (r.status) {
                200 -> {
                    val o = JSONObject(r.text)
                    if (o.optBoolean("done")) return Upload.DONE
                    offset = o.getInt("received")
                }
                409 -> {
                    val o = JSONObject(r.text)
                    if (o.optString("error") == "checksum" && ++restarts > 1) throw SyncError("audio_checksum")
                    offset = o.optInt("received", 0)
                }
                410 -> return Upload.FORGOTTEN
                404 -> return Upload.UNKNOWN
                429 -> throw SyncError("busy")
                401 -> throw SyncError("unauthorized")
                else -> throw SyncError("http_${r.status}")
            }
            if (offset !in 0..audio.size) throw SyncError("audio_offset")
        }
    }

    private var report: SyncReport? = null

    private fun note(r: SyncReply) {
        lastRelayed = r.relayed
        if (r.relayed) report?.relayed = true
    }

    // ---- JSON ----

    private suspend fun postJson(path: String, body: JSONObject): JSONObject {
        val r = transport.post(path, JSON, body.toString().toByteArray(), 120_000)
        note(r)
        return when (r.status) {
            200 -> JSONObject(r.text)
            401 -> throw SyncError("unauthorized")
            429 -> throw SyncError("busy")
            else -> throw SyncError("http_${r.status}")
        }
    }

    companion object {
        private const val TAG = "Sync"
        private const val JSON = "application/json"
        private const val OCTET = "application/octet-stream"
        private const val MAX_ROUNDS = 200

        /** 一段录音结束后等这么久再交它的文字(晚到的转写、重转改动跟着一起交) */
        const val SETTLE_MS = 2 * 60_000L

        /** 一轮最多传多少音频;剩下的由 [SyncJob.scheduleContinue] 马上接着排的下一轮传 */
        const val AUDIO_BUDGET_BYTES = 200L * 1024 * 1024
        /** 一批 JSON 的上限(字符数;中文一个字符三个字节,直连那条路一次最多 2 MB) */
        private const val MAX_JSON_CHARS = 300_000

        internal fun captureJson(c: SyncCapture, segs: List<TranscriptSegmentEntity>): JSONObject = JSONObject()
            .put("id", c.id).put("startTime", c.startTime).put("endTime", c.endTime).put("durationMs", c.durationMs)
            .put("timeZone", c.timeZone ?: JSONObject.NULL).put("sampleRate", c.sampleRate).put("bitrateBps", c.bitrateBps)
            .put("hasAudio", c.filePath.isNotEmpty())
            .put("segments", JSONArray().apply {
                segs.forEach { s ->
                    put(JSONObject().put("startMs", s.startMs).put("endMs", s.endMs).put("text", s.text)
                        .put("qwenText", s.qwenText ?: JSONObject.NULL).put("qwenAt", s.qwenAt ?: JSONObject.NULL)
                        .put("language", s.language ?: JSONObject.NULL).put("engine", s.engine ?: JSONObject.NULL)
                        .put("qwenEngine", s.qwenEngine ?: JSONObject.NULL).put("confidence", s.confidence.toDouble())
                        .put("needsQwen", s.needsQwen ?: JSONObject.NULL))
                }
            })

        internal fun turnJson(t: com.jetzhu.aac.data.AssistantTurnEntity): JSONObject = JSONObject()
            .put("id", t.id).put("threadId", t.threadId).put("seq", t.seq)
            .put("startMs", t.startMs).put("endMs", t.endMs)
            .put("replyToStartMs", t.replyToStartMs ?: JSONObject.NULL).put("replyToEndMs", t.replyToEndMs ?: JSONObject.NULL)
            .put("text", t.text).put("language", t.language ?: JSONObject.NULL)
            .put("spoken", t.spoken).put("interrupted", t.interrupted).put("lookedUp", t.lookedUp)
            .put("sources", JSONArray(com.jetzhu.aac.records.RecordStore.assistantSpans(t.sources).map { JSONArray().put(it.first).put(it.second) }))
            .put("generator", t.generator ?: JSONObject.NULL).put("fallbackFrom", t.fallbackFrom ?: JSONObject.NULL)
            .put("promptVersion", t.promptVersion ?: JSONObject.NULL)
            .put("createdAt", t.createdAt).put("updatedAt", t.updatedAt)

        internal fun noteJson(n: NoteEntity, items: List<NoteItemEntity>): JSONObject {
            val o = JSONObject().put("id", n.id).put("startMs", n.startMs).put("endMs", n.endMs)
                .put("updatedAt", n.updatedAt).put("createdAt", n.createdAt).put("userEdited", n.userEdited)
            if (n.deletedAt != null) return o.put("deletedAt", n.deletedAt)       // 墓碑:只有时间
            return o.put("title", n.title).put("summary", n.summary).put("language", n.language ?: JSONObject.NULL)
                .put("sourceStamp", n.sourceStamp).put("generator", n.generator ?: JSONObject.NULL)
                .put("promptVersion", n.promptVersion ?: JSONObject.NULL).put("provisional", n.provisional)
                .put("items", JSONArray().apply {
                    items.forEach { i ->
                        put(JSONObject().put("id", i.id).put("kind", i.kind).put("position", i.position).put("text", i.text)
                            .put("atMs", i.atMs ?: JSONObject.NULL).put("owner", i.owner ?: JSONObject.NULL)
                            .put("due", i.due ?: JSONObject.NULL).put("done", i.done).put("itemKey", i.itemKey)
                            .put("userEdited", i.userEdited).put("dismissed", i.dismissed))
                    }
                })
        }

        internal fun pageJson(p: PageEntity): JSONObject {
            val o = JSONObject().put("id", p.id).put("kind", p.kind).put("pageKey", p.pageKey)
                .put("startMs", p.startMs ?: JSONObject.NULL).put("endMs", p.endMs ?: JSONObject.NULL)
                .put("updatedAt", p.updatedAt).put("createdAt", p.createdAt).put("userEdited", p.userEdited)
            if (p.deletedAt != null) return o.put("deletedAt", p.deletedAt)
            return o.put("title", p.title).put("body", p.body).put("generator", p.generator ?: JSONObject.NULL)
                .put("promptVersion", p.promptVersion ?: JSONObject.NULL).put("provisional", p.provisional)
        }

        /** 电脑写的一条笔记(JSON 和手机交过去的同一个样子)。墓碑和读不懂的返回 null。 */
        internal fun noteFrom(o: JSONObject): Pair<NoteEntity, List<NoteItemEntity>>? = try {
            if (o.has("deletedAt") && !o.isNull("deletedAt")) null else {
                val id = o.getString("id")
                val n = NoteEntity(
                    id = id, startMs = o.getLong("startMs"), endMs = o.getLong("endMs"),
                    title = o.getString("title"), summary = o.getString("summary"), language = o.optStringOrNull("language"),
                    sourceStamp = o.optLong("sourceStamp", 0L), generator = o.optStringOrNull("generator"),
                    promptVersion = o.optStringOrNull("promptVersion"), provisional = o.optBoolean("provisional", false),
                    userEdited = o.optBoolean("userEdited", false), createdAt = o.optLong("createdAt", o.getLong("updatedAt")),
                    updatedAt = o.getLong("updatedAt"),
                )
                val arr = o.optJSONArray("items") ?: JSONArray()
                val items = (0 until arr.length()).map { i ->
                    val it = arr.getJSONObject(i)
                    NoteItemEntity(
                        id = it.getString("id"), noteId = id, kind = it.getString("kind"), position = it.optInt("position", i),
                        text = it.optString("text"), atMs = if (it.isNull("atMs") || !it.has("atMs")) null else it.getLong("atMs"),
                        owner = it.optStringOrNull("owner"), due = it.optStringOrNull("due"), done = it.optBoolean("done", false),
                        itemKey = it.optString("itemKey", ""), userEdited = it.optBoolean("userEdited", false),
                        dismissed = it.optBoolean("dismissed", false),
                    )
                }
                n to items
            }
        } catch (e: org.json.JSONException) {
            null
        }

        internal fun pageFrom(o: JSONObject): PageEntity? = try {
            if (o.has("deletedAt") && !o.isNull("deletedAt")) null else PageEntity(
                id = o.getString("id"), kind = o.getString("kind"), pageKey = o.getString("pageKey"), title = o.getString("title"),
                body = o.getString("body"),
                startMs = if (o.isNull("startMs") || !o.has("startMs")) null else o.getLong("startMs"),
                endMs = if (o.isNull("endMs") || !o.has("endMs")) null else o.getLong("endMs"),
                generator = o.optStringOrNull("generator"), promptVersion = o.optStringOrNull("promptVersion"),
                provisional = o.optBoolean("provisional", false), userEdited = o.optBoolean("userEdited", false),
                createdAt = o.optLong("createdAt", o.getLong("updatedAt")), updatedAt = o.getLong("updatedAt"),
            )
        } catch (e: org.json.JSONException) {
            null
        }

        private fun JSONObject.optStringOrNull(key: String): String? = if (!has(key) || isNull(key)) null else optString(key)

        internal fun linkJson(l: RecordLinkEntity): JSONObject = JSONObject()
            .put("fromKind", l.fromKind).put("fromId", l.fromId).put("relation", l.relation)
            .put("toKind", l.toKind).put("toId", l.toId)
    }
}

class SyncError(val code: String, cause: Throwable? = null) : Exception(code, cause)
