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

        Spacer(Modifier.height(24.dp))
        Text("数据", style = MaterialTheme.typography.titleSmall)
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
