package com.jetzhu.aac.stt.download

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlin.coroutines.coroutineContext

/**
 * 照 [FailoverPlan] 说的做:发请求、写 .part、算速度、判断太慢、校验、解整包(设计第 7、8 节)。
 *
 * - 续传:有 .part 且 .part.json 说它就是这个文件 → `Range: bytes=<len>-`,换了来源也一样(身份是 sha256 + 字节数)。
 *   回 206 时 Content-Range 必须接得上、总长对;回 200(服务器不理 Range)→ .part 截成 0 从头写;回 416 且 .part 已满 → 去校验。
 * - 每 [Config.checkEveryMs] 一个检查点:要不要停下([Listener.shouldPause])、是不是太慢([SlowSwitchRule])。
 * - 取消:正卡在读上也马上停(关掉连接),.part 和 .part.json 留着,下次接着下。
 * - 日志只写主机名、文件名、字节数、速度、用时、HTTP 码,不写完整网址(CDN 跳转网址里带签名;自定义地址可能带令牌)。
 */
class FailoverDownloader(
    private val http: RangeHttp,
    private val clock: MonoClock = MonoClock.SYSTEM,
    private val cfg: Config = Config(),
    private val sleep: suspend (Long) -> Unit = { delay(it) },
    private val log: (String) -> Unit = {},
) {
    data class Config(
        val connectMs: Long = 15_000,
        /** 20 秒没收到一个字节算卡住 */
        val readMs: Long = 20_000,
        val checkEveryMs: Long = 5_000,
        val windowMs: Long = 10_000,
        val progressEveryMs: Long = 1_000,
    )

    enum class Phase { DOWNLOADING, VERIFYING, EXTRACTING }

    data class Progress(
        val source: Source,
        val finalHost: String,
        val doneBytes: Long,
        val totalBytes: Long,
        /** 最近 10 秒的平均速度 */
        val bps: Long,
        val switches: Int,
        val lastSwitch: SwitchWhy?,
        val lastSwitchFrom: String?,
    )

    interface Listener {
        fun onProgress(p: Progress) {}
        fun onPhase(phase: Phase) {}
        /** 一个文件从这个来源下完、校验通过、就位了;[bps] 是这次尝试的平均速度 */
        fun onFileOk(source: Source, file: String, bps: Long, finalHost: String) {}
        fun onSourceFail(source: Source, reason: String) {}
        /** 检查点上问一次:要停下吗(自动下载时网络变成计费、更要紧的模型在排队)。.part 留着 */
        fun shouldPause(): Boolean = false
    }

    sealed class Result {
        object Done : Result() {
            override fun toString() = "Done"
        }
        data class Failed(val why: FailWhy, val tried: List<Tried>) : Result()
        object Paused : Result() {
            override fun toString() = "Paused"
        }
    }

    suspend fun run(spec: ModelSpec, dir: File, workDir: File, plan: FailoverPlan, listener: Listener): Result =
        withContext(Dispatchers.IO) {
            dir.mkdirs()
            while (true) {
                coroutineContext.ensureActive()
                when (val step = plan.next()) {
                    is Step.Done -> return@withContext Result.Done
                    is Step.Fail -> return@withContext Result.Failed(step.why, step.tried)
                    is Step.Wait -> {
                        log("等 ${step.ms}ms 再试")
                        sleep(step.ms)
                        if (listener.shouldPause()) return@withContext Result.Paused
                    }
                    is Step.Fetch -> {
                        val ctx = Ctx(spec, dir, workDir, plan, listener, step.source)
                        val o = when (val t = step.target) {
                            is Target.One -> fetchOne(ctx, t.file)
                            is Target.Whole -> fetchWhole(ctx, t)
                        } ?: return@withContext Result.Paused
                        if (o.kind != OutcomeKind.DONE) listener.onSourceFail(step.source, failCode(o))
                        plan.report(o)
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            Result.Done
        }

    private class Ctx(
        val spec: ModelSpec,
        val dir: File,
        val workDir: File,
        val plan: FailoverPlan,
        val listener: Listener,
        val source: Source,
    ) {
        val doneBytes: Long get() = spec.files.filter { it.name in plan.doneFiles }.sumOf { it.size }
    }

    private fun failCode(o: Outcome) = when (o.kind) {
        OutcomeKind.HTTP_GONE, OutcomeKind.HTTP_RETRY -> "HTTP_${o.httpCode ?: 0}"
        else -> o.kind.name
    }

    private fun httpOutcome(code: Int, partLen: Long): Outcome = when (code) {
        429, in 500..599 -> Outcome(OutcomeKind.HTTP_RETRY, partLen, httpCode = code)
        in 400..499 -> Outcome(OutcomeKind.HTTP_GONE, partLen, httpCode = code)
        else -> Outcome(OutcomeKind.NET, partLen, httpCode = code)
    }

    // ---------------- 一个文件 ----------------

    private suspend fun fetchOne(c: Ctx, mf: ModelFile): Outcome? {
        val src = c.source as Source.PerFile
        val part = ReadyCheck.partFile(c.dir, mf.name)
        val meta = ReadyCheck.partMeta(c.dir, mf.name)
        if (!PartMeta.matches(meta, mf.sha256, mf.size)) {
            part.delete()
            PartMeta.write(meta, mf.sha256, mf.size)
        }
        var have = if (part.isFile) part.length() else 0L
        if (have > mf.size) { part.delete(); have = 0 }
        val tag = "${c.spec.id}/${mf.name}"
        if (have == mf.size) return finishFile(c, mf, "-", 0)
        val url = src.urls.getValue(mf.name)
        log("下 $tag ← ${src.id} (${hostOf(url)}) 从 ${have}B")
        val reply = try {
            http.get(url, have, null, cfg.connectMs, cfg.readMs)
        } catch (e: Exception) {
            // 不只 IOException:网址不成立时 OkHttp 抛 IllegalArgumentException,不能漏到协程外面
            coroutineContext.ensureActive()
            log("$tag ${src.id} 连不上: ${Prober.classify(e)}")
            return Outcome(OutcomeKind.NET, have)
        }
        val end: StreamEnd
        reply.use {
            // 回 200 但带着成立的 Content-Range(ModelScope 的小文件)当 206 看,见 [HttpReply.rangeCode]
            when (reply.rangeCode) {
                206 -> {
                    val cr = reply.contentRange
                    if (cr == null || cr.start != have || cr.total != mf.size) {
                        log("$tag ${src.id} 给的不是这个文件(Content-Range 对不上)")
                        return Outcome(OutcomeKind.WRONG_FILE, have)
                    }
                }
                200 -> {
                    if (reply.contentLength >= 0 && reply.contentLength != mf.size) {
                        log("$tag ${src.id} 给的不是这个文件(长度 ${reply.contentLength}B)")
                        return Outcome(OutcomeKind.WRONG_FILE, have)
                    }
                    if (have > 0) {
                        log("$tag ${src.id} 不理 Range,从头写")
                        FileOutputStream(part, false).close()
                        have = 0
                    }
                }
                416 -> {
                    return if (part.length() == mf.size) finishFile(c, mf, reply.finalHost, 0)
                    else {
                        part.delete()
                        Outcome(OutcomeKind.NET, 0)
                    }
                }
                else -> {
                    log("$tag ${src.id} HTTP ${reply.code}")
                    return httpOutcome(reply.code, have)
                }
            }
            end = stream(c, reply, part, have, mf.size, mf.name) { got -> c.doneBytes + got }
        }
        val len = part.length()
        return when (end.kind) {
            EndKind.COMPLETE -> if (len == mf.size) finishFile(c, mf, reply.finalHost, end.avgBps)
                else if (len > mf.size) { part.delete(); Outcome(OutcomeKind.BAD_HASH, 0) }
                else Outcome(OutcomeKind.NET, len)
            EndKind.IO -> {
                log("$tag ${src.id} 中途断了/卡住,已下 ${len}B")
                Outcome(OutcomeKind.NET, len)
            }
            EndKind.SLOW -> Outcome(OutcomeKind.TOO_SLOW, len, measuredBps = end.curBps)
            EndKind.NO_SPACE -> Outcome(OutcomeKind.NO_SPACE, len)
            EndKind.PAUSED -> null
        }
    }

    /** 校验 .part → rename 成最终文件、写 .verified.json;对不上就删掉 .part */
    private fun finishFile(c: Ctx, mf: ModelFile, finalHost: String, bps: Long): Outcome {
        val part = ReadyCheck.partFile(c.dir, mf.name)
        c.listener.onPhase(Phase.VERIFYING)
        val t0 = clock.nowMs()
        val ok = FileVerifier.matches(part, mf)
        val ms = clock.nowMs() - t0
        if (!ok) {
            log("校验不对 ${c.spec.id}/${mf.name} ${part.length()}B 用时 ${ms}ms ← ${c.source.id}")
            part.delete()
            ReadyCheck.partMeta(c.dir, mf.name).delete()
            return Outcome(OutcomeKind.BAD_HASH, 0)
        }
        val dest = File(c.dir, mf.name)
        if (!part.renameTo(dest)) {
            dest.delete()
            if (!part.renameTo(dest)) {
                log("改名失败 ${c.spec.id}/${mf.name}")
                return Outcome(OutcomeKind.NET, part.length())
            }
        }
        ReadyCheck.partMeta(c.dir, mf.name).delete()
        VerifiedLog(c.dir).put(mf, dest)
        log("校验通过 ${c.spec.id}/${mf.name} ${mf.size}B sha256 ${mf.sha256.take(8)}… 用时 ${ms}ms")
        c.listener.onFileOk(c.source, mf.name, bps, finalHost)
        c.listener.onPhase(Phase.DOWNLOADING)
        return Outcome(OutcomeKind.DONE, mf.size, okFiles = setOf(mf.name))
    }

    // ---------------- 整包 ----------------

    private suspend fun fetchWhole(c: Ctx, t: Target.Whole): Outcome? {
        val a = t.archive
        val part = ReadyCheck.archivePart(c.workDir, a)
        val meta = ReadyCheck.archiveMeta(c.workDir, a)
        c.workDir.mkdirs()
        val resumable = a.sha256 != null && a.size != null
        var have = 0L
        if (resumable && PartMeta.matches(meta, a.sha256!!, a.size!!) && part.isFile) {
            have = part.length()
        } else {
            part.delete()
            meta.delete()
            if (resumable) PartMeta.write(meta, a.sha256!!, a.size!!)
        }
        if (a.size != null && have > a.size) { part.delete(); have = 0 }
        val tag = "${c.spec.id}/${a.url.substringBefore('?').substringAfterLast('/')}"
        var finalHost = "-"
        var avgBps = 0L
        if (a.size == null || have < a.size) {
            log("下 $tag ← ${a.id} (${hostOf(a.url)}) 整包 从 ${have}B")
            val reply = try {
                http.get(a.url, have, null, cfg.connectMs, cfg.readMs)
            } catch (e: Exception) {
                coroutineContext.ensureActive()
                log("$tag ${a.id} 连不上: ${Prober.classify(e)}")
                return Outcome(OutcomeKind.NET, have)
            }
            val end: StreamEnd
            var expected = a.size
            reply.use {
                finalHost = reply.finalHost
                when (reply.rangeCode) {
                    206 -> {
                        val cr = reply.contentRange
                        if (cr == null || cr.start != have || (a.size != null && cr.total != a.size)) {
                            log("$tag ${a.id} 给的不是这个整包(Content-Range 对不上)")
                            return Outcome(OutcomeKind.WRONG_FILE, have)
                        }
                        expected = cr.total
                    }
                    200 -> {
                        if (a.size != null && reply.contentLength >= 0 && reply.contentLength != a.size) {
                            log("$tag ${a.id} 给的不是这个整包(长度 ${reply.contentLength}B)")
                            return Outcome(OutcomeKind.WRONG_FILE, have)
                        }
                        if (have > 0) FileOutputStream(part, false).close()
                        have = 0
                        if (expected == null && reply.contentLength >= 0) expected = reply.contentLength
                    }
                    416 -> if (a.size == null || part.length() != a.size) {
                        part.delete()
                        return Outcome(OutcomeKind.NET, 0)
                    }
                    else -> {
                        log("$tag ${a.id} HTTP ${reply.code}")
                        return httpOutcome(reply.code, have)
                    }
                }
                val wantBytes = t.files.sumOf { it.size }
                end = if (reply.code == 416) StreamEnd(EndKind.COMPLETE, 0, 0)
                else stream(c, reply, part, have, expected, t.files.maxByOrNull { it.size }?.name ?: "") { got ->
                    // 整包按比例折成"要的文件"的字节,进度条和按文件下的一致
                    val total = expected ?: return@stream c.doneBytes
                    c.doneBytes + (got.toDouble() / total * wantBytes).toLong()
                }
            }
            avgBps = end.avgBps
            val len = part.length()
            // 不能续传的整包(不知道 sha256)半截没用:没下完就删掉,不在 models/.dl 里白占几百 MB
            fun dropIfNotResumable() { if (!resumable) { part.delete(); meta.delete() } }
            when (end.kind) {
                EndKind.COMPLETE -> if (expected != null && len != expected) {
                    if (len > expected) { part.delete(); return Outcome(OutcomeKind.BAD_HASH, 0) }
                    dropIfNotResumable()
                    return Outcome(OutcomeKind.NET, if (resumable) len else 0)
                }
                EndKind.IO -> {
                    log("$tag ${a.id} 中途断了/卡住,已下 ${len}B")
                    dropIfNotResumable()
                    return Outcome(OutcomeKind.NET, if (resumable) len else 0)
                }
                EndKind.SLOW -> {
                    dropIfNotResumable()
                    return Outcome(OutcomeKind.TOO_SLOW, if (resumable) len else 0, measuredBps = end.curBps)
                }
                EndKind.NO_SPACE -> {
                    dropIfNotResumable()
                    return Outcome(OutcomeKind.NO_SPACE, if (resumable) len else 0)
                }
                EndKind.PAUSED -> {
                    dropIfNotResumable()
                    return null
                }
            }
        }
        // 整包下完:有 sha256 先校验整包(不用解压 500 MB 才知道坏了)
        if (a.sha256 != null) {
            c.listener.onPhase(Phase.VERIFYING)
            if (!FileVerifier.matches(part, a.sha256, a.size)) {
                log("整包校验不对 $tag ← ${a.id}")
                part.delete(); meta.delete()
                return Outcome(OutcomeKind.BAD_HASH, 0)
            }
        }
        c.listener.onPhase(Phase.EXTRACTING)
        val got = try {
            Extractor.extract(a.format, part, a.members, t.files, c.dir)
        } catch (e: Exception) {
            coroutineContext.ensureActive()
            log("解压失败 $tag ← ${a.id}: ${e.javaClass.simpleName}")
            part.delete(); meta.delete()
            return Outcome(OutcomeKind.BAD_HASH, 0)
        }
        part.delete(); meta.delete()
        val ok = mutableSetOf<String>()
        var bad = false
        for (mf in t.files.filter { it.name in got }) {
            val o = finishFile(c, mf, finalHost, avgBps)
            if (o.kind == OutcomeKind.DONE) ok += mf.name else bad = true
        }
        val missing = t.files.map { it.name }.toSet() - got
        if (missing.isNotEmpty()) log("$tag ← ${a.id} 包里缺 ${missing.size} 个文件")
        return if (bad) Outcome(OutcomeKind.BAD_HASH, 0, okFiles = ok) else Outcome(OutcomeKind.DONE, 0, okFiles = ok, missing = missing)
    }

    // ---------------- 读字节 ----------------

    private enum class EndKind { COMPLETE, IO, SLOW, NO_SPACE, PAUSED }

    private class StreamEnd(val kind: EndKind, val avgBps: Long, val curBps: Long)

    /**
     * 把 [reply] 的正文接到 [out] 后面([startLen] 是已有长度),读到 [expected] 字节或流结束。
     * [doneOf]:这次已写入的字节总数 → 整个模型"已下"多少(给进度)。
     */
    private suspend fun stream(
        c: Ctx,
        reply: HttpReply,
        out: File,
        startLen: Long,
        expected: Long?,
        fileName: String,
        doneOf: (Long) -> Long,
    ): StreamEnd = coroutineScope {
        // 协程被取消时马上关连接,卡在读上的那一下也会出来
        val watcher = launch {
            try {
                awaitCancellation()
            } finally {
                reply.cancel()
            }
        }
        val t0 = clock.nowMs()
        var len = startLen
        var gotThis = 0L
        val samples = ArrayDeque<Pair<Long, Long>>().apply { addLast(t0 to 0L) }
        var nextCheck = t0 + cfg.checkEveryMs
        var nextProgress = t0
        fun windowBps(now: Long): Long {
            while (samples.size > 1 && samples[1].first <= now - cfg.windowMs) samples.removeFirst()
            val (t, b) = samples.first()
            val dt = now - t
            return if (dt <= 0) 0 else (gotThis - b) * 1000 / dt
        }
        fun emit(now: Long) {
            val p = c.plan
            c.listener.onProgress(
                Progress(c.source, reply.finalHost, doneOf(len), c.spec.totalBytes, windowBps(now), p.switches, p.lastSwitch, p.lastSwitchFrom),
            )
        }
        val result = try {
            FileOutputStream(out, true).use { fos ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val want = if (expected != null) minOf(buf.size.toLong(), expected - len).toInt() else buf.size
                    if (want <= 0) return@use StreamEnd(EndKind.COMPLETE, avg(gotThis, t0), 0)
                    val n = try {
                        reply.body.read(buf, 0, want)
                    } catch (e: IOException) {
                        coroutineContext.ensureActive()
                        return@use StreamEnd(EndKind.IO, avg(gotThis, t0), 0)
                    }
                    if (n < 0) return@use StreamEnd(EndKind.COMPLETE, avg(gotThis, t0), 0)
                    try {
                        fos.write(buf, 0, n)
                    } catch (e: IOException) {
                        val msg = e.message.orEmpty()
                        return@use StreamEnd(if ("ENOSPC" in msg || "No space" in msg) EndKind.NO_SPACE else EndKind.IO, avg(gotThis, t0), 0)
                    }
                    len += n
                    gotThis += n
                    val now = clock.nowMs()
                    samples.addLast(now to gotThis)
                    if (now >= nextProgress) {
                        nextProgress = now + cfg.progressEveryMs
                        emit(now)
                    }
                    if (now >= nextCheck) {
                        nextCheck = now + cfg.checkEveryMs
                        coroutineContext.ensureActive()
                        if (c.listener.shouldPause()) return@use StreamEnd(EndKind.PAUSED, avg(gotThis, t0), 0)
                        val elapsed = now - t0
                        if (elapsed >= cfg.windowMs) {
                            val cur = windowBps(now)
                            val nextBps = c.plan.nextSpeedAfter(c.source.id, fileName)
                            val remaining = if (expected != null) expected - len else Long.MAX_VALUE
                            if (SlowSwitchRule.shouldSwitch(elapsed, cur, nextBps, remaining, c.plan.slowSwitchAllowed(c.source.id))) {
                                log("换源 ${c.spec.id}/$fileName ${c.source.id} 原因=太慢 10s均速 ${formatBps(cur)}(下一名 ${formatBps(nextBps ?: 0)}) 已下 $len/${expected ?: "?"}B")
                                return@use StreamEnd(EndKind.SLOW, avg(gotThis, t0), cur)
                            }
                        }
                    }
                }
                @Suppress("UNREACHABLE_CODE")
                StreamEnd(EndKind.COMPLETE, 0, 0)
            }
        } finally {
            watcher.cancel()
        }
        emit(clock.nowMs())
        result
    }

    private fun avg(bytes: Long, t0: Long): Long {
        val ms = (clock.nowMs() - t0).coerceAtLeast(1)
        return bytes * 1000 / ms
    }
}
