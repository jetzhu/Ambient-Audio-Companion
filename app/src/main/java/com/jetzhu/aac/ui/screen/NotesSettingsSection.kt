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
import kotlinx.coroutines.launch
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
    // 唤醒词表(CONV-18):开关在「对话」页上;这里只改"识别器会写成的样子",一行一种
    var words by remember { mutableStateOf(ApiKeyStore.getConvHotWords(context)) }
    Text(stringResource(R.string.set_conv_hotwords), style = MaterialTheme.typography.bodyMedium)
    androidx.compose.material3.OutlinedTextField(
        value = words,
        onValueChange = { words = it; ApiKeyStore.setConvHotWords(context, it); com.jetzhu.aac.converse.HotWordWatch.refresh(context) },
        minLines = 3, maxLines = 6,
        modifier = Modifier.fillMaxWidth().testTag("conv_hotwords"),
    )
    Text(stringResource(R.string.set_conv_hotwords_hint), style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
    var soundAlike by remember { mutableStateOf(ApiKeyStore.isConvHotWordSoundAlike(context)) }
    androidx.compose.foundation.layout.Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.set_conv_hotword_sound), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.set_conv_hotword_sound_hint), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        androidx.compose.material3.Switch(
            checked = soundAlike,
            onCheckedChange = { v -> ApiKeyStore.setConvHotWordSoundAlike(context, v); soundAlike = v; com.jetzhu.aac.converse.HotWordWatch.refresh(context) },
            modifier = Modifier.testTag("conv_hotword_sound"),
        )
    }
    Spacer(Modifier.height(10.dp))
    // 念回答(CONV-13):语速、手机上有没有离线语音、来自记录的回答只显示文字
    var rate by remember { mutableStateOf(ApiKeyStore.getConvSpeechRate(context)) }
    Text(stringResource(R.string.set_conv_rate), style = MaterialTheme.typography.bodyMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (r in ApiKeyStore.CONV_RATE_CHOICES) {
            FilterChip(
                selected = rate == r,
                onClick = { ApiKeyStore.setConvSpeechRate(context, r); rate = r },
                label = { Text(stringResource(R.string.set_conv_rate_x, r)) },
            )
        }
    }
    // 从「去系统里装语音」回来时重新看一遍装了哪些语音
    var resumed by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                // 从语音设置回来:引擎全部重连;别的时候回到这一页也重新列连着的引擎的语音(别处装的语音包收不到广播)
                com.jetzhu.aac.converse.SpeechOut.backFromVoiceSettings()
                resumed++
            }
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    var showDiag by remember { mutableStateOf(false) }
    val voices by androidx.compose.runtime.produceState<com.jetzhu.aac.converse.SpeechOut.OfflineVoices?>(null, resumed) { value = com.jetzhu.aac.converse.SpeechOut.offlineVoices(context) }
    voices?.let { v ->
        val zh = v.has("zh")
        val en = v.has("en")
        if (!v.engineOk) {
            Text(stringResource(R.string.set_conv_voice_no_engine), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("conv_voices"))
        } else {
            Text(
                stringResource(R.string.set_conv_voices,
                    stringResource(if (zh) R.string.set_conv_voice_yes else R.string.set_conv_voice_no),
                    stringResource(if (en) R.string.set_conv_voice_yes else R.string.set_conv_voice_no)),
                style = MaterialTheme.typography.bodySmall,
                color = if (zh && en) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                modifier = Modifier.testTag("conv_voices"),
            )
            // 装着的离线语音都有哪些语言(用界面文字的语言写语言名)
            val shown = java.util.Locale.forLanguageTag(stringResource(R.string.ui_locale_tag))
            val engineOf = stringResource(R.string.set_conv_voice_engine_of)
            Text(
                if (v.langs.isEmpty()) stringResource(R.string.set_conv_voice_langs_none)
                else stringResource(R.string.set_conv_voice_langs,
                    v.langs.joinToString(if (shown.language == "zh") "、" else ", ") { l ->
                        val name = java.util.Locale.forLanguageTag(l).getDisplayLanguage(shown).ifBlank { l }
                        // 手机上有几个语音引擎时写明这种语言用的是哪个引擎(中文界面用全角括号)
                        val engine = v.engineOf[l]
                        if (v.engines > 1 && engine != null) engineOf.format(name, engine) else name
                    }),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("conv_voice_langs"),
            )
        }
        // 随时可以去装别的语言
        // 缺中文就指向能装中文的引擎,再是英文
        val missing = if (!zh) "zh" else if (!en) "en" else null
        Row {
            androidx.compose.material3.TextButton(onClick = {
                com.jetzhu.aac.converse.SpeechOut.openVoiceSettings(context, engineMissing = !v.engineOk, lang = missing)
            }, modifier = Modifier.testTag("conv_voice_settings")) { Text(stringResource(R.string.set_conv_voice_settings)) }
            androidx.compose.material3.TextButton(onClick = { showDiag = !showDiag }, modifier = Modifier.testTag("conv_voice_diag")) {
                Text(stringResource(R.string.set_conv_voice_diag))
            }
        }
    }
    // 语音诊断:每个引擎有什么语音、每种语言会选哪个(查新的手机型号用;只有手机型号、引擎、语音的名字,没有文字)。
    // 连不上 adb 的手机靠这个:能选中、能复制、能分享给 jet;「试念」用念回答的同一条路合成一句自带的话,不出声
    if (showDiag) VoiceDiagnosis(context, resumed)
    Spacer(Modifier.height(10.dp))
    var recordsTextOnly by remember { mutableStateOf(ApiKeyStore.isConvRecordsTextOnly(context)) }
    ConvSwitch(R.string.set_conv_records_text_only, R.string.set_conv_records_text_only_hint, recordsTextOnly, "conv_records_text_only") {
        ApiKeyStore.setConvRecordsTextOnly(context, it); recordsTextOnly = it
    }
    Spacer(Modifier.height(10.dp))
    ConvSwitch(R.string.set_conv_start_on_open, R.string.set_conv_start_on_open_hint, startOnOpen, "conv_start_on_open") {
        ApiKeyStore.setConvStartOnOpen(context, it); startOnOpen = it
    }
    Spacer(Modifier.height(10.dp))
    ConvSwitch(R.string.set_conv_locked, R.string.set_conv_locked_hint, lockedChatOnly, "conv_locked_chat_only") {
        ApiKeyStore.setConvLockedChatOnly(context, it); lockedChatOnly = it
    }
    var barge by remember { mutableStateOf(ApiKeyStore.isConvBargeIn(context)) }
    ConvSwitch(R.string.set_conv_barge, R.string.set_conv_barge_hint, barge, "conv_barge_in") {
        ApiKeyStore.setConvBargeIn(context, it); barge = it
    }
    var echo by remember { mutableStateOf(ApiKeyStore.isConvEchoCancel(context)) }
    ConvSwitch(R.string.set_conv_echo, R.string.set_conv_echo_hint, echo, "conv_echo_cancel") {
        ApiKeyStore.setConvEchoCancel(context, it); echo = it
    }
}

/** 语音诊断的文字和按钮(复制、分享、试念) */
@Composable
private fun VoiceDiagnosis(context: android.content.Context, resumed: Int) {
    val lines by androidx.compose.runtime.produceState<List<String>?>(null, resumed) {
        value = com.jetzhu.aac.converse.SpeechOut.diagnose(context, voicesUnder = 60)
    }
    var tests by remember { mutableStateOf<List<String>>(emptyList()) }
    var testing by remember { mutableStateOf(false) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val all = (lines.orEmpty() + tests).joinToString("\n")
    val copied = stringResource(R.string.set_conv_voice_diag_copied)
    androidx.compose.foundation.text.selection.SelectionContainer {
        Text(
            if (lines == null) stringResource(R.string.set_conv_voice_diag_wait) else all,
            style = MaterialTheme.typography.bodySmall.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("conv_voice_diag_text"),
        )
    }
    if (lines == null) return
    Row {
        androidx.compose.material3.TextButton(enabled = !testing, onClick = {
            testing = true
            scope.launch {
                val out = ArrayList<String>()
                for (l in listOf("zh", "en")) out += com.jetzhu.aac.converse.SpeechOut.testRead(context, l)
                tests = out
                testing = false
            }
        }, modifier = Modifier.testTag("conv_voice_diag_test")) {
            Text(stringResource(if (testing) R.string.set_conv_voice_diag_testing else R.string.set_conv_voice_diag_test))
        }
        androidx.compose.material3.TextButton(onClick = {
            val cm = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("AAC voice check", all))
            android.widget.Toast.makeText(context, copied, android.widget.Toast.LENGTH_SHORT).show()
        }, modifier = Modifier.testTag("conv_voice_diag_copy")) { Text(stringResource(R.string.set_conv_voice_diag_copy)) }
        androidx.compose.material3.TextButton(onClick = {
            val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                .putExtra(android.content.Intent.EXTRA_SUBJECT, "AAC voice check")
                .putExtra(android.content.Intent.EXTRA_TEXT, all)
            try { context.startActivity(android.content.Intent.createChooser(send, null).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
            catch (_: Exception) {}
        }, modifier = Modifier.testTag("conv_voice_diag_share")) { Text(stringResource(R.string.set_conv_voice_diag_share)) }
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
