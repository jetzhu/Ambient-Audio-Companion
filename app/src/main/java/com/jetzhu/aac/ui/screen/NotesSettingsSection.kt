package com.jetzhu.aac.ui.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.notes.NotesRunner
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.query.LlmRouter

/**
 * 设置页的"笔记"一节:允不允许云端模型写笔记(NOTE-13),以及现在写笔记会用哪几档。
 * 开关改动立即保存(不走设置页底部的"保存")。
 *
 * @param refreshKey 变了就重读一遍设置(选了别的预设之后,开关会回到那个预设的默认值)
 */
@Composable
fun NotesSettingsSection(refreshKey: Any?) {
    val context = LocalContext.current
    var remote by remember { mutableStateOf(true) }
    var askRemote by remember { mutableStateOf(true) }
    var using by remember { mutableStateOf<List<String>>(emptyList()) }
    var blocker by remember { mutableStateOf(NotesRunner.Blocker.NONE) }
    var refresh by remember { mutableIntStateOf(0) }

    LaunchedEffect(refreshKey, refresh) {
        remote = ApiKeyStore.isNotesRemoteAllowed(context)
        askRemote = ApiKeyStore.isAskRemoteAllowed(context)
        using = NotesRunner.chain(context).map { LlmRouter.describe(context, it) }
        blocker = NotesRunner.blocker(context)
    }

    Text(stringResource(R.string.set_notes_title), style = MaterialTheme.typography.titleSmall)
    Text(
        stringResource(R.string.set_notes_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(stringResource(R.string.set_notes_remote), style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(R.string.set_notes_remote_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = remote,
            onCheckedChange = {
                ApiKeyStore.setNotesRemoteAllowed(context, it)
                refresh++
            },
            modifier = Modifier.testTag("notes_remote_switch"),
        )
    }
    Spacer(Modifier.height(4.dp))
    when (blocker) {
        NotesRunner.Blocker.NONE ->
            Text(stringResource(R.string.set_notes_will_use, using.joinToString(" → ")), style = MaterialTheme.typography.bodySmall)
        NotesRunner.Blocker.NO_MODEL ->
            Text(stringResource(R.string.notes_blocker_no_model), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        NotesRunner.Blocker.REMOTE_OFF ->
            Text(stringResource(R.string.notes_blocker_remote_off), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
    }
    Spacer(Modifier.height(12.dp))
    // 提问和对话能不能用云端模型(QA-3a、CONV-9):和写笔记的开关分开
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(stringResource(R.string.set_ask_remote), style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(R.string.set_ask_remote_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = askRemote,
            onCheckedChange = {
                ApiKeyStore.setAskRemoteAllowed(context, it)
                refresh++
            },
            modifier = Modifier.testTag("ask_remote_switch"),
        )
    }
    Spacer(Modifier.height(16.dp))
    ConversationSettings(context)
}

/** 说话对话的设置(CONV-4、CONV-17) */
@Composable
private fun ConversationSettings(context: android.content.Context) {
    var pause by remember { mutableStateOf(ApiKeyStore.getConvPauseMs(context)) }
    var startOnOpen by remember { mutableStateOf(ApiKeyStore.isConvStartOnOpen(context)) }
    var lockedChatOnly by remember { mutableStateOf(ApiKeyStore.isConvLockedChatOnly(context)) }
    Text(stringResource(R.string.set_conv_title), style = MaterialTheme.typography.titleSmall)
    Spacer(Modifier.height(6.dp))
    Text(stringResource(R.string.set_conv_pause), style = MaterialTheme.typography.bodyMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (ms in ApiKeyStore.CONV_PAUSE_CHOICES) {
            FilterChip(
                selected = pause == ms,
                onClick = { ApiKeyStore.setConvPauseMs(context, ms); pause = ms },
                label = { Text(stringResource(R.string.set_conv_pause_sec, ms / 1000.0)) },
            )
        }
    }
    Text(stringResource(R.string.set_conv_pause_hint), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    Spacer(Modifier.height(10.dp))
    ConvSwitch(R.string.set_conv_start_on_open, R.string.set_conv_start_on_open_hint, startOnOpen, "conv_start_on_open") {
        ApiKeyStore.setConvStartOnOpen(context, it); startOnOpen = it
    }
    Spacer(Modifier.height(10.dp))
    ConvSwitch(R.string.set_conv_locked, R.string.set_conv_locked_hint, lockedChatOnly, "conv_locked_chat_only") {
        ApiKeyStore.setConvLockedChatOnly(context, it); lockedChatOnly = it
    }
}

@Composable
private fun ConvSwitch(title: Int, hint: Int, checked: Boolean, tag: String, onChange: (Boolean) -> Unit) {
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(stringResource(title), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onChange, modifier = Modifier.testTag(tag))
    }
}
