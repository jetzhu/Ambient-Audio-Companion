package com.jetzhu.aac.converse

import kotlin.math.abs

/**
 * 回声消除的对时(第 8.3 节)。消回声靠"喇叭里这一刻出的声音"和"麦克风这一刻听到的"一个样本一个样本对上:
 * 两头的时刻前后抖 1 毫秒(16 个样本),滤波器就学不住(2026-12-24 单元测试:21.9 dB 掉到 7.8 dB)。
 * 这里的三样东西都是为了让时刻**稳**(差一个固定的量没关系,滤波器有 320 毫秒长):
 * [MicClock] 麦克风那一路按样本数走的钟,[PlayAnchor] 一句播放的"第几帧 ↔ 什么时刻",[WallOffset] 两种钟之间只量一次的差。
 */

/**
 * 麦克风这一路自己的钟。帧上的时刻是"读完那一刻的墙钟往前推一帧"(`AudioRecorderEngine`):只有整毫秒,
 * 读完得晚(线程排队)就偏晚,从不偏早。所以不一帧一帧地信它:时刻由第一帧定,以后一帧接一帧按样本数往下走,
 * 帧上的时刻只用来看"是不是出事了"。差一个固定的量没关系(滤波器吸收得了),要紧的是这个量别变;变了就要么改得明白、要么从头学。
 *
 * 看的是"帧上的时刻比自己的钟晚多少"和平常比差多少([level]:定时刻以后头 [RING] 帧里最早的那个。
 * 不拿定时刻的那一帧自己当零点:它自己可能就读晚了几十毫秒):
 * - 偶尔晚一下(一两帧,或者卡了一下以后连着几帧一帧比一帧少晚一帧的长度):只是读晚了,样本没少,不管。
 * - 连着几帧都晚出同一个量,而且正好是整帧数:消费的那头慢了、整帧整帧地丢了。按整帧数往前跳,帧里面的对应没动,滤波器学到的还作数。
 * - 晚出的量不是整帧数、连着几帧都偏早、或者最近一秒半里最早的那一帧也比平常晚出 [BREAK_MS]:断过(录音停过、系统时间被改)。
 *   重新定时刻,[rebased] 告诉外面"以前学到的不作数了"。真的只是忙得每一帧都读晚的话,这样会白白重学一两次;
 *   分不出来,宁可重学(几秒),不带着一个错的量过几分钟。
 * - 平常晚的量变了一点(不到 [BREAK_MS]:声卡的钟和系统的钟慢慢走开,或者断过很短的一下):连着两段(各 5 秒)都看出来了,
 *   就把"平常"改过去,**钟不动**。2026-12-24 量过:这套滤波器跟不住参考信号滑动 —— 每秒滑 0.8 个样本(50 ppm)
 *   回声衰减就从 21.4 dB 掉到 17.2 dB,每秒 10 个样本(原来"一帧挪一个样本"的做法)只剩 3.4 dB;
 *   断 5 到 8 毫秒不去管它,滤波器自己 4 秒里缓回 19 到 25 dB,和重新定时刻从头学一样快。
 *   攒下来走开了 [DRIFT_MAX_MS](参考信号快出滤波器够得着的范围了)才重新定时刻。
 */
class MicClock(
    /** 每这么多帧(5 秒)看一次两种钟走开了没有 */
    private val window: Int = 50,
) {
    /** 下一个样本的时刻(毫秒,墙钟) */
    private var next = Double.NaN
    /** 平常的帧,帧上的时刻比自己的钟晚多少(头 [RING] 帧里最小的;之后不变,直到重新定时刻) */
    private var level = 0.0
    /** 定时刻以后收了几帧平常的;到 [RING] 帧 [level] 就定下来了 */
    private var seen = 0
    /** 最近 [RING] 帧平常的帧各晚多少(看"最早的那一帧也晚了"用) */
    private val ring = DoubleArray(RING)
    private var ringN = 0
    private var ringAt = 0
    /** 连着晚了很多的那几帧各晚多少 */
    private val late = DoubleArray(MAX_RUN)
    private var lateN = 0
    private var earlyRun = 0
    /** 这一段里最早的那一帧晚多少;上一段比 [level] 多出死区的量(0 = 没超) */
    private var winMin = Double.MAX_VALUE
    private var winN = 0
    private var prevOut = 0.0
    /** 这次定时刻以来"平常"一共改了多少(两种钟走开了多少) */
    private var drifted = 0.0

    /** 重新定过几次时刻(断过) */
    var resyncs = 0; private set
    /** 按整帧跳过几次(丢帧) */
    var skips = 0; private set
    /** 从头到现在"平常"一共改了多少毫秒(带正负;除以时长就是两种钟差多少,也含很短的断) */
    var driftMs = 0.0; private set
    /** 刚才那一次 [frameStart] 重新定了时刻:和以前的时刻接不上了 */
    var rebased = false; private set

    /** 这一帧([samples] 个 16 kHz 的样本,帧上的时刻 [stampMs])第一个样本的时刻 */
    fun frameStart(stampMs: Long, samples: Int): Double {
        rebased = false
        val given = stampMs.toDouble()
        val frameMs = samples / 16.0
        if (next.isNaN()) anchor(given)
        else {
            val lag = given - next
            val d = lag - level
            when {
                d > LATE_MS -> onLate(lag, given, frameMs)
                // 刚定时刻:定时刻的那一帧自己可能读晚了,后面更早的才是平常的样子
                seen < RING -> { lateN = 0; if (lag < level) level = lag; push(lag); seen++ }
                // 比平常早这么多:读得再快也早不出来。连着几帧都这样,是系统时间被往回改了,或者之前一直读得晚
                d < -BREAK_MS -> { lateN = 0; if (++earlyRun >= EARLY_FRAMES) rebase(given) }
                else -> onUsual(lag, given)
            }
        }
        val at = next
        next += frameMs
        return at
    }

    private fun onUsual(lag: Double, given: Double) {
        earlyRun = 0
        lateN = 0
        push(lag)
        // 最近一秒半里最早的那一帧也比平常晚出这么多:不是偶尔读晚(那样总有几帧是准的),是整个错开了
        if (ringN >= RING && ringMin() - level > BREAK_MS) { rebase(given); return }
        if (lag < winMin) winMin = lag
        if (++winN >= window) {
            val out = (winMin - level).let { if (abs(it) > DEADBAND_MS) it else 0.0 }
            // 连着两段都往同一边超出去,才是平常晚的量真的变了(不是这一段碰巧都读得晚)。钟不跟着挪(挪的时候回声消不掉),
            // 只把"平常"改过去:差一个固定的量,滤波器自己吸收
            if (out != 0.0 && prevOut != 0.0 && (out > 0) == (prevOut > 0)) {
                val move = if (out > 0) minOf(out, prevOut) else maxOf(out, prevOut)
                level += move
                drifted += move
                driftMs += move
                prevOut = 0.0
                if (abs(drifted) > DRIFT_MAX_MS) { rebase(given); return }
            } else prevOut = out
            winMin = Double.MAX_VALUE
            winN = 0
        }
    }

    /** 晚了很多的一帧:攒着看,是丢了整帧、断过,还是只是读晚了(那样后面的帧会回到平常,这里攒的就清掉) */
    private fun onLate(lag: Double, given: Double, frameMs: Double) {
        earlyRun = 0
        if (lateN < MAX_RUN) late[lateN++] = lag
        // 只看最后一回"又多晚出半帧以上"之后的那几帧:紧接着又丢了一回的话(晚 100、100、200、200、200),
        // 前面那几帧是上一回的量,拿它们当最早的,后面的就永远"对不上"、白白重新定时刻。
        // 卡了一下以后补读的是一帧比一帧少晚(390、290、190),往回数越来越大,整段都算进来,照样对不上
        var from = lateN - 1
        var runMin = late[from]
        while (from > 0 && late[from - 1] >= runMin - frameMs / 2) { from--; if (late[from] < runMin) runMin = late[from] }
        var agree = 0
        for (i in from until lateN) if (late[i] <= runMin + AGREE_MS) agree++
        val full = lateN >= MAX_RUN
        if (agree < LATE_FRAMES) {
            // 各帧晚的量对不上(一帧比一帧少晚:卡了一下以后在补读):再等等;一直这样就当断过
            if (full) rebase(given)
            return
        }
        val over = runMin - level
        val lost = Math.round(over / frameMs)
        val rest = abs(over - lost * frameMs)
        when {
            lost >= 1 && rest <= SKIP_SLACK_MS -> { next += lost * frameMs; skips++; lateN = 0 }
            // 明摆着不是整帧,或者等够了还是说不准:断过
            rest > CLEAR_MS || full -> rebase(given)
            // 差一点像整帧(这几帧可能都读晚了一点):再看几帧
        }
    }

    private fun ringMin(): Double { var m = Double.MAX_VALUE; for (i in 0 until ringN) if (ring[i] < m) m = ring[i]; return m }

    private fun push(lag: Double) {
        ring[ringAt] = lag
        ringAt = (ringAt + 1) % RING
        if (ringN < RING) ringN++
    }

    private fun rebase(at: Double) {
        anchor(at)
        resyncs++
        rebased = true
    }

    private fun anchor(at: Double) {
        next = at
        level = 0.0
        seen = 0
        ringN = 0; ringAt = 0
        lateN = 0
        earlyRun = 0
        winMin = Double.MAX_VALUE; winN = 0; prevOut = 0.0
        drifted = 0.0
    }

    companion object {
        /** 比平常晚出这么多毫秒才算"晚了很多"(一帧 100 毫秒,丢一帧就晚 100;平常读晚不过几十毫秒) */
        const val LATE_MS = 60.0
        /** 连着这么多帧晚出同一个量才当真 */
        const val LATE_FRAMES = 3
        /** "同一个量":和这几帧里最早的那个差不出这么多 */
        const val AGREE_MS = 10.0
        /** 晚出的量离"整帧数 × 帧长"在这以内:丢的是整帧 */
        const val SKIP_SLACK_MS = 10.0
        /** 离整帧数差出这么多:明摆着不是整帧 */
        const val CLEAR_MS = 25.0
        /** 晚了很多的帧最多攒这么多,还定不下来就当断过 */
        const val MAX_RUN = 8
        /** 看"最早的那一帧"用多少帧(1.5 秒) */
        const val RING = 15
        /** 最近 [RING] 帧里最早的也晚出(或者连着几帧早出)这么多毫秒:断过 */
        const val BREAK_MS = 10.0
        const val EARLY_FRAMES = 3
        /** 整毫秒的时刻自己就有不到 1 毫秒的出入,一段里最早的那一帧也不一定一点没晚:变得比这多才算走开了 */
        const val DEADBAND_MS = 1.0
        /** "平常"攒着改了这么多毫秒就重新定时刻:取参考信号时只多取 40 毫秒([EchoCanceller] 的 leadMs),走开一半就该对回去了 */
        const val DRIFT_MAX_MS = 20.0
    }
}

/**
 * 一句播放的"第几帧 ↔ 什么时刻"。`AudioTrack.getTimestamp` 每次给一对(播到第几帧,在什么时候),
 * 各次之间有零点几毫秒的出入,刚开始播的那几次还可能偏得多些;每次都直接换,参考信号就跟着抖。
 * 所以把各次算出来的"第 0 帧的时刻"取平均(越往后越稳:一句里面播放和麦克风用的是同一个声卡的钟,
 * 对上以后就该不动);离得远的先不信,连着几次都远才当真(断流过)。
 * 一句和下一句各有各的,但平均过以后彼此只差不到一个样本。
 */
class PlayAnchor(private val rate: Int, guessZeroWallMs: Double) {
    /** 第 0 帧从喇叭出来的时刻(毫秒,墙钟) */
    @Volatile var zeroWallMs = guessZeroWallMs; private set
    /** 用过几次时间戳(0 = 还是估的) */
    @Volatile var fixes = 0; private set
    /** 离得远的那几次(彼此对得上的):几次、加起来多少 */
    private var farN = 0
    private var farSum = 0.0

    fun wallOf(frame: Double): Double = zeroWallMs + frame * 1000.0 / rate

    @Synchronized
    fun onTimestamp(framePosition: Long, wallMs: Double) {
        val zero = wallMs - framePosition * 1000.0 / rate
        if (fixes == 0) { zeroWallMs = zero; fixes = 1; farN = 0; farSum = 0.0; return }
        val d = zero - zeroWallMs
        if (abs(d) > JUMP_MS) {
            // 离得远:先不信。连着几次都远、而且彼此对得上(都指着同一个新的时刻),才是真的跳了;
            // 各说各的(一次偏 8 毫秒、一次偏 30)只是几次不准的,不算
            if (farN > 0 && abs(zero - farSum / farN) > JUMP_MS) { farN = 0; farSum = 0.0 }
            farN++
            farSum += zero
            if (farN >= JUMP_RUN) { zeroWallMs = farSum / farN; fixes = farN; farN = 0; farSum = 0.0 }
            return
        }
        farN = 0
        farSum = 0.0
        fixes = minOf(fixes + 1, AVERAGE)
        zeroWallMs += d / fixes
    }

    companion object {
        const val JUMP_MS = 3.0
        const val JUMP_RUN = 3
        /** 平均到这么多次(20 秒)以后,每次只占 1/1000(几乎不动;只占 1/50 的话参考信号一直有三分之一个样本的抖动) */
        const val AVERAGE = 1000
    }
}

/**
 * 墙钟(`currentTimeMillis`)比开机以来的钟(`nanoTime`)多多少毫秒。只量一次:墙钟只有整毫秒,
 * 每次现量,换算出来的时刻就带着最多 1 毫秒的出入。系统时间被改了(差出 20 毫秒)才重量。
 */
object WallOffset {
    @Volatile private var offset = Double.NaN

    fun ms(): Double {
        val now = System.currentTimeMillis() - System.nanoTime() / 1e6
        val o = offset
        if (o.isNaN() || abs(now - o) > 20) { offset = now; return now }
        return o
    }

    /** 开机以来的钟上的一个时刻(纳秒)换成墙钟的毫秒 */
    fun wallOfNanos(nanos: Long): Double = nanos / 1e6 + ms()
}
