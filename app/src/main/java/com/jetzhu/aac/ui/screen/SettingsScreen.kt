package com.jetzhu.aac.ui.screen

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.LocaleManager
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.query.ClaudeProvider
import com.jetzhu.aac.stt.TranslationManager
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var apiKey by remember { mutableStateOf("") }
    var model by remember { mutableStateOf(ClaudeProvider.DEFAULT_MODEL) }
    var sliceChoice by remember { mutableStateOf(ApiKeyStore.SliceDuration.MEDIUM) }
    var autoStart by remember { mutableStateOf(false) }
    var pauseChoice by remember { mutableStateOf(ApiKeyStore.PauseDuration.ONE_MIN) }
    var vadChoice by remember { mutableStateOf(ApiKeyStore.VadSensitivity.MEETING) }
    var offlineSttChoice by remember { mutableStateOf(ApiKeyStore.OfflineSttModel.NONE) }
    var qwenModelExists by remember { mutableStateOf(false) }
    var showKey by remember { mutableStateOf(false) }
    var modelDropdownOpen by remember { mutableStateOf(false) }

    var testing by remember { mutableStateOf(false) }
    var testMessage by remember { mutableStateOf<String?>(null) }
    var testOk by remember { mutableStateOf<Boolean?>(null) }

    // 首次进入加载已存的
    LaunchedEffect(Unit) {
        apiKey = ApiKeyStore.getApiKey(context).orEmpty()
        model = ApiKeyStore.getModel(context)
        sliceChoice = ApiKeyStore.SliceDuration.fromMs(ApiKeyStore.getSliceDurationMs(context))
        autoStart = ApiKeyStore.getAutoStartRecording(context)
        pauseChoice = ApiKeyStore.PauseDuration.fromMs(ApiKeyStore.getPauseDurationMs(context))
        vadChoice = ApiKeyStore.VadSensitivity.fromMs(ApiKeyStore.getVadSilenceMs(context))
        offlineSttChoice = ApiKeyStore.getOfflineSttModel(context)
        qwenModelExists = com.jetzhu.aac.stt.ModelManager.findLargeModel(
            context, ApiKeyStore.SttModel.QWEN_06B_Q8.modelFileName
        ) != null
        com.jetzhu.aac.stt.ModelDownloader.refreshStatus(context)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(stringResource(R.string.nav_settings), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)

        // --- 界面语言 ---
        Text(stringResource(R.string.set_ui_lang), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.set_ui_lang_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val curLang = remember { LocaleManager.getLang(context) }
        for ((code, labelRes) in listOf(
            LocaleManager.SYSTEM to R.string.lang_system,
            "zh" to R.string.lang_chinese,
            "en" to R.string.lang_english,
        )) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = curLang == code,
                    onClick = {
                        if (curLang != code) {
                            LocaleManager.setLang(context, code)
                            (context as? android.app.Activity)?.recreate()
                        }
                    },
                )
                Text(stringResource(labelRes), modifier = Modifier.padding(start = 4.dp))
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.set_intro),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // --- API key ---
        Text(stringResource(R.string.set_api_key), style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("sk-ant-…") },
            singleLine = true,
            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showKey = !showKey }) {
                    Icon(
                        if (showKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = if (showKey) "隐藏" else "显示",
                    )
                }
            }
        )

        // --- 模型 ---
        Text(stringResource(R.string.set_model), style = MaterialTheme.typography.titleSmall)
        Box(modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { modelDropdownOpen = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = model,
                    modifier = Modifier.weight(1f),
                )
                Icon(Icons.Default.ArrowDropDown, contentDescription = "展开")
            }
            DropdownMenu(
                expanded = modelDropdownOpen,
                onDismissRequest = { modelDropdownOpen = false },
            ) {
                ClaudeProvider.AVAILABLE_MODELS.forEach { m ->
                    DropdownMenuItem(
                        text = { Text(m) },
                        onClick = {
                            model = m
                            modelDropdownOpen = false
                        }
                    )
                }
            }
        }

        // --- 按钮 ---
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = {
                    ApiKeyStore.setApiKey(context, apiKey)
                    ApiKeyStore.setModel(context, model)
                    ApiKeyStore.setSliceDurationMs(context, sliceChoice.ms)
                    ApiKeyStore.setAutoStartRecording(context, autoStart)
                    ApiKeyStore.setPauseDurationMs(context, pauseChoice.ms)
                    ApiKeyStore.setVadSilenceMs(context, vadChoice.silenceMs)
                    ApiKeyStore.setOfflineSttModel(context, offlineSttChoice)
                    testOk = null
                    testMessage = "已保存到 Keystore"
                },
                modifier = Modifier.weight(1f),
            ) { Text(stringResource(R.string.set_save)) }

            OutlinedButton(
                onClick = {
                    if (apiKey.isBlank()) {
                        testOk = false
                        testMessage = "请先填 API key"
                        return@OutlinedButton
                    }
                    testing = true
                    testOk = null
                    testMessage = null
                    scope.launch {
                        val provider = ClaudeProvider(apiKey.trim(), model)
                        when (val r = provider.ask(
                            systemPrompt = "你是连通性测试。",
                            userMessage = "请用一个字回复:好",
                            model = model,
                        )) {
                            is AacResult.Success -> {
                                testOk = true
                                testMessage = "✓ 连通: ${r.value.trim().take(60)}"
                            }
                            is AacResult.Failure -> {
                                testOk = false
                                testMessage = "✗ ${r.error.message}"
                            }
                        }
                        testing = false
                    }
                },
                enabled = !testing,
                modifier = Modifier.weight(1f),
            ) { Text(if (testing) stringResource(R.string.set_testing) else stringResource(R.string.set_test)) }
        }

        testMessage?.let { msg ->
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = when (testOk) {
                        true -> MaterialTheme.colorScheme.primaryContainer
                        false -> MaterialTheme.colorScheme.errorContainer
                        null -> MaterialTheme.colorScheme.surfaceVariant
                    }
                )
            ) {
                Text(
                    text = msg,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        Spacer(Modifier.height(16.dp))

        // --- 录音切片时长 ---
        Text(stringResource(R.string.set_slice), style = MaterialTheme.typography.titleSmall)
        Text(
            "切片越短转写越早出,但磁盘 IO + 转写次数高。改后下一片生效。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (opt in ApiKeyStore.SliceDuration.entries) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = sliceChoice == opt,
                    onClick = { sliceChoice = opt },
                )
                Column(Modifier.padding(start = 4.dp)) {
                    Text(opt.label, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        opt.hint,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // --- 录音行为 ---
        Text(stringResource(R.string.set_rec_behavior), style = MaterialTheme.typography.titleSmall)
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("App 启动后自动开始录音", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "默认关。开启后,每次冷启动 App(同意屏过、权限已授)自动开始录音。" +
                        "手动停止后切后台再回来不会重启。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = autoStart, onCheckedChange = { autoStart = it })
        }

        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.set_engine), style = MaterialTheme.typography.titleSmall)
        val deviceSummary = remember { com.jetzhu.aac.stt.DeviceCapability.deviceSummary() }
        Card(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
        ) {
            Column(Modifier.padding(12.dp)) {
                Text("sherpa-onnx 中英双语(端侧流式 RNN-T)", style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    "录音时近实时出文,中英原生,全平台离线(含无 GMS 设备)。自动选用,无需手动切换。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                Text(deviceSummary, style = MaterialTheme.typography.labelSmall)

                // --- 模型下载状态 ---
                val dlStatus by com.jetzhu.aac.stt.ModelDownloader.sherpa.collectAsState()
                Spacer(Modifier.height(8.dp))
                val statusText = when (val s = dlStatus) {
                    is com.jetzhu.aac.stt.ModelDownloader.Status.Ready -> "✓ 模型已就位"
                    is com.jetzhu.aac.stt.ModelDownloader.Status.Pending -> "模型未下载(~168MB)"
                    is com.jetzhu.aac.stt.ModelDownloader.Status.WaitingWifi -> "等 Wi-Fi 自动下载,或手动下载"
                    is com.jetzhu.aac.stt.ModelDownloader.Status.Downloading -> "下载中 ${s.pct}% · ${s.source}"
                    is com.jetzhu.aac.stt.ModelDownloader.Status.Extracting -> "解压中…"
                    is com.jetzhu.aac.stt.ModelDownloader.Status.Failed -> "下载失败:${s.msg}"
                }
                Text(
                    statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (dlStatus is com.jetzhu.aac.stt.ModelDownloader.Status.Failed)
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
                val showDownloadBtn = dlStatus is com.jetzhu.aac.stt.ModelDownloader.Status.Pending ||
                    dlStatus is com.jetzhu.aac.stt.ModelDownloader.Status.WaitingWifi ||
                    dlStatus is com.jetzhu.aac.stt.ModelDownloader.Status.Failed
                if (showDownloadBtn) {
                    Spacer(Modifier.height(4.dp))
                    OutlinedButton(onClick = {
                        scope.launch {
                            com.jetzhu.aac.stt.ModelDownloader.ensureSherpa(context, userInitiated = true)
                        }
                    }) { Text("立即下载模型 (~168MB)") }
                }

                // --- Google SODA bootstrap/fallback ---
                Spacer(Modifier.height(8.dp))
                val googleAvail = remember { com.jetzhu.aac.stt.GoogleLiveTranscriber.isAvailable(context) }
                Text(
                    if (googleAvail) "Google 端侧(SODA):可用 — sherpa 下载期间临时顶上(仅 GMS 设备)。输入语言在时间线右上 ⋮ 选。"
                    else "Google 端侧(SODA):不可用(需 GMS + Android 13+)",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (googleAvail) {
                    OutlinedButton(onClick = {
                        com.jetzhu.aac.stt.GoogleLiveTranscriber.ensureLanguageModel(context, "zh-CN")
                    }) { Text("下载 Google 中文语音包") }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.set_offline), style = MaterialTheme.typography.titleSmall)
        Text(
            "录音空闲时用更强模型(Qwen)把实时转写重新跑一遍,提升质量(尤其难句)。 " +
                "后台触发,不影响实时录音。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (opt in ApiKeyStore.OfflineSttModel.entries) {
            val needsQwenMissing = opt == ApiKeyStore.OfflineSttModel.QWEN_06B && !qwenModelExists
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = offlineSttChoice == opt,
                    onClick = { if (!needsQwenMissing) offlineSttChoice = opt },
                    enabled = !needsQwenMissing,
                )
                Text(
                    if (needsQwenMissing) "${opt.label} (未下载)" else opt.label,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
        }
        // --- Qwen 模型下载(opt-in,1.35GB)---
        val qwenDl by com.jetzhu.aac.stt.ModelDownloader.qwen.collectAsState()
        val qwenText = when (val s = qwenDl) {
            is com.jetzhu.aac.stt.ModelDownloader.Status.Ready -> "✓ Qwen 模型已就位"
            is com.jetzhu.aac.stt.ModelDownloader.Status.Downloading -> "下载中 ${s.pct}% · ${s.source}"
            is com.jetzhu.aac.stt.ModelDownloader.Status.Failed -> "下载失败:${s.msg}"
            else -> "Qwen 模型未下载(1.35GB,仅手动)"
        }
        Text(qwenText, style = MaterialTheme.typography.bodySmall,
            color = if (qwenDl is com.jetzhu.aac.stt.ModelDownloader.Status.Failed)
                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
        if (qwenDl !is com.jetzhu.aac.stt.ModelDownloader.Status.Ready &&
            qwenDl !is com.jetzhu.aac.stt.ModelDownloader.Status.Downloading) {
            OutlinedButton(onClick = {
                scope.launch { com.jetzhu.aac.stt.ModelDownloader.ensureQwen(context) }
            }) { Text("下载 Qwen (1.35GB)") }
        }

        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.set_trans), style = MaterialTheme.typography.titleSmall)
        Text(
            "把转写译成所选语言显示(ML Kit 端侧,离线)。默认关;开启后时间线顶栏出现「原文 / 译文 / 双行」切换。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val transEnabled by TranslationManager.enabled.collectAsState()
        val transTarget by TranslationManager.target.collectAsState()
        val transModel by TranslationManager.model.collectAsState()
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.set_trans_enable), style = MaterialTheme.typography.bodyMedium)
                Text(
                    "zh↔en 语言包各 ~30MB,首次按需下;无 GMS 设备可能不支持。",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = transEnabled, onCheckedChange = { TranslationManager.setEnabled(context, it) })
        }
        if (transEnabled) {
            Text(stringResource(R.string.set_trans_target), style = MaterialTheme.typography.labelMedium)
            for ((code, label) in listOf("en" to "英文", "zh" to "中文")) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = transTarget == code,
                        onClick = { TranslationManager.setTarget(context, code) },
                    )
                    Text(label, modifier = Modifier.padding(start = 4.dp))
                }
            }
            val mStatus = transModel
            val msg = when (mStatus) {
                TranslationManager.ModelStatus.READY -> "✓ 翻译模型已就位"
                TranslationManager.ModelStatus.DOWNLOADING -> "下载中…"
                TranslationManager.ModelStatus.FAILED -> "下载失败(无网?或设备无 GMS 不支持)"
                TranslationManager.ModelStatus.UNKNOWN -> "模型未确认(点下方按钮下载/检查)"
            }
            Text(
                msg,
                style = MaterialTheme.typography.bodySmall,
                color = if (mStatus == TranslationManager.ModelStatus.FAILED)
                    MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
            )
            OutlinedButton(onClick = { scope.launch { TranslationManager.ensureModel() } }) {
                Text(stringResource(R.string.set_trans_dl))
            }
        }

        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.set_vad), style = MaterialTheme.typography.titleSmall)
        Text(
            "VAD 等多久静音才认为一句话结束。朗读连贯停顿短;对话停顿长。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (opt in ApiKeyStore.VadSensitivity.entries) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = vadChoice == opt,
                    onClick = { vadChoice = opt },
                )
                Column(Modifier.padding(start = 4.dp)) {
                    Text(opt.label, style = MaterialTheme.typography.bodyMedium)
                    Text(opt.hint, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.set_pause_unit), style = MaterialTheme.typography.titleSmall)
        Text(
            "录音胶囊点 ☕ 暂停一次的时长,也是暂停态 ±1 步进的单位。到点自动恢复。" +
                "默认 1 分钟(临时听一下);暂停态里可用预设和比例快调跳到更长。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (opt in ApiKeyStore.PauseDuration.entries) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = pauseChoice == opt,
                    onClick = { pauseChoice = opt },
                )
                Text(opt.label, modifier = Modifier.padding(start = 4.dp))
            }
        }

        Spacer(Modifier.height(24.dp))
        Text(stringResource(R.string.set_data), style = MaterialTheme.typography.titleSmall)

        OutlinedButton(
            onClick = {
                scope.launch {
                    try {
                        val intent = com.jetzhu.aac.query.TranscriptExporter
                            .exportToShareIntent(context)
                        context.startActivity(intent)
                    } catch (e: Throwable) {
                        testOk = false
                        testMessage = "导出失败: ${e.message}"
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.set_export))
        }

        OutlinedButton(
            onClick = {
                ApiKeyStore.clearAll(context)
                apiKey = ""
                model = ClaudeProvider.DEFAULT_MODEL
                testMessage = "凭据已清除"
                testOk = null
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.set_clear))
        }
    }
}
