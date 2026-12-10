package com.jetzhu.aac.ui.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.sync.SyncRunner
import kotlinx.coroutines.launch

/**
 * 设置 → 我的电脑:认电脑、同步、给电脑多少;「网页访问」一行点进它自己的一页;
 * 局域网 PIN 配对(旧的做法)收在「其他连接方式」里。
 */
@Composable
fun ComputerSettingsPage(onBack: () -> Unit, openWeb: () -> Unit) {
    val context = LocalContext.current
    var hasComputer by remember { mutableStateOf(SyncRunner.codeIdentity(context) != null) }
    LaunchedEffect(Unit) {
        if (!hasComputer) hasComputer = try { SyncRunner.status(context).computer != null } catch (e: Throwable) { false }
    }
    SettingsPageFrame(stringResource(R.string.computer_title), onBack) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            ComputerSettingsSection(showTitle = false)
        }

        Spacer(Modifier.height(8.dp))
        HorizontalDivider()
        Row(
            modifier = Modifier.fillMaxWidth().clickable(enabled = hasComputer, onClick = openWeb).testTag("settings_row_web")
                .padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.web_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    stringResource(if (hasComputer) R.string.web_row_desc else R.string.web_row_need_computer),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (hasComputer) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
        HorizontalDivider()

        SettingsFold(stringResource(R.string.other_connections), tag = "other_connections") {
            LanPairingSection()
        }
    }
}

@Composable
fun WebAccessSettingsPage(onBack: () -> Unit) {
    SettingsPageFrame(stringResource(R.string.web_title), onBack) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            WebAccessSection(showTitle = false)
        }
    }
}

/** 局域网里 PIN 配对的电脑(ADR-018 的做法;现在家里的电脑用设备码认,这里留给 PC 转写之类的老用法) */
@Composable
private fun LanPairingSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cfg by remember { mutableStateOf(ApiKeyStore.getCompanion(context)) }
    var on by remember { mutableStateOf(ApiKeyStore.isCompanionEnabled(context)) }
    var showPair by remember { mutableStateOf(false) }
    var health by remember { mutableStateOf<String?>(null) }

    Text(stringResource(R.string.set_companion), style = MaterialTheme.typography.titleSmall)
    Text(stringResource(R.string.set_companion_desc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val c = cfg
    if (c == null) {
        OutlinedButton(onClick = { showPair = true }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.companion_search_pair)) }
    } else {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(c.name, style = MaterialTheme.typography.bodyMedium)
                Text("${c.host}:${c.port}" + (health?.let { "  ·  $it" } ?: ""), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = on, onCheckedChange = {
                on = it
                ApiKeyStore.setCompanionEnabled(context, it)
                ApiKeyStore.reapplyOfflineForProfile(context)       // 最省/隐私:重新看高质量重转该用哪档
            })
        }
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(modifier = Modifier.weight(1f), onClick = {
                health = context.getString(R.string.companion_checking)
                scope.launch {
                    health = when (val r = com.jetzhu.aac.companion.CompanionClient.health(c)) {
                        is com.jetzhu.aac.core.AacResult.Success -> "${context.getString(R.string.companion_ok)} · ${r.value.engine ?: "?"}"
                        is com.jetzhu.aac.core.AacResult.Failure -> "${context.getString(R.string.companion_unreachable)}: ${r.error.message}"
                    }
                }
            }) { Text(stringResource(R.string.companion_test)) }
            OutlinedButton(modifier = Modifier.weight(1f), onClick = {
                ApiKeyStore.clearCompanion(context); cfg = null; health = null
                ApiKeyStore.reapplyOfflineForProfile(context)
            }) { Text(stringResource(R.string.companion_unpair)) }
        }
        TextButton(onClick = { showPair = true }) { Text(stringResource(R.string.companion_research)) }
    }
    if (showPair) {
        CompanionPairingDialog(
            pairedId = cfg?.id,
            onDismiss = { showPair = false },
            onPaired = { paired ->
                ApiKeyStore.setCompanion(context, paired)
                cfg = paired; on = true; showPair = false
                ApiKeyStore.reapplyOfflineForProfile(context)
            },
        )
    }
}
