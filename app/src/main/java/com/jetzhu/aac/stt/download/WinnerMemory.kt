package com.jetzhu.aac.stt.download

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * 记住上次谁快(设计 6.3):按网络种类("UNMETERED" / "METERED")分开,每种一张"测速组 → 记录"的小表。
 * 不按 Wi-Fi 名字分(读 Wi-Fi 名字要定位权限,不值得)。时间是墙上时钟(毫秒)。
 */
data class MemoryEntry(
    val bps: Long = 0,
    val okAt: Long = 0,
    val failAt: Long = 0,
    val failReason: String? = null,
)

interface WinnerMemory {
    fun load(net: String): Map<String, MemoryEntry>
    /** 一个文件从这个来源下完并校验通过:记 okAt 和这次下载的平均速度 */
    fun recordOk(net: String, group: String, bps: Long, atMs: Long)
    /** 来源失败:记 failAt、failReason(只是类别,如 CONNECT、HTTP_503),原来的速度留着 */
    fun recordFail(net: String, group: String, reason: String, atMs: Long)
}

object MemoryCodec {
    fun encode(m: Map<String, MemoryEntry>): String = JsonObject(m.mapValues { (_, e) ->
        buildJsonObject {
            put("bps", e.bps); put("okAt", e.okAt); put("failAt", e.failAt)
            e.failReason?.let { put("failReason", it) }
        }
    }).toString()

    fun decode(s: String?): Map<String, MemoryEntry> = try {
        if (s.isNullOrBlank()) emptyMap()
        else Json.parseToJsonElement(s).jsonObject.mapValues { (_, v) ->
            val o = v.jsonObject
            fun l(k: String) = (o[k] as? JsonPrimitive)?.longOrNull ?: 0L
            MemoryEntry(l("bps"), l("okAt"), l("failAt"), o["failReason"]?.jsonPrimitive?.contentOrNull)
        }
    } catch (_: Exception) {
        emptyMap()
    }

    fun withOk(m: Map<String, MemoryEntry>, group: String, bps: Long, at: Long): Map<String, MemoryEntry> =
        m + (group to (m[group] ?: MemoryEntry()).copy(bps = bps, okAt = at))

    fun withFail(m: Map<String, MemoryEntry>, group: String, reason: String, at: Long): Map<String, MemoryEntry> =
        m + (group to (m[group] ?: MemoryEntry()).copy(failAt = at, failReason = reason))
}

class InMemoryWinnerMemory : WinnerMemory {
    private val byNet = mutableMapOf<String, Map<String, MemoryEntry>>()

    @Synchronized override fun load(net: String) = byNet[net] ?: emptyMap()

    @Synchronized override fun recordOk(net: String, group: String, bps: Long, atMs: Long) {
        byNet[net] = MemoryCodec.withOk(load(net), group, bps, atMs)
    }

    @Synchronized override fun recordFail(net: String, group: String, reason: String, atMs: Long) {
        byNet[net] = MemoryCodec.withFail(load(net), group, reason, atMs)
    }
}

/**
 * 存在 SharedPreferences("model_dl"),键 `mem_<网络种类>`。几个模型共用:同一个测速组(如 "ms")是同一家主机,
 * sherpa 下完记下的速度,标点模型在计费网络上也能拿来跳过测速。
 */
class PrefsWinnerMemory(context: Context) : WinnerMemory {
    private val prefs = context.applicationContext.getSharedPreferences("model_dl", Context.MODE_PRIVATE)
    private fun key(net: String) = "mem_$net"

    @Synchronized override fun load(net: String) = MemoryCodec.decode(prefs.getString(key(net), null))

    @Synchronized override fun recordOk(net: String, group: String, bps: Long, atMs: Long) {
        prefs.edit().putString(key(net), MemoryCodec.encode(MemoryCodec.withOk(load(net), group, bps, atMs))).apply()
    }

    @Synchronized override fun recordFail(net: String, group: String, reason: String, atMs: Long) {
        prefs.edit().putString(key(net), MemoryCodec.encode(MemoryCodec.withFail(load(net), group, reason, atMs))).apply()
    }
}
