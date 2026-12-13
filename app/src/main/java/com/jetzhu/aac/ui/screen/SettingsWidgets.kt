package com.jetzhu.aac.ui.screen

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.link.LinkCode
import com.jetzhu.aac.link.LinkCodeScan
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.query.LLMProvider
import com.jetzhu.aac.query.LocalLlmConfig
import com.jetzhu.aac.query.LocalLlmEndpoint
import com.jetzhu.aac.query.LocalLlmProvider
import com.jetzhu.aac.query.PcModels
import com.jetzhu.aac.stt.CloudSttProvider
import com.jetzhu.aac.stt.WavEncoder
import com.journeyapps.barcodescanner.ScanContract
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * 设置页共用的小件(2026-12-10 改版):每一组一页的外框、开关行、单选行、"改了就存"、测试结果的提示条,
 * 以及原来设置页里的输入框和连通性测试。
 */

/** 页上方的提示条(测试结果、出错):ok = true 绿,false 红,null 灰 */
class PageMessage {
    var text by mutableStateOf<String?>(null)
    var ok by mutableStateOf<Boolean?>(null)
    fun show(ok: Boolean?, text: String?) { this.ok = ok; this.text = text }
}

/**
 * 一组设置的一页:顶上固定的返回箭头和标题(下面是提示条),内容可以滚。系统返回键也回到上一层。
 */
@Composable
fun SettingsPageFrame(title: String, onBack: () -> Unit, message: PageMessage? = null, content: @Composable () -> Unit) {
    BackHandler(onBack = onBack)
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 24.dp, top = 8.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onBack, modifier = Modifier.testTag("settings_back")) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.set_back))
            }
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        }
        message?.text?.let { msg ->
            Card(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 4.dp),
                colors = CardDefaults.cardColors(
                    containerColor = when (message.ok) {
                        true -> MaterialTheme.colorScheme.primaryContainer
                        false -> MaterialTheme.colorScheme.errorContainer
                        null -> MaterialTheme.colorScheme.surfaceVariant
                    },
                ),
            ) { Text(msg, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall) }
        }
        Column(
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Spacer(Modifier.height(4.dp))
            content()
        }
    }
}

/** 页里的一小节标题(上面空一点) */
@Composable
fun SettingsHeading(text: String, desc: String? = null) {
    Spacer(Modifier.height(12.dp))
    Text(text, style = MaterialTheme.typography.titleSmall)
    desc?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
}

/** 一行开关:标题、说明、右边的开关。改了马上生效(由 [onChange] 存) */
@Composable
fun SettingsSwitchRow(title: String, desc: String?, checked: Boolean, onChange: (Boolean) -> Unit, tag: String? = null, enabled: Boolean = true) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            desc?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled, modifier = if (tag != null) Modifier.testTag(tag) else Modifier)
    }
}

/** 一行单选:整行都能点 */
@Composable
fun SettingsRadioRow(title: String, hint: String?, selected: Boolean, onClick: () -> Unit, enabled: Boolean = true) {
    Row(
        modifier = Modifier.fillMaxWidth().clickable(enabled = enabled, role = Role.RadioButton, onClick = onClick).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null, enabled = enabled)
        Column(Modifier.padding(start = 8.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            hint?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

/** 点开/收起的一块(如"高级"、"其他连接方式") */
@Composable
fun SettingsFold(title: String, tag: String? = null, content: @Composable () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(
        modifier = Modifier.fillMaxWidth().clickable { open = !open }.padding(vertical = 8.dp)
            .then(if (tag != null) Modifier.testTag(tag) else Modifier),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        Icon(if (open) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown, contentDescription = null)
    }
    if (open) content()
}

/**
 * 输入框"改了就存":值停下 0.5 秒存一次;离开这一页时还没存的马上存。
 * 第一次(刚读出来的值)不存。[keys] 是要盯着的值,[save] 用它们的最新值写进去。
 */
@Composable
fun AutoSave(vararg keys: Any?, save: () -> Unit) {
    val saver by rememberUpdatedState(save)
    val pending = remember { booleanArrayOf(false, true) }     // [0] 有没存的改动,[1] 还是第一次
    LaunchedEffect(*keys) {
        if (pending[1]) { pending[1] = false; return@LaunchedEffect }
        pending[0] = true
        delay(500)
        saver()
        pending[0] = false
    }
    DisposableEffect(Unit) { onDispose { if (pending[0]) saver() } }
}

/** 改了录音、转写这些工作流设置以后:预设变成"自定义" */
fun markCustomProfile(context: android.content.Context) =
    ApiKeyStore.setSelectedProfile(context, ApiKeyStore.Profile.CUSTOM)

/** 一个"自己的模型"是不是填好了:有模型名,并且至少有一个可用的地址或者一个认得出来的直连码。 */
internal fun ownModelReady(url: String, moreUrls: List<String>, model: String, link: String): Boolean =
    LocalLlmProvider.isUsable(LocalLlmConfig(url, model, null, moreUrls, link.ifBlank { null }))

/** 第 2、3 个地址输入框里的示例:顺着"家里 → Tailscale → 公网"的常见排法 */
private val MORE_ADDRESS_EXAMPLES = listOf("http://100.x.y.z:11434", "https://pc.example.com")

/**
 * 一个"自己的模型"的输入框:地址(可以填几个,见 [LocalLlmConfig.moreUrls])、模型名、可选的 key、可选的直连码。
 * 后面的地址框只在前一个填了之后才出现,不填的人看不到多余的框。
 */
@Composable
internal fun OwnModelFields(
    url: String, onUrl: (String) -> Unit,
    moreUrls: List<String>, onMoreUrls: (List<String>) -> Unit,
    model: String, onModel: (String) -> Unit,
    key: String, onKey: (String) -> Unit,
    link: String, onLink: (String) -> Unit,
) {
    var showKey by remember { mutableStateOf(false) }
    var showLink by remember { mutableStateOf(false) }
    val ctx = LocalContext.current
    // 从电脑取模型名(jet 2026-12-12 同意):经直连码问电脑的 /v1/models,一个就填上,几个让人挑,出错不动输入框
    val scope = rememberCoroutineScope()
    val nowModel by rememberUpdatedState(model)
    val nowKey by rememberUpdatedState(key)
    val setModel by rememberUpdatedState(onModel)
    var fetching by remember { mutableStateOf(false) }
    var fetchNote by remember { mutableStateOf<Pair<Boolean, String>?>(null) }     // (成没成, 说什么)
    var askReplace by remember { mutableStateOf<PcModels.Fill.AskReplace?>(null) }
    var choose by remember { mutableStateOf<PcModels.Fill.Choose?>(null) }
    val fetchModels: (String) -> Unit = fetch@{ codeText ->
        val code = LinkCode.parse(codeText) ?: return@fetch
        if (fetching) return@fetch
        fetching = true
        fetchNote = null
        scope.launch {
            val outcome = PcModels.fetch(ctx, code, nowKey.ifBlank { null })
            fetching = false
            when (outcome) {
                is PcModels.Outcome.Failed -> fetchNote = false to ctx.getString(when (outcome.problem) {
                    PcModels.Problem.UNREACHABLE -> R.string.set_local_llm_models_unreachable
                    PcModels.Problem.NO_MODEL_SERVICE -> R.string.set_local_llm_models_no_service
                    PcModels.Problem.NO_ANSWER -> R.string.set_local_llm_models_no_answer
                    PcModels.Problem.REFUSED -> R.string.set_local_llm_models_refused
                    PcModels.Problem.UNSUPPORTED -> R.string.set_local_llm_models_unsupported
                    PcModels.Problem.BAD_REPLY -> R.string.set_local_llm_models_bad
                    PcModels.Problem.EMPTY -> R.string.set_local_llm_models_empty
                })
                is PcModels.Outcome.Ok -> when (val fill = PcModels.decide(nowModel, outcome.ids)) {
                    is PcModels.Fill.Set -> {
                        setModel(fill.id)       // 这一页改了就存(AutoSave),不用另外存
                        fetchNote = true to ctx.getString(R.string.set_local_llm_models_filled, fill.id)
                    }
                    is PcModels.Fill.Already -> fetchNote = true to ctx.getString(R.string.set_local_llm_models_already, fill.id)
                    is PcModels.Fill.AskReplace -> askReplace = fill
                    is PcModels.Fill.Choose -> choose = fill
                }
            }
        }
    }
    // 扫码填直连码:扫到的不是直连码时,在下面说一句(扫到的内容本身不显示、不记)
    var scanProblem by remember { mutableStateOf(false) }
    val scanPrompt = stringResource(R.string.set_local_llm_link_scan_prompt)
    val scanner = androidx.activity.compose.rememberLauncherForActivityResult(ScanContract()) { result ->
        val scanned = result.contents ?: return@rememberLauncherForActivityResult      // 没扫就退出来了
        val code = LinkCodeScan.accept(scanned)
        scanProblem = code == null
        if (code != null) {
            onLink(code)
            if (nowModel.isBlank()) fetchModels(code)      // 有了码、还没模型名:顺手问电脑
        }
    }
    val extraSlots = LocalLlmConfig.MAX_ADDRESSES - 1
    val more = List(extraSlots) { moreUrls.getOrElse(it) { "" } }
    AddressField(
        value = url, onChange = onUrl,
        label = stringResource(R.string.set_local_llm_url),
        example = if (more.any { it.isNotBlank() }) "http://192.168.1.20:11434" else "http://100.x.y.z:11434",
    )
    for (i in 0 until extraSlots) {
        val previous = if (i == 0) url else more[i - 1]
        if (previous.isBlank() && more.drop(i).all { it.isBlank() }) break
        AddressField(
            value = more[i],
            onChange = { typed -> onMoreUrls(more.toMutableList().also { it[i] = typed }) },
            label = stringResource(R.string.set_local_llm_url_more, i + 2),
            example = MORE_ADDRESS_EXAMPLES.getOrElse(i) { "" },
        )
    }
    OutlinedTextField(
        value = model,
        onValueChange = onModel,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.set_local_llm_model)) },
        placeholder = { Text("qwen2.5:14b") },
        singleLine = true,
    )
    // 有认得出来的直连码时:可以从电脑取模型名
    if (remember(link) { LinkCode.parse(link) } != null) {
        TextButton(enabled = !fetching, onClick = { fetchModels(link) }) {
            Text(stringResource(if (fetching) R.string.set_local_llm_fetching_models else R.string.set_local_llm_fetch_models))
        }
    }
    fetchNote?.let { (ok, text) ->
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = if (ok) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
        )
    }
    askReplace?.let { fill ->
        AlertDialog(
            onDismissRequest = { askReplace = null },
            title = { Text(stringResource(R.string.set_local_llm_models_replace_title)) },
            text = { Text(stringResource(R.string.set_local_llm_models_replace_body, fill.current, fill.id)) },
            confirmButton = {
                TextButton(onClick = {
                    askReplace = null
                    onModel(fill.id)
                    fetchNote = true to ctx.getString(R.string.set_local_llm_models_filled, fill.id)
                }) { Text(stringResource(R.string.set_local_llm_models_replace)) }
            },
            dismissButton = { TextButton(onClick = { askReplace = null }) { Text(stringResource(R.string.set_local_llm_models_keep)) } },
        )
    }
    choose?.let { fill ->
        AlertDialog(
            onDismissRequest = { choose = null },
            title = { Text(stringResource(R.string.set_local_llm_models_choose_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    fill.ids.forEach { id ->
                        SettingsRadioRow(id, null, selected = id == fill.current, onClick = {
                            choose = null
                            onModel(id)     // 挑了就算同意换
                            fetchNote = true to ctx.getString(R.string.set_local_llm_models_filled, id)
                        })
                    }
                }
            },
            confirmButton = {},
            // 原来空着时没什么可"不换"的,就是取消
            dismissButton = {
                TextButton(onClick = { choose = null }) {
                    Text(stringResource(if (fill.current.isEmpty()) R.string.cancel else R.string.set_local_llm_models_keep))
                }
            },
        )
    }
    OutlinedTextField(
        value = key,
        onValueChange = onKey,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.set_local_llm_key)) },
        singleLine = true,
        visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { showKey = !showKey }) {
                Icon(
                    if (showKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = null,
                )
            }
        },
    )
    // 直连码:它就是钥匙,和 key 一样默认遮住
    OutlinedTextField(
        value = link,
        onValueChange = { onLink(it.trim()) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.set_local_llm_link)) },
        placeholder = { Text(LinkCode.PREFIX + "…") },
        singleLine = true,
        visualTransformation = if (showLink) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { showLink = !showLink }) {
                Icon(
                    if (showLink) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = null,
                )
            }
        },
    )
    Row {
        TextButton(onClick = { scanProblem = false; scanner.launch(LinkCodeScan.options(scanPrompt)) }) {
            Text(stringResource(R.string.set_local_llm_link_scan))
        }
        // 已经认下了「我的电脑」:同一个设备码也能经电脑的前门用它的模型,不用再扫一次;顺手问电脑要模型名
        val computerCode = remember { ApiKeyStore.getComputerLink(ctx) }
        if (computerCode != null && computerCode != link) {
            TextButton(onClick = { onLink(computerCode); fetchModels(computerCode) }) {
                Text(stringResource(R.string.set_local_llm_use_computer))
            }
        }
    }
    if (scanProblem) {
        Text(
            stringResource(R.string.set_local_llm_link_scan_bad),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (link.isNotBlank()) {
        val parsed = remember(link) { LinkCode.parse(link) }
        Text(
            if (parsed != null && parsed.invite != null) stringResource(R.string.set_local_llm_link_ok_relay, parsed.mailboxHost)
            else if (parsed != null) stringResource(R.string.set_local_llm_link_ok, parsed.mailboxHost)
            else stringResource(R.string.set_local_llm_link_bad),
            style = MaterialTheme.typography.bodySmall,
            color = if (parsed != null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
        )
    }
}

/** 一个地址输入框:边填边提示会调用哪里、哪里不对。 */
@Composable
private fun AddressField(value: String, onChange: (String) -> Unit, label: String, example: String) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = { Text(example) },
        singleLine = true,
    )
    when (val parsed = LocalLlmEndpoint.parse(value)) {
        is LocalLlmEndpoint.Parsed.Ok -> Text(
            stringResource(
                if (parsed.cleartext) R.string.set_local_llm_will_call_http else R.string.set_local_llm_will_call,
                parsed.chatUrl,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        is LocalLlmEndpoint.Parsed.Bad -> when (parsed.problem) {
            LocalLlmEndpoint.Problem.EMPTY -> {}
            LocalLlmEndpoint.Problem.NOT_A_URL -> Text(
                stringResource(R.string.set_local_llm_bad_url),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            LocalLlmEndpoint.Problem.PUBLIC_CLEARTEXT -> Text(
                stringResource(R.string.set_local_llm_public_http),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

/** RPM 输入框(留空=自动;supportingText 显示当前学到的速率)。 */
@Composable
internal fun RpmField(labelRes: Int, rlKey: String, value: String, onValue: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onValue(it.filter { c -> c.isDigit() }.take(5)) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(labelRes)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        supportingText = {
            Text(
                stringResource(R.string.set_rpm_hint, com.jetzhu.aac.core.RateLimiter.currentRpm(rlKey).toInt()),
                style = MaterialTheme.typography.labelSmall,
            )
        },
    )
}

/**
 * 连通性测试:用给定 provider 发一条极短问答,回填结果。非 composable(在 onClick 里调)。
 */
internal fun testProviderConnectivity(
    scope: CoroutineScope,
    provider: LLMProvider,
    context: android.content.Context,
    onStart: () -> Unit,
    onResult: (Boolean, String) -> Unit,
) {
    onStart()
    scope.launch {
        when (val r = provider.ask("你是连通性测试。", "请用一个字回复:好")) {
            is AacResult.Success -> onResult(true, context.getString(R.string.set_test_ok, r.value.trim().take(60)))
            is AacResult.Failure -> onResult(false, "✗ ${r.error.message}")
        }
    }
}

/**
 * 云端 STT 连通性测试:用 0.5s 静音 WAV 发一次,HTTP 成功即视为连通(转写为空属正常)。
 */
internal fun testCloudSttConnectivity(
    scope: CoroutineScope,
    provider: CloudSttProvider,
    context: android.content.Context,
    onStart: () -> Unit,
    onResult: (Boolean, String) -> Unit,
) {
    onStart()
    scope.launch {
        val silent = WavEncoder.pcm16Wav(FloatArray(8_000), 16_000) // 0.5s 静音
        when (val r = provider.transcribe(silent, "auto")) {
            is AacResult.Success ->
                onResult(true, context.getString(R.string.set_test_ok, r.value.trim().take(60).ifBlank { "OK" }))
            is AacResult.Failure -> onResult(false, "✗ ${r.error.message}")
        }
    }
}
