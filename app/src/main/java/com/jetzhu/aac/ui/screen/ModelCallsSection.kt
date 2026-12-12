package com.jetzhu.aac.ui.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.ModelCallEntity
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.query.CallTag
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 设置页的"发给模型的记录"一节(COST-1):最近 30 天每一档发了多少次、多少字,和最近的 20 次。
 * 只是长度、时间和用途,没有内容(内容本来就没记)。
 */
@Composable
fun ModelCallsSection() {
    val context = LocalContext.current
    val dao = remember { AacDatabase.get(context.applicationContext).modelCallDao() }
    val since = remember { System.currentTimeMillis() - 30 * 86_400_000L }
    val summary by dao.observeSummary(since).collectAsState(initial = emptyList())
    val recent by dao.observeRecent(20).collectAsState(initial = emptyList())
    var showRecent by remember { mutableStateOf(false) }

    Text(stringResource(R.string.set_calls_title), style = MaterialTheme.typography.titleSmall)
    Text(
        stringResource(R.string.set_calls_desc),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    Spacer(Modifier.height(8.dp))
    if (summary.isEmpty()) {
        Text(stringResource(R.string.set_calls_none), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("calls_none"))
        return
    }
    Column(Modifier.testTag("calls_summary")) {
        for (s in summary) {
            Text(
                stringResource(
                    R.string.set_calls_row, providerNames()(s.provider), s.calls, s.failures,
                    chars(s.sentChars), chars(s.replyChars),
                ),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
    TextButton(onClick = { showRecent = !showRecent }) {
        Text(stringResource(if (showRecent) R.string.set_calls_hide else R.string.set_calls_show))
    }
    if (showRecent) {
        val zone = ZoneId.systemDefault()
        val names = providerNames()
        for (c in recent) {
            Text(recentLine(c, zone, taskName(c.task), names), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun taskName(task: String): String = stringResource(
    when (task) {
        CallTag.ASK -> R.string.set_calls_task_ask
        CallTag.CONVERSE -> R.string.set_calls_task_converse
        CallTag.WARM -> R.string.set_calls_task_warm
        CallTag.NOTE -> R.string.set_calls_task_note
        CallTag.DIGEST -> R.string.set_calls_task_digest
        CallTag.TRANSLATE -> R.string.set_calls_task_translate
        CallTag.TEST -> R.string.set_calls_task_test
        else -> R.string.set_calls_task_other
    }
)

private val TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm")
private val DAY = DateTimeFormatter.ofPattern("MM-dd")

/** 一行:什么时候 · 用途 · 哪一档 · 发出/收回字数 · 发的是哪段时间的记录 · 失败 */
private fun recentLine(c: ModelCallEntity, zone: ZoneId, task: String, providerName: (String) -> String): String {
    val at = TIME.format(Instant.ofEpochMilli(c.atMs).atZone(zone))
    val span = if (c.dataFromMs != null && c.dataToMs != null) {
        val a = Instant.ofEpochMilli(c.dataFromMs).atZone(zone)
        val b = Instant.ofEpochMilli(c.dataToMs).atZone(zone)
        if (a.toLocalDate() == b.toLocalDate()) " · ${TIME.format(a)}–${b.toLocalTime().toString().take(5)}"
        else " · ${DAY.format(a)}–${DAY.format(b)}"
    } else ""
    val model = c.model?.let { "/$it" } ?: ""
    return "$at · $task · ${providerName(c.provider)}$model · ↑${chars(c.sentChars.toLong())} ↓${chars(c.replyChars.toLong())}$span" +
        if (c.ok) "" else " · ✕"
}

/** 记账里存的档名(LOCAL / CLAUDE …)→ 给人看的名字 */
@Composable
private fun providerNames(): (String) -> String {
    val local = stringResource(R.string.llm_local)
    val local2 = stringResource(R.string.llm_local_2)
    return { p ->
        when (runCatching { ApiKeyStore.LlmProviderId.valueOf(p) }.getOrNull()) {
            ApiKeyStore.LlmProviderId.LOCAL -> local
            ApiKeyStore.LlmProviderId.LOCAL_2 -> local2
            ApiKeyStore.LlmProviderId.CLAUDE -> "Claude"
            ApiKeyStore.LlmProviderId.GEMINI -> "Gemini"
            ApiKeyStore.LlmProviderId.OPENROUTER -> "OpenRouter"
            null -> p
        }
    }
}

private fun chars(n: Long): String = when {
    n >= 1_000_000 -> "%.1fM".format(n / 1_000_000.0)
    n >= 10_000 -> "%.0fk".format(n / 1_000.0)
    n >= 1_000 -> "%.1fk".format(n / 1_000.0)
    else -> n.toString()
}
