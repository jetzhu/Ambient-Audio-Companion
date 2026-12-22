package com.jetzhu.aac.ui.screen

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.format.DateFormat
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import kotlin.math.roundToInt
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.jetzhu.aac.R
import com.jetzhu.aac.audio.RecordingController
import com.jetzhu.aac.audio.RecordingState
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.TranscriptWithTime
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.stt.TranslationManager
import com.jetzhu.aac.ui.text.ReadingText
import com.jetzhu.aac.ui.text.ReadingTextScope
import com.jetzhu.aac.ui.text.ReadingZoomChip
import com.jetzhu.aac.ui.text.contentPadding
import com.jetzhu.aac.ui.text.currentReadingScale
import com.jetzhu.aac.ui.text.readingPinchZoom
import com.jetzhu.aac.ui.text.rememberReadingAnchor
import com.jetzhu.aac.ui.text.rememberReadingZoom
import com.jetzhu.aac.ui.text.scaledBy
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.time.ZoneId
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * 时间线 tab —— 纯转写流。
 * 录音控制(胶囊)+ 开始录音 FAB + 顶栏语言/菜单都在 [MainScaffold];本屏只管显示转写。
 * 旧上新下、最新贴底、录音时自动跟随、上滑看历史;大时间跳跃(>5min)插时间条,每天开头插日期条。
 * 上滑到顶自动往前装一页(一直能翻到第一句),装的时候屏幕上看着的那几行不动(见 [TimelineWindow]、[TimelineRows])。
 */
@Composable
fun HomeScreen() {
    val context = LocalContext.current
    val state by RecordingController.state.collectAsState()

    val db = remember { AacDatabase.get(context.applicationContext) }
    val scope = rememberCoroutineScope()
    // 时间线装着一段时间窗,往上滑到顶自动往前装,往回翻很远时从最新那头丢(见 TimelinePaging.kt)
    val window = remember {
        TimelineWindow(db.transcriptDao(), scope, TimelinePager(db.transcriptDao(), aacStarts = db.assistantTurnDao()::startsBetween))
    }
    LaunchedEffect(window) {
        window.start()
        window.keepFilled()   // 窗口里的句子全被忘掉时重新装(不返回)
    }
    val slice by window.slice.collectAsState()
    val pageLoading by window.loading.collectAsState()
    val transcripts = slice?.newestFirst ?: emptyList()
    val range = slice?.range ?: TimelineRange.ALL
    val windowLiveLatest by rememberUpdatedState(range.live)

    // AAC 在对话里说的话(CONV-7):从窗口里最老的一句起(没有转写时看最近一天),到窗口的另一头,按时间插进来。
    // 不用 remember(aacFrom) 换新的 Flow:那样换的一瞬间 collectAsState 回到空列表,AAC 的行先消失再出来,
    // 屏幕上正好有一行时列表会跳。这里窗口换了只换查询,新结果到之前一直显示老的
    val dayAgo = remember { System.currentTimeMillis() - 24 * 3600_000L }
    val aacFrom = transcripts.lastOrNull()?.absoluteStartMs ?: dayAgo
    val aacTo = if (range.live) Long.MAX_VALUE else range.highMs
    val aacSpan = remember { MutableStateFlow(aacFrom to aacTo) }
    SideEffect { aacSpan.value = aacFrom to aacTo }
    val aacTurns by remember {
        @OptIn(ExperimentalCoroutinesApi::class)
        aacSpan.flatMapLatest { (from, to) -> db.assistantTurnDao().observeBetween(from, to) }
    }.collectAsState(initial = emptyList())

    // 实时行。不直接 collectAsState:要在同一处认出"前面一截定稿出去了",和显示的文字在同一个快照里一起改
    var live by remember { mutableStateOf(RecordingController.interim.value) }
    var hold by remember { mutableStateOf<LiveHold?>(null) }
    val probe = remember { TimelineProbe() }
    val transcriptsLatest by rememberUpdatedState(transcripts)
    val fx = remember { FollowFx() }
    LaunchedEffect(Unit) {
        var prev = live
        var discards = RecordingController.interimDiscards
        RecordingController.interim.collect { t ->
            // 已经接住(段到了、等着清掉)的影子不再往上接:下一截从头另起,不然会把已出来的段又算进来
            val h = hold?.takeIf { it !== fx.released }
            val cut = LiveText.finalizedPrefix(prev, t)
            if (RecordingController.interimDiscards != discards) {
                // 忘掉一段时作废了在途的话:不是定稿,段不会来,这截话也不该再显示 —— 不留影子,留着的也去掉
                discards = RecordingController.interimDiscards
                hold = null
            } else if (cut != null && cut.isNotBlank() && !windowLiveLatest) {
                // 往回翻着(窗口没到最新):实时行不显示,新定稿的段也不在窗口里 —— 不留影子
                hold = null
            } else if (cut != null && cut.isNotBlank()) {
                // 录音服务已经把这截换走,定稿段还在写库的路上:先留着它(影子),段到了再换。连着定稿两截就接在一起
                val smooth = TimelineSmoothing.enabled
                hold = LiveHold(
                    ghost = LiveText.join(h?.ghost ?: "", cut),
                    afterId = h?.afterId ?: (transcriptsLatest.maxOfOrNull { it.id } ?: 0L),
                    smooth = smooth,
                )
                probe.onFinalizeStart(cut.trim().length, smooth)
            } else if (h != null && LiveText.norm(h.ghost).let { g -> g.isNotEmpty() && LiveText.norm(t).startsWith(g) }) {
                hold = null   // 认错了:新的实时行里本来就有这截,不再另外留
            }
            live = t
            prev = t
        }
    }
    val holdNow = hold
    val heldSegs = remember(holdNow, transcripts) {
        if (holdNow == null) emptyList() else transcripts.filter { it.id > holdNow.afterId }
    }
    // 定稿段到了(字数接得住影子):这一帧起就不显示影子,段和剩下的实时行同时出现 —— 中间不会空一下
    val caught = holdNow != null && LiveText.coveredBy(holdNow.ghost, heldSegs.map { it.text })
    val interim = if (holdNow != null && holdNow.smooth && !caught) LiveText.join(holdNow.ghost, live) else live

    val textMeasurer = rememberTextMeasurer()
    // 字距估计要用屏幕上真在用的字号量(双指缩放 / 设置里调过文字大小以后,时间线的字是放大过的):
    // 宽度和字号一起放大,算出来的 em 不变,实时行的字距(em)在哪个大小都对。
    // 倍数到量的时候(下面的 LaunchedEffect 里)才读:这里读的话每换一档整个时间线页都要重组一遍(捏的时候每档都慢)
    val baseBodyStyle = MaterialTheme.typography.bodyLarge
    val uiDensity = LocalDensity.current
    var freshIds by remember { mutableStateOf(emptySet<Long>()) }
    // 新段第一次组合时就得知道它是"刚定稿的"(颜色从灰起步),所以接住的这一帧直接算进来,不等下面的副作用
    val freshNow = if (caught && holdNow!!.smooth) freshIds + heldSegs.map { it.id } else freshIds
    if (caught) SideEffect {
        // 这一帧提交后立刻(下一帧之前)告诉跟随和量的:段出来了。用 LaunchedEffect 会晚一帧,跟随先按老办法猛追一下
        if (fx.released !== holdNow) {
            fx.released = holdNow
            probe.onRelease(heldSegs.sumOf { it.text.length }, heldSegs.size, heldSegs.map<TranscriptWithTime, Any> { "s${it.id}" }.toSet())
            if (holdNow!!.smooth) fx.settleRequested = true   // 跟随把多出来的高度缓缓滚上去
        }
    }
    LaunchedEffect(holdNow, caught) {
        val h = holdNow ?: return@LaunchedEffect
        if (!caught) {
            // 等太久段也没来(回声过滤丢了、忘掉了、云端还没回):不再留影子
            delay(HOLD_MAX_MS)
            if (hold === h) { probe.onGiveUp(); hold = null }
            return@LaunchedEffect
        }
        // 量一下同一段话定稿前后各占多宽,喂给字距估计(只用宽度和字数)。
        // 只在定稿段和影子字一样时量(本机识别 + 标点模型);云端换了说法、回声剪了字时宽度差不全是标点,不量
        val ghost = h.ghost.trim()
        val cjk = LiveText.isCjk(ghost)
        val bodyStyle = baseBodyStyle.scaledBy(ReadingText.scale)
        val fontPx = with(uiDensity) { bodyStyle.fontSize.toPx() }
        val usedEm = TimelineSmoothing.density.spacingEm(cjk)
        val texts = heldSegs.sortedBy { it.id }.map { it.text }   // transcripts 是新的在前:按说的先后接起来再比
        val sample = if (!LiveText.sameWords(ghost, texts)) null else {
            fun width(s: String) = textMeasurer.measure(s, bodyStyle, softWrap = false, maxLines = 1).size.width.toFloat()
            TimelineSmoothing.density.record(cjk, width(ghost), texts.sumOf { width(it).toDouble() }.toFloat(), ghost.length, fontPx)
        }
        probe.onSample(usedEm, sample)
        if (h.smooth) freshIds = freshIds + heldSegs.map { it.id }   // 颜色动画跑完前一直算"刚定稿"
        if (hold === h) hold = null   // 这期间又定稿了一截(新的影子)就别把它清掉
    }
    LaunchedEffect(freshIds) {
        if (freshIds.isNotEmpty()) { delay(1_500); freshIds = emptySet() }
    }

    val listState = rememberLazyListState()
    // 双指缩放文字(2026-12-22):三页共用一个大小,见 ReadingText / ReadingZoom
    val zoom = rememberReadingZoom(listState, "Timeline")
    // 日期条按手机现在的时区分天,"今天/昨天"按现在的日期(见 rememberTimelineClock:过了午夜、睡了一夜醒来、换了时区都会换)
    val clock by rememberTimelineClock()
    val today = clock.today
    val rows = remember(transcripts, aacTurns, range.fromStart, clock) {
        TimelineRows.build(transcripts, aacTurns, clock.zone, range.fromStart)
    }
    // 往回翻着(窗口没到最新)时不显示实时行:它会接在几天前那一句后面
    val showInterim = interim.isNotBlank() && range.live
    val itemCount = if (rows.isEmpty() && !showInterim) 1 else rows.size + (if (showInterim) 1 else 0)
    fun lastIndex() = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)

    // 首次有内容瞬移到底(从顶部匀速 crawl 到底会很慢)。
    // 窗口空过(句子全被忘掉,窗口重新装了最新一页,见 TimelineWindow.keepFilled)也算"首次":重新瞬移到底,
    // 不然列表停在新一页的最上面,还会马上触发往前装
    var didInitialScroll by remember { mutableStateOf(false) }
    LaunchedEffect(rows.size) {
        if (rows.isEmpty()) didInitialScroll = false
        if (!didInitialScroll && rows.isNotEmpty()) {
            delay(60)
            listState.scrollToItem(lastIndex())
            didInitialScroll = true
        }
    }

    // 锚点按模式选:翻译模式锚定"最新已定稿段"(读译文);否则锚定灰色实时行(读原文生长点)。
    val transEnabled by TranslationManager.enabled.collectAsState()
    val transMode by TranslationManager.mode.collectAsState()
    val translating = transEnabled && transMode.translate
    val anchorKey: String = when {
        translating -> (rows.lastOrNull { it is TranscriptRow.Seg } as? TranscriptRow.Seg)?.key
            ?: if (showInterim) TimelineProbe.INTERIM_KEY else ""
        showInterim -> TimelineProbe.INTERIM_KEY
        else -> rows.lastOrNull()?.key ?: ""
    }
    val anchorKeyLatest by rememberUpdatedState(anchorKey)
    val translatingLatest by rememberUpdatedState(translating)

    // 跟随:每帧让"锚点项的底"对齐视口底(翻译模式留点 margin 让实时行露头)。
    // 自动滚屏速度 = drift(到锚点的待显示距离)/ 目标时间,封顶防飞 —— buffer 多就快点、少就慢点。
    // 高度突变(译文异步插行/实时转固化)只是平滑重对齐锚点,不甩走正在读的行。
    // 用户主动上滑 → 关跟随 + 显示「↓ 回到实时」;滑回底部 → 自动重开。仅录音时跑,不可见自停。
    var follow by remember { mutableStateOf(true) }
    // 用户手动拖动 = 接管 → 关跟随。用拖动交互判定:布局重排(实时转固化/译文异步插行)不会误触。
    // (之前用 firstVisibleItem 位移启发式,重排时被误判成"用户上滑"而错误停掉跟随 → 实时行掉出屏需手动滑。)
    LaunchedEffect(listState) {
        listState.interactionSource.interactions.collect { i ->
            if (i is DragInteraction.Start) follow = false
        }
    }
    // 双指缩放和跟随(S6):捏一下也算用户接管(关跟随,右上角出「回到实时」)——
    // 除非本来就跟着实时、捏的又正是跟随对着的那一行(灰色实时行;翻译模式下是最新定稿的那段;没在说话时是最后一行):
    // 那是在看正在说的话,放开手接着跟。实时行下面露着、捏的却是它上面那句,算接管 —— 不然手一放列表又跳回底下
    // "本来跟着"按第一根手指按下时算:第二根手指到之前,第一根手指可能已经让列表开始拖、把跟随关了
    val zoomFollow = remember { ZoomFollowMemo() }
    zoom.onFirstDown = { zoomFollow.followAtDown = follow }
    zoom.onPinchStart = { key ->
        val live = key == TimelineProbe.INTERIM_KEY || key == anchorKeyLatest
        zoomFollow.keep = zoomFollow.followAtDown && windowLiveLatest && live
        follow = zoomFollow.keep
    }
    zoom.onPinchEnd = { if (zoomFollow.keep && windowLiveLatest) follow = true }
    LaunchedEffect(state) {
        if (state !is RecordingState.Recording) return@LaunchedEffect
        var lastT = 0L
        var lastStep = 0f
        var settling = false
        var settleElapsed = 0f
        var settlePrev = 0f
        while (true) {
            val t = withFrameNanos { it }
            val dt = if (lastT == 0L) 0f else (t - lastT) / 1_000_000_000f
            lastT = t
            val info = listState.layoutInfo
            probe.onFrame(info, lastStep, follow)
            lastStep = 0f
            if (info.totalItemsCount == 0) continue
            // 双指缩放时锚点归缩放管(手指下面那个字不动),跟随这几帧不滚,也不判断"滑回了底部"。
            // 手抬起来后临时垫的空白还在收的那 0.35 秒也不滚:底部留白里还算着空白,按它对齐会滚进空白、再被拉回来
            if (zoom.busy) continue
            if (fx.settleRequested) { fx.settleRequested = false; settling = true; settleElapsed = 0f; settlePrev = 0f }

            // 底部留白(afterContentPadding)也要算进去:不然锚点的底对齐到列表最底边,实时行半截压在录音胶囊的阴影下
            val margin = (if (translatingLatest) ANCHOR_MARGIN_PX else 0) + info.afterContentPadding
            val desired = info.viewportEndOffset - margin
            val anchor = info.visibleItemsInfo.firstOrNull { it.key == anchorKeyLatest }
            val drift: Float = when {
                anchor != null -> (anchor.offset + anchor.size - desired).toFloat()
                (info.visibleItemsInfo.lastOrNull()?.index ?: 0) < info.totalItemsCount - 1 -> Float.MAX_VALUE
                else -> 0f
            }

            if (!follow) {
                // 滑回底部 → 自动重开。往回翻着(窗口没到最新)时窗口的底不是"现在",不算
                if (drift in 0f..1f && windowLiveLatest) follow = true
                else continue
            }
            // 刚定稿的那一下(段比实时行多占的高度):按缓动曲线在 SETTLE_SEC 内滚完 —— 起步和收尾都慢,
            // 不按比例一下猛追;到点一定滚完,所以实时行最多被压住这么一会儿。期间实时行接着长也一起算进去。
            // 时间按每帧最多 50 毫秒走(和下面的比例追赶一样):掉帧时多走几帧,不一步跨一大截
            val settleFrac: Float? = if (!settling) null else {
                settleElapsed += dt.coerceAtMost(0.05f)
                val u = (settleElapsed / SETTLE_SEC).coerceIn(0f, 1f)
                val f = u * u * (3f - 2f * u)
                val frac = if (settlePrev >= 1f) 1f else ((f - settlePrev) / (1f - settlePrev)).coerceIn(0f, 1f)
                settlePrev = f
                if (u >= 1f) settling = false
                frac
            }
            if (drift > 1f) {
                // 锚点已经有一截掉出可见区(新长出一行):快点追上,别让半行压在底下;只是还差一点时照常慢慢滑
                val drain = if (drift > CATCH_UP_PX) CATCH_UP_DRAIN_SEC else FOLLOW_DRAIN_SEC
                val step = when {
                    drift == Float.MAX_VALUE -> MAX_STEP_PX
                    settleFrac != null -> (drift * settleFrac).coerceAtMost(MAX_STEP_PX)
                    else -> ((drift / drain) * dt.coerceAtMost(0.05f)).coerceAtMost(MAX_STEP_PX).coerceAtMost(drift)
                }
                if (step > 0.5f) lastStep = listState.scrollBy(step)
            }
        }
    }

    // ---- 往回翻(2026-12-14)----
    // 窗口从最新那头丢过句子(往回翻得很远)就不再跟着实时:关跟随,右上角出「回到实时」
    LaunchedEffect(range.live) { if (!range.live) follow = false }
    val rowsLatest by rememberUpdatedState(rows)
    val itemCountLatest by rememberUpdatedState(itemCount)
    val sliceLatest by rememberUpdatedState(slice)
    // 列表已经按现在的数据排好了(条数对得上)。新的一页刚到、还没排的那一两帧里,firstVisibleItemIndex 还是老数据的,
    // 拿它判"靠近顶上"会多翻一页
    fun laidOut(): Boolean = listState.layoutInfo.totalItemsCount == itemCountLatest && listState.layoutInfo.visibleItemsInfo.isNotEmpty()
    // 点了「回到实时」、正在换回最新一页并滑到底:这期间列表先停在新数据的开头,不能当成"用户滑到了顶"
    var jumpingLive by remember { mutableStateOf(false) }
    // 没在录音时上面的跟随循环不跑,"滑回底部 → 自动重开"也就没人管:拖一下就一直不跟随,
    // 「回到实时」和顶上的时间(2026-12-15)一直挂着。这里补上:窗口到了最新、滑到了最底、手和惯性都停了 → 重开跟随
    LaunchedEffect(state) {
        if (state is RecordingState.Recording) return@LaunchedEffect
        snapshotFlow {
            !follow && windowLiveLatest && !jumpingLive && !zoom.busy && !listState.isScrollInProgress && laidOut() && !listState.canScrollForward
        }.collect { if (it) follow = true }
    }
    // 一页分几步换(见 TimelinePaging.MAX_STEP_ROWS),每步等列表按新数据排好了再换下一步:
    // Compose 每次只在看着的那一行附近找它的 key,一步挪得太远就找不到了
    val awaitShown: suspend (TimelineRange) -> Unit = remember {
        { r ->
            withTimeoutOrNull(3_000) { snapshotFlow { sliceLatest?.range == r && laidOut() }.first { it } }
            withFrameNanos { }
        }
    }
    // 靠近窗口顶上(还有更早的)→ 往前装一页;窗口没到最新、靠近底下 → 往后装一页。一次只装一页,装完等列表排好再看
    LaunchedEffect(window) {
        while (true) {
            val dir = snapshotFlow {
                val s = sliceLatest
                when {
                    // 双指缩放时不翻页:字号一变屏幕上的行数跟着变,别把这当成"滑到了顶";手抬起来后再看
                    s == null || !didInitialScroll || jumpingLive || zoom.busy || rowsLatest.isEmpty() || !laidOut() -> null
                    !s.range.fromStart && listState.firstVisibleItemIndex < PREFETCH_ROWS -> TimelineWindow.Loading.OLDER
                    !s.range.live && (listState.layoutInfo.visibleItemsInfo.last().index >=
                        listState.layoutInfo.totalItemsCount - 1 - PREFETCH_ROWS) -> TimelineWindow.Loading.NEWER
                    else -> null
                }
            }.filterNotNull().first()
            if (dir == TimelineWindow.Loading.OLDER) window.loadOlder(awaitShown) else window.loadNewer(awaitShown)
            withFrameNanos { }
            withFrameNanos { }
        }
    }
    // 跟着实时、停在最底下,窗口却因为一直在录(或刚从很远处回来)长到 TRIM_AT 句以上:换回最新的一页。
    // 去掉的都是屏幕上面很远的行,分步去掉(每步不超过 MAX_STEP_ROWS 行),看着的最后几行(有固定 key)一点不动 ——
    // 一步去掉几百行时 Compose 找不到 key 会摆到列表最底,翻译模式下实时行故意露在视口下面一截,那样就往上跳了
    LaunchedEffect(window) {
        fun wanted(): Boolean {
            val s = sliceLatest ?: return false
            val info = listState.layoutInfo
            return follow && !zoom.busy && s.range.live && s.newestFirst.size > TimelinePaging.TRIM_AT && laidOut() &&
                info.visibleItemsInfo.last().index >= info.totalItemsCount - 1
        }
        while (true) {
            snapshotFlow { wanted() }.first { it }
            delay(1_000)
            if (wanted()) window.trimToNewest(awaitShown)
            withFrameNanos { }
            withFrameNanos { }
        }
    }
    // 翻页前后屏幕上那一行动了没有(只记像素和句数,给日志)
    val pageProbe = remember { PageProbe() }
    SideEffect { pageProbe.beforeLayout(range, listState.layoutInfo) }
    LaunchedEffect(range) {
        withFrameNanos { }
        withFrameNanos { }
        pageProbe.afterLayout(range, listState.layoutInfo, transcripts.size)
    }

    val todayWord = stringResource(R.string.timeline_today)
    val yesterdayWord = stringResource(R.string.timeline_yesterday)
    val dayPattern = stringResource(R.string.timeline_day_pattern)
    val dayPatternYear = stringResource(R.string.timeline_day_pattern_year)
    val dayLocale = stringResource(R.string.timeline_day_locale)
    val dayLabels = remember(todayWord, yesterdayWord, dayPattern, dayPatternYear, dayLocale) {
        DayLabels(todayWord, yesterdayWord, dayPattern, dayPatternYear, Locale.forLanguageTag(dayLocale))
    }
    // DateFormat 记着建它时的时区和 12/24 小时制:换了时区、改了制式要换一个
    val timeFormat = remember(context, clock) {
        DateFormat.getTimeFormat(context).apply { timeZone = TimeZone.getTimeZone(clock.zone) }
    }

    // ---- 顶上的时间(2026-12-15)----
    // 列表最上面那一行是哪天几点。往回翻着(没跟着实时,右上角有「回到实时」)时一直显示 —— 看历史的整段时间都想知道
    // "这是什么时候说的";回到实时(滑回最底或点了按钮)后再留 TOP_TIME_LINGER_MS 才淡出,别在底部附近来回滑时一闪一闪。
    // 跟着实时、停在最底下时不显示,不挡最新的字
    var topTimeShown by remember { mutableStateOf(false) }
    LaunchedEffect(follow) {
        if (!follow) topTimeShown = true
        else { delay(TOP_TIME_LINGER_MS); topTimeShown = false }
    }
    val showInterimLatest by rememberUpdatedState(showInterim)
    val zoneLatest by rememberUpdatedState(clock.zone)
    val topMemo = remember { TopTimeMemo() }
    // 标签下边沿离列表顶上多少像素(标签量出来的;它盖住的那一截里的行不算"看得见的最上面一行")
    var pillBottomPx by remember { mutableIntStateOf(0) }
    var boxTopPx by remember { mutableIntStateOf(0) }
    // 只看可见的那几行;同一分钟里换了行还是同一个对象,标签不重组。
    // 新的一页刚换上、列表还没按它排好的那一帧(条数对不上,或者那个序号上的 key 不是现在的行),序号还是老数据的:
    // 用上一次的,不闪一下别的时间
    val topTime = remember(listState) {
        derivedStateOf(structuralEqualityPolicy()) {
            val info = listState.layoutInfo
            val items = info.visibleItemsInfo
            if (info.totalItemsCount != itemCountLatest || items.isEmpty()) return@derivedStateOf topMemo.keep()
            val covered = pillBottomPx - boxTopPx
            val k = TimelineTopTime.readableTop(items.size, covered) { items[it].offset + items[it].size - info.viewportStartOffset }
            val item = items[k]
            val rs = rowsLatest
            val interim = showInterimLatest
            val expected: Any? = when {
                item.index < rs.size -> rs[item.index].key
                interim && item.index == rs.size -> TimelineProbe.INTERIM_KEY
                else -> null   // 空列表那一项("还没有转写"):下面 update 给 null
            }
            if (expected != null && item.key != expected) topMemo.keep()
            else topMemo.update(rs, item.index, interim, System.currentTimeMillis(), zoneLatest)
        }
    }
    val pillMemo = remember { PillMemo() }
    // 正在往前/往后装一页的提示(合进顶上的标签里,不另放 —— 列表最上面的行会在装完时挪走,见 TimelineRows.build)
    val loadingText = when (pageLoading) {
        TimelineWindow.Loading.OLDER -> stringResource(R.string.timeline_loading_older)
        TimelineWindow.Loading.NEWER -> stringResource(R.string.timeline_loading_newer)
        else -> null
    }

    Box(modifier = Modifier.fillMaxSize().onGloballyPositioned { boxTopPx = it.positionInRoot().y.roundToInt() }) {
      // 列表里的字按阅读文字大小放大;浮在上面的时间标签、「回到实时」不在里面,不放大
      ReadingTextScope(zoom) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().readingPinchZoom(zoom),
            // 没在录音时右下角有「开始录音」按钮浮在上面:多留出它的高度,最后几行不被它挡住
            // 再加上捏的时候在开头 / 末尾临时垫的空白(平时 0;排版时才读,见 ReadingZoom.startSlackPx)
            contentPadding = zoom.contentPadding(PaddingValues(start = 24.dp, end = 24.dp, top = 12.dp,
                bottom = if (state is RecordingState.Idle || state is RecordingState.Error) 96.dp else 20.dp)),
            verticalArrangement = Arrangement.spacedBy(ReadingText.spacing(8.dp, currentReadingScale())),
        ) {
            if (rows.isEmpty() && !showInterim) {
                item {
                    // 窗口没到第一句却空了:马上会重新装(TimelineWindow.keepFilled),这一下不说"还没有转写"。
                    // 第一页还没查回来(slice 是 null,模拟器上 4600 句时约 1 秒)也不说
                    if (slice != null && range.fromStart) Text(
                        text = stringResource(R.string.home_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(rows, key = { it.key }) { row ->
                    when (row) {
                        is TranscriptRow.Start -> StartRow()
                        is TranscriptRow.DayHeader -> DayHeaderRow(dayLabels.label(row.day, today))
                        is TranscriptRow.Marker -> TimeMarker(timeFormat.format(Date(row.ms)))
                        is TranscriptRow.Seg -> SegmentRow(row.ts, row.key, fresh = row.ts.id in freshNow)
                        is TranscriptRow.Aac -> AacRow(row.turn, row.key)
                    }
                }
                if (showInterim) {
                    item(key = TimelineProbe.INTERIM_KEY) { InterimRow(interim, smooth = TimelineSmoothing.enabled) }
                }
            }
        }
      }
        // 捏的时候顶上中间的百分比(在时间标签和「回到实时」那一排下面,不挡它们)
        ReadingZoomChip(zoom, Modifier.align(Alignment.TopCenter).padding(top = 64.dp))
        // 顶上一排(浮在列表上,不占列表的地方 —— 列表排法不变,翻页时看着的行照样不动):
        // 左边是"现在看的是什么时候"的小标签(往前/往后装一页时前面加个转圈,装页的提示合进来了),右边是「回到实时」。
        // 放在一个 Row 里:标签最多占到按钮左边,字长了截断,两个永远不会叠在一起
        // 标签和按钮上下居中对齐(按钮的触摸区比它画出来的高,顶对齐时两个看着错开);
        // 这一排至少按钮那么高:按钮消失时标签不往上跳一下
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.align(Alignment.TopStart).fillMaxWidth()
                .padding(top = 8.dp, start = 12.dp, end = 12.dp).heightIn(min = 48.dp),
        ) {
            Box(Modifier.weight(1f)) {
                // 正在淡出(两样都不显示了)时保持最后显示的样子(字和转圈),不在淡出的半路换
                val pillVisible = topTimeShown || loadingText != null
                if (pillVisible) {
                    pillMemo.showedTime = topTimeShown
                    pillMemo.loadingText = loadingText
                }
                val showTime = pillMemo.showedTime
                val loadingNow = pillMemo.loadingText
                FadeInOut(visible = pillVisible) {
                    // 只有标签在显示时才读顶上的时间(读了它,滚动时每帧要核一次;跟着实时时不读、不算)
                    val top = if (showTime) topTime.value else null
                    val parts = top?.let { t ->
                        remember(t, today, clock.zone, dayLabels, timeFormat) {
                            val time: (Long) -> String = { ms -> timeFormat.format(Date(ms)) }
                            TimelineTopTime.dayPart(t, clock.zone, today, dayLabels) to TimelineTopTime.timePart(t, time)
                        }
                    }
                    val timeText = parts?.let { (d, t) -> if (t == null) d else "$d $t" }
                    val main = parts?.first ?: loadingNow
                    if (main != null) {
                        val description = buildString {
                            if (timeText != null) append(stringResource(R.string.timeline_top_time_desc, timeText))
                            if (timeText != null && loadingNow != null) append(stringResource(R.string.timeline_top_time_sep))
                            if (loadingNow != null) append(loadingNow)
                        }
                        TopTimePill(
                            day = main,
                            time = parts?.second,
                            loading = loadingNow != null,
                            description = description,
                            modifier = Modifier.onGloballyPositioned { c ->
                                pillBottomPx = (c.positionInRoot().y + c.size.height).roundToInt()
                            },
                        )
                    }
                }
            }
            if (!follow) {
                Spacer(Modifier.width(8.dp))
                FilledTonalButton(
                    onClick = {
                        scope.launch {
                            jumpingLive = true
                            try {
                                // 往回翻着(窗口不到最新)时先换回最新的一页,等它排好再滑到底
                                if (sliceLatest?.range?.live != true) {
                                    window.resetToNewest()
                                    withTimeoutOrNull(3_000) { snapshotFlow { sliceLatest?.range?.live == true && laidOut() }.first { it } }
                                }
                                follow = true
                                listState.scrollToItem(lastIndex())
                                withFrameNanos { }
                            } finally {
                                jumpingLive = false
                            }
                        }
                    },
                    // 放在右上角:不挡底下正在长的实时行和录音胶囊
                ) {
                    Text(stringResource(R.string.live_jump))
                }
            }
        }
    }
}

/**
 * 日期条和时间条用的"现在"(见 [TimelineClock])。重读的时候:界面回到前台(手机睡了一夜醒来)、
 * 日期/时间/时区变了的广播(时区的广播到的时候进程的默认时区可能还没换,过一会儿再读一次)、前台时每 30 秒。
 */
@Composable
private fun rememberTimelineClock(): State<TimelineClock> {
    val context = LocalContext.current
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    val clock = remember { mutableStateOf(readClock(context)) }
    val scope = rememberCoroutineScope()
    DisposableEffect(context, lifecycle) {
        fun refresh() {
            val c = readClock(context)
            if (c != clock.value) clock.value = c
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                refresh()
                scope.launch { delay(2_000); refresh() }
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        val registered = try {
            ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            true
        } catch (e: Exception) {
            Logger.w("Timeline", "收不到日期/时区变了的广播:${e.javaClass.simpleName}")
            false
        }
        // 回到前台时马上读一次;在前台时每 CHECK_MS 再核一次(delay 在深睡时不走,但前台时手机醒着)
        val job = scope.launch {
            lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    refresh()
                    delay(TimelineClock.CHECK_MS)
                }
            }
        }
        onDispose {
            job.cancel()
            if (registered) try { context.unregisterReceiver(receiver) } catch (_: Exception) {}
        }
    }
    return clock
}

private fun readClock(context: Context): TimelineClock =
    TimelineClock.at(System.currentTimeMillis(), ZoneId.systemDefault(), DateFormat.is24HourFormat(context))

/** 回到实时后顶上的时间再留多久才淡出 */
private const val TOP_TIME_LINGER_MS = 1_500L
private const val TOP_TIME_FADE_IN_MS = 150
private const val TOP_TIME_FADE_OUT_MS = 400

/** 淡入淡出(单独一个函数:在 Row 里直接调 AnimatedVisibility 会被认成 RowScope 的那个) */
@Composable
private fun FadeInOut(visible: Boolean, content: @Composable () -> Unit) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(TOP_TIME_FADE_IN_MS)),
        exit = fadeOut(tween(TOP_TIME_FADE_OUT_MS)),
    ) { content() }
}

/** 顶上标签淡出时保持最后的样子(只在组合里读写,不用触发重组) */
private class PillMemo {
    var showedTime = true
    var loadingText: String? = null
}

/**
 * 顶上的小标签:"今天 14:32",装页时前面一个转圈。
 * [day] 是日期那一截(或者只有装页提示时的提示字),[time] 是几点几分:一行放不下时在两截之间折成两行
 * (见 [TimelineTopTime.pillText]),日期和时间都完整;两行还放不下才截断。
 * 不用 Surface:不可点的 Surface 会吃掉落在它上面的触摸,这里要让手指照样能拖动底下的列表。
 * 读屏时整块读一句 [description](不设 liveRegion:滚动时每换一分钟都念一遍太吵)
 */
@Composable
private fun TopTimePill(day: String, time: String?, loading: Boolean, description: String, modifier: Modifier = Modifier) {
    val style = MaterialTheme.typography.labelLarge
    val color = MaterialTheme.colorScheme.onSecondaryContainer
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .clearAndSetSemantics { contentDescription = description }
            .shadow(2.dp, MaterialTheme.shapes.small)
            .background(MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.shapes.small)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        if (loading) {
            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(14.dp))
            Spacer(Modifier.width(8.dp))
        }
        val text = remember(day, time) { TimelineTopTime.pillText(day, time) }
        Text(text, style = style, color = color, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** 离窗口顶(底)还有这么多行时就开始装下一页:一般滑到顶之前新的一页已经到了 */
private const val PREFETCH_ROWS = 40

/**
 * 量翻页时屏幕上看着的那一行动了没有:装之前记下第一个有固定 key 的可见行(句子 / AAC 的话)在哪,
 * 装完排好后再看它在哪。写一行日志,只有句数和像素。
 */
private class PageProbe {
    private var range: TimelineRange? = null
    private var key: Any? = null
    private var offset = 0
    private var fromRange: TimelineRange? = null

    /** 每次组合提交后调用(这时布局还是上一帧的):窗口换了就记下换之前那一行的位置 */
    fun beforeLayout(r: TimelineRange, info: LazyListLayoutInfo) {
        if (r == range) return
        fromRange = range
        range = r
        val a = info.visibleItemsInfo.firstOrNull { (it.key as? String)?.let { k -> k.startsWith("s") || k.startsWith("a") } == true }
        key = a?.key
        offset = a?.offset ?: 0
    }

    fun afterLayout(r: TimelineRange, info: LazyListLayoutInfo, sentences: Int) {
        val k = key ?: return
        if (r != range || fromRange == null) return
        key = null
        val now = info.visibleItemsInfo.firstOrNull { it.key == k }
        val dir = when {
            r.lowMs < fromRange!!.lowMs -> "往前"
            r.highMs > fromRange!!.highMs -> "往后"
            else -> "换窗口"
        }
        Logger.i(
            "Timeline",
            "翻页[$dir]后 $sentences 句;看着的那一行" + (if (now == null) "不在屏幕上了" else "移动了 ${now.offset - offset} px"),
        )
    }
}

/** 自动滚屏:待显示 buffer 在约这么多秒内追上锚点(越大越慢越稳)。 */
private const val FOLLOW_DRAIN_SEC = 0.8f
/** 每帧最大滚动像素(封顶,只防大 buffer 瞬间teleport;正常跟随由 drift/DRAIN 比例控);~30px@60fps ≈ 1800px/s,够快追上不掉屏。 */
private const val MAX_STEP_PX = 30f

/** 锚点掉出可见区超过这么多像素(大约半行)就快追 */
private const val CATCH_UP_PX = 24f
private const val CATCH_UP_DRAIN_SEC = 0.2f
/** 翻译模式锚点离视口底留的 margin(px),让灰色实时行(原文)在底部露头。 */
private const val ANCHOR_MARGIN_PX = 64

/** 定稿时多出来的高度在这么久内缓缓滚完 */
private const val SETTLE_SEC = 0.45f
/**
 * 影子最多留这么久。定稿段一般几十到几百毫秒就到(模拟器很忙时量到过一秒多);云端实时要一两秒。
 * 等不到(回声过滤丢了这句、忘掉了刚才这段)就照老样子去掉 —— 那截话多显示这么一会儿,不要紧
 */
private const val HOLD_MAX_MS = 2_500L
/** 新定稿段从实时行的灰变成正文颜色用的时间 */
private const val FRESH_COLOR_MS = 450

/**
 * 定稿出去、但定稿段还没到的那截实时文字(影子)。
 * @param afterId 认出定稿时库里最大的段 id:之后来的段才算接它的
 * @param smooth 认出时平滑开着没有(关着只量不显示影子,给前后对比)
 */
private class LiveHold(val ghost: String, val afterId: Long, val smooth: Boolean)

/** 双指缩放和跟随(只在手势回调里读写,不用触发重组) */
private class ZoomFollowMemo {
    var followAtDown = true
    /** 这一次捏的是正在跟着的最底下那一行:放开手接着跟 */
    var keep = false
}

/** 界面(定稿段到了)告诉跟随循环:下一帧开始缓动 */
private class FollowFx {
    @Volatile var settleRequested = false
    /** 已经报过"段出来了"的那个影子(接住后到清掉影子之间会组合好几次,只报一次) */
    var released: LiveHold? = null
}

/** AAC 在对话里说的一段:另一种样式,前面写"AAC",不是有人说的话 */
@Composable
private fun AacRow(t: com.jetzhu.aac.data.AssistantTurnEntity, key: Any) {
    val anchor = rememberReadingAnchor(key)
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = stringResource(R.string.timeline_aac_label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.padding(top = 3.dp, end = 8.dp),
        )
        Text(
            text = t.text + if (t.interrupted) " …" else "",
            style = MaterialTheme.typography.bodyLarge,
            fontStyle = androidx.compose.ui.text.font.FontStyle.Italic,
            color = MaterialTheme.colorScheme.tertiary,
            modifier = anchor.modifier,
            onTextLayout = anchor.onTextLayout,
        )
    }
}

/**
 * 时间条:大时间跳跃处(和每天第一句前)显示一行紧凑时间(居中、淡)。
 * 以前写"5 分钟前 / 昨天 09:12";现在有了日期条,这里只写几点几分(跟系统的 12/24 小时制),也不会放久了就不对。
 */
@Composable
private fun TimeMarker(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp),
        textAlign = TextAlign.Center,
    )
}

/** 日期条:一天的开头,两边一条细线,中间"今天 / 昨天 / 12月13日 周六" */
@Composable
private fun DayHeaderRow(label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 2.dp),
    ) {
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 12.dp),
        )
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.outlineVariant)
    }
}

/** 最老的一句前面:前面没有记录了 */
@Composable
private fun StartRow() {
    Text(
        text = stringResource(R.string.timeline_start),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp),
        textAlign = TextAlign.Center,
    )
}

/**
 * 一段已定稿转写:紧凑流式。Qwen 重转过显 ✨ 优先;长按切回原文。
 * 翻译启用时按显示模式:译文(译不出退原文)/ 双行(原文 + 译文)。原文模式与原行为一致。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SegmentRow(ts: TranscriptWithTime, key: Any, fresh: Boolean = false) {
    // 双指缩放按手指下面的字定位:原文一段、译文一段
    val anchor0 = rememberReadingAnchor(key, 0)
    val anchor1 = rememberReadingAnchor(key, 1)
    var showQwen by remember(ts.id) { mutableStateOf(true) }
    // 刚从实时行定稿过来的段:从实时行的灰慢慢变成正文颜色 —— 看起来是"写定了",不是突然换了一行字
    val settle = remember(ts.id) { Animatable(if (fresh) 0f else 1f) }
    LaunchedEffect(ts.id) { if (settle.value < 1f) settle.animateTo(1f, tween(FRESH_COLOR_MS)) }
    val textColor = lerp(MaterialTheme.colorScheme.onSurfaceVariant, MaterialTheme.colorScheme.onSurface, settle.value)
    val hasQwen = !ts.qwenText.isNullOrBlank()
    val foreignPending = ts.needsQwen == true && !hasQwen
    val baseText = when {
        hasQwen && showQwen -> ts.qwenText!!
        // 占位段里有手机自己的转写就显示它;完全没有文字时才显示"待补转"
        foreignPending && ts.text.isBlank() ->
            stringResource(R.string.seg_qwen_pending, ts.language ?: stringResource(R.string.seg_foreign))
        else -> ts.text
    }

    val transEnabled by TranslationManager.enabled.collectAsState()
    val mode by TranslationManager.mode.collectAsState()
    val backend by TranslationManager.backend.collectAsState()
    val needTranslate = transEnabled && !foreignPending && mode.translate
    val srcLang = remember(ts.id, baseText) { ts.language ?: if (hasCjk(baseText)) "zh" else "en" }
    val translated by produceState<String?>(null, ts.id, baseText, mode, backend, transEnabled) {
        val tgt = mode.target
        value = if (needTranslate && tgt != null) TranslationManager.translate(baseText, srcLang, tgt) else null
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = {}, onLongClick = { if (hasQwen) showQwen = !showQwen })
            .padding(vertical = 1.dp),
    ) {
        when {
            !needTranslate -> Text(
                text = if (hasQwen && showQwen) "$baseText ✨" else baseText,
                style = MaterialTheme.typography.bodyLarge,
                color = if (foreignPending) MaterialTheme.colorScheme.onSurfaceVariant else textColor,
                modifier = anchor0.modifier,
                onTextLayout = anchor0.onTextLayout,
            )
            !mode.bilingual -> Text(
                // 仅译文:译出优先;还没译出/译不动时退回原文
                text = translated ?: baseText,
                style = MaterialTheme.typography.bodyLarge,
                color = textColor,
                modifier = anchor0.modifier,
                onTextLayout = anchor0.onTextLayout,
            )
            else -> {  // 双语:原文 + 译文(已是目标语言的段 translated=null,只显原文那一行)
                Text(baseText, style = MaterialTheme.typography.bodyLarge, color = textColor,
                    modifier = anchor0.modifier, onTextLayout = anchor0.onTextLayout)
                if (translated != null) {
                    Text(
                        translated!!,
                        style = MaterialTheme.typography.bodyMedium,
                        fontStyle = FontStyle.Italic,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = anchor1.modifier,
                        onTextLayout = anchor1.onTextLayout,
                    )
                }
            }
        }
    }
}

/** 含中日韩统一表意文字 → 视作中文段(段语言缺失时的兜底判断)。 */
private fun hasCjk(s: String): Boolean = s.any { it.code in 0x4E00..0x9FFF }

/**
 * 实时行:在途假设,灰色显示在最底部,定稿后清空。
 * [smooth] 时和定稿段用同一种字(不斜体),只用颜色区分 —— 定稿时字形不变,只是变深、加上标点;
 * 再按实测的"定稿后会松多少"加一点字距(见 [LiveDensity]),让两者折行差不多,定稿时不跳行。
 */
@Composable
private fun InterimRow(text: String, smooth: Boolean) {
    val anchor = rememberReadingAnchor(TimelineProbe.INTERIM_KEY)
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        fontStyle = if (smooth) null else FontStyle.Italic,
        letterSpacing = if (smooth) TimelineSmoothing.density.spacingEm(LiveText.isCjk(text)).em else TextUnit.Unspecified,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp).then(anchor.modifier),
        onTextLayout = anchor.onTextLayout,
    )
}
