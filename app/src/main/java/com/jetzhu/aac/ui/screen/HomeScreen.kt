package com.jetzhu.aac.ui.screen

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.jetzhu.aac.audio.RecordingController
import com.jetzhu.aac.audio.RecordingState
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.TranscriptWithTime
import com.jetzhu.aac.query.ApiKeyStore
import kotlinx.coroutines.delay

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen() {
    val context = LocalContext.current
    val state by RecordingController.state.collectAsState()

    // 转写语言快速切换 — 跟 Settings 屏共享 ApiKeyStore
    var langChoice by remember {
        mutableStateOf(ApiKeyStore.getTranscriptionLanguage(context))
    }

    // 转写时间线
    val db = remember { AacDatabase.get(context.applicationContext) }
    val transcripts by db.transcriptDao()
        .observeRecentWithTime()
        .collectAsState(initial = emptyList())

    // 实时行 + 旧上新下流式显示
    val interim by RecordingController.interim.collectAsState()
    val listState = rememberLazyListState()
    val rows = remember(transcripts) { buildTranscriptRows(transcripts) }
    // 首次有内容时直接跳到底部(最新),符合"新在下"的阅读习惯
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
            delay(60)  // 等新项测量完,totalItemsCount 才是最新
            val info = listState.layoutInfo
            val n = info.totalItemsCount
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            if (n > 0 && lastVisible >= n - 4) listState.animateScrollToItem(n - 1)
        }
    }

    val requiredPerms = remember {
        buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            // 来电监听 — 没授不影响录音,但缺了就没法在通话时自动暂停
            add(Manifest.permission.READ_PHONE_STATE)
        }.toTypedArray()
    }

    var pendingStart by remember { mutableStateOf(false) }
    var permDenied by remember { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        // RECORD_AUDIO 是硬必需,其它(POST_NOTIFICATIONS / READ_PHONE_STATE)缺了仅功能降级
        val criticalGranted = result[Manifest.permission.RECORD_AUDIO] == true
        permDenied = !criticalGranted
        if (criticalGranted && pendingStart) {
            pendingStart = false
            RecordingController.start(context.applicationContext)
        }
    }

    val onStart: () -> Unit = onStart@{
        val missing = requiredPerms.any {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing) {
            pendingStart = true
            permDenied = false
            permLauncher.launch(requiredPerms)
            return@onStart
        }
        RecordingController.start(context.applicationContext)
    }

    val onStop: () -> Unit = {
        RecordingController.stop(context.applicationContext)
    }
    val onPause: () -> Unit = {
        val durationMs = ApiKeyStore.getPauseDurationMs(context)
        RecordingController.pause(context.applicationContext, durationMs)
    }
    val onResume: () -> Unit = {
        RecordingController.resume(context.applicationContext)
    }
    val onReducePause: () -> Unit = {
        val durationMs = ApiKeyStore.getPauseDurationMs(context)
        RecordingController.reducePause(context.applicationContext, durationMs)
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
            item {
                Text(
                    text = "全天候音频助手",
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold
                )
            }
            item {
                Text(
                    text = "v0.1.0 · 玩具版 · 朋友测试 release",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            item { StatusCard(state = state) }
            if (permDenied) {
                item { PermissionWarningCard() }
            }
            item {
                LanguageChipRow(
                    selected = langChoice,
                    onSelect = { lang ->
                        langChoice = lang
                        ApiKeyStore.setTranscriptionLanguage(context, lang)
                    },
                )
            }
            item {
                RecordingButtons(
                    state = state,
                    pauseDurationMs = ApiKeyStore.getPauseDurationMs(context),
                    onStart = onStart,
                    onStop = onStop,
                    onPause = onPause,
                    onResume = onResume,
                    onReducePause = onReducePause,
                )
            }
            item { Spacer(Modifier.height(12.dp)) }
            item { HorizontalDivider() }
            item {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "最近转写",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(Modifier.size(8.dp))
                    Text(
                        text = "(${transcripts.size} 段)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        if (rows.isEmpty() && interim.isBlank()) {
            item {
                Text(
                    text = "还没有转写片段。开始录音 — 边说边出文。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            // 旧 → 新;大时间跳跃(>5min)插时间条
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
            // 实时行(在途假设,灰显,不入库)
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LanguageChipRow(
    selected: ApiKeyStore.TranscriptionLanguage,
    onSelect: (ApiKeyStore.TranscriptionLanguage) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "转写语言:",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (opt in ApiKeyStore.TranscriptionLanguage.entries) {
            FilterChip(
                selected = selected == opt,
                onClick = { onSelect(opt) },
                label = {
                    Text(
                        text = when (opt) {
                            ApiKeyStore.TranscriptionLanguage.CHINESE -> "中"
                            ApiKeyStore.TranscriptionLanguage.ENGLISH -> "英"
                            ApiKeyStore.TranscriptionLanguage.AUTO -> "自动"
                        },
                    )
                },
            )
        }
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
        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
    )
}

/** 一段已定稿转写:紧凑流式,无卡片、无逐句时间戳。Qwen 重转过显 ✨ 并优先显示;长按切回原文。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SegmentRow(ts: TranscriptWithTime) {
    var showQwen by remember(ts.id) { mutableStateOf(true) }
    val hasQwen = !ts.qwenText.isNullOrBlank()
    val foreignPending = ts.needsQwen == true && !hasQwen
    val displayText = when {
        hasQwen && showQwen -> ts.qwenText!!
        foreignPending -> "🌐 ${ts.language ?: "非英文"} · 待 Qwen 转写"
        else -> ts.text
    }
    Text(
        text = if (hasQwen && showQwen) "$displayText ✨" else displayText,
        style = MaterialTheme.typography.bodyLarge,
        color = if (foreignPending) MaterialTheme.colorScheme.onSurfaceVariant
        else MaterialTheme.colorScheme.onSurface,
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = {},
                onLongClick = { if (hasQwen) showQwen = !showQwen },
            )
            .padding(vertical = 1.dp),
    )
}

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

@Composable
private fun StatusCard(state: RecordingState) {
    val elapsedMs by produceState(initialValue = 0L, state) {
        when (state) {
            is RecordingState.Recording -> {
                while (true) {
                    value = System.currentTimeMillis() - state.sessionStartMs
                    delay(500L)
                }
            }
            else -> value = 0L
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = when (state) {
                is RecordingState.Recording -> MaterialTheme.colorScheme.errorContainer
                is RecordingState.Error -> MaterialTheme.colorScheme.errorContainer
                is RecordingState.Paused -> MaterialTheme.colorScheme.tertiaryContainer
                RecordingState.Idle -> MaterialTheme.colorScheme.surfaceVariant
            }
        )
    ) {
        Column(Modifier.padding(20.dp)) {
            when (state) {
                RecordingState.Idle -> {
                    Text("● 未在录音", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "点击下方按钮开始。后台连续录音,每 15 分钟切片加密落盘 + 自动转写。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                is RecordingState.Paused -> {
                    val remainMs by produceState(initialValue = 0L, state) {
                        while (true) {
                            value = (state.resumeAtMs - System.currentTimeMillis()).coerceAtLeast(0)
                            kotlinx.coroutines.delay(500L)
                        }
                    }
                    Text("⏸ 暂停中", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    val resumeAtFmt = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                        .format(java.util.Date(state.resumeAtMs))
                    Text(
                        "$resumeAtFmt 自动恢复(${formatElapsed(remainMs)} 后)· 已完成 ${state.completedSlices} 段",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                is RecordingState.Recording -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            Icons.Default.Mic,
                            contentDescription = null,
                            tint = Color.Red,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(Modifier.size(8.dp))
                        Text(
                            "录音中 · ${formatElapsed(elapsedMs)}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "已完成切片:${state.completedSlices} 段",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
                is RecordingState.Error -> {
                    Text("⚠ 录音出错", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(4.dp))
                    Text(state.message, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

@Composable
private fun PermissionWarningCard() {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(
                "需要麦克风权限和通知权限",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "请到系统设置 → 应用 → AAC → 权限 中开启,然后重新点开始。",
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
private fun RecordingButtons(
    state: RecordingState,
    pauseDurationMs: Long,
    onStart: () -> Unit,
    onStop: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onReducePause: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (state) {
            RecordingState.Idle, is RecordingState.Error -> {
                BigButton(
                    text = "开始录音",
                    icon = Icons.Default.Mic,
                    color = MaterialTheme.colorScheme.primary,
                    onClick = onStart,
                )
            }
            is RecordingState.Recording -> {
                BigButton(
                    text = "停止录音",
                    icon = Icons.Default.Stop,
                    color = MaterialTheme.colorScheme.error,
                    onClick = onStop,
                )
                // 暂停 — 次按钮,outline 风格
                val mins = pauseDurationMs / 60_000
                OutlinedButton(
                    onClick = onPause,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("☕ 暂停 ${mins} 分钟(连点累加)")
                }
            }
            is RecordingState.Paused -> {
                BigButton(
                    text = "立即恢复",
                    icon = Icons.Default.Mic,
                    color = MaterialTheme.colorScheme.primary,
                    onClick = onResume,
                )
                val mins = pauseDurationMs / 60_000
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = onReducePause,
                        modifier = Modifier.weight(1f),
                    ) { Text("−${mins}min") }
                    OutlinedButton(
                        onClick = onPause,
                        modifier = Modifier.weight(1f),
                    ) { Text("+${mins}min") }
                    OutlinedButton(
                        onClick = onStop,
                        modifier = Modifier.weight(1f),
                    ) { Text("停止") }
                }
            }
        }
    }
}

@Composable
private fun BigButton(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    color: androidx.compose.ui.graphics.Color,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        modifier = Modifier
            .fillMaxWidth()
            .height(72.dp),
        colors = ButtonDefaults.buttonColors(containerColor = color),
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(28.dp))
        Spacer(Modifier.size(12.dp))
        Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    }
}

private fun formatElapsed(ms: Long): String {
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s)
    else "%d:%02d".format(m, s)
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
