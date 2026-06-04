package com.jetzhu.aac.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Divider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.jetzhu.aac.R
import com.jetzhu.aac.companion.CompanionClient
import com.jetzhu.aac.companion.CompanionConfig
import com.jetzhu.aac.companion.CompanionDiscovery
import com.jetzhu.aac.companion.DiscoveredCompanion
import com.jetzhu.aac.core.AacResult
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch

/**
 * 近端 PC companion 配对对话框(slice 2)。
 * mDNS 发现局域网 companion → 选一台 → 输 PIN → 配对成功回 [onPaired]。
 * 发现不到时可手动填 host:port。
 */
@Composable
fun CompanionPairingDialog(
    pairedId: String?,                 // 已配对那台的实例 id(用于高亮置顶 + 「已配对」标);未配对传 null
    onDismiss: () -> Unit,
    onPaired: (CompanionConfig) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val discovery = remember { CompanionDiscovery(context) }
    val found by discovery.found.collectAsState()

    DisposableEffect(Unit) {
        discovery.start()
        onDispose { discovery.stop() }
    }

    // 选中的目标(来自发现列表或手动输入)
    var targetHost by remember { mutableStateOf("") }
    var targetPort by remember { mutableStateOf("8765") }
    var targetName by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var manual by remember { mutableStateOf(false) }
    var pairing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val picked = targetHost.isNotBlank()

    fun choose(c: DiscoveredCompanion) {
        targetHost = c.host; targetPort = c.port.toString(); targetName = c.name; error = null
    }

    fun doPair() {
        val port = targetPort.toIntOrNull() ?: 8765
        if (targetHost.isBlank() || pin.length < 4) { error = context.getString(R.string.companion_need_pin); return }
        pairing = true; error = null
        scope.launch {
            when (val r = CompanionClient.pair(targetHost.trim(), port, pin.trim())) {
                is AacResult.Success -> { pairing = false; onPaired(r.value) }
                is AacResult.Failure -> { pairing = false; error = r.error.message }
            }
        }
    }

    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = MaterialTheme.shapes.large, tonalElevation = 6.dp) {
            Column(
                Modifier.padding(20.dp).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(stringResource(R.string.companion_pair_title), style = MaterialTheme.typography.titleMedium)

                if (!picked && !manual) {
                    // 发现列表
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.padding(end = 8.dp), strokeWidth = 2.dp)
                        Text(stringResource(R.string.companion_searching), style = MaterialTheme.typography.bodySmall)
                    }
                    Column(Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState())) {
                        // 永远列全部、绝不过滤;已配对那台(按 id)置顶 + 高亮 + 标「已配对」(tiered §5.1)
                        val ordered = found.sortedByDescending { !pairedId.isNullOrBlank() && it.id == pairedId }
                        ordered.forEach { c ->
                            val isPaired = !pairedId.isNullOrBlank() && c.id == pairedId
                            Column(
                                Modifier.fillMaxWidth()
                                    .clickable { choose(c) }
                                    .background(
                                        if (isPaired) MaterialTheme.colorScheme.primaryContainer
                                        else MaterialTheme.colorScheme.surface
                                    )
                                    .padding(horizontal = 8.dp, vertical = 8.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(c.name, style = MaterialTheme.typography.bodyLarge)
                                    if (isPaired) {
                                        Text(
                                            "  ✓ ${stringResource(R.string.companion_paired_badge)}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                                Text(
                                    "${c.host}:${c.port}" + (c.engine?.let { "  ·  $it" } ?: "") +
                                        (c.id?.take(6)?.let { "  ·  #$it" } ?: ""),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Divider()
                        }
                    }
                    TextButton(onClick = { manual = true }) { Text(stringResource(R.string.companion_manual)) }
                } else {
                    // 已选目标 / 手动输入 + PIN
                    if (manual && !picked) {
                        OutlinedTextField(
                            value = targetHost, onValueChange = { targetHost = it },
                            label = { Text(stringResource(R.string.companion_host)) },
                            singleLine = true, modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = targetPort, onValueChange = { targetPort = it },
                            label = { Text(stringResource(R.string.companion_port)) },
                            singleLine = true, modifier = Modifier.fillMaxWidth(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                    } else {
                        Text(
                            "${targetName.ifBlank { targetHost }}  (${targetHost}:${targetPort})",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                    OutlinedTextField(
                        value = pin, onValueChange = { pin = it.filter { ch -> ch.isDigit() }.take(6) },
                        label = { Text(stringResource(R.string.companion_pin)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                    )
                    Text(
                        stringResource(R.string.companion_pin_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                error?.let {
                    Text(it, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                }

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismiss, enabled = !pairing) { Text(stringResource(R.string.cancel)) }
                    if (picked || manual) {
                        Button(onClick = { doPair() }, enabled = !pairing) {
                            Text(
                                if (pairing) stringResource(R.string.companion_pairing)
                                else stringResource(R.string.companion_do_pair)
                            )
                        }
                    }
                }
            }
        }
    }
}
