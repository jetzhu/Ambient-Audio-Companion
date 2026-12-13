package com.jetzhu.aac.ui.screen

import android.text.format.DateUtils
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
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
import com.jetzhu.aac.audio.RecordingController
import com.jetzhu.aac.audio.RecordingState
import com.jetzhu.aac.R
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.TranscriptWithTime
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.stt.TranslationManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 时间线 tab —— 纯转写流。
 * 录音控制(胶囊)+ 开始录音 FAB + 顶栏语言/菜单都在 [MainScaffold];本屏只管显示转写。
 * 旧上新下、最新贴底、录音时自动跟随、上滑看历史;大时间跳跃(>5min)插时间条。
 */
@Composable
fun HomeScreen() {
    val context = LocalContext.current
    val state by RecordingController.state.collectAsState()

    val db = remember { AacDatabase.get(context.applicationContext) }
    val transcripts by db.transcriptDao()
        .observeRecentWithTime()
        .collectAsState(initial = emptyList())

    // AAC 在对话里说的话(CONV-7):从显示的最老一段起(没有转写时看最近一天),按时间插进来
    val aacFrom = transcripts.lastOrNull()?.absoluteStartMs ?: remember { System.currentTimeMillis() - 24 * 3600_000L }
    val aacTurns by remember(aacFrom) { db.assistantTurnDao().observeBetween(aacFrom, Long.MAX_VALUE) }
        .collectAsState(initial = emptyList())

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
    val bodyStyle = MaterialTheme.typography.bodyLarge
    val fontPx = with(LocalDensity.current) { bodyStyle.fontSize.toPx() }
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
    val rows = remember(transcripts, aacTurns) { buildTranscriptRows(transcripts, aacTurns) }
    val scope = rememberCoroutineScope()
    fun lastIndex() = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)

    // 首次有内容瞬移到底(从顶部匀速 crawl 到底会很慢)
    var didInitialScroll by remember { mutableStateOf(false) }
    LaunchedEffect(rows.size) {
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
        translating -> (rows.lastOrNull { it is TranscriptRow.Seg } as? TranscriptRow.Seg)?.let { "s${it.ts.id}" }
            ?: if (interim.isNotBlank()) "__interim__" else ""
        interim.isNotBlank() -> "__interim__"
        else -> when (val r = rows.lastOrNull()) {
            is TranscriptRow.Seg -> "s${r.ts.id}"
            is TranscriptRow.Marker -> "m${r.ms}"
            is TranscriptRow.Aac -> "a${r.turn.id}"
            null -> ""
        }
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
                if (drift in 0f..1f) follow = true   // 滑回底部 → 自动重开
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

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            // 没在录音时右下角有「开始录音」按钮浮在上面:多留出它的高度,最后几行不被它挡住
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 12.dp,
                bottom = if (state is RecordingState.Idle || state is RecordingState.Error) 96.dp else 20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (rows.isEmpty() && interim.isBlank()) {
                item {
                    Text(
                        text = stringResource(R.string.home_empty),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(
                    rows,
                    key = { row ->
                        when (row) {
                            is TranscriptRow.Marker -> "m${row.ms}"
                            is TranscriptRow.Seg -> "s${row.ts.id}"
                            is TranscriptRow.Aac -> "a${row.turn.id}"
                        }
                    },
                ) { row ->
                    when (row) {
                        is TranscriptRow.Marker -> TimeMarker(row.ms)
                        is TranscriptRow.Seg -> SegmentRow(row.ts, fresh = row.ts.id in freshNow)
                        is TranscriptRow.Aac -> AacRow(row.turn)
                    }
                }
                if (interim.isNotBlank()) {
                    item(key = TimelineProbe.INTERIM_KEY) { InterimRow(interim, smooth = TimelineSmoothing.enabled) }
                }
            }
        }
        if (!follow) {
            FilledTonalButton(
                onClick = { follow = true; scope.launch { listState.scrollToItem(lastIndex()) } },
                // 放在右上角:不挡底下正在长的实时行和录音胶囊
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 12.dp),
            ) {
                Text(stringResource(R.string.live_jump))
            }
        }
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

/** 界面(定稿段到了)告诉跟随循环:下一帧开始缓动 */
private class FollowFx {
    @Volatile var settleRequested = false
    /** 已经报过"段出来了"的那个影子(接住后到清掉影子之间会组合好几次,只报一次) */
    var released: LiveHold? = null
}

/** 转写流的显示行:时间条、语音段、AAC 说的话。 */
private sealed interface TranscriptRow {
    data class Marker(val ms: Long) : TranscriptRow
    data class Seg(val ts: TranscriptWithTime) : TranscriptRow
    data class Aac(val turn: com.jetzhu.aac.data.AssistantTurnEntity) : TranscriptRow
}

/** newestFirst(DAO 倒序)+ AAC 的话 → 旧到新的显示行,首段及 >5min 跳跃前插时间条。 */
private fun buildTranscriptRows(
    newestFirst: List<TranscriptWithTime>,
    aac: List<com.jetzhu.aac.data.AssistantTurnEntity> = emptyList(),
): List<TranscriptRow> {
    val timed = ArrayList<Pair<Long, TranscriptRow>>(newestFirst.size + aac.size)
    for (ts in newestFirst.asReversed()) timed += ts.absoluteStartMs to TranscriptRow.Seg(ts)
    for (t in aac) timed += t.startMs to TranscriptRow.Aac(t)
    timed.sortBy { it.first }   // 稳定排序:同一时刻转写在前
    val out = ArrayList<TranscriptRow>(timed.size + 8)
    var prevMs = -1L
    for ((ms, row) in timed) {
        if (prevMs < 0L || ms - prevMs > 5 * 60_000L) out.add(TranscriptRow.Marker(ms))
        out.add(row)
        prevMs = ms
    }
    return out
}

/** AAC 在对话里说的一段:另一种样式,前面写"AAC",不是有人说的话 */
@Composable
private fun AacRow(t: com.jetzhu.aac.data.AssistantTurnEntity) {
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
        )
    }
}

/** 时间条:大时间跳跃处显示一行紧凑时间(居中、淡)。 */
@Composable
private fun TimeMarker(ms: Long) {
    Text(
        text = relativeTime(ms),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 2.dp),
        textAlign = TextAlign.Center,
    )
}

/**
 * 一段已定稿转写:紧凑流式。Qwen 重转过显 ✨ 优先;长按切回原文。
 * 翻译启用时按显示模式:译文(译不出退原文)/ 双行(原文 + 译文)。原文模式与原行为一致。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SegmentRow(ts: TranscriptWithTime, fresh: Boolean = false) {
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
            )
            !mode.bilingual -> Text(
                // 仅译文:译出优先;还没译出/译不动时退回原文
                text = translated ?: baseText,
                style = MaterialTheme.typography.bodyLarge,
                color = textColor,
            )
            else -> {  // 双语:原文 + 译文(已是目标语言的段 translated=null,只显原文那一行)
                Text(baseText, style = MaterialTheme.typography.bodyLarge, color = textColor)
                if (translated != null) {
                    Text(
                        translated!!,
                        style = MaterialTheme.typography.bodyMedium,
                        fontStyle = FontStyle.Italic,
                        color = MaterialTheme.colorScheme.primary,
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
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        fontStyle = if (smooth) null else FontStyle.Italic,
        letterSpacing = if (smooth) TimelineSmoothing.density.spacingEm(LiveText.isCjk(text)).em else TextUnit.Unspecified,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp),
    )
}

/** "5 分钟前" / "今天 15:43" / "昨天 09:12" — 系统本地化 */
private fun relativeTime(epochMs: Long): String {
    return DateUtils.getRelativeDateTimeString(
        null,
        epochMs,
        DateUtils.MINUTE_IN_MILLIS,
        DateUtils.WEEK_IN_MILLIS,
        0,
    ).toString()
}
