package com.jetzhu.aac.ui.screen

import android.text.format.DateFormat
import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.records.RetentionRunner
import com.jetzhu.aac.records.RetentionStatus
import com.jetzhu.aac.records.TextPruneResult
import java.util.Date
import kotlinx.coroutines.launch

/**
 * 设置页的"存储与清理"一节:音频保留期、文字空间上限、现状和手动清理。
 * 改动立即保存(不走设置页底部的"保存")。清理规则在 records/RetentionManager。
 */
@Composable
fun StorageSettingsSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var audioRetention by remember { mutableStateOf<ApiKeyStore.AudioRetention?>(null) }
    var audioMaxKeep by remember { mutableStateOf<ApiKeyStore.AudioMaxKeep?>(null) }
    var textBudget by remember { mutableStateOf(ApiKeyStore.TextBudget.GB_1) }
    var status by remember { mutableStateOf<RetentionStatus?>(null) }
    var refresh by remember { mutableIntStateOf(0) }
    var confirming by remember { mutableStateOf(false) }
    var running by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var erasing by remember { mutableStateOf(false) }
    var eraseMessage by remember { mutableStateOf<String?>(null) }
    val forgottenCount by remember(context) {
        AacDatabase.get(context.applicationContext).forgetDao().observeCount()
    }.collectAsState(initial = 0)

    LaunchedEffect(refresh, forgottenCount) {
        audioRetention = ApiKeyStore.getAudioRetention(context)
        audioMaxKeep = ApiKeyStore.getAudioMaxKeep(context)
        textBudget = ApiKeyStore.getTextBudget(context)
        status = try {
            RetentionRunner.status(context)
        } catch (e: Throwable) {
            null
        }
    }

    fun size(bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

    Text(stringResource(R.string.retention_title), style = MaterialTheme.typography.titleSmall)
    status?.let { s ->
        Text(
            stringResource(R.string.retention_status_audio, s.audio.count, size(s.audio.bytes)),
            style = MaterialTheme.typography.bodySmall,
        )
        Text(
            stringResource(R.string.retention_status_text, size(s.text.usageBefore), size(s.text.budget)),
            style = MaterialTheme.typography.bodySmall,
        )
    }

    // --- 音频:至少保留多久 ---
    Spacer(Modifier.height(8.dp))
    Text(stringResource(R.string.retention_audio_title), style = MaterialTheme.typography.bodyMedium)
    Text(
        stringResource(
            if (status?.policy?.hasPc == true) R.string.retention_audio_desc_pc else R.string.retention_audio_desc_phone
        ),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    for (opt in ApiKeyStore.AudioRetention.entries) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = audioRetention == opt,
                onClick = {
                    ApiKeyStore.setAudioRetention(context, opt)
                    // "最多"不能比"至少"短:短了就顺手抬到第一个够长的选项
                    val min = opt.days
                    val max = ApiKeyStore.getAudioMaxKeep(context).days
                    if (min != null && max != null && max < min) {
                        ApiKeyStore.AudioMaxKeep.entries.firstOrNull { it.days == null || it.days >= min }
                            ?.let { ApiKeyStore.setAudioMaxKeep(context, it) }
                    }
                    message = null
                    refresh++
                },
            )
            val suffix =
                if (opt == ApiKeyStore.DEFAULT_AUDIO_RETENTION) " " + stringResource(R.string.retention_default_suffix) else ""
            Text(stringResource(opt.labelRes) + suffix, style = MaterialTheme.typography.bodyMedium)
        }
    }

    // --- 音频:最多保留多久("至少"选了永久时没有意义,不显示)---
    val minDays = audioRetention?.days
    if (minDays != null) {
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.retention_audio_max_title), style = MaterialTheme.typography.bodyMedium)
        Text(
            stringResource(
                if (status?.policy?.hasPc == true) {
                    R.string.retention_audio_max_desc_pc
                } else {
                    R.string.retention_audio_max_desc_phone
                }
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (opt in ApiKeyStore.AudioMaxKeep.entries) {
            val allowed = opt.days == null || opt.days >= minDays
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = audioMaxKeep == opt,
                    enabled = allowed,
                    onClick = {
                        ApiKeyStore.setAudioMaxKeep(context, opt)
                        message = null
                        refresh++
                    },
                )
                val suffix =
                    if (opt == ApiKeyStore.AudioMaxKeep.DEFAULT) " " + stringResource(R.string.retention_default_suffix) else ""
                Text(
                    stringResource(opt.labelRes) + suffix,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (allowed) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
    status?.let { s ->
        val p = s.audioPreview
        Column(Modifier.padding(top = 4.dp)) {
            Text(
                if (p.deleted > 0) {
                    stringResource(R.string.retention_preview, p.deleted, size(p.freedBytes))
                } else {
                    stringResource(R.string.retention_preview_none)
                },
                style = MaterialTheme.typography.bodySmall,
            )
            if (p.deletedWithoutPcCopy > 0) {
                Text(
                    stringResource(R.string.retention_preview_unconfirmed, p.deletedWithoutPcCopy),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (p.deletedWithoutText > 0) {
                Text(
                    stringResource(R.string.retention_preview_no_text, p.deletedWithoutText),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (p.waitingForPc > 0) {
                Text(
                    stringResource(R.string.retention_waiting_pc, p.waitingForPc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (p.waitingForTranscript > 0) {
                Text(
                    stringResource(R.string.retention_waiting_transcript, p.waitingForTranscript),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (p.deleted > 0 && System.currentTimeMillis() < s.policy.audioGraceUntilMs) {
                val day = DateFormat.getMediumDateFormat(context).format(Date(s.policy.audioGraceUntilMs))
                Text(
                    stringResource(R.string.retention_grace, day),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        OutlinedButton(
            enabled = p.deleted > 0 && !running,
            onClick = { confirming = true },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(if (running) R.string.retention_running else R.string.retention_run_now))
        }
    }
    message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }

    // --- 文字空间上限 ---
    Spacer(Modifier.height(12.dp))
    Text(stringResource(R.string.retention_text_title), style = MaterialTheme.typography.bodyMedium)
    Text(
        stringResource(R.string.retention_text_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    for (opt in ApiKeyStore.TextBudget.entries) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(
                selected = textBudget == opt,
                onClick = {
                    ApiKeyStore.setTextBudget(context, opt)
                    refresh++
                },
            )
            val suffix =
                if (opt == ApiKeyStore.TextBudget.GB_1) " " + stringResource(R.string.retention_default_suffix) else ""
            Text(stringResource(opt.labelRes) + suffix, style = MaterialTheme.typography.bodyMedium)
        }
    }
    status?.let { s ->
        if (s.text.state == TextPruneResult.State.OVER_BUDGET) {
            val res = when (s.text.blocker) {
                TextPruneResult.Blocker.PHONE_ONLY -> R.string.retention_text_over_phone_only
                null -> null // 能清:下次充电时自动清
                else -> R.string.retention_text_over_blocked
            }
            res?.let {
                Text(
                    stringResource(it),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
        s.textPrunedThroughMs?.let { through ->
            val day = DateFormat.getMediumDateFormat(context).format(Date(through))
            Text(
                stringResource(R.string.retention_pruned_through, day),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }

    // --- 同步到自己的电脑(STO-4):交给了哪台电脑、算谁的、还有多少没交 ---
    Spacer(Modifier.height(16.dp))
    Text(stringResource(R.string.sync_title), style = MaterialTheme.typography.titleSmall)
    val syncing by com.jetzhu.aac.sync.SyncRunner.running.collectAsState()
    var sync by remember { mutableStateOf<com.jetzhu.aac.sync.SyncStatus?>(null) }
    LaunchedEffect(refresh, syncing) {
        sync = try { com.jetzhu.aac.sync.SyncRunner.status(context) } catch (e: Throwable) { null }
    }
    sync?.let { st ->
        val small = MaterialTheme.typography.bodySmall
        val dim = MaterialTheme.colorScheme.onSurfaceVariant
        Text(
            if (st.computer != null) stringResource(R.string.sync_to, st.computer, st.person.orEmpty())
            else stringResource(R.string.sync_none),
            style = small, color = dim,
        )
        if (st.lastAttemptAt > 0) {
            val whenOk = if (st.lastSuccessAt > 0) {
                android.text.format.DateUtils.formatDateTime(
                    context, st.lastSuccessAt,
                    android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME,
                )
            } else stringResource(R.string.sync_never)
            Text(stringResource(R.string.sync_last, whenOk, syncResultText(st.lastResult)), style = small, color = dim)
        }
        if (st.computer != null) {
            Text(stringResource(R.string.sync_pending, st.pendingCaptures, st.pendingAudio, st.pendingNotes), style = small, color = dim)
        }
    }
    OutlinedButton(
        enabled = !syncing,
        onClick = { scope.launch { com.jetzhu.aac.sync.SyncRunner.runNow(context); refresh++ } },
        modifier = Modifier.fillMaxWidth().testTag("settings_sync_now"),
    ) { Text(stringResource(if (syncing) R.string.sync_running else R.string.sync_now)) }

    // --- 删除记录:四种删法各是什么(FGT-3),和其中两种的入口 ---
    Spacer(Modifier.height(16.dp))
    Text(stringResource(R.string.removal_title), style = MaterialTheme.typography.titleSmall)
    Text(
        stringResource(R.string.removal_explain),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Text(
        stringResource(R.string.removal_pc_note),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (forgottenCount > 0) {
        Text(stringResource(R.string.removal_forgotten_count, forgottenCount), style = MaterialTheme.typography.bodySmall)
    }
    OutlinedButton(onClick = { ForgetUi.open() }, modifier = Modifier.fillMaxWidth().testTag("settings_forget")) {
        Text(stringResource(R.string.forget_menu))
    }
    OutlinedButton(onClick = { erasing = true }, modifier = Modifier.fillMaxWidth().testTag("settings_erase")) {
        Text(stringResource(R.string.removal_erase_button), color = MaterialTheme.colorScheme.error)
    }
    eraseMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    if (erasing) {
        EraseDialog(
            onDismiss = { erasing = false },
            onDone = {
                erasing = false
                eraseMessage = it
                refresh++
            },
        )
    }

    // --- 手动清理前确认:删除不可恢复 ---
    val preview = status?.audioPreview
    if (confirming && preview != null) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(R.string.retention_confirm_title)) },
            text = {
                Column {
                    Text(stringResource(R.string.retention_confirm_body, preview.deleted, size(preview.freedBytes)))
                    if (preview.deletedWithoutPcCopy > 0) {
                        Text(
                            stringResource(R.string.retention_confirm_body_unconfirmed, preview.deletedWithoutPcCopy),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (preview.deletedWithoutText > 0) {
                        Text(
                            stringResource(R.string.retention_confirm_body_no_text, preview.deletedWithoutText),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirming = false
                    running = true
                    scope.launch {
                        try {
                            val r = RetentionRunner.runNow(context).audio
                            message = if (r.failed > 0) {
                                context.getString(R.string.retention_done_failed, r.deleted, size(r.freedBytes), r.failed)
                            } else {
                                context.getString(R.string.retention_done, r.deleted, size(r.freedBytes))
                            }
                        } catch (e: Throwable) {
                            message = e.message
                        } finally {
                            running = false
                            refresh++
                        }
                    }
                }) { Text(stringResource(R.string.retention_confirm_ok)) }
            },
            dismissButton = {
                TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

@Composable
private fun syncResultText(code: String?): String = stringResource(
    when (code) {
        "ok" -> R.string.sync_r_ok
        "no_target" -> R.string.sync_r_no_target
        "no_archive" -> R.string.sync_r_no_archive
        "unauthorized" -> R.string.sync_r_unauthorized
        "unreachable" -> R.string.sync_r_unreachable
        "other_computer" -> R.string.sync_r_other_computer
        "busy" -> R.string.sync_r_busy
        "no_consent" -> R.string.sync_r_no_consent
        else -> R.string.sync_r_error
    }
)
