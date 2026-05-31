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
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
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
        if (transcripts.isEmpty()) {
            item {
                Text(
                    text = "还没有转写片段。开始录音 + 后台 Whisper 自动转写。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            items(transcripts, key = { it.id }) { ts ->
                TranscriptItem(ts = ts)
            }
        }
    }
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

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun TranscriptItem(ts: TranscriptWithTime) {
    // Qwen 重转过 → 优先显示 Qwen 文本 + ✨ 标记;长按切回查看 Whisper 原文
    var showQwen by remember(ts.id) { mutableStateOf(true) }
    val hasQwen = !ts.qwenText.isNullOrBlank()
    // 非英文段:实时没转(text 空),等 Qwen 离线原生语言重转 → 显示占位 marker
    val foreignPending = ts.needsQwen == true && !hasQwen
    val displayText = when {
        hasQwen && showQwen -> ts.qwenText!!
        foreignPending -> "🌐 ${ts.language ?: "非英文"} · 待 Qwen 转写"
        else -> ts.text
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = {},
                onLongClick = { if (hasQwen) showQwen = !showQwen },
            ),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant,
        )
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = relativeTime(ts.absoluteStartMs),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.size(8.dp))
                if (!ts.language.isNullOrBlank()) {
                    Text(
                        text = ts.language,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (hasQwen) {
                    Spacer(Modifier.size(8.dp))
                    Text(
                        text = if (showQwen) "✨ Qwen" else "Whisper (长按切回)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = displayText,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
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
