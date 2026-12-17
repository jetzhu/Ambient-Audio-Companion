package com.jetzhu.aac.ui.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.stt.ModelDownloader
import com.jetzhu.aac.stt.download.FailWhy
import com.jetzhu.aac.stt.download.ModelCatalog
import com.jetzhu.aac.stt.download.RowState
import com.jetzhu.aac.stt.download.SourceRanker
import com.jetzhu.aac.stt.download.SwitchWhy
import com.jetzhu.aac.stt.download.Tried
import com.jetzhu.aac.stt.download.TriedWhy

/**
 * 一个端侧模型的下载现状(docs/model-download-design.md 第 12 节):主行一句、需要时小字第二行、没下好时一个按钮,
 * 下面一行可点的"下载地址 ▸",展开后每个来源一行(测出来的速度 / 连不上 / 在用 / 上次用的)和自定义下载地址。
 * 下载中不放按钮、也不放"手动换地址":自动换就够,少一个让人迷惑的东西。
 */
@Composable
fun ModelDownloadBlock(
    modelId: String,
    status: ModelDownloader.Status,
    readyText: String,
    pendingText: String,
    buttonText: String,
    onDownload: () -> Unit,
) {
    val readyFrom by ModelDownloader.readyFromOf(modelId).collectAsState()
    val (main, second) = statusLines(modelId, status, readyText, pendingText, readyFrom)
    Text(
        main, style = MaterialTheme.typography.bodySmall,
        color = if (status is ModelDownloader.Status.Failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
    )
    if (second != null) {
        Text(second, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    val showButton = status is ModelDownloader.Status.Pending || status is ModelDownloader.Status.WaitingWifi ||
        status is ModelDownloader.Status.Failed
    if (showButton) {
        OutlinedButton(onClick = onDownload) {
            Text(if (status is ModelDownloader.Status.Failed) stringResource(R.string.dl_retry) else buttonText)
        }
    }
    SourcesPanel(modelId, status)
}

@Composable
private fun statusLines(
    modelId: String,
    s: ModelDownloader.Status,
    readyText: String,
    pendingText: String,
    readyFrom: String?,
): Pair<String, String?> = when (s) {
    is ModelDownloader.Status.Ready -> readyText to readyFrom?.let { stringResource(R.string.dl_from, it) }
    is ModelDownloader.Status.Pending -> pendingText to null
    is ModelDownloader.Status.WaitingWifi -> stringResource(R.string.mdl_waitwifi) to null
    is ModelDownloader.Status.Queued ->
        stringResource(if (modelId == ModelCatalog.SHERPA.id) R.string.dl_queued else R.string.dl_queued_after_live) to null
    is ModelDownloader.Status.Probing -> stringResource(R.string.dl_probing) to null
    is ModelDownloader.Status.Downloading -> {
        val eta = etaText(s.totalBytes - s.doneBytes, s.bps)
        val main = stringResource(R.string.dl_downloading, s.pct, s.source, speedText(s.bps), eta)
        val second = if (s.switches > 0 && s.lastSwitch != null) {
            stringResource(R.string.dl_switched, s.switches, s.lastSwitchFrom ?: "", switchWhyText(s.lastSwitch))
        } else null
        main to second
    }
    is ModelDownloader.Status.Verifying -> stringResource(R.string.dl_verifying) to null
    is ModelDownloader.Status.Extracting -> stringResource(R.string.dl_extracting) to null
    is ModelDownloader.Status.Failed -> {
        val main = if (s.why == FailWhy.NO_SPACE) stringResource(R.string.dl_failed_space, (s.needBytes / 1_000_000).coerceAtLeast(1))
        else stringResource(R.string.dl_failed_all, s.tried.size)
        main to s.tried.takeIf { it.isNotEmpty() }?.map { triedText(it) }?.joinToString(" · ")
    }
}

@Composable
private fun speedText(bps: Long): String =
    if (bps < 1_000_000) stringResource(R.string.dl_speed_kb, bps / 1000)
    else stringResource(R.string.dl_speed_mb, "%.1f".format(bps / 1_000_000.0))

@Composable
private fun etaText(left: Long, bps: Long): String {
    if (bps <= 0) return stringResource(R.string.dl_eta_unknown)
    val sec = left / bps
    return when {
        sec < 60 -> stringResource(R.string.dl_eta_sec, sec.coerceAtLeast(1))
        sec < 3600 -> stringResource(R.string.dl_eta_min, (sec + 59) / 60)
        else -> stringResource(R.string.dl_eta_long)
    }
}

@Composable
private fun switchWhyText(w: SwitchWhy): String = stringResource(
    when (w) {
        SwitchWhy.SLOW -> R.string.dl_why_slow
        SwitchWhy.ERROR -> R.string.dl_why_error
        SwitchWhy.BAD_FILE -> R.string.dl_why_bad
    },
)

@Composable
private fun triedText(t: Tried): String {
    val why = when (t.why) {
        TriedWhy.SLOW -> stringResource(R.string.dl_tried_slow)
        TriedWhy.CONNECT -> stringResource(R.string.dl_tried_connect)
        TriedWhy.BAD_FILE -> stringResource(R.string.dl_tried_bad)
        TriedWhy.NOT_FOUND -> stringResource(R.string.dl_tried_notfound, t.code ?: 404)
        TriedWhy.HTTP_ERROR -> stringResource(R.string.dl_tried_http, t.code ?: 0)
        TriedWhy.NO_SPACE -> stringResource(R.string.dl_tried_space)
    }
    return "${t.label} $why"
}

/** "下载地址 ▸":展开后每个来源一行 + 自定义下载地址 */
@Composable
private fun SourcesPanel(modelId: String, status: ModelDownloader.Status) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    Text(
        stringResource(if (open) R.string.dl_sources_open else R.string.dl_sources),
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.clickable { open = !open }.padding(vertical = 6.dp),
    )
    if (!open) return
    val probed by ModelDownloader.rowsOf(modelId).collectAsState()
    val inUse by ModelDownloader.inUseOf(modelId).collectAsState()
    val rows = probed.ifEmpty { remember(modelId) { ModelDownloader.memoryRows(context, modelId) } }
    Column(Modifier.padding(start = 8.dp)) {
        for (r in rows) {
            val state = when (r.state) {
                RowState.OK -> speedText(r.bps ?: 0)
                RowState.UNREACHABLE -> stringResource(R.string.dl_row_unreachable)
                RowState.WRONG_FILE -> stringResource(R.string.dl_row_wrong)
                RowState.NOT_FOUND -> stringResource(R.string.dl_row_notfound)
                RowState.UNTESTED -> r.memBps?.let { stringResource(R.string.dl_row_mem, speedText(it)) }
                    ?: stringResource(R.string.dl_row_untested)
            }
            val tags = buildList {
                if (inUse == r.id && status is ModelDownloader.Status.Downloading) add(stringResource(R.string.dl_row_inuse))
                if (r.lastUsed) add(stringResource(R.string.dl_row_last))
            }.joinToString(" ")
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(if (r.id == SourceRanker.CUSTOM_ID) stringResource(R.string.dl_src_custom) else r.label, style = MaterialTheme.typography.bodySmall)
                Text("$state $tags".trim(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        CustomUrlField(modelId)
    }
}

@Composable
private fun CustomUrlField(modelId: String) {
    val context = LocalContext.current
    var text by remember(modelId) { mutableStateOf(ModelDownloader.customUrl(context, modelId)) }
    var note by remember(modelId) { mutableStateOf<Int?>(null) }
    OutlinedTextField(
        value = text,
        onValueChange = { text = it; note = null },
        label = { Text(stringResource(R.string.dl_custom_title)) },
        placeholder = { Text(stringResource(R.string.dl_custom_hint)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
    )
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        TextButton(onClick = {
            note = when (ModelDownloader.setCustomUrl(context, modelId, text)) {
                null -> R.string.dl_custom_cleared
                is ModelCatalog.Custom.Ok -> R.string.dl_custom_saved
                ModelCatalog.Custom.NotHttps -> R.string.dl_custom_https
                ModelCatalog.Custom.Unsupported -> R.string.dl_custom_unsupported
                ModelCatalog.Custom.Invalid -> R.string.dl_custom_invalid
            }
        }) { Text(stringResource(R.string.dl_custom_save)) }
        note?.let {
            Text(
                stringResource(it), style = MaterialTheme.typography.labelSmall,
                color = if (it == R.string.dl_custom_saved || it == R.string.dl_custom_cleared) MaterialTheme.colorScheme.onSurfaceVariant
                else MaterialTheme.colorScheme.error,
            )
        }
    }
}
