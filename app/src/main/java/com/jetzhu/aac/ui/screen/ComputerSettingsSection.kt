package com.jetzhu.aac.ui.screen

import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.link.LinkCodeScan
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.sync.ArchiveLevel
import com.jetzhu.aac.sync.ComputerCheck
import com.jetzhu.aac.sync.NetKind
import com.jetzhu.aac.sync.PairCommand
import com.jetzhu.aac.sync.PhonePairing
import com.jetzhu.aac.sync.SyncRunner
import com.jetzhu.aac.sync.SyncStatus
import com.journeyapps.barcodescanner.ScanContract
import kotlinx.coroutines.launch

/**
 * 设置 →「我的电脑」(2026-12-10):用设备码认下自己的电脑(扫码或粘贴),之后同步和问答都经直连走,不用在同一个局域网里;
 * 同步现状、"用移动数据同步文字"、立即同步(按流量计费的网络上先问一句,说要用多少)。
 *
 * 设备码就是钥匙:输入框默认遮住,扫到的内容不显示、不进日志;认之前先连过去问清楚是哪台电脑、算在谁名下。
 */
@Composable
fun ComputerSettingsSection(showTitle: Boolean = true) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    val small = MaterialTheme.typography.bodySmall
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val err = MaterialTheme.colorScheme.error

    if (showTitle) Text(stringResource(R.string.computer_title), style = MaterialTheme.typography.titleSmall)

    // ---- 认电脑 ----
    var identity by remember { mutableStateOf(SyncRunner.codeIdentity(context)) }
    var editing by remember { mutableStateOf(identity == null) }
    var code by remember { mutableStateOf("") }
    var showCode by remember { mutableStateOf(false) }
    var checking by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    val scanPrompt = stringResource(R.string.computer_scan_prompt)
    // 网页上「让新手机来申请」的门票:申请 → 显示数字 → 等网页上批准 → 拿到设备码再照常认电脑
    var asked by remember { mutableStateOf<PhonePairing.Asked?>(null) }
    var pairJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }

    fun check(candidate: String) {
        if (candidate.isBlank() || checking) return
        val parsed = com.jetzhu.aac.link.LinkCode.parse(candidate.trim())
        if (parsed?.pairTicket == true) {
            checking = true
            problem = null
            pairJob = scope.launch {
                val pairing = PhonePairing(com.jetzhu.aac.sync.LinkTransport(context.applicationContext, parsed))
                var handedOver = false
                try {
                    val a = pairing.ask(PairCommand.phoneName(context).orEmpty().ifBlank { "手机" }, android.os.Build.MODEL.orEmpty())
                    asked = a
                    val deadline = System.currentTimeMillis() + 11 * 60_000L
                    while (System.currentTimeMillis() < deadline) {
                        kotlinx.coroutines.delay(2_000)
                        when (val o = pairing.result(a.requestId)) {
                            is PhonePairing.Outcome.Approved -> {
                                asked = null
                                checking = false
                                code = ""
                                handedOver = true
                                check(o.deviceCode)           // 拿到的是真的设备码:照常认这台电脑
                                return@launch
                            }
                            PhonePairing.Outcome.Rejected -> { problem = context.getString(R.string.pair_rejected); break }
                            PhonePairing.Outcome.Expired -> { problem = context.getString(R.string.pair_expired); break }
                            PhonePairing.Outcome.Waiting -> Unit
                        }
                    }
                    if (problem == null) problem = context.getString(R.string.pair_expired)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    problem = context.getString(R.string.pair_failed, syncResultTextOf(context, (e as? com.jetzhu.aac.sync.SyncError)?.code ?: "error"))
                } finally {
                    if (!handedOver) {
                        asked = null
                        checking = false
                    }
                }
            }
            return
        }
        checking = true
        problem = null
        scope.launch {
            when (val r = SyncRunner.checkComputer(context, candidate)) {
                is ComputerCheck.Ok -> {
                    SyncRunner.saveComputer(context, candidate, r)
                    identity = r.computer to r.person
                    editing = false
                    code = ""
                    refresh++
                    // 认下之后马上交一次(按现在的网络:移动数据上只交忘掉的记号,文字看设置)
                    SyncRunner.runNow(context)
                    refresh++
                }
                is ComputerCheck.OtherComputer -> problem = context.getString(R.string.computer_other, r.current)
                ComputerCheck.NotDeviceCode -> problem = context.getString(R.string.computer_not_device_code)
                is ComputerCheck.Failed -> problem = context.getString(R.string.computer_failed, syncResultTextOf(context, r.code))
            }
            checking = false
        }
    }

    val scanner = androidx.activity.compose.rememberLauncherForActivityResult(ScanContract()) { result ->
        val scanned = result.contents ?: return@rememberLauncherForActivityResult
        val accepted = LinkCodeScan.accept(scanned)
        if (accepted == null) problem = context.getString(R.string.computer_not_device_code) else check(accepted)
    }

    val id = identity
    val showing = asked
    if (showing != null) {
        // 申请发出去了:显示数字,等网页上批准
        Text(stringResource(R.string.pair_asked, showing.computer, showing.person), style = MaterialTheme.typography.bodyMedium)
        Text(stringResource(R.string.pair_number_hint), style = small, color = dim)
        Text(showing.number.chunked(3).joinToString(" "), style = MaterialTheme.typography.displaySmall,
            modifier = Modifier.testTag("pair_number"))
        Text(stringResource(R.string.pair_waiting), style = small, color = dim)
        TextButton(onClick = { pairJob?.cancel(); asked = null; checking = false }) { Text(stringResource(android.R.string.cancel)) }
    } else if (id != null && !editing) {
        Text(stringResource(R.string.computer_ok, id.first, id.second), style = MaterialTheme.typography.bodyMedium)
        Row(Modifier.fillMaxWidth()) {
            TextButton(onClick = { editing = true; problem = null }) { Text(stringResource(R.string.computer_change)) }
            TextButton(onClick = { SyncRunner.removeComputer(context); identity = null; editing = true; refresh++ }) {
                Text(stringResource(R.string.computer_remove))
            }
        }
    } else {
        Text(stringResource(R.string.computer_desc), style = small, color = dim)
        // 第 1 步:电脑上要做的事就写在这里(不用翻手册);命令带上这部手机的名字,能复制、能分享给自己
        val pairCmd = remember { PairCommand.forThisPhone(context) }
        val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
        Text(stringResource(R.string.computer_step1), style = small)
        androidx.compose.foundation.text.selection.SelectionContainer {
            Text(pairCmd, style = MaterialTheme.typography.bodyMedium.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace),
                modifier = Modifier.testTag("computer_pair_cmd"))
        }
        Row {
            TextButton(onClick = {
                clipboard.setText(androidx.compose.ui.text.AnnotatedString(pairCmd))
                android.widget.Toast.makeText(context, R.string.computer_cmd_copied, android.widget.Toast.LENGTH_SHORT).show()
            }, modifier = Modifier.testTag("computer_cmd_copy")) { Text(stringResource(R.string.computer_cmd_copy)) }
            TextButton(onClick = {
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(android.content.Intent.EXTRA_TEXT, pairCmd)
                context.startActivity(android.content.Intent.createChooser(send, null).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
            }, modifier = Modifier.testTag("computer_cmd_share")) { Text(stringResource(R.string.computer_cmd_share)) }
        }
        Text(stringResource(R.string.computer_step2), style = small)
        OutlinedButton(
            onClick = { problem = null; scanner.launch(LinkCodeScan.options(scanPrompt)) },
            enabled = !checking,
            modifier = Modifier.fillMaxWidth().testTag("computer_scan"),
        ) { Text(stringResource(R.string.computer_scan)) }
        Text(stringResource(R.string.computer_step3), style = small, color = dim)
        OutlinedTextField(
            value = code,
            onValueChange = { code = it.trim(); problem = null },
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.computer_paste_label)) },
            singleLine = true,
            visualTransformation = if (showCode) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showCode = !showCode }) {
                    Icon(if (showCode) Icons.Default.VisibilityOff else Icons.Default.Visibility, contentDescription = null)
                }
            },
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedButton(onClick = { check(code) }, enabled = code.isNotBlank() && !checking) {
                Text(stringResource(if (checking) R.string.computer_checking else R.string.computer_check))
            }
            if (id != null) {
                Spacer(Modifier.width(8.dp))
                TextButton(onClick = { editing = false; problem = null; code = "" }) { Text(stringResource(android.R.string.cancel)) }
            }
        }
    }
    problem?.let { Text(it, style = small, color = err) }

    // ---- 同步现状 ----
    val syncing by SyncRunner.running.collectAsState()
    var st by remember { mutableStateOf<SyncStatus?>(null) }
    LaunchedEffect(refresh, syncing) { st = try { SyncRunner.status(context) } catch (e: Throwable) { null } }
    var textOnMobile by remember { mutableStateOf(ApiKeyStore.getSyncTextOnMobile(context)) }
    var confirm by remember { mutableStateOf<SyncStatus?>(null) }

    st?.let { s ->
        Text(
            if (s.computer != null) stringResource(R.string.sync_to, s.computer, s.person.orEmpty()) else stringResource(R.string.sync_none),
            style = small, color = dim,
        )
        if (s.lastAttemptAt > 0) {
            val whenOk = if (s.lastSuccessAt > 0) {
                DateUtils.formatDateTime(context, s.lastSuccessAt, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)
            } else stringResource(R.string.sync_never)
            Text(stringResource(R.string.sync_last, whenOk, syncResultTextOf(context, s.lastResult)), style = small, color = dim)
        }
        s.lastRoute?.let { route ->
            Text(
                stringResource(
                    when (route) {
                        "lan" -> R.string.sync_route_lan
                        "relay" -> R.string.sync_route_relay
                        else -> R.string.sync_route_link
                    },
                ),
                style = small, color = dim,
            )
        }
        if ((s.computer != null || identity != null) && s.level == ArchiveLevel.FULL) {
            Text(stringResource(R.string.sync_pending, s.pendingCaptures, s.pendingAudio, s.pendingNotes), style = small, color = dim)
            if (s.audioHeld && s.pendingAudio > 0) {
                Text(stringResource(R.string.sync_waiting_audio, Formatter.formatShortFileSize(context, s.pendingAudioBytes)), style = small, color = dim)
            }
            if (s.textHeld && s.pendingCaptures + s.pendingNotes > 0 && !s.textOnMobile) {
                Text(stringResource(R.string.sync_waiting_text), style = small, color = dim)
            }
        }
        if (s.net == NetKind.METERED) Text(stringResource(R.string.sync_net_metered), style = small, color = dim)
        when (s.pcKept) {
            true -> s.pcStats?.let { Text(stringResource(R.string.pc_archive_has, it.captures, it.segments, it.notes), style = small, color = dim) }
            false -> Text(stringResource(R.string.pc_archive_none), style = small, color = dim)
            null -> {}
        }
    }

    // ---- 家里共用的电脑(电脑上有不止一个成员时,先看过才交) ----
    st?.takeIf { it.householdNeeded }?.let { s ->
        Text(stringResource(R.string.household_waiting), style = small, color = err)
        Text(stringResource(R.string.household_title), style = MaterialTheme.typography.titleSmall)
        Text(stringResource(R.string.household_body, s.computer.orEmpty(), s.members), style = small)
        OutlinedButton(
            onClick = {
                SyncRunner.setHouseholdAccepted(context)
                refresh++
                scope.launch { SyncRunner.runNow(context); refresh++ }
            },
            modifier = Modifier.fillMaxWidth().testTag("household_accept"),
        ) { Text(stringResource(R.string.household_accept)) }
    }

    // ---- 给电脑多少(HH-12) ----
    if (identity != null || st?.computer != null) {
        var level by remember { mutableStateOf(SyncRunner.archiveLevel(context)) }
        Text(stringResource(R.string.archive_level_title), style = MaterialTheme.typography.bodyMedium)
        for ((value, title, desc) in listOf(
            Triple(ArchiveLevel.FULL, R.string.archive_level_full, R.string.archive_level_full_desc),
            Triple(ArchiveLevel.PROCESSING, R.string.archive_level_processing, R.string.archive_level_processing_desc),
        )) {
            Row(
                Modifier.fillMaxWidth().selectable(selected = level == value, role = Role.RadioButton, onClick = {
                    if (level != value) {
                        level = value
                        SyncRunner.setArchiveLevel(context, value)
                        refresh++
                    }
                }).testTag("archive_level_$value"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = level == value, onClick = null)
                Column(Modifier.weight(1f)) {
                    Text(stringResource(title), style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(desc), style = small, color = dim)
                }
            }
        }
        Text(stringResource(R.string.archive_level_note), style = small, color = dim)
        if (level == ArchiveLevel.PROCESSING) {
            Text(stringResource(R.string.sync_processing), style = small, color = dim)
            Text(stringResource(R.string.archive_level_back), style = small, color = dim)
        }
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.sync_text_mobile), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(R.string.sync_text_mobile_desc), style = small, color = dim)
        }
        Switch(
            checked = textOnMobile,
            onCheckedChange = { on -> textOnMobile = on; ApiKeyStore.setSyncTextOnMobile(context, on); refresh++ },
            modifier = Modifier.testTag("sync_text_mobile"),
        )
    }

    OutlinedButton(
        enabled = !syncing,
        onClick = {
            val s = st
            // 按流量计费的网络上、又没打开"用移动数据同步文字":先说要用多少,问一句
            if (s != null && s.net == NetKind.METERED && !s.textOnMobile && s.pendingCaptures + s.pendingNotes > 0) {
                confirm = s
            } else {
                scope.launch { SyncRunner.runNow(context); refresh++ }
            }
        },
        modifier = Modifier.fillMaxWidth().testTag("settings_sync_now"),
    ) { Text(stringResource(if (syncing) R.string.sync_running else R.string.sync_now)) }

    confirm?.let { s ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(stringResource(R.string.sync_confirm_title)) },
            text = {
                Text(
                    stringResource(
                        R.string.sync_confirm_body,
                        Formatter.formatShortFileSize(context, s.pendingTextBytes),
                        Formatter.formatShortFileSize(context, s.pendingAudioBytes),
                    ),
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirm = null
                    scope.launch { SyncRunner.runNow(context, textOnMobile = true); refresh++ }
                }) { Text(stringResource(R.string.sync_confirm_ok)) }
            },
            dismissButton = {
                TextButton(onClick = {
                    confirm = null
                    // 只交忘掉的记号(很小),文字和音频等 Wi-Fi
                    scope.launch { SyncRunner.runNow(context); refresh++ }
                }) { Text(stringResource(R.string.sync_confirm_wait)) }
            },
        )
    }
}

/** 同步结果码 → 给人看的一句话。 */
internal fun syncResultTextOf(context: android.content.Context, code: String?): String = context.getString(
    when (code) {
        "ok" -> R.string.sync_r_ok
        "no_target" -> R.string.sync_r_no_target
        "no_archive" -> R.string.sync_r_no_archive
        "unauthorized" -> R.string.sync_r_unauthorized
        "unreachable" -> R.string.sync_r_unreachable
        "other_computer" -> R.string.sync_r_other_computer
        "busy" -> R.string.sync_r_busy
        "no_consent" -> R.string.sync_r_no_consent
        "household_consent" -> R.string.sync_r_household_consent
        else -> R.string.sync_r_error
    },
)
