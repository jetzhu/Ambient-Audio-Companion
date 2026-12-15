package com.jetzhu.aac.ui.screen

import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.TranscriptSegmentDao
import com.jetzhu.aac.data.TranscriptWithTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.ZoneId

/**
 * 时间线往回翻(2026-12-14,jet 在三星上发现只看得到最新 200 句)。
 *
 * 做法:时间线装着一段**时间窗** [lowMs, highMs](绝对时间,两头都含),用 Room 的 Flow 盯着这段时间里的全部转写段。
 * - 窗口按时间定界,不按条数:窗口里的段被改(重转出 qwenText)、被删(忘掉一段)、新来的段(highMs = [LIVE] 时),
 *   Flow 都会重新发,界面跟着变 —— 和以前一样是"活的"。
 * - 往回翻 = 查一次"low 之前最近的 [PAGE] 句的时间",把 low 挪到其中最老那句的时间。同一时刻有好几句时,
 *   因为窗口是按时间(含 low)取的,同一时刻的全都在窗口里 —— 不会漏一句,也不会重复(窗口是一个集合,不是拼起来的几页)。
 * - 查不满一页 = 前面没有了:low 设成 [START],界面显示"记录从这里开始"。
 * - 窗口最多装 [CAP] 句左右:往回翻超过了,就从最新那头丢(high 往回挪,窗口不再"跟着实时");
 *   往回翻好几天也只占这么多内存,每来一句新的重查的量也有上限。用户往下滑到窗口底,再往后装(对称);
 *   点「回到实时」直接换回最新的一页。
 * - 跟着实时、停在最底下、窗口又长到 [TRIM_AT] 句以上(一直开着录了很久):换回最新的一页,内存和每次重查的量回到原样。
 */
internal object TimelinePaging {
    /** 一页多少句 */
    const val PAGE = 200
    /**
     * 窗口最多大概装这么多句;超了从另一头丢。模拟器上实测(2026-12-15,共 6.9 万句):3000 句的窗口每重查一次
     * 定界 89 ms + 取 295 ms(全库 6.9 万句要 2.2 s + 4.0 s);App 的 Java 堆装着 3000 句时约 21 MB。
     * 一页一页往前翻,一天几千句的话能翻回大约一两天,再往前从最新那头丢、窗口跟着往前挪,一直能翻到第一句。
     */
    const val CAP = 3_000
    /** 跟着实时、在最底下时,窗口超过这么多句就换回最新的一页 */
    const val TRIM_AT = 3 * PAGE

    /**
     * 窗口要不要重新装:当前窗口里一句都没有了(窗口里的句子全被忘掉/删了),窗口又没到第一句 —— 前面还可能有。
     * 窗口是按时间定的,不会自己去拿窗口外面更早的来补(以前 LIMIT 200 会);界面这时也没有行可滑、不会触发往前装,
     * 不重新装就一直停在"还没有转写",早上的几千句都看不到。[current] = 窗口现在应该是哪个(换窗口的途中老数据不算)。
     */
    fun needsRefill(slice: TimelineSlice, current: TimelineRange?): Boolean =
        slice.range == current && slice.newestFirst.isEmpty() && !slice.range.fromStart

    /** "从第一句开始"。用 Long 的四分之一当哨兵:SQL 里再减掉 startMs 也不会溢出 */
    const val START = Long.MIN_VALUE / 4
    /** "到最新为止、跟着实时" */
    const val LIVE = Long.MAX_VALUE / 4

    /**
     * 窗口顶上一次最多加(或去掉)这么多行,多了分几步做。
     * 为什么:LazyColumn(Compose foundation 1.6)换数据时靠"屏幕最上面那一行的 key"保持阅读位置,但它只在
     * 那一行原来序号附近大约 100 行的范围里找这个 key(NearestRangeKeyIndexMap:30 行的滑动窗口前后各加 100)。
     * 一次在上面插进 200 多行,key 的新序号超出范围、找不到,就按老序号摆 —— 屏幕跳到新一页的开头去了
     * (模拟器上实测:每装一页都跳,还接着触发下一页,一口气翻到第一句)。每步不超过 80 行,key 一定找得到,
     * 位置由 Compose 自己在同一帧里保持,不用我们去滚(滚动会和用户的手指抢)。
     */
    const val MAX_STEP_ROWS = 80

    /** 找一页时先看这么长一段时间,不够再放大([pageBefore])—— 查询只碰窗口附近的录音,不用每次扫全库 */
    const val FIRST_SPAN_MS = 6 * 3_600_000L

    /** 往前翻了一页([olderDesc] = low 之前的段的时间,新的在前,最多 [page] 个)之后的 low */
    fun lowAfterOlder(olderDesc: List<Long>, page: Int): Long =
        if (olderDesc.size < page) START else olderDesc.last()

    /** 往后翻了一页([newerAsc] = high 之后的段的时间,老的在前)之后的 high */
    fun highAfterNewer(newerAsc: List<Long>, page: Int): Long =
        if (newerAsc.size < page) LIVE else newerAsc.last()

    /**
     * 往前装了 [added] 句以后超过 [cap]:从最新那头丢掉多出来的,返回新的 high(含)。不用丢就返回 null。
     * [loadedDesc] = 现在窗口里各句的时间,新的在前。和新 high 同一时刻的几句都留着(窗口含 high),不会只留半截。
     */
    fun highAfterCap(loadedDesc: List<Long>, added: Int, cap: Int): Long? {
        val drop = loadedDesc.size + added - cap
        if (drop <= 0 || loadedDesc.isEmpty()) return null
        return loadedDesc[drop.coerceAtMost(loadedDesc.size - 1)]
    }

    /** 往后装了 [added] 句以后超过 [cap]:从最老那头丢,返回新的 low(含)。不用丢就返回 null。 */
    fun lowAfterCap(loadedDesc: List<Long>, added: Int, cap: Int): Long? {
        val drop = loadedDesc.size + added - cap
        if (drop <= 0 || loadedDesc.isEmpty()) return null
        return loadedDesc[(loadedDesc.size - 1 - drop).coerceAtLeast(0)]
    }

    /** 估一行要占几个显示行:它自己,和前一个隔了 [TimelineRows.GAP_MS] 以上多一个时间条,换了一天再多一个日期条 */
    private fun rowCost(t: Long, prev: Long?, zone: ZoneId): Int = when {
        prev == null -> 1
        TimelineRows.dayOf(t, zone) != TimelineRows.dayOf(prev, zone) -> 3
        kotlin.math.abs(t - prev) > TimelineRows.GAP_MS -> 2
        else -> 1
    }

    /**
     * 往前装一页时 low 分几步挪(见 [MAX_STEP_ROWS]):每步在窗口顶上新加的行(句子 + AAC 的话 + 时间条 + 日期条)估计不超过 [maxRows]。
     * @param sentencesDesc 这一页新装的句子的时间,新的在前([pageBefore] 的结果)
     * @param aacTimes 这段时间里 AAC 的话的开始时刻(顺序随意)
     * @param finalLow 最后的 low(这一页最老那句的时间,或 [START])
     * @return 各步的 low,严格递减,最后一个是 [finalLow]。每步的 low 都是某一句的时间(窗口按时间含 low,同一时刻的几句一起进来)
     */
    fun olderLowSteps(sentencesDesc: List<Long>, aacTimes: List<Long>, finalLow: Long, zone: ZoneId, maxRows: Int = MAX_STEP_ROWS): List<Long> {
        val items = (sentencesDesc.map { it to true } + aacTimes.map { it to false }).sortedByDescending { it.first }
        val steps = ArrayList<Long>()
        var acc = 2   // 原来最上面那句前面会多出一个日期条 + 时间条
        var prev: Long? = null
        for ((t, isSentence) in items) {
            acc += rowCost(t, prev, zone)
            prev = t
            // 留 3 行余量:到这一句为止(含它的时间条、日期条)不超过 maxRows
            if (isSentence && acc >= maxRows - 3 && t > finalLow && t != steps.lastOrNull()) {
                steps += t
                acc = 0
            }
        }
        steps += finalLow
        return steps
    }

    /**
     * 往后装、超了上限要从最老那头去掉时,low 分几步往后挪(去掉的行在窗口顶上,和往前装一样要分步)。
     * @param loadedAsc 现在窗口里各句的时间,老的在前
     * @param aacTimes 要去掉的那段时间里 AAC 的话的开始时刻
     * @param finalLow 最后的 low(更晚)
     * @return 各步的 low,严格递增,最后一个是 [finalLow]
     */
    fun removalLowSteps(loadedAsc: List<Long>, aacTimes: List<Long>, finalLow: Long, zone: ZoneId, maxRows: Int = MAX_STEP_ROWS): List<Long> {
        val removed = (loadedAsc.filter { it < finalLow }.map { it to true } + aacTimes.filter { it < finalLow }.map { it to false })
            .sortedBy { it.first }
        val steps = ArrayList<Long>()
        var acc = 2
        var prev: Long? = null
        for ((i, item) in removed.withIndex()) {
            val (t, _) = item
            acc += rowCost(t, prev, zone)
            prev = t
            if (acc >= maxRows - 3) {
                // 去掉到这一个为止:新的 low = 后面第一句比它晚的句子的时间
                val next = removed.drop(i + 1).firstOrNull { it.second && it.first > t }?.first ?: break
                if (next < finalLow && next != steps.lastOrNull()) {
                    steps += next
                    acc = 0
                }
            }
        }
        steps += finalLow
        return steps
    }

    /**
     * [beforeMs] 之前最近的 [need] 句的时间(新的在前)。先查 [FIRST_SPAN_MS] 这么长的一段,不够就放大四倍再查,
     * 扩到 [earliestMs](所有段的最早时间的下界)就查全部。平时一两次就够,查询只碰窗口附近几片录音。
     * @param query (fromMs 含, beforeMs 不含, limit) → 时间,新的在前
     */
    suspend fun pageBefore(
        beforeMs: Long,
        need: Int,
        earliestMs: Long,
        latestMs: Long,
        query: suspend (fromMs: Long, beforeMs: Long, limit: Int) -> List<Long>,
    ): List<Long> {
        val top = minOf(beforeMs, latestMs + 1)   // beforeMs 是 LIVE 时从最后一句往前算,不然要放大几十次才碰到数据
        var span = FIRST_SPAN_MS
        while (true) {
            val from = if (top - span <= earliestMs) START else top - span
            val got = query(from, beforeMs, need)
            if (got.size >= need || from == START) return got
            span *= 4
        }
    }

    /** 和 [pageBefore] 对称:[afterMs] 之后最近的 [need] 句的时间(老的在前)。query = (afterMs 不含, toMs 含, limit) */
    suspend fun pageAfter(
        afterMs: Long,
        need: Int,
        earliestMs: Long,
        latestMs: Long,
        query: suspend (afterMs: Long, toMs: Long, limit: Int) -> List<Long>,
    ): List<Long> {
        val bottom = maxOf(afterMs, earliestMs - 1)
        var span = FIRST_SPAN_MS
        while (true) {
            val to = if (bottom + span >= latestMs) LIVE else bottom + span
            val got = query(afterMs, to, need)
            if (got.size >= need || to == LIVE) return got
            span *= 4
        }
    }
}

/** 时间线装着的时间窗(绝对时间,两头都含)。 */
internal data class TimelineRange(val lowMs: Long, val highMs: Long) {
    /** 最老的一句也在窗口里了(前面没有了) */
    val fromStart: Boolean get() = lowMs == TimelinePaging.START
    /** 窗口一直到最新,新来的句子会出现在底部 */
    val live: Boolean get() = highMs == TimelinePaging.LIVE

    companion object {
        val ALL = TimelineRange(TimelinePaging.START, TimelinePaging.LIVE)
    }
}

/**
 * 窗口怎么换:依次换成 [steps] 里的每一个(最后一个是目标),每换一个等界面排好再换下一个(见 [TimelinePaging.MAX_STEP_ROWS])。
 * [added] = 这一页新装进来的句数(-1 = 不是翻页)。
 */
internal data class WindowMove(val steps: List<TimelineRange>, val added: Int)

/** 算新的时间窗(要查库,但不碰界面;单测用内存里的真 SQLite)。 */
internal class TimelinePager(
    private val dao: TranscriptSegmentDao,
    private val page: Int = TimelinePaging.PAGE,
    private val cap: Int = TimelinePaging.CAP,
    /** 一段时间里 AAC 的话的开始时刻(估分步用);不给 = 当作没有 */
    private val aacStarts: suspend (fromMs: Long, toMs: Long) -> List<Long> = { _, _ -> emptyList() },
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private suspend fun bounds(): Pair<Long, Long>? {
        val b = dao.timeBounds()
        return if (b.earliestMs == null || b.latestMs == null) null else b.earliestMs to b.latestMs
    }

    /** 最新的一页(打开时间线、回到实时) */
    suspend fun newest(): TimelineRange {
        val (earliest, latest) = bounds() ?: return TimelineRange.ALL
        val starts = TimelinePaging.pageBefore(TimelinePaging.LIVE, page, earliest, latest, dao::startsBefore)
        return TimelineRange(TimelinePaging.lowAfterOlder(starts, page), TimelinePaging.LIVE)
    }

    /**
     * 往前再装一页。[loadedDesc] = 现在窗口里各句的时间(新的在前)。超了上限从最新那头丢(第一步就丢:丢的在屏幕下面很远,不挪位置)。
     * @return 已经到头时返回 null
     */
    suspend fun older(range: TimelineRange, loadedDesc: List<Long>): WindowMove? {
        if (range.fromStart) return null
        val (earliest, latest) = bounds() ?: return WindowMove(listOf(TimelineRange.ALL), 0)
        val starts = TimelinePaging.pageBefore(range.lowMs, page, earliest, latest, dao::startsBefore)
        val low = TimelinePaging.lowAfterOlder(starts, page)
        val high = TimelinePaging.highAfterCap(loadedDesc, starts.size, cap) ?: range.highMs
        val aac = aacStarts(starts.lastOrNull() ?: range.lowMs, range.lowMs)
        val steps = TimelinePaging.olderLowSteps(starts, aac, low, zone()).map { TimelineRange(it, high) }
        return WindowMove(steps, starts.size)
    }

    /**
     * 跟着实时、窗口太大(一直开着录):换回最新的一页,但从窗口顶上**分步**去掉多出来的(每步不超过
     * [TimelinePaging.MAX_STEP_ROWS] 行)。一步去掉几百行时 Compose 找不到看着的那一行的 key,按老序号摆、超出就摆到列表最底;
     * 翻译模式下跟随故意让实时行露在视口下面一截,摆到最底就是往上跳了一截(实时行减掉留的边)。分步去掉 key 一定找得到,一点不动。
     * 窗口不是跟着实时的、或已经不比最新一页大时返回 null。
     */
    suspend fun trimmedToNewest(range: TimelineRange, loadedDesc: List<Long>): WindowMove? {
        if (!range.live) return null
        val target = newest()
        if (target.lowMs <= range.lowMs) return null
        val loadedAsc = loadedDesc.asReversed()
        val aac = aacStarts(range.lowMs.coerceAtLeast(loadedAsc.firstOrNull() ?: target.lowMs), target.lowMs)
        val steps = TimelinePaging.removalLowSteps(loadedAsc, aac, target.lowMs, zone()).map { TimelineRange(it, TimelinePaging.LIVE) }
        return WindowMove(steps, -1)
    }

    /** 往后再装一页(窗口没跟着实时时,用户往下滑到了底)。超了上限从最老那头分步去掉。已经跟着实时时返回 null */
    suspend fun newer(range: TimelineRange, loadedDesc: List<Long>): WindowMove? {
        if (range.live) return null
        val (earliest, latest) = bounds() ?: return WindowMove(listOf(TimelineRange.ALL), 0)
        val starts = TimelinePaging.pageAfter(range.highMs, page, earliest, latest, dao::startsAfter)
        val high = TimelinePaging.highAfterNewer(starts, page)
        val low = TimelinePaging.lowAfterCap(loadedDesc, starts.size, cap)
            ?: return WindowMove(listOf(TimelineRange(range.lowMs, high)), starts.size)
        val loadedAsc = loadedDesc.asReversed()
        val aac = aacStarts(range.lowMs.coerceAtLeast(loadedAsc.firstOrNull() ?: low), low)
        val steps = TimelinePaging.removalLowSteps(loadedAsc, aac, low, zone()).map { TimelineRange(it, high) }
        return WindowMove(steps, starts.size)
    }
}

/** 窗口里的段(新的在前)和它是哪个窗口查出来的 */
internal data class TimelineSlice(val range: TimelineRange, val newestFirst: List<TranscriptWithTime>)

/**
 * 时间线的窗口:一个时间窗 + 盯着它的 Flow。翻页一次只做一件事(锁),新窗口的第一批数据到了才算翻完 ——
 * 界面在那之前不会再判一次"要不要接着翻"(不然拿旧的位置又多翻一页)。
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class TimelineWindow(
    private val dao: TranscriptSegmentDao,
    scope: CoroutineScope,
    private val pager: TimelinePager,
) {
    enum class Loading { OLDER, NEWER, NEWEST }

    private val range = MutableStateFlow<TimelineRange?>(null)
    private val mutex = Mutex()

    /** 正在翻哪一头(界面显示"正在加载");null = 没在翻 */
    private val _loading = MutableStateFlow<Loading?>(null)
    val loading: StateFlow<Loading?> = _loading.asStateFlow()

    /** 当前窗口的内容。窗口换了以后,新窗口的第一批数据到之前一直是老的(界面不会闪成空的) */
    val slice: StateFlow<TimelineSlice?> = range.filterNotNull()
        .flatMapLatest { r -> dao.observeRange(r.lowMs, r.highMs).map { TimelineSlice(r, it) } }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /** 打开时间线:装最新的一页 */
    suspend fun start() = move(Loading.NEWEST, {}) { WindowMove(listOf(pager.newest()), -1) }

    /** [awaitShown]:每一步换完窗口、数据到了以后,等界面按新数据排好(见 [TimelinePaging.MAX_STEP_ROWS]) */
    suspend fun loadOlder(awaitShown: suspend (TimelineRange) -> Unit = {}) = move(Loading.OLDER, awaitShown) { cur ->
        pager.older(cur.range, cur.newestFirst.map { it.absoluteStartMs })
    }

    suspend fun loadNewer(awaitShown: suspend (TimelineRange) -> Unit = {}) = move(Loading.NEWER, awaitShown) { cur ->
        pager.newer(cur.range, cur.newestFirst.map { it.absoluteStartMs })
    }

    /**
     * 「回到实时」:换回最新的一页。一步换完:点完马上滑到最底下,屏幕上原来那几行本来就不留。
     * (跟着实时时窗口太大用 [trimToNewest],分步去掉,不挪位置。)
     */
    suspend fun resetToNewest() = move(Loading.NEWEST, {}) { WindowMove(listOf(pager.newest()), -1) }

    /** 跟着实时、窗口太大:分步换回最新的一页,每步等界面排好(见 [TimelinePager.trimmedToNewest]) */
    suspend fun trimToNewest(awaitShown: suspend (TimelineRange) -> Unit = {}) = move(Loading.NEWEST, awaitShown) { cur ->
        pager.trimmedToNewest(cur.range, cur.newestFirst.map { it.absoluteStartMs })
    }

    /** 窗口空了(见 [TimelinePaging.needsRefill])就重新装最新的一页;换窗口的途中又不空了就什么都不做 */
    suspend fun refillIfEmpty() = move(Loading.NEWEST, {}) { cur ->
        if (TimelinePaging.needsRefill(cur, range.value)) WindowMove(listOf(pager.newest()), -1) else null
    }

    /**
     * 一直盯着窗口:里面的句子全没了(忘掉一段、删了一片录音)而前面还有更早的,就重新装 —— 不然界面停在空白上,
     * 没有行可滑也就不会往前装。和界面同生同灭(HomeScreen 在 [start] 之后调用,不返回)。
     */
    suspend fun keepFilled() {
        slice.collect { s ->
            if (s != null && TimelinePaging.needsRefill(s, range.value)) {
                Logger.i(TAG, "窗口里的句子都没了,前面还有:重新装最新的一页")
                refillIfEmpty()
            }
        }
    }

    /** 换窗口:依次换成 [next] 给的每一步,每步等新窗口的第一批数据到、再等界面排好。返回 null 或窗口没变就什么都不做。 */
    private suspend fun move(
        kind: Loading,
        awaitShown: suspend (TimelineRange) -> Unit,
        next: suspend (TimelineSlice) -> WindowMove?,
    ) {
        mutex.withLock {
            val cur = slice.value
            if (kind != Loading.NEWEST && (cur == null || cur.range != range.value)) return   // 上一次的还没到
            _loading.value = kind
            try {
                val t0 = System.nanoTime()
                val m = next(cur ?: TimelineSlice(TimelineRange.ALL, emptyList())) ?: return
                var got: TimelineSlice? = null
                var steps = 0
                for (r in m.steps) {
                    if (r == range.value) continue
                    range.value = r
                    got = slice.first { it?.range == r }
                    steps++
                    awaitShown(r)
                }
                if (got == null) return
                val ms = (System.nanoTime() - t0) / 1_000_000
                // 只有句数和用时,没有内容
                Logger.i(
                    TAG,
                    "窗口[${kind.name}]: ${cur?.newestFirst?.size ?: 0} → ${got.newestFirst.size} 句" +
                        (if (m.added >= 0) ",这一页 ${m.added} 句分 $steps 步" else "") +
                        ",到头=${got.range.fromStart} 跟着实时=${got.range.live},用了 $ms ms",
                )
            } finally {
                _loading.value = null
            }
        }
    }

    companion object {
        private const val TAG = "Timeline"
    }
}
