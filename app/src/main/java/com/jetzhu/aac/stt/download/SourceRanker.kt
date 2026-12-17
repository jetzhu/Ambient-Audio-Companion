package com.jetzhu.aac.stt.download

/** 排好的一个来源。[bps] = 测出来的(没测就用记忆里的),"太慢就换"拿它比;[etaSec] = 估计下完要多久(没测出来为 null)。 */
data class Ranked(val source: Source, val bps: Long?, val etaSec: Double?, val probe: ProbeResult?)

/** [excluded]:来源 id → 不用的原因(WRONG_FILE、HTTP_404、自定义地址测不通的原因)。 */
data class Ranking(val order: List<Ranked>, val excluded: Map<String, String>)

/**
 * 测速以后怎么排(设计 6.2–6.4),纯函数。
 *
 * - 估计秒数 = 首字节秒数 + 这个来源还要下的字节数 / 测出来的速度,升序;
 * - 差 15% 以内算一样快,先看记忆里上次在这种网络上成功的那个,再看默认顺序;
 * - 两个都在 300 毫秒内收完测速那段的算"都很快"(256 KB 量不出真带宽),同样按记忆、默认顺序;
 * - 没测出来的排在测通的后面(按默认顺序);WRONG_FILE、404/410 不进列表;lastResort 永远最后;
 * - 自定义地址测通了排第一(用户特意填的),测不通不用。
 */
object SourceRanker {
    const val CUSTOM_ID = "custom"
    private const val TIE = 1.15
    private const val WEEK_MS = 7L * 24 * 3600_000
    private const val FAST_ENOUGH_BPS = 1_000_000L

    /** 没测速时的默认顺序:本地区好用的在前(国内按 [ModelSpec.cnOrder] 的先后),其余照清单;lastResort 最后。 */
    fun defaultOrder(spec: ModelSpec, sources: List<Source>, region: Region): List<Source> {
        val normal = sources.filter { !it.lastResort }
        val first = when (region) {
            Region.CN -> spec.cnOrder.mapNotNull { id -> normal.firstOrNull { it.id == id } } +
                normal.filter { Region.CN in it.goodIn && it.id !in spec.cnOrder }
            Region.GLOBAL -> normal.filter { Region.GLOBAL in it.goodIn }
        }
        return first + normal.filter { it !in first } + sources.filter { it.lastResort }
    }

    /** 这个来源还要下的字节:按文件 = 没校验过、它有的文件减去能续传的部分;整包 = 整包字节数(能续传时减去已有的)。 */
    fun remainingBytes(spec: ModelSpec, source: Source, local: LocalState): Long {
        val todo = spec.files.filter { it.name !in local.verified && source.has(it.name) }
        return when (source) {
            is Source.PerFile -> todo.sumOf { (it.size - (local.partLen[it.name] ?: 0L)).coerceAtLeast(0) }
            is Source.Archive -> {
                if (todo.isEmpty()) 0L
                else (source.size ?: todo.sumOf { it.size }) - (local.archivePartLen[source.id] ?: 0L)
            }
        }
    }

    /** 记忆里最近一次成功的测速组 */
    fun lastWinner(memory: Map<String, MemoryEntry>): String? =
        memory.filter { it.value.okAt > 0 }.maxByOrNull { it.value.okAt }?.key

    /** 按流量计费、又记得 7 天内在这种网络上有个来源成功过而且当时不低于 1 MB/s → 不测速 */
    fun needProbe(metered: Boolean, memory: Map<String, MemoryEntry>, nowMs: Long): Boolean {
        if (!metered) return true
        return memory.values.none { it.okAt > 0 && nowMs - it.okAt <= WEEK_MS && it.bps >= FAST_ENOUGH_BPS }
    }

    /** [probes] = null:这次没测速(按记忆 → 默认顺序) */
    fun rank(
        spec: ModelSpec,
        sources: List<Source>,
        local: LocalState,
        probes: Map<String, ProbeResult>?,
        memory: Map<String, MemoryEntry>,
        region: Region,
    ): Ranking {
        val defaults = defaultOrder(spec, sources, region)
        val defIndex = defaults.withIndex().associate { it.value.id to it.index }
        val winner = lastWinner(memory)
        val memBps = { s: Source -> memory[s.probeGroup]?.bps?.takeIf { it > 0 } }
        val custom = sources.firstOrNull { it.id == CUSTOM_ID }
        val excluded = linkedMapOf<String, String>()

        if (probes == null) {
            val normal = defaults.filter { !it.lastResort && it.id != CUSTOM_ID }
            val (won, rest) = normal.partition { winner != null && it.probeGroup == winner }
            val order = listOfNotNull(custom) + won + rest + defaults.filter { it.lastResort && it.id != CUSTOM_ID }
            return Ranking(order.map { Ranked(it, memBps(it), null, null) }, excluded)
        }

        val ok = mutableListOf<Ranked>()
        val unmeasured = mutableListOf<Ranked>()
        var customRanked: Ranked? = null
        val lastResort = mutableListOf<Ranked>()
        for (s in defaults) {
            val p = probes[s.id]
            if (p != null && !p.ok && p.failReason in setOf("WRONG_FILE", "HTTP_404", "HTTP_410")) {
                excluded[s.id] = p.failReason!!
                continue
            }
            if (s.id == CUSTOM_ID) {
                if (p != null && p.ok) customRanked = Ranked(s, p.bps, eta(spec, s, local, p), p)
                else excluded[s.id] = p?.failReason ?: "TIMEOUT"
                continue
            }
            when {
                s.lastResort -> lastResort += Ranked(s, p?.takeIf { it.ok }?.bps ?: memBps(s), p?.takeIf { it.ok }?.let { eta(spec, s, local, it) }, p)
                p != null && p.ok -> ok += Ranked(s, p.bps, eta(spec, s, local, p), p)
                else -> unmeasured += Ranked(s, memBps(s), null, p)
            }
        }

        // "都很快"的那几个当成一样快:估计秒数都按其中最小的算
        val fastest = ok.filter { it.probe?.veryFast == true }.mapNotNull { it.etaSec }.minOrNull()
        fun effEta(r: Ranked) = if (r.probe?.veryFast == true && fastest != null) fastest else r.etaSec ?: Double.MAX_VALUE
        val tieKey = compareBy<Ranked>({ if (winner != null && it.source.probeGroup == winner) 0 else 1 }, { defIndex[it.source.id] ?: Int.MAX_VALUE })

        val byEta = ok.sortedWith(compareBy<Ranked> { effEta(it) }.then(tieKey))
        val sortedOk = mutableListOf<Ranked>()
        var i = 0
        while (i < byEta.size) {
            val head = effEta(byEta[i])
            var j = i
            while (j < byEta.size && effEta(byEta[j]) <= head * TIE) j++
            sortedOk += byEta.subList(i, j).sortedWith(tieKey)
            i = j
        }
        return Ranking(listOfNotNull(customRanked) + sortedOk + unmeasured + lastResort, excluded)
    }

    private fun eta(spec: ModelSpec, s: Source, local: LocalState, p: ProbeResult): Double =
        p.ttfbMs / 1000.0 + remainingBytes(spec, s, local).toDouble() / p.bps.coerceAtLeast(1)
}
