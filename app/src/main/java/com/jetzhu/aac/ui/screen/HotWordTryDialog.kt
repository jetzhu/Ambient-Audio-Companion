package com.jetzhu.aac.ui.screen

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.audio.RecordingController
import com.jetzhu.aac.audio.RecordingState
import com.jetzhu.aac.converse.HotWord
import com.jetzhu.aac.converse.HotWordWatch
import com.jetzhu.aac.query.ApiKeyStore

/**
 * 「试一试」唤醒词(CONV-18,第 7.1 节):对着手机说几遍,看识别器写成了什么、算不算叫到了;
 * 没认出来的写法一点就加进表。也在这里改唤醒词本身(表的第一行)。
 *
 * 开着时实时转写的字都交给这里([HotWordWatch.startProbe]),听到唤醒词也不开始对话;关掉就恢复。
 * 听到的字只显示在对话框里,不存、不写日志。要在录音时才有字。
 */
@Composable
fun HotWordTryDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val recording by RecordingController.state.collectAsState()
    var name by remember { mutableStateOf(ApiKeyStore.getConvHotWordName(context)) }
    var matcher by remember { mutableStateOf(HotWordWatch.build(context)) }
    var heard by remember { mutableStateOf("") }
    val hits = remember { mutableStateListOf<Pair<String, Boolean>>() }   // 听到的那段字的末尾,是不是按读音算上的
    var toAdd by remember { mutableStateOf("") }
    var added by remember { mutableStateOf<String?>(null) }

    DisposableEffect(Unit) {
        val main = Handler(Looper.getMainLooper())
        HotWordWatch.startProbe(context) { text, final ->
            main.post {
                if (text.isNotBlank()) {
                    heard = tail(text, 60)
                    toAdd = lastWords(text, 4)
                }
                val m = matcher ?: return@post
                if (m.onText(text, final, System.currentTimeMillis())) {
                    hits.add(0, tail(text, 40) to (m.lastMatch?.bySound == true))
                }
            }
        }
        onDispose { HotWordWatch.stopProbe() }
    }

    fun setLines(lines: List<String>) {
        ApiKeyStore.setConvHotWords(context, lines.joinToString("\n"))
        // 对话框里马上用新表;正常的唤醒词等对话框关了(stopProbe → refresh)再换
        matcher = HotWordWatch.build(context)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.hw_try_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { v ->
                        name = v
                        val rest = HotWord.parse(ApiKeyStore.getConvHotWords(context)).drop(1)
                        if (v.isNotBlank()) {
                            ApiKeyStore.setConvHotWords(context, (listOf(v.trim()) + rest).joinToString("\n"))
                            matcher = HotWordWatch.build(context)
                        }
                    },
                    label = { Text(stringResource(R.string.hw_try_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("hw_try_name"),
                )
                if (recording !is RecordingState.Recording) {
                    Text(stringResource(R.string.hw_try_not_recording), color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium)
                } else {
                    Text(stringResource(R.string.hw_try_say, name), style = MaterialTheme.typography.bodyMedium)
                }
                Text(
                    if (heard.isBlank()) stringResource(R.string.hw_try_heard_none) else stringResource(R.string.hw_try_heard, heard),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("hw_try_heard"),
                )
                Text(stringResource(R.string.hw_try_hits, hits.size), style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.testTag("hw_try_hits"))
                for ((t, bySound) in hits.take(5)) {
                    Text(
                        stringResource(if (bySound) R.string.hw_try_hit_sound else R.string.hw_try_hit_exact, t),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                // 没认出来:把识别器写成的样子加进表
                Text(stringResource(R.string.hw_try_add_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = toAdd, onValueChange = { toAdd = it }, singleLine = true,
                        modifier = Modifier.weight(1f).testTag("hw_try_add_text"),
                    )
                    OutlinedButton(
                        onClick = {
                            val v = toAdd.trim()
                            if (v.isNotEmpty()) {
                                val lines = HotWord.parse(ApiKeyStore.getConvHotWords(context))
                                if (lines.none { it.equals(v, ignoreCase = true) }) setLines(lines + v)
                                added = v
                            }
                        },
                        enabled = toAdd.isNotBlank(),
                        modifier = Modifier.testTag("hw_try_add"),
                    ) { Text(stringResource(R.string.hw_try_add)) }
                }
                added?.let { Text(stringResource(R.string.hw_try_added, it), style = MaterialTheme.typography.bodySmall) }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("hw_try_done")) { Text(stringResource(R.string.hw_try_done)) } },
    )
}

private fun tail(s: String, n: Int): String = s.trim().let { if (it.length <= n) it else "…" + it.takeLast(n) }

/** 最后几个词(英文按空格,汉字按字) */
private fun lastWords(s: String, n: Int): String {
    val t = s.trim().trimEnd('.', '。', ',', ',', '?', '?', '!', '!')
    val words = t.split(Regex("\\s+")).filter { it.isNotEmpty() }
    return if (words.size > 1) words.takeLast(n).joinToString(" ") else t.takeLast(n * 2)
}
