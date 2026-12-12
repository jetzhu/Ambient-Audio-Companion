package com.jetzhu.aac.ui.screen

import android.text.format.DateUtils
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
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

    val interim by RecordingController.interim.collectAsState()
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
        while (true) {
            val t = withFrameNanos { it }
            val dt = if (lastT == 0L) 0f else (t - lastT) / 1_000_000_000f
            lastT = t
            val info = listState.layoutInfo
            if (info.totalItemsCount == 0) continue

            val margin = if (translatingLatest) ANCHOR_MARGIN_PX else 0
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
            if (drift > 1f) {
                val step = if (drift == Float.MAX_VALUE) MAX_STEP_PX
                else ((drift / FOLLOW_DRAIN_SEC) * dt.coerceAtMost(0.05f)).coerceAtMost(MAX_STEP_PX).coerceAtMost(drift)
                if (step > 0.5f) listState.scrollBy(step)
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 28.dp),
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
                        is TranscriptRow.Seg -> SegmentRow(row.ts)
                        is TranscriptRow.Aac -> AacRow(row.turn)
                    }
                }
                if (interim.isNotBlank()) {
                    item(key = "__interim__") { InterimRow(interim) }
                }
            }
        }
        if (!follow) {
            FilledTonalButton(
                onClick = { follow = true; scope.launch { listState.scrollToItem(lastIndex()) } },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp),
            ) {
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(4.dp))
                Text(stringResource(R.string.live_jump))
            }
        }
    }
}

/** 自动滚屏:待显示 buffer 在约这么多秒内追上锚点(越大越慢越稳)。 */
private const val FOLLOW_DRAIN_SEC = 0.8f
/** 每帧最大滚动像素(封顶,只防大 buffer 瞬间teleport;正常跟随由 drift/DRAIN 比例控);~30px@60fps ≈ 1800px/s,够快追上不掉屏。 */
private const val MAX_STEP_PX = 30f
/** 翻译模式锚点离视口底留的 margin(px),让灰色实时行(原文)在底部露头。 */
private const val ANCHOR_MARGIN_PX = 64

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
private fun SegmentRow(ts: TranscriptWithTime) {
    var showQwen by remember(ts.id) { mutableStateOf(true) }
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
                color = if (foreignPending) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.onSurface,
            )
            !mode.bilingual -> Text(
                // 仅译文:译出优先;还没译出/译不动时退回原文
                text = translated ?: baseText,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface,
            )
            else -> {  // 双语:原文 + 译文(已是目标语言的段 translated=null,只显原文那一行)
                Text(baseText, style = MaterialTheme.typography.bodyLarge)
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

/** 实时行:在途假设,灰色斜体显示在最底部,定稿后清空。 */
@Composable
private fun InterimRow(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyLarge,
        fontStyle = FontStyle.Italic,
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
