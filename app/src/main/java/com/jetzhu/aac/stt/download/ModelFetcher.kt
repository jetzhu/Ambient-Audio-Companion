package com.jetzhu.aac.stt.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

/** 设置页"下载地址 ▸"展开后的一行 */
data class SourceRow(
    val id: String,
    val label: String,
    val state: RowState,
    /** 这次测出来的速度 */
    val bps: Long?,
    /** 记忆里上次在这种网络上的速度 */
    val memBps: Long?,
    /** 上次在这种网络上成功的那个 */
    val lastUsed: Boolean,
)

enum class RowState { OK, UNREACHABLE, WRONG_FILE, NOT_FOUND, UNTESTED }

/**
 * 下一个模型的全过程(不碰 Android,门面 ModelDownloader 管网络种类、地区、空间、状态):
 * 看本地有什么 → 测速(计费网络上有可用记忆就不测)→ 排名 → 第一名测速收到的字节写进它的 .part → 照 [FailoverPlan] 下 → 记忆。
 */
class ModelFetcher(
    private val http: RangeHttp,
    private val memory: WinnerMemory,
    private val clock: MonoClock = MonoClock.SYSTEM,
    private val wallClock: () -> Long = System::currentTimeMillis,
    private val proberCfg: Prober.Config = Prober.Config(),
    private val dlCfg: FailoverDownloader.Config = FailoverDownloader.Config(),
    private val log: (String) -> Unit = {},
) {
    /** [net]:"UNMETERED" / "METERED"(记忆按它分开);[custom]:用户填的地址(没填为 null) */
    data class Env(val net: String, val metered: Boolean, val region: Region, val custom: Source?)

    interface Events : FailoverDownloader.Listener {
        fun onProbing() {}
        fun onRanked(rows: List<SourceRow>) {}
        /** 空间够不够([needBytes] 已含 10% 余量) */
        fun hasSpace(needBytes: Long): Boolean = true
    }

    sealed class Result {
        /** [bySource]:来源 label → 下成了几个文件 */
        data class Done(val bySource: Map<String, Int>) : Result()
        data class Failed(val why: FailWhy, val tried: List<Tried>, val needBytes: Long = 0) : Result()
        object Paused : Result() {
            override fun toString() = "Paused"
        }
    }

    private fun sourcesOf(spec: ModelSpec, env: Env) = listOfNotNull(env.custom) + spec.sources

    suspend fun fetch(spec: ModelSpec, dir: File, workDir: File, env: Env, events: Events): Result {
        val t0 = clock.nowMs()
        val sources = sourcesOf(spec, env)
        // 老安装缺一个文件时(还没"就位"):字节数对、只是没有校验记录的那几个先算 sha256 收下,不跟着重下(设计第 9 节)
        val adopted = withContext(Dispatchers.IO) { ReadyCheck.adoptUnverified(spec, dir) }
        if (adopted.isNotEmpty()) log("补校验 ${spec.id}: 收下已有的 ${adopted.size} 个文件,不重下")
        var local = ReadyCheck.localState(spec, dir, workDir, sources)
        val mem = memory.load(env.net)
        val probes = if (SourceRanker.needProbe(env.metered, mem, wallClock())) {
            events.onProbing()
            val chunk = if (env.metered) 64 * 1024 else 256 * 1024
            withContext(Dispatchers.IO) { Prober(http, clock, proberCfg).probe(spec, sources, local, chunk) }
                .also { log(probeLine(spec, sources, it)) }
        } else {
            log("测速 ${spec.id}: 计费网络,记得 7 天内有够快的来源,不测")
            null
        }
        val ranking = SourceRanker.rank(spec, sources, local, probes?.results, mem, env.region)
        val winner = SourceRanker.lastWinner(mem)
        log(
            "排名 ${spec.id}: " + ranking.order.joinToString(" > ") { it.source.id + if (it.source.lastResort) "(lastResort)" else "" } +
                (if (ranking.excluded.isEmpty()) "" else ";不用 " + ranking.excluded.entries.joinToString { "${it.key}=${it.value}" }) +
                ";记忆 ${env.net} 上次 ${winner ?: "无"}",
        )
        events.onRanked(rows(sources, ranking, probes?.results, mem))
        if (ranking.order.isEmpty()) {
            val tried = sources.filter { it.id in ranking.excluded }.map {
                Tried(it.label, if (ranking.excluded[it.id] == "WRONG_FILE") TriedWhy.BAD_FILE else TriedWhy.NOT_FOUND)
            }
            return Result.Failed(FailWhy.ALL_SOURCES, tried)
        }

        val first = ranking.order.first().source
        val need = (SourceRanker.remainingBytes(spec, first, local) +
            if (first is Source.Archive) spec.files.filter { it.name !in local.verified && first.has(it.name) }.sumOf { it.size } else 0L
            ) * 11 / 10
        if (!events.hasSpace(need)) return Result.Failed(FailWhy.NO_SPACE, emptyList(), need)

        probes?.chunkOf(first.id)?.let { c ->
            if (writeHead(spec, dir, workDir, first, c)) local = ReadyCheck.localState(spec, dir, workDir, sources)
        }

        val plan = FailoverPlan(spec, ranking.order, local)
        val listener = object : FailoverDownloader.Listener by events {
            override fun onFileOk(source: Source, file: String, bps: Long, finalHost: String) {
                if (source.id != SourceRanker.CUSTOM_ID && bps > 0) memory.recordOk(env.net, source.probeGroup, bps, wallClock())
                events.onFileOk(source, file, bps, finalHost)
            }

            override fun onSourceFail(source: Source, reason: String) {
                if (source.id != SourceRanker.CUSTOM_ID) memory.recordFail(env.net, source.probeGroup, reason, wallClock())
                events.onSourceFail(source, reason)
            }
        }
        val r = FailoverDownloader(http, clock, dlCfg, log = log).run(spec, dir, workDir, plan, listener)
        val secs = (clock.nowMs() - t0) / 1000
        return when (r) {
            is FailoverDownloader.Result.Done -> {
                // 模型齐了:别的整包来源下了一半的 .part(中途换走的)再也用不上,删掉
                val dropped = ReadyCheck.dropArchiveParts(workDir, sources)
                if (dropped > 0) log("${spec.id} 删掉用不上的整包半截 ${dropped} 个")
                val by = plan.filesBySource()
                log(
                    "${spec.id} 就位:${spec.files.size} 个文件,${spec.totalBytes}B,用时 ${secs}s,换源 ${plan.switches} 次,来源 " +
                        by.entries.joinToString(" ") { "${it.key}×${it.value}" },
                )
                val labels = sources.associate { it.id to it.label }
                Result.Done(by.mapKeys { labels[it.key] ?: it.key })
            }
            is FailoverDownloader.Result.Failed -> {
                log("${spec.id} 没下成:${r.why},用时 ${secs}s,试过 " + r.tried.joinToString { "${it.label}=${it.why}${it.code?.let { c -> "($c)" } ?: ""}" })
                Result.Failed(r.why, r.tried, if (r.why == FailWhy.NO_SPACE) need else 0)
            }
            is FailoverDownloader.Result.Paused -> {
                log("${spec.id} 停下了(.part 留着),用时 ${secs}s")
                Result.Paused
            }
        }
    }

    /** 只测速、只写日志、不下载(调试动作 model_dl_probe 用) */
    fun probeOnly(spec: ModelSpec, dir: File, workDir: File, env: Env): List<SourceRow> {
        val sources = sourcesOf(spec, env)
        val local = ReadyCheck.localState(spec, dir, workDir, sources)
        val out = Prober(http, clock, proberCfg).probe(spec, sources, local, if (env.metered) 64 * 1024 else 256 * 1024)
        log(probeLine(spec, sources, out))
        val mem = memory.load(env.net)
        val ranking = SourceRanker.rank(spec, sources, local, out.results, mem, env.region)
        log("排名 ${spec.id}(只测速): " + ranking.order.joinToString(" > ") { it.source.id })
        return rows(sources, ranking, out.results, mem)
    }

    /** 测速收到的那段接到对应的 .part 后面(接得上才写;服务器回 200 的从 0 写)。整包只有知道 sha256 的才写。 */
    private fun writeHead(spec: ModelSpec, dir: File, workDir: File, src: Source, c: ProbeChunk): Boolean {
        val (part, meta, sha, size) = if (c.fileName != null) {
            val mf = spec.file(c.fileName)
            Quad(ReadyCheck.partFile(dir, mf.name), ReadyCheck.partMeta(dir, mf.name), mf.sha256, mf.size)
        } else {
            val a = src as? Source.Archive ?: return false
            if (a.sha256 == null || a.size == null) return false
            Quad(ReadyCheck.archivePart(workDir, a), ReadyCheck.archiveMeta(workDir, a), a.sha256, a.size)
        }
        return try {
            part.parentFile?.mkdirs()
            if (!PartMeta.matches(meta, sha, size)) {
                part.delete()
                PartMeta.write(meta, sha, size)
            }
            // 只在接得上时写(不拿一小段去盖掉更长的 .part;服务器不理 Range 的,下载时自己会从头写)
            val cur = if (part.isFile) part.length() else 0L
            if (c.offset != cur || c.offset + c.bytes.size > size) return false
            FileOutputStream(part, true).use { it.write(c.bytes) }
            true
        } catch (e: Exception) {
            log("测速字节写不进 .part: ${e.javaClass.simpleName}")
            false
        }
    }

    private data class Quad(val part: File, val meta: File, val sha: String, val size: Long)

    private fun rows(sources: List<Source>, ranking: Ranking, probes: Map<String, ProbeResult>?, mem: Map<String, MemoryEntry>): List<SourceRow> {
        val winner = SourceRanker.lastWinner(mem)
        val ordered = ranking.order.map { it.source } + sources.filter { s -> ranking.order.none { it.source.id == s.id } }
        return ordered.map { s ->
            val p = probes?.get(s.id)
            val state = when {
                p == null -> RowState.UNTESTED
                p.ok -> RowState.OK
                p.failReason == "WRONG_FILE" -> RowState.WRONG_FILE
                p.failReason in setOf("HTTP_404", "HTTP_410", "HTTP_403") -> RowState.NOT_FOUND
                else -> RowState.UNREACHABLE
            }
            SourceRow(
                s.id, s.label, state, p?.takeIf { it.ok }?.bps,
                mem[s.probeGroup]?.bps?.takeIf { it > 0 }, winner != null && s.probeGroup == winner,
            )
        }
    }

    private fun probeLine(spec: ModelSpec, sources: List<Source>, o: ProbeOutcome): String {
        val parts = sources.mapNotNull { s ->
            val r = o.results[s.id] ?: return@mapNotNull null
            if (r.inherited) return@mapNotNull null
            if (r.ok) "${s.id} 首字节 ${r.ttfbMs}ms 收到 ${r.bytes}B ${formatBps(r.bps)}${if (r.veryFast) "(很快)" else ""}"
            else "${s.id} ${r.failReason}"
        }
        return "测速 ${spec.id}: ${parts.joinToString(" | ")} | 共 ${"%.1f".format(java.util.Locale.ROOT, o.totalMs / 1000.0)}s"
    }
}
