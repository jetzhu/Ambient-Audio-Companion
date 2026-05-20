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
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.query.ClaudeProvider
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var apiKey by remember { mutableStateOf("") }
    var model by remember { mutableStateOf(ClaudeProvider.DEFAULT_MODEL) }
    var sliceChoice by remember { mutableStateOf(ApiKeyStore.SliceDuration.MEDIUM) }
    var langChoice by remember { mutableStateOf(ApiKeyStore.TranscriptionLanguage.CHINESE) }
    var primaryLang by remember { mutableStateOf(ApiKeyStore.DEFAULT_PRIMARY_LANG) }
    var secondaryLang by remember { mutableStateOf(ApiKeyStore.DEFAULT_SECONDARY_LANG) }
    var detectLow by remember { mutableStateOf(ApiKeyStore.DEFAULT_DETECT_LOW) }
    var detectHigh by remember { mutableStateOf(ApiKeyStore.DEFAULT_DETECT_HIGH) }
    var primaryDropdownOpen by remember { mutableStateOf(false) }
    var secondaryDropdownOpen by remember { mutableStateOf(false) }
    var autoStart by remember { mutableStateOf(false) }
    var pauseChoice by remember { mutableStateOf(ApiKeyStore.PauseDuration.TEN_MIN) }
    var vadChoice by remember { mutableStateOf(ApiKeyStore.VadSensitivity.MEETING) }
    var primarySttChoice by remember { mutableStateOf(ApiKeyStore.SttModel.WHISPER_BASE_Q5) }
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
        langChoice = ApiKeyStore.getTranscriptionLanguage(context)
        primaryLang = ApiKeyStore.getPrimaryLanguage(context)
        secondaryLang = ApiKeyStore.getSecondaryLanguage(context)
        detectLow = ApiKeyStore.getDetectLowThreshold(context)
        detectHigh = ApiKeyStore.getDetectHighThreshold(context)
        autoStart = ApiKeyStore.getAutoStartRecording(context)
        pauseChoice = ApiKeyStore.PauseDuration.fromMs(ApiKeyStore.getPauseDurationMs(context))
        vadChoice = ApiKeyStore.VadSensitivity.fromMs(ApiKeyStore.getVadSilenceMs(context))
        primarySttChoice = ApiKeyStore.getPrimarySttModel(context)
        offlineSttChoice = ApiKeyStore.getOfflineSttModel(context)
        qwenModelExists = com.jetzhu.aac.stt.ModelManager.findLargeModel(
            context, ApiKeyStore.SttModel.QWEN_06B_Q8.modelFileName
        ) != null
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("设置", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            "Claude API 凭据加密保存在本机 Keystore,不上传任何服务器。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // --- API key ---
        Text("Anthropic API Key", style = MaterialTheme.typography.titleSmall)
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
        Text("模型", style = MaterialTheme.typography.titleSmall)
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
                    ApiKeyStore.setTranscriptionLanguage(context, langChoice)
                    ApiKeyStore.setPrimaryLanguage(context, primaryLang)
                    ApiKeyStore.setSecondaryLanguage(context, secondaryLang)
                    ApiKeyStore.setDetectLowThreshold(context, detectLow)
                    ApiKeyStore.setDetectHighThreshold(context, detectHigh)
                    ApiKeyStore.setAutoStartRecording(context, autoStart)
                    ApiKeyStore.setPauseDurationMs(context, pauseChoice.ms)
                    ApiKeyStore.setVadSilenceMs(context, vadChoice.silenceMs)
                    ApiKeyStore.setPrimarySttModel(context, primarySttChoice)
                    ApiKeyStore.setOfflineSttModel(context, offlineSttChoice)
                    testOk = null
                    testMessage = "已保存到 Keystore"
                },
                modifier = Modifier.weight(1f),
            ) { Text("保存") }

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
            ) { Text(if (testing) "测试中…" else "测试连接") }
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

        // --- 转写语言 ---
        Text("转写语言", style = MaterialTheme.typography.titleSmall)
        Text(
            "Whisper 端侧多语言模型,但 hint 错会导致跨语言段被音译。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (opt in ApiKeyStore.TranscriptionLanguage.entries) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = langChoice == opt,
                    onClick = { langChoice = opt },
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

        // AUTO 高级配置(仅 langChoice == AUTO 时显示)
        if (langChoice == ApiKeyStore.TranscriptionLanguage.AUTO) {
            Spacer(Modifier.height(8.dp))
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "AUTO 高级",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        "detect 出首要语言直接用;辅助语言按 prob 决策:" +
                            "≤下阈值用首要 / 上阈值以上用辅助 / 中间双跑选汉字占比高那次。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Spacer(Modifier.height(12.dp))
                    // 主要语言下拉
                    Text("首要语言", style = MaterialTheme.typography.labelMedium)
                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { primaryDropdownOpen = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(primaryLang, modifier = Modifier.weight(1f))
                            Icon(Icons.Default.ArrowDropDown, contentDescription = "展开")
                        }
                        DropdownMenu(
                            expanded = primaryDropdownOpen,
                            onDismissRequest = { primaryDropdownOpen = false },
                        ) {
                            for (code in ApiKeyStore.AUTO_LANG_CHOICES) {
                                DropdownMenuItem(
                                    text = { Text(code) },
                                    onClick = {
                                        primaryLang = code
                                        primaryDropdownOpen = false
                                    }
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(8.dp))
                    Text("辅助语言", style = MaterialTheme.typography.labelMedium)
                    Box(modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(
                            onClick = { secondaryDropdownOpen = true },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(secondaryLang, modifier = Modifier.weight(1f))
                            Icon(Icons.Default.ArrowDropDown, contentDescription = "展开")
                        }
                        DropdownMenu(
                            expanded = secondaryDropdownOpen,
                            onDismissRequest = { secondaryDropdownOpen = false },
                        ) {
                            for (code in ApiKeyStore.AUTO_LANG_CHOICES) {
                                DropdownMenuItem(
                                    text = { Text(code) },
                                    onClick = {
                                        secondaryLang = code
                                        secondaryDropdownOpen = false
                                    }
                                )
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))
                    Text(
                        "双跑下阈值: ${"%.2f".format(detectLow)}",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Slider(
                        value = detectLow,
                        onValueChange = { detectLow = it.coerceIn(0.4f, detectHigh - 0.01f) },
                        valueRange = 0.4f..0.8f,
                    )

                    Text(
                        "双跑上阈值: ${"%.2f".format(detectHigh)}",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Slider(
                        value = detectHigh,
                        onValueChange = { detectHigh = it.coerceIn(detectLow + 0.01f, 0.95f) },
                        valueRange = 0.6f..0.95f,
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // --- 录音切片时长 ---
        Text("录音切片时长", style = MaterialTheme.typography.titleSmall)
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
        Text("录音行为", style = MaterialTheme.typography.titleSmall)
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
        Text("主 STT 模型(实时转写)", style = MaterialTheme.typography.titleSmall)
        Text(
            "决定录完一段后立即转写用哪个模型。Whisper 快但错字多;Qwen 质量高但慢, " +
                "Pixel 6a 上 90s 音频约 95s 推理。高配手机可尝试 Qwen 做主模型。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // --- 自动检测推荐 ---
        var benchmarkResult by remember { mutableStateOf<String?>(null) }
        var benchmarking by remember { mutableStateOf(false) }
        val deviceRec = remember { com.jetzhu.aac.stt.DeviceCapability.recommendBySoc() }
        val deviceSummary = remember { com.jetzhu.aac.stt.DeviceCapability.deviceSummary() }
        Card(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
        ) {
            Column(Modifier.padding(12.dp)) {
                Text(deviceSummary, style = MaterialTheme.typography.labelSmall)
                Spacer(Modifier.height(4.dp))
                Text(
                    "SOC 推荐: ${deviceRec.model.label.substringBefore('(')} — ${deviceRec.reason}",
                    style = MaterialTheme.typography.bodySmall,
                )
                benchmarkResult?.let {
                    Spacer(Modifier.height(4.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary)
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            primarySttChoice = deviceRec.model
                            benchmarkResult = "已应用 SOC 推荐: ${deviceRec.model.label.substringBefore('(')}"
                        },
                        modifier = Modifier.weight(1f),
                    ) { Text("应用 SOC 推荐") }
                    OutlinedButton(
                        enabled = !benchmarking && qwenModelExists,
                        onClick = {
                            benchmarking = true
                            benchmarkResult = "正在跑 JFK 11s benchmark..."
                            scope.launch {
                                val r = com.jetzhu.aac.stt.QwenBenchmark.run(context)
                                benchmarking = false
                                benchmarkResult = r.describe()
                                // 自动应用 verdict 对应模型
                                primarySttChoice = r.verdict.recommendedModel
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(if (benchmarking) "Benchmark 中..." else "跑 Benchmark")
                    }
                }
                if (!qwenModelExists) {
                    Text(
                        "(Qwen 模型未就位 — benchmark 按钮禁用)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        for (opt in ApiKeyStore.SttModel.entries) {
            val needsQwenMissing = opt == ApiKeyStore.SttModel.QWEN_06B_Q8 && !qwenModelExists
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = primarySttChoice == opt,
                    onClick = { if (!needsQwenMissing) primarySttChoice = opt },
                    enabled = !needsQwenMissing,
                )
                Column(Modifier.padding(start = 4.dp)) {
                    Text(opt.label, style = MaterialTheme.typography.bodyMedium)
                    Text(
                        if (needsQwenMissing)
                            "${opt.hint} — ⚠ 模型未就位,先 adb push 到 externalFilesDir/models/"
                        else opt.hint,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (needsQwenMissing) MaterialTheme.colorScheme.error
                        else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        Text("高质量离线重转(v0.2 backlog)", style = MaterialTheme.typography.titleSmall)
        Text(
            "录音空闲时用更强模型把 Whisper 的转写重新跑一遍,显著提升质量。 " +
                "需要主模型先出文,后台触发,不影响实时录音。",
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
                    if (needsQwenMissing) "${opt.label} (⚠ 模型未就位)" else opt.label,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        Text("VAD 灵敏度(语音切句)", style = MaterialTheme.typography.titleSmall)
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
        Text("每次暂停时长", style = MaterialTheme.typography.titleSmall)
        Text(
            "时间线主屏点\"暂停\"按钮一次,录音暂停指定时长后自动恢复。连点累加。",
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
        Text("数据", style = MaterialTheme.typography.titleSmall)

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
            Text("导出转写(发邮件/微信给 jet 反馈)")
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
            Text("清除 API 凭据")
        }
    }
}
