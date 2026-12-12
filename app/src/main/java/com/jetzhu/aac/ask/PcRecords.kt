package com.jetzhu.aac.ask

import android.content.Context
import com.jetzhu.aac.sync.SyncRunner
import com.jetzhu.aac.sync.SyncTransport
import com.jetzhu.aac.sync.SyncTransports
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * 电脑上的只读记录工具(QA-9;协议 sync-protocol.md §4b)。问答引擎通过 [HybridAskTools] 用它,在电脑上自己的全部记录里找材料。
 *
 * 只连同步时认下的那台电脑(实例 id 对得上才用):记录只交给一台电脑,也只向那台电脑问。
 * 连上的那条路记住几分钟,一次对话里的几次工具调用不用每次都重新找路。
 */
interface PcRecordsApi {
    /** 一次工具调用:路径(`search`、`notes`…)和请求体;回来的 JSON。连不上 / 出错抛 [IOException];记录不在了返回 null(410)。 */
    suspend fun call(tool: String, body: JSONObject): JSONObject?
}

class PcRecords private constructor(private val app: Context) : PcRecordsApi {
    private val mutex = Mutex()
    private var transport: SyncTransport? = null
    private var chosenAt = 0L

    override suspend fun call(tool: String, body: JSONObject): JSONObject? {
        val t = route()
        val r = try {
            t.post("/v1/records/$tool", "application/json", body.toString().toByteArray(), CALL_TIMEOUT_MS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            forgetRoute()
            throw IOException("records_unreachable", e)
        }
        return when (r.status) {
            200 -> JSONObject(r.text)
            410 -> null
            else -> {
                if (r.status != 400) forgetRoute()
                throw IOException("records_http_${r.status}")
            }
        }
    }

    private suspend fun route(): SyncTransport = mutex.withLock {
        transport?.takeIf { System.currentTimeMillis() - chosenAt < ROUTE_TTL_MS }?.let { return it }
        val pinned = SyncRunner.computerId(app) ?: throw IOException("no_archive")
        for (t in SyncTransports.candidates(app)) {
            val ok = try {
                val r = t.post("/v1/sync/hello", "application/json", "{}".toByteArray(), HELLO_TIMEOUT_MS)
                r.status == 200 && JSONObject(r.text).optString("id") == pinned
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
            if (ok) {
                Logger.i(TAG, "问电脑:走 ${t.label}")
                transport = t
                chosenAt = System.currentTimeMillis()
                return t
            }
        }
        throw IOException("records_unreachable")
    }

    private fun forgetRoute() {
        transport = null
    }

    companion object {
        private const val TAG = "PcRecords"
        private const val ROUTE_TTL_MS = 5 * 60_000L
        private const val HELLO_TIMEOUT_MS = 15_000L
        private const val CALL_TIMEOUT_MS = 30_000L

        @Volatile private var instance: PcRecords? = null

        fun get(context: Context): PcRecords =
            instance ?: synchronized(this) { instance ?: PcRecords(context.applicationContext).also { instance = it } }

        /** 电脑回来的一条材料 → [Ledger] 里的一条。ref 前面加 `pc:`,和手机上的记录分开,也让"读原话""出处"知道该问谁。 */
        fun add(ledger: Ledger, o: JSONObject): Excerpt? {
            val kind = when (o.optString("kind")) {
                "sentence" -> Excerpt.Kind.SENTENCE
                "item" -> Excerpt.Kind.ITEM
                "note" -> Excerpt.Kind.NOTE
                "day" -> Excerpt.Kind.DAY
                "assistant" -> Excerpt.Kind.ASSISTANT
                else -> return null
            }
            val ref = o.optString("ref").ifEmpty { return null }
            return ledger.add(
                kind, o.optLong("startMs"), o.optLong("endMs"), o.optString("text"),
                o.optStringOrNull("label"), PC_PREFIX + ref, o.optStringOrNull("extra"),
            )
        }

        fun excerpts(ledger: Ledger, r: JSONObject?): List<Excerpt> {
            val arr: JSONArray = r?.optJSONArray("excerpts") ?: return emptyList()
            return (0 until arr.length()).mapNotNull { add(ledger, arr.getJSONObject(it)) }
        }

        const val PC_PREFIX = "pc:"
        fun isPc(e: Excerpt): Boolean = e.ref.startsWith(PC_PREFIX)
        fun pcRef(e: Excerpt): String = e.ref.removePrefix(PC_PREFIX)
        fun kindName(k: Excerpt.Kind): String = when (k) {
            Excerpt.Kind.SENTENCE -> "sentence"
            Excerpt.Kind.ITEM -> "item"
            Excerpt.Kind.NOTE -> "note"
            Excerpt.Kind.DAY -> "day"
            Excerpt.Kind.ASSISTANT -> "assistant"
        }

        private fun JSONObject.optStringOrNull(key: String): String? =
            if (isNull(key) || !has(key)) null else optString(key).ifEmpty { null }
    }
}
