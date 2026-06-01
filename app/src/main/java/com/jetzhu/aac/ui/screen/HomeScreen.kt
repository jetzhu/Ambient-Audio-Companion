package com.jetzhu.aac.ui.screen

import android.text.format.DateUtils
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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

    val interim by RecordingController.interim.collectAsState()
    val listState = rememberLazyListState()
    val rows = remember(transcripts) { buildTranscriptRows(transcripts) }

    // 首次有内容直接跳到底部(最新)
    var didInitialScroll by remember { mutableStateOf(false) }
    LaunchedEffect(rows.size) {
        if (!didInitialScroll && rows.isNotEmpty()) {
            delay(60)
            val n = listState.layoutInfo.totalItemsCount
            if (n > 0) listState.scrollToItem(n - 1)
            didInitialScroll = true
        }
    }
    // 录音时自动跟随到底部(用户上滑看历史时不打扰)
    LaunchedEffect(rows.size, interim, state) {
        if (state is RecordingState.Recording) {
            delay(60)
            val info = listState.layoutInfo
            val n = info.totalItemsCount
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            if (n > 0 && lastVisible >= n - 4) listState.animateScrollToItem(n - 1)
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 12.dp),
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
                    }
                },
            ) { row ->
                when (row) {
                    is TranscriptRow.Marker -> TimeMarker(row.ms)
                    is TranscriptRow.Seg -> SegmentRow(row.ts)
                }
            }
            if (interim.isNotBlank()) {
                item(key = "__interim__") { InterimRow(interim) }
            }
        }
    }
}

/** 转写流的显示行:时间条 或 语音段。 */
private sealed interface TranscriptRow {
    data class Marker(val ms: Long) : TranscriptRow
    data class Seg(val ts: TranscriptWithTime) : TranscriptRow
}

/** newestFirst(DAO 倒序)→ 旧到新的显示行,首段及 >5min 跳跃前插时间条。 */
private fun buildTranscriptRows(newestFirst: List<TranscriptWithTime>): List<TranscriptRow> {
    val out = ArrayList<TranscriptRow>(newestFirst.size + 8)
    var prevMs = -1L
    for (ts in newestFirst.asReversed()) {
        if (prevMs < 0L || ts.absoluteStartMs - prevMs > 5 * 60_000L) {
            out.add(TranscriptRow.Marker(ts.absoluteStartMs))
        }
        out.add(TranscriptRow.Seg(ts))
        prevMs = ts.absoluteStartMs
    }
    return out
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
        foreignPending -> stringResource(R.string.seg_qwen_pending, ts.language ?: stringResource(R.string.seg_foreign))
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
