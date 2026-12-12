package com.jetzhu.aac.ui.screen

import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.audio.RecordingController
import com.jetzhu.aac.audio.RecordingState
import kotlinx.coroutines.delay
import kotlin.math.roundToLong

/**
 * 全局录音控制胶囊 —— 贴底部 tab 栏上方,录音/暂停时常驻(兼"录音中"指示器,各 tab 可见)。
 *
 * 三态:
 * - 录音中:一行 `🔴计时 · ☕暂停(入口单位,长按说时长) · ⏹停止`。
 * - 已暂停:A+C 展开 —— 预设 chip(绝对)+ 步进行 + 继续/停止(左右窄高);倒计时右侧 🎤 语音设时长。
 * - 未录音/出错:不显示(由时间线的"开始录音"FAB 顶)。
 *
 * 暂停时长经 [onAdjust](正=延长,负=缩短)与绝对目标换算;[onVoice] 走语音设时长(复用 sherpa)。
 *
 * @param entryUnitMs 录音态点 ☕ 的暂停入口单位(= 设置里的 PauseDuration,默认 1min)
 * @param onStop 组件内已弹确认,回调触发时即用户已确认
 */
@Composable
fun RecordCapsule(
    state: RecordingState,
    entryUnitMs: Long,
    onPauseEntry: () -> Unit,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onAdjust: (deltaMs: Long) -> Unit,
    onVoice: () -> Unit,
) {
    when (state) {
        is RecordingState.Recording -> RecordingCapsule(state, entryUnitMs, onPauseEntry, onVoice, onStop)
        is RecordingState.Paused -> PausedCapsule(state, onResume, onStop, onAdjust, onVoice)
        else -> Unit
    }
}

@Composable
private fun CapsuleSurface(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        shape = RoundedCornerShape(20.dp),
        tonalElevation = 3.dp,
        shadowElevation = 8.dp,
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
            content = content,
        )
    }
}

/** 语音设时长的反馈行(听着/听到/没听清);Idle 时不占位。 */
@Composable
private fun VoiceFeedback() {
    val v by RecordingController.voice.collectAsState()
    val msg = when (val s = v) {
        is RecordingController.VoiceState.Listening -> stringResource(R.string.voice_listening)
        is RecordingController.VoiceState.Heard -> stringResource(R.string.voice_heard, s.text)
        is RecordingController.VoiceState.Failed ->
            if (s.heard.isBlank()) stringResource(R.string.voice_failed)
            else stringResource(R.string.voice_failed_heard, s.heard)
        is RecordingController.VoiceState.Idle -> null
    }
    if (msg != null) {
        Text(
            msg,
            style = MaterialTheme.typography.labelMedium,
            fontStyle = if (v is RecordingController.VoiceState.Listening) FontStyle.Italic else FontStyle.Normal,
            color = if (v is RecordingController.VoiceState.Failed) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.primary,
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RecordingCapsule(
    state: RecordingState.Recording,
    entryUnitMs: Long,
    onPauseEntry: () -> Unit,
    onVoice: () -> Unit,
    onStop: () -> Unit,
) {
    val elapsed by produceState(initialValue = 0L, state) {
        while (true) {
            value = System.currentTimeMillis() - state.sessionStartMs
            delay(500L)
        }
    }
    var confirmStop by remember { mutableStateOf(false) }
    val entryMin = (entryUnitMs / 60_000L).coerceAtLeast(1L)

    CapsuleSurface {
        VoiceFeedback()
        ConversationLine()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.Mic, contentDescription = null, tint = Color.Red, modifier = Modifier.size(18.dp))
            Spacer(Modifier.size(6.dp))
            Text(formatElapsed(elapsed), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.weight(1f))
            // ☕ 暂停:点 = 暂停入口单位;长按 = 语音说时长
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color.Transparent,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.combinedClickable(onClick = onPauseEntry, onLongClick = onVoice),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.cap_pause_min, entryMin.toInt()))
                    Spacer(Modifier.size(6.dp))
                    Icon(
                        Icons.Default.Mic,
                        contentDescription = stringResource(R.string.cap_voice_hint),
                        modifier = Modifier.size(15.dp),
                    )
                }
            }
            Spacer(Modifier.size(8.dp))
            Button(
                onClick = { confirmStop = true },
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            ) {
                Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.size(4.dp))
                Text(stringResource(R.string.cap_stop))
            }
        }
    }
    if (confirmStop) StopConfirmDialog(onConfirm = { confirmStop = false; onStop() }, onDismiss = { confirmStop = false })
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PausedCapsule(
    state: RecordingState.Paused,
    onResume: () -> Unit,
    onStop: () -> Unit,
    onAdjust: (Long) -> Unit,
    onVoice: () -> Unit,
) {
    val remainMs by produceState(initialValue = 0L, state) {
        while (true) {
            value = (state.resumeAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
            delay(500L)
        }
    }
    var confirmStop by remember { mutableStateOf(false) }

    fun remainingNow(): Long = (state.resumeAtMs - System.currentTimeMillis()).coerceAtLeast(0L)
    fun setTo(targetMs: Long) = onAdjust(targetMs - remainingNow())
    fun quarterMs(): Long = (((remainingNow() / 60_000.0) / 4.0).roundToLong().coerceAtLeast(1L)) * 60_000L

    CapsuleSurface {
        VoiceFeedback()
        // 倒计时 + 🎤 语音设时长
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.cap_paused, formatElapsed(remainMs)),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onVoice) {
                Icon(Icons.Default.Mic, contentDescription = stringResource(R.string.cap_voice_btn))
            }
        }
        Spacer(Modifier.size(8.dp))

        // 预设(绝对),8 个自动换行
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            PRESETS.forEach { (mins, label) ->
                AssistChip(onClick = { setTo(mins * 60_000L) }, label = { Text(label) })
            }
        }
        Spacer(Modifier.size(8.dp))

        // 步进:⏪ −¼ | ➖ −1 | [倒计时] | ➕ +1 | ⏩ +¼
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            OutlinedIconButton(onClick = { onAdjust(-quarterMs()) }) {
                Icon(Icons.Default.FastRewind, contentDescription = stringResource(R.string.a11y_minus_quarter))
            }
            OutlinedIconButton(onClick = { onAdjust(-60_000L) }) {
                Icon(Icons.Default.Remove, contentDescription = stringResource(R.string.a11y_minus_one))
            }
            Text(
                formatElapsed(remainMs),
                modifier = Modifier.weight(1f),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
            )
            OutlinedIconButton(onClick = { onAdjust(60_000L) }) {
                Icon(Icons.Default.Add, contentDescription = stringResource(R.string.a11y_plus_one))
            }
            OutlinedIconButton(onClick = { onAdjust(quarterMs()) }) {
                Icon(Icons.Default.FastForward, contentDescription = stringResource(R.string.a11y_plus_quarter))
            }
        }
        Spacer(Modifier.size(12.dp))

        // 继续(左,主色)/ 停止(右,error)—— 窄而高、中间留缝,防误触
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
        ) {
            Button(
                onClick = onResume,
                modifier = Modifier.weight(1f).height(64.dp),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(22.dp))
                    Text(stringResource(R.string.cap_resume), style = MaterialTheme.typography.labelLarge)
                }
            }
            Button(
                onClick = { confirmStop = true },
                modifier = Modifier.weight(1f).height(64.dp),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Default.Stop, contentDescription = null, modifier = Modifier.size(22.dp))
                    Text(stringResource(R.string.cap_stop_full), style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    }
    if (confirmStop) StopConfirmDialog(onConfirm = { confirmStop = false; onStop() }, onDismiss = { confirmStop = false })
}

@Composable
private fun StopConfirmDialog(onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.dlg_stop_title)) },
        text = { Text(stringResource(R.string.dlg_stop_msg)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.dlg_stop_confirm)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.dlg_cancel)) } },
    )
}

/** 暂停预设(分钟 to 显示),绝对设定剩余时长。 */
private val PRESETS = listOf(
    1 to "1m", 5 to "5m", 15 to "15m", 30 to "30m",
    60 to "1h", 120 to "2h", 240 to "4h", 480 to "8h",
)

private fun formatElapsed(ms: Long): String {
    val totalSec = ms / 1000
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}


/** 对话进行中:在哪个页都看得见,带「结束」(CONV-16) */
@Composable
private fun ConversationLine() {
    val st by com.jetzhu.aac.converse.ConversationController.state.collectAsState()
    // 要从收集到的状态判断(读了它,状态变了这里才会重画)
    if (!com.jetzhu.aac.converse.ConversationController.isOnState(st)) return
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp)) {
        Text(
            stringResource(R.string.conv_capsule, conversationStateText(st)),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            modifier = Modifier.weight(1f).testTag("conv_capsule"),
        )
        androidx.compose.material3.TextButton(onClick = { com.jetzhu.aac.converse.ConversationController.stop() }) {
            Text(stringResource(R.string.conv_end))
        }
    }
}
