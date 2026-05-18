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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.query.ClaudeProvider
import com.jetzhu.aac.query.QueryEngine
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QueryScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val db = remember { AacDatabase.get(context.applicationContext) }

    var question by remember { mutableStateOf("") }
    var window by remember { mutableStateOf(QueryEngine.TimeWindow.TODAY) }
    var loading by remember { mutableStateOf(false) }
    var answer by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var meta by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("问答", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(
            "选时间窗 → 输入问题 → Claude 基于转写记录回答。" +
                "v0.1 没上 FTS5,整段时间窗喂给 Claude;200K context 应付一天没问题。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // 时间窗 chips
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            QueryEngine.TimeWindow.entries.forEach { tw ->
                FilterChip(
                    selected = window == tw,
                    onClick = { window = tw },
                    label = { Text(tw.label) },
                )
            }
        }

        OutlinedTextField(
            value = question,
            onValueChange = { question = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("例:今天我说了什么关于 AAC 测试的事?") },
            minLines = 3,
            maxLines = 6,
        )

        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = !loading && question.isNotBlank(),
            onClick = {
                loading = true
                answer = null
                error = null
                meta = null
                scope.launch {
                    val apiKey = ApiKeyStore.getApiKey(context)
                    if (apiKey == null) {
                        error = "请先到「设置」配置 Anthropic API key"
                        loading = false
                        return@launch
                    }
                    val (start, end) = QueryEngine.computeWindow(window)
                    val segments = db.transcriptDao().listBetween(start, end)
                    if (segments.isEmpty()) {
                        error = "选中时间窗(${window.label})没有转写片段。先去时间线录一段?"
                        loading = false
                        return@launch
                    }
                    val totalChars = segments.sumOf { it.text.length }
                    meta = "时间窗 ${window.label}:${segments.size} 段转写,${totalChars} 字喂给 Claude"
                    val systemPrompt = QueryEngine.buildSystemPrompt(segments, window.label)
                    val model = ApiKeyStore.getModel(context)
                    val provider = ClaudeProvider(apiKey, model)
                    Logger.i(TAG, "查询:model=$model, segs=${segments.size}, q=${question.take(60)}")
                    when (val r = provider.ask(systemPrompt, question, model)) {
                        is AacResult.Success -> answer = r.value
                        is AacResult.Failure -> error = r.error.message
                    }
                    loading = false
                }
            }
        ) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.height(20.dp),
                    color = MaterialTheme.colorScheme.onPrimary,
                    strokeWidth = 2.dp,
                )
                Spacer(Modifier.height(0.dp))
                Text("  Claude 思考中…", style = MaterialTheme.typography.titleMedium)
            } else {
                Text("问 Claude", style = MaterialTheme.typography.titleMedium)
            }
        }

        meta?.let {
            Text(
                it,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (error != null) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    "⚠ " + error,
                    modifier = Modifier.padding(12.dp),
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }
        if (answer != null) {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(
                        "回答",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        answer!!,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

private const val TAG = "QueryScreen"
