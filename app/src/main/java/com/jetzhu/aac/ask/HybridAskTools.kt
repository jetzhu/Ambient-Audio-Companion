package com.jetzhu.aac.ask

import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.records.RecordStore
import com.jetzhu.aac.records.SearchText
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId

/**
 * 先问电脑、再问自己(QA-9、STO-6)。时间轴在 [cutoffMs] 处切开:
 * - 之前的问电脑:电脑上有这个人的全部记录,包括手机为了存储预算删掉的老记录;
 * - 从 [cutoffMs] 起问手机:电脑还没确认收下的(正在录的、还没同步的)只在手机上。
 * [cutoffMs] = 电脑还没确认文字的采集里最早的开始时间(`SyncDao.oldestUnconfirmedStart`),所以两边不重叠也不漏。
 *
 * 电脑连不上(或者中途断了)就整段只问手机,回答上标出"只查了手机上有的"([coverage])。
 * 工具的名字、参数、上限、返回给模型的说明都和 [AskTools] 一样,模型看不出材料是从哪边来的。
 */
class HybridAskTools(
    db: AacDatabase,
    store: RecordStore,
    private val pc: PcRecordsApi,
    private val cutoffMs: Long,
    zone: () -> ZoneId = { ZoneId.systemDefault() },
) : AskTools(db, store, zone) {

    @Volatile private var pcOk = true

    override fun coverage(): Coverage = if (pcOk) Coverage.PC_AND_PHONE else Coverage.PHONE_PC_UNREACHABLE

    /** 电脑回的 JSON;记录不在了(410)是 [Reply] 里的 null。电脑这次用不了返回 null,之后这次对话都只问手机。 */
    private class Reply(val json: JSONObject?)

    private suspend fun pcCall(tool: String, body: JSONObject): Reply? {
        if (!pcOk) return null
        return try {
            Reply(pc.call(tool, body))
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            pcOk = false
            Logger.w(TAG, "问电脑($tool)不行:${e.message};这次只查手机上有的")
            null
        }
    }

    /** [from, to] 里电脑管的那一段;没有就 null。 */
    private fun pcPart(from: Long, to: Long): Pair<Long, Long>? {
        val end = minOf(to, cutoffMs - 1)
        return if (from <= end) from to end else null
    }

    /** [from, to] 里手机管的那一段;没有就 null。 */
    private fun phonePart(from: Long, to: Long): Pair<Long, Long>? {
        val start = maxOf(from, cutoffMs)
        return if (start <= to) start to to else null
    }

    override suspend fun search(
        ledger: Ledger, query: String, fromMs: Long, toMs: Long, limit: Int, mode: SearchText.Mode,
    ): Result {
        val pcRange = pcPart(fromMs, toMs) ?: return super.search(ledger, query, fromMs, toMs, limit, mode)
        val reply = pcCall(
            "search",
            JSONObject().put("query", query).put("mode", mode.name).put("fromMs", pcRange.first).put("toMs", pcRange.second).put("limit", limit),
        ) ?: return super.search(ledger, query, fromMs, toMs, limit, mode)
        val fromPc = PcRecords.excerpts(ledger, reply.json)
        val hits = reply.json?.optInt("hits") ?: 0
        val local = phonePart(fromMs, toMs)?.let { (f, t) -> super.search(ledger, query, f, t, limit, mode) }
        // 最近的(手机上的)放前面:问"刚才"的事时它们最相关,也不会被材料上限挤掉
        val all = ((local?.excerpts ?: emptyList()) + fromPc).distinctBy { it.handle }
        val note = if (local == null) "找到 $hits 处" else "找到 $hits 处;最近还没交给电脑的里${local.note}"
        return Result(all, note)
    }

    override suspend fun listNotes(ledger: Ledger, fromMs: Long, toMs: Long, limit: Int): Result {
        val pcRange = pcPart(fromMs, toMs) ?: return super.listNotes(ledger, fromMs, toMs, limit)
        val reply = pcCall("notes", JSONObject().put("fromMs", pcRange.first).put("toMs", pcRange.second).put("limit", limit))
            ?: return super.listNotes(ledger, fromMs, toMs, limit)
        val fromPc = PcRecords.excerpts(ledger, reply.json)
        var total = reply.json?.optInt("total") ?: fromPc.size
        val local = phonePart(fromMs, toMs)?.let { (f, t) -> super.listNotes(ledger, f, t, limit) }
        // 跨在分界线上的笔记两边都有:同一个 id 只留电脑那份
        val pcIds = fromPc.map { PcRecords.pcRef(it) }.toSet()
        val extra = local?.excerpts.orEmpty().filter { it.ref !in pcIds }
        total += extra.size
        val shown = (fromPc + extra).take(limit)
        return Result(shown, "有 $total 条笔记" + if (total > shown.size) ",只列了前 ${shown.size} 条" else "")
    }

    override suspend fun listItems(ledger: Ledger, kind: String?, fromMs: Long, toMs: Long, limit: Int): Result {
        val pcRange = pcPart(fromMs, toMs) ?: return super.listItems(ledger, kind, fromMs, toMs, limit)
        val body = JSONObject().put("fromMs", pcRange.first).put("toMs", pcRange.second).put("limit", limit)
        if (kind != null) body.put("kind", kind)
        val reply = pcCall("items", body) ?: return super.listItems(ledger, kind, fromMs, toMs, limit)
        val fromPc = PcRecords.excerpts(ledger, reply.json)
        var total = reply.json?.optInt("total") ?: fromPc.size
        val local = phonePart(fromMs, toMs)?.let { (f, t) -> super.listItems(ledger, kind, f, t, limit) }
        val pcRefs = fromPc.map { PcRecords.pcRef(it) }.toSet()
        val extra = local?.excerpts.orEmpty().filter { it.ref !in pcRefs }
        total += extra.size
        val shown = (fromPc + extra).take(limit)
        return Result(shown, "有 $total 条" + if (total > shown.size) ",只列了前 ${shown.size} 条" else "")
    }

    override suspend fun read(ledger: Ledger, handle: String): Result? {
        val e = ledger[handle] ?: return null
        if (!PcRecords.isPc(e)) return super.read(ledger, handle)
        val reply = pcCall(
            "read",
            JSONObject().put("kind", PcRecords.kindName(e.kind)).put("ref", PcRecords.pcRef(e))
                .put("startMs", e.startMs).put("endMs", e.endMs),
        ) ?: return super.read(ledger, handle)          // 电脑连不上:按时间读手机上有的
        val json = reply.json ?: return null             // 电脑上这条已经不在了
        val got = PcRecords.excerpts(ledger, json)
        return Result(got, if (e.kind == Excerpt.Kind.DAY) "日摘要全文" else "原话 ${got.size} 句")
    }

    override suspend fun readDay(ledger: Ledger, date: LocalDate): Result {
        val (s, e) = TimeResolver.toMillis(date, date, zone())
        // 这天(至少一部分)还在分界线之后:手机上的日摘要最新
        if (e >= cutoffMs) localDigest(ledger, date)?.let { return it }
        if (s < cutoffMs) {
            val json = pcCall("day", JSONObject().put("date", date.toString()).put("fromMs", s).put("toMs", e))?.json
            if (json != null && json.optBoolean("digest")) {
                val got = PcRecords.excerpts(ledger, json)
                if (got.isNotEmpty()) return Result(got, "日摘要")
            }
            // 电脑上没有(或连不上):手机上也许还有
            if (e < cutoffMs) localDigest(ledger, date)?.let { return it }
        }
        // 没有日摘要:列那天的笔记(两边都查,和 listNotes 一样)
        return listNotes(ledger, s, e).let { it.copy(note = "这天没有日摘要;" + it.note) }
    }

    companion object {
        private const val TAG = "HybridAskTools"
    }
}
