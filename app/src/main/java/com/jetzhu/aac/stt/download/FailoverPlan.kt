package com.jetzhu.aac.stt.download

/** 一次请求要拿的东西:一个文件,或者一个整包(连同包里要的、还没好的文件)。 */
sealed class Target {
    data class One(val file: ModelFile) : Target()
    data class Whole(val archive: Source.Archive, val files: List<ModelFile>) : Target()
}

sealed class Step {
    data class Fetch(val target: Target, val source: Source, val from: Long) : Step()
    data class Wait(val ms: Long) : Step()
    data class Fail(val why: FailWhy, val tried: List<Tried>) : Step()
    object Done : Step() {
        override fun toString() = "Done"
    }
}

/** 一次尝试的结果(设计 7.2 的表)。 */
enum class OutcomeKind { DONE, BAD_HASH, HTTP_GONE, HTTP_RETRY, WRONG_FILE, NET, TOO_SLOW, NO_SPACE }

/**
 * [partLen]:尝试结束时这个文件(或整包)的 .part 有多长;[okFiles]:校验通过、已就位的文件;
 * [missing]:整包里没有的文件;[measuredBps]:太慢换走时实测的速度。
 */
data class Outcome(
    val kind: OutcomeKind,
    val partLen: Long = 0,
    val okFiles: Set<String> = emptySet(),
    val missing: Set<String> = emptySet(),
    val measuredBps: Long? = null,
    val httpCode: Int? = null,
)

/** 换源原因(界面上:太慢 / 出错 / 文件不对) */
enum class SwitchWhy { SLOW, ERROR, BAD_FILE }

/** 一个来源为什么没下成(界面上每个来源一条) */
enum class TriedWhy { SLOW, CONNECT, BAD_FILE, NOT_FOUND, HTTP_ERROR, NO_SPACE }

data class Tried(val label: String, val why: TriedWhy, val code: Int? = null)

enum class FailWhy { ALL_SOURCES, NO_SPACE }

/**
 * 换源规则(设计 7.4)的纯逻辑部分:输入排好的来源 + 文件 + 本地已有状态;`next()` 说下一步做什么,`report()` 喂回结果。
 * 真正发请求、读字节、算速度的在 [FailoverDownloader],它只照这里说的做。
 *
 * - 文件从小到大下:坏来源在小文件上就暴露。整包来源一次拿包里所有还没好的。
 * - 404/410/403:这个来源对**这个文件**判死;429/5xx:等 2 秒同来源再试一次;连不上 / 断了 / 卡住:立刻同来源再试一次;
 *   再出事就"降级"(挪到所有没降级的后面、lastResort 前面),换下一个。
 * - 校验不对 / 给的不是这个文件:这个来源本次判死(校验不对时 .part 从 0 重来)。
 * - 太慢:换下一个,它的速度改成实测值重新排;同一来源最多因为太慢被换走一次,总共最多 3 次。
 * - 一轮用完再来一轮(先等 5 秒,第三轮前等 15 秒),最多 3 轮。
 */
class FailoverPlan(
    private val spec: ModelSpec,
    ranked: List<Ranked>,
    local: LocalState,
    private val maxRounds: Int = 3,
    private val retryWaitMs: Long = 2_000,
    private val roundWaitMs: List<Long> = listOf(5_000, 15_000),
    private val maxSlowSwitches: Int = 3,
) {
    private val order = ranked.map { it.source }.let { l -> l.filter { !it.lastResort } + l.filter { it.lastResort } }.toMutableList()
    private val speed = ranked.associate { it.source.id to it.bps }.toMutableMap()
    private val done = local.verified.toMutableSet()
    private val pending: List<ModelFile> = spec.files.sortedBy { it.size }
    private val partLen = local.partLen.toMutableMap()
    private val archivePartLen = local.archivePartLen.toMutableMap()

    private val deadAll = mutableSetOf<String>()
    private val deadFor = mutableMapOf<String, MutableSet<String>>()
    private val demoted = mutableSetOf<String>()
    private val triedThisRound = mutableMapOf<String, MutableSet<String>>()
    private val retried = mutableSetOf<String>()
    private val slowFrom = mutableSetOf<String>()
    private var slowCount = 0
    private var round = 1
    private val tried = linkedMapOf<String, Tried>()
    private val used = linkedMapOf<String, Int>()
    private val queued = ArrayDeque<Step>()
    private var current: Step.Fetch? = null
    private var pendingSwitch: Pair<SwitchWhy, String>? = null

    /** 换过几次来源、上次为什么换、从哪个换走的(界面第二行) */
    var switches = 0; private set
    var lastSwitch: SwitchWhy? = null; private set
    var lastSwitchFrom: String? = null; private set

    val doneFiles: Set<String> get() = done

    /** 每个来源下成了几个文件(最后一行日志用) */
    fun filesBySource(): Map<String, Int> = used.toMap()

    fun currentOrder(): List<String> = order.map { it.id }

    fun slowSwitchAllowed(sourceId: String): Boolean = sourceId !in slowFrom && slowCount < maxSlowSwitches

    /** 排名里 [sourceId] 之后、这个文件下一个能用的来源测出来(或记忆里)的速度;不知道 = null(不能拿它换) */
    fun nextSpeedAfter(sourceId: String, fileName: String): Long? =
        candidates(fileName).firstOrNull { it.id != sourceId && it.id !in (triedThisRound[fileName] ?: emptySet<String>()) }
            ?.let { speed[it.id] }

    private fun candidates(fileName: String): List<Source> = order.filter {
        it.has(fileName) && it.id !in deadAll && it.id !in (deadFor[fileName] ?: emptySet<String>())
    }

    private fun keyOf(f: Step.Fetch) = f.source.id + "|" + when (val t = f.target) {
        is Target.One -> t.file.name
        is Target.Whole -> "*"
    }

    fun next(): Step {
        queued.removeFirstOrNull()?.let { if (it is Step.Fetch) current = it; return it }
        val file = pending.firstOrNull { it.name !in done } ?: return Step.Done
        val all = candidates(file.name)
        val untried = all.filter { it.id !in (triedThisRound[file.name] ?: emptySet<String>()) }
        if (untried.isEmpty()) {
            if (all.isEmpty() || round >= maxRounds) return Step.Fail(FailWhy.ALL_SOURCES, tried.values.toList())
            round++
            triedThisRound.clear()
            retried.clear()
            return Step.Wait(roundWaitMs.getOrElse(round - 2) { roundWaitMs.last() })
        }
        val src = untried.first()
        val step = when (src) {
            is Source.Archive -> Step.Fetch(
                Target.Whole(src, pending.filter { it.name !in done && src.has(it.name) && src.id !in (deadFor[it.name] ?: emptySet<String>()) }),
                src,
                if (src.sha256 != null) archivePartLen[src.id] ?: 0L else 0L,
            )
            is Source.PerFile -> Step.Fetch(Target.One(file), src, partLen[file.name] ?: 0L)
        }
        pendingSwitch?.let { (why, from) ->
            if (from != src.id) {
                switches++
                lastSwitch = why
                lastSwitchFrom = order.firstOrNull { it.id == from }?.label ?: from
            }
        }
        pendingSwitch = null
        current = step
        return step
    }

    fun report(o: Outcome) {
        val f = current ?: return
        current = null
        val src = f.source
        val names = when (val t = f.target) {
            is Target.One -> listOf(t.file.name)
            is Target.Whole -> t.files.map { it.name }
        }
        // .part 长度
        when (f.target) {
            is Target.One -> partLen[names[0]] = if (o.kind == OutcomeKind.BAD_HASH) 0L else o.partLen
            is Target.Whole -> archivePartLen[src.id] = if (o.kind == OutcomeKind.BAD_HASH) 0L else o.partLen
        }
        for (n in o.okFiles) {
            done += n
            partLen.remove(n)
            used[src.id] = (used[src.id] ?: 0) + 1
        }
        fun markTried(why: TriedWhy, switchWhy: SwitchWhy) {
            for (n in names) triedThisRound.getOrPut(n) { mutableSetOf() } += src.id
            tried[src.id] = Tried(src.label, why, o.httpCode)
            pendingSwitch = switchWhy to src.id
        }
        fun retryOrDemote(why: TriedWhy, waitMs: Long?) {
            val key = keyOf(f)
            if (key !in retried) {
                retried += key
                if (waitMs != null) queued.addLast(Step.Wait(waitMs))
                queued.addLast(f.copy(from = o.partLen))
            } else {
                demote(src)
                markTried(why, SwitchWhy.ERROR)
            }
        }
        when (o.kind) {
            OutcomeKind.DONE -> {
                for (n in o.missing) deadFor.getOrPut(n) { mutableSetOf() } += src.id
                if (o.missing.isNotEmpty()) pendingSwitch = SwitchWhy.ERROR to src.id
            }
            OutcomeKind.BAD_HASH, OutcomeKind.WRONG_FILE -> {
                deadAll += src.id
                markTried(TriedWhy.BAD_FILE, SwitchWhy.BAD_FILE)
            }
            OutcomeKind.HTTP_GONE -> {
                if (f.target is Target.Whole) deadAll += src.id
                else deadFor.getOrPut(names[0]) { mutableSetOf() } += src.id
                markTried(TriedWhy.NOT_FOUND, SwitchWhy.ERROR)
            }
            OutcomeKind.HTTP_RETRY -> retryOrDemote(TriedWhy.HTTP_ERROR, retryWaitMs)
            OutcomeKind.NET -> retryOrDemote(TriedWhy.CONNECT, null)
            OutcomeKind.TOO_SLOW -> {
                slowFrom += src.id
                slowCount++
                o.measuredBps?.let { reposition(src, it) }
                markTried(TriedWhy.SLOW, SwitchWhy.SLOW)
            }
            OutcomeKind.NO_SPACE -> {
                tried[src.id] = Tried(src.label, TriedWhy.NO_SPACE)
                queued.clear()
                queued.addLast(Step.Fail(FailWhy.NO_SPACE, tried.values.toList()))
            }
        }
    }

    /** 降级:挪到所有没降级的来源后面、lastResort 前面 */
    private fun demote(src: Source) {
        if (src.lastResort) return
        demoted += src.id
        order.remove(src)
        val firstLr = order.indexOfFirst { it.lastResort }.let { if (it < 0) order.size else it }
        order.add(firstLr, src)
    }

    /** 太慢换走:速度改成实测的,排到比它快的后面(不会被马上换回来) */
    private fun reposition(src: Source, bps: Long) {
        speed[src.id] = bps
        if (src.lastResort) return
        order.remove(src)
        val at = order.indexOfFirst { s ->
            s.lastResort || s.id in demoted || (speed[s.id] ?: -1L) in 0 until bps.coerceAtLeast(1) || speed[s.id] == null
        }.let { if (it < 0) order.size else it }
        order.add(at, src)
    }
}
