package com.jetzhu.aac.ui.screen

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.link.LinkCode
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.query.ApiKeyStore.LlmProviderId
import com.jetzhu.aac.query.ClaudeProvider
import com.jetzhu.aac.query.GeminiProvider
import com.jetzhu.aac.query.LocalLlmConfig
import com.jetzhu.aac.query.LocalLlmProvider
import com.jetzhu.aac.query.OpenRouterProvider
import com.jetzhu.aac.stt.DashScopeAsrProvider
import com.jetzhu.aac.stt.GeminiAudioProvider
import kotlinx.coroutines.launch

/**
 * 设置 → 模型和服务:自己的模型(两档)、云端模型的 key、用哪个的顺序;云端转写(高质量重转)的 key。
 * 速率限制和云端转写的顺序收在「高级」里。输入框停下半秒就存,离开这一页时没存的马上存。
 */
@Composable
fun ModelsSettingsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val message = remember { PageMessage() }
    var testing by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }
    val onStart = { testing = true; message.show(null, null) }
    val onResult = { ok: Boolean, msg: String -> message.show(ok, msg); testing = false }

    // ---- 读出现在的值(都是同步读) ----
    var apiKey by remember { mutableStateOf(ApiKeyStore.getApiKey(context).orEmpty()) }
    var model by remember { mutableStateOf(ApiKeyStore.getModel(context)) }
    var geminiKey by remember { mutableStateOf(ApiKeyStore.getGeminiKey(context).orEmpty()) }
    var openrouterKey by remember { mutableStateOf(ApiKeyStore.getOpenRouterKey(context).orEmpty()) }
    var openrouterModel by remember { mutableStateOf(ApiKeyStore.getOpenRouterModel(context)) }
    var dashscopeKey by remember { mutableStateOf(ApiKeyStore.getDashScopeKey(context).orEmpty()) }
    val l1 = remember { ApiKeyStore.getLocalLlmDraft(context) }
    var localUrl by remember { mutableStateOf(l1.url) }
    var localMore by remember { mutableStateOf(l1.moreUrls) }
    var localModel by remember { mutableStateOf(l1.model) }
    var localKey by remember { mutableStateOf(l1.apiKey.orEmpty()) }
    var localLink by remember { mutableStateOf(l1.linkCode.orEmpty()) }
    val l2 = remember { ApiKeyStore.getLocalLlmDraft(context, LlmProviderId.LOCAL_2) }
    var local2Url by remember { mutableStateOf(l2.url) }
    var local2More by remember { mutableStateOf(l2.moreUrls) }
    var local2Model by remember { mutableStateOf(l2.model) }
    var local2Key by remember { mutableStateOf(l2.apiKey.orEmpty()) }
    var local2Link by remember { mutableStateOf(l2.linkCode.orEmpty()) }
    var tailscaleWake by remember { mutableStateOf(ApiKeyStore.getTailscaleWake(context)) }
    var llmOrder by remember { mutableStateOf(ApiKeyStore.getLlmOrder(context)) }
    var llmOn by remember { mutableStateOf(LlmProviderId.entries.associateWith { ApiKeyStore.isLlmEnabled(context, it) }) }
    var sttOrder by remember { mutableStateOf(ApiKeyStore.getCloudSttOrder(context)) }
    var sttOn by remember {
        mutableStateOf(ApiKeyStore.CloudSttProviderId.entries.associateWith { ApiKeyStore.isCloudSttEnabled(context, it) })
    }
    val rpmKeys = listOf("claude", "gemini", "openrouter", "dashscope")
    var rpm by remember { mutableStateOf(rpmKeys.associateWith { k -> ApiKeyStore.getRpm(context, k).let { if (it > 0) it.toString() else "" } }) }

    // ---- 改了就存 ----
    AutoSave(apiKey) { ApiKeyStore.setApiKey(context, apiKey) }
    AutoSave(geminiKey) { ApiKeyStore.setGeminiKey(context, geminiKey) }
    AutoSave(openrouterKey) { ApiKeyStore.setOpenRouterKey(context, openrouterKey) }
    AutoSave(openrouterModel) { ApiKeyStore.setOpenRouterModel(context, openrouterModel) }
    AutoSave(dashscopeKey) { ApiKeyStore.setDashScopeKey(context, dashscopeKey) }
    AutoSave(localUrl, localMore, localModel, localKey, localLink) {
        ApiKeyStore.setLocalLlm(context, localUrl, localModel, localKey, moreUrls = localMore, linkCode = localLink)
    }
    AutoSave(local2Url, local2More, local2Model, local2Key, local2Link) {
        ApiKeyStore.setLocalLlm(context, local2Url, local2Model, local2Key, LlmProviderId.LOCAL_2, local2More, local2Link)
    }
    AutoSave(rpm) { rpmKeys.forEach { k -> ApiKeyStore.setRpm(context, k, rpm[k]?.trim()?.toIntOrNull() ?: 0) } }

    val testOwnModel = { url: String, more: List<String>, modelName: String, key: String, link: String ->
        // 和真正调用走同一条路:先看哪个地址连得上;都不通时试直连;在 Tailscale 里且没连着时再请它连接
        val cfg = LocalLlmConfig(url, modelName, key.ifBlank { null }, more, link.ifBlank { null })
        val p = LocalLlmProvider.from(context, cfg, interactive = true, wakeTailscale = tailscaleWake)
        if (p == null) {
            message.show(false, context.getString(R.string.set_local_llm_need))
        } else {
            testProviderConnectivity(scope, p, context, onStart = onStart, onResult = { ok, msg ->
                val paths = cfg.addresses.size + if (LinkCode.parse(cfg.linkCode) != null) 1 else 0
                val used = when {
                    p.usedRelay -> context.getString(R.string.set_local_llm_used_relay)
                    p.usedLink -> context.getString(R.string.set_local_llm_used_link)
                    else -> p.usedAddress
                }?.takeIf { ok && paths > 1 }
                onResult(ok, if (used != null) context.getString(R.string.set_local_llm_used, msg, used) else msg)
                // 设备码:再问一句前门"我是谁",写明连到了哪台电脑、算在谁名下
                val code = LinkCode.parse(cfg.linkCode)
                if (ok && code?.version == 2) {
                    scope.launch {
                        val who = com.jetzhu.aac.query.Whoami.overLink(context, code)
                        message.show(true, (message.text ?: "") + "\n" + if (who != null)
                            context.getString(R.string.set_local_llm_whoami, who.computer, who.person)
                        else context.getString(R.string.set_local_llm_whoami_unknown))
                    }
                }
            })
        }
    }
    val testLabel = { what: String -> if (testing) context.getString(R.string.set_testing) else "${context.getString(R.string.set_test)} · $what" }

    SettingsPageFrame(stringResource(R.string.grp_models), onBack, message) {
        Text(stringResource(R.string.set_intro), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        // ================= 自己的模型 =================
        SettingsHeading(stringResource(R.string.set_local_llm), stringResource(R.string.set_local_llm_desc))
        OwnModelFields(
            url = localUrl, onUrl = { localUrl = it }, moreUrls = localMore, onMoreUrls = { localMore = it },
            model = localModel, onModel = { localModel = it }, key = localKey, onKey = { localKey = it },
            link = localLink, onLink = { localLink = it },
        )
        OutlinedButton(enabled = !testing, onClick = { testOwnModel(localUrl, localMore, localModel, localKey, localLink) },
            modifier = Modifier.fillMaxWidth()) { Text(testLabel(stringResource(R.string.llm_local))) }

        SettingsHeading(stringResource(R.string.set_local_llm_2), stringResource(R.string.set_local_llm_2_desc))
        OwnModelFields(
            url = local2Url, onUrl = { local2Url = it }, moreUrls = local2More, onMoreUrls = { local2More = it },
            model = local2Model, onModel = { local2Model = it }, key = local2Key, onKey = { local2Key = it },
            link = local2Link, onLink = { local2Link = it },
        )
        OutlinedButton(enabled = !testing, onClick = { testOwnModel(local2Url, local2More, local2Model, local2Key, local2Link) },
            modifier = Modifier.fillMaxWidth()) { Text(testLabel(stringResource(R.string.llm_local_2))) }
        SettingsSwitchRow(stringResource(R.string.set_tailscale_wake), stringResource(R.string.set_tailscale_wake_hint), tailscaleWake, {
            tailscaleWake = it; ApiKeyStore.setTailscaleWake(context, it)
        })

        // ================= 云端模型 =================
        SettingsHeading(stringResource(R.string.set_cloud_llm), stringResource(R.string.set_cloud_llm_desc))
        SecretField(stringResource(R.string.set_api_key), apiKey, { apiKey = it }, "sk-ant-…")
        var dropdown by remember { mutableStateOf(false) }
        Text(stringResource(R.string.set_model), style = MaterialTheme.typography.labelMedium)
        Box(Modifier.fillMaxWidth()) {
            OutlinedButton(onClick = { dropdown = true }, modifier = Modifier.fillMaxWidth()) {
                Text(model, modifier = Modifier.weight(1f))
                Icon(Icons.Default.ArrowDropDown, contentDescription = null)
            }
            DropdownMenu(expanded = dropdown, onDismissRequest = { dropdown = false }) {
                ClaudeProvider.AVAILABLE_MODELS.forEach { m ->
                    DropdownMenuItem(text = { Text(m) }, onClick = { model = m; ApiKeyStore.setModel(context, m); dropdown = false })
                }
            }
        }
        OutlinedButton(enabled = !testing, modifier = Modifier.fillMaxWidth(), onClick = {
            if (apiKey.isBlank()) message.show(false, context.getString(R.string.set_need_key))
            else testProviderConnectivity(scope, ClaudeProvider(apiKey.trim(), model), context, onStart, onResult)
        }) { Text(testLabel("Claude")) }

        SecretField(stringResource(R.string.set_gemini_key), geminiKey, { geminiKey = it }, "AIza…")
        OutlinedButton(enabled = !testing, modifier = Modifier.fillMaxWidth(), onClick = {
            if (geminiKey.isBlank()) message.show(false, context.getString(R.string.set_need_key))
            else testProviderConnectivity(scope, GeminiProvider(geminiKey.trim()), context, onStart, onResult)
        }) { Text(testLabel("Gemini")) }

        SecretField(stringResource(R.string.set_openrouter_key), openrouterKey, { openrouterKey = it }, "sk-or-…")
        OutlinedTextField(
            value = openrouterModel, onValueChange = { openrouterModel = it }, modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.set_openrouter_model)) }, placeholder = { Text(OpenRouterProvider.DEFAULT_MODEL) },
            singleLine = true, supportingText = { Text(stringResource(R.string.set_openrouter_model_hint), style = MaterialTheme.typography.labelSmall) },
        )
        OutlinedButton(enabled = !testing, modifier = Modifier.fillMaxWidth(), onClick = {
            if (openrouterKey.isBlank()) message.show(false, context.getString(R.string.set_need_key))
            else testProviderConnectivity(scope, OpenRouterProvider(openrouterKey.trim(), openrouterModel.trim().ifBlank { OpenRouterProvider.DEFAULT_MODEL }),
                context, onStart, onResult)
        }) { Text(testLabel("OpenRouter")) }

        // ================= 用哪个的顺序 =================
        SettingsHeading(stringResource(R.string.set_fallback_order))
        val ready = mapOf(
            LlmProviderId.CLAUDE to apiKey.isNotBlank(),
            LlmProviderId.GEMINI to geminiKey.isNotBlank(),
            LlmProviderId.OPENROUTER to openrouterKey.isNotBlank(),
            LlmProviderId.LOCAL to ownModelReady(localUrl, localMore, localModel, localLink),
            LlmProviderId.LOCAL_2 to ownModelReady(local2Url, local2More, local2Model, local2Link),
        )
        OrderList(
            order = llmOrder, label = { stringResource(it.labelRes) },
            missing = { id -> if (ready[id] == true) null else stringResource(if (id.isOwnModel) R.string.set_local_llm_not_set else R.string.set_no_key_dim) },
            on = { llmOn[it] == true },
            onMove = { llmOrder = it; ApiKeyStore.setLlmOrder(context, it) },
            onToggle = { id, v -> llmOn = llmOn + (id to v); ApiKeyStore.setLlmEnabled(context, id, v) },
        )

        // ================= 云端转写 =================
        SettingsHeading(stringResource(R.string.set_cloud_stt), stringResource(R.string.set_cloud_stt_desc))
        Text(stringResource(R.string.set_gemini_reuse_note), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        SecretField(stringResource(R.string.set_dashscope_key), dashscopeKey, { dashscopeKey = it }, "sk-…")
        Text(stringResource(R.string.set_dashscope_warn), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
        OutlinedButton(enabled = !testing, modifier = Modifier.fillMaxWidth(), onClick = {
            if (dashscopeKey.isBlank()) message.show(false, context.getString(R.string.set_need_key))
            else testCloudSttConnectivity(scope, DashScopeAsrProvider(dashscopeKey.trim()), context, onStart, onResult)
        }) { Text(testLabel("DashScope")) }
        OutlinedButton(enabled = !testing, modifier = Modifier.fillMaxWidth(), onClick = {
            if (geminiKey.isBlank()) message.show(false, context.getString(R.string.set_need_key))
            else testCloudSttConnectivity(scope, GeminiAudioProvider(geminiKey.trim()), context, onStart, onResult)
        }) { Text(testLabel("Gemini-audio")) }

        // ================= 高级 =================
        Spacer(Modifier.height(8.dp))
        SettingsFold(stringResource(R.string.set_advanced), tag = "models_advanced") {
            Text(stringResource(R.string.set_cloud_stt_order), style = MaterialTheme.typography.titleSmall)
            val sttReady = mapOf(
                ApiKeyStore.CloudSttProviderId.GEMINI to geminiKey.isNotBlank(),
                ApiKeyStore.CloudSttProviderId.DASHSCOPE to dashscopeKey.isNotBlank(),
            )
            OrderList(
                order = sttOrder, label = { stringResource(it.labelRes) },
                missing = { id -> if (sttReady[id] == true) null else stringResource(R.string.set_no_key_dim) },
                on = { sttOn[it] == true },
                onMove = { sttOrder = it; ApiKeyStore.setCloudSttOrder(context, it) },
                onToggle = { id, v -> sttOn = sttOn + (id to v); ApiKeyStore.setCloudSttEnabled(context, id, v) },
            )
            SettingsHeading(stringResource(R.string.set_rpm), stringResource(R.string.set_rpm_desc))
            RpmField(R.string.llm_claude, "claude", rpm["claude"].orEmpty()) { rpm = rpm + ("claude" to it) }
            RpmField(R.string.llm_gemini, "gemini", rpm["gemini"].orEmpty()) { rpm = rpm + ("gemini" to it) }
            RpmField(R.string.llm_openrouter, "openrouter", rpm["openrouter"].orEmpty()) { rpm = rpm + ("openrouter" to it) }
            RpmField(R.string.stt_dashscope, "dashscope", rpm["dashscope"].orEmpty()) { rpm = rpm + ("dashscope" to it) }
        }

        // ================= 清除凭据 =================
        SettingsHeading(stringResource(R.string.set_clear), stringResource(R.string.set_clear_desc))
        OutlinedButton(onClick = { confirmClear = true }, modifier = Modifier.fillMaxWidth().testTag("set_clear")) {
            Text(stringResource(R.string.set_clear))
        }
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text(stringResource(R.string.set_clear)) },
            text = { Text(stringResource(R.string.set_clear_desc)) },
            confirmButton = {
                TextButton(onClick = {
                    ApiKeyStore.clearCredentials(context)
                    apiKey = ""; geminiKey = ""; openrouterKey = ""; dashscopeKey = ""
                    localKey = ""; localLink = ""; local2Key = ""; local2Link = ""
                    confirmClear = false
                    message.show(null, context.getString(R.string.set_cleared))
                }) { Text(stringResource(R.string.set_clear)) }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text(stringResource(android.R.string.cancel)) } },
        )
    }
}

/** key 输入框:默认遮住,右边一个眼睛 */
@Composable
private fun SecretField(label: String, value: String, onChange: (String) -> Unit, placeholder: String) {
    var show by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value, onValueChange = onChange, modifier = Modifier.fillMaxWidth(),
        label = { Text(label) }, placeholder = { Text(placeholder) }, singleLine = true,
        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { show = !show }) {
                Icon(if (show) Icons.Default.VisibilityOff else Icons.Default.Visibility, contentDescription = null)
            }
        },
    )
}

/** 先用哪个的顺序:上移、下移、每一档的开关。改了马上存(由回调存) */
@Composable
private fun <T> OrderList(
    order: List<T>,
    label: @Composable (T) -> String,
    missing: @Composable (T) -> String?,
    on: (T) -> Boolean,
    onMove: (List<T>) -> Unit,
    onToggle: (T, Boolean) -> Unit,
) {
    order.forEachIndexed { i, id ->
        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("${i + 1}. ${label(id)}", style = MaterialTheme.typography.bodyMedium)
            missing(id)?.let { Text(" $it", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            Spacer(Modifier.weight(1f))
            IconButton(enabled = i > 0, onClick = { onMove(order.toMutableList().also { it[i] = it[i - 1]; it[i - 1] = id }) }) {
                Icon(Icons.Default.KeyboardArrowUp, contentDescription = stringResource(R.string.set_move_up))
            }
            IconButton(enabled = i < order.lastIndex, onClick = { onMove(order.toMutableList().also { it[i] = it[i + 1]; it[i + 1] = id }) }) {
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = stringResource(R.string.set_move_down))
            }
            Spacer(Modifier.width(4.dp))
            Switch(checked = on(id), onCheckedChange = { onToggle(id, it) }, modifier = Modifier.testTag("order_switch_$i"))
        }
    }
}
