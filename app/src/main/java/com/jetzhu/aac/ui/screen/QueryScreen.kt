package com.jetzhu.aac.ui.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.ClickableText
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material3.OutlinedButton
import com.jetzhu.aac.audio.ClipPlayer
import kotlinx.coroutines.launch
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.ask.AskEngine
import com.jetzhu.aac.ask.AskResult
import com.jetzhu.aac.ask.AskRunner
import com.jetzhu.aac.ask.AskTools
import com.jetzhu.aac.ask.Citation
import com.jetzhu.aac.ask.Excerpt
import com.jetzhu.aac.ask.PcRecords
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.query.LlmRouter
import com.jetzhu.aac.records.RecordStore

/**
 * 问答(第 3 步):在手机持有的记录里找答案,回答带出处,点出处看原话(QA-1、QA-4、QA-5、NOTE-15 的看原话部分)。
 */
@Composable
fun QueryScreen() {
    val context = LocalContext.current
    val turns by AskRunner.turns.collectAsState()
    val running by AskRunner.running.collectAsState()
    var question by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var opened by remember { mutableStateOf<Excerpt?>(null) }
    val scroll = rememberScrollState()

    LaunchedEffect(turns.size, running) { scroll.animateScrollTo(scroll.maxValue) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scroll)
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 页面标题在顶栏上;这里只放"新对话"
        if (turns.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { AskRunner.reset(); error = null }) { Text(stringResource(R.string.query_new)) }
            }
        }
        if (turns.isEmpty()) {
            Text(
                stringResource(R.string.query_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        for (turn in turns) TurnCard(turn, onOpen = { opened = it })

        running?.let { r ->
            QuestionBubble(r.question)
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text(progressText(r.progress), style = MaterialTheme.typography.bodySmall)
            }
        }

        error?.let {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("⚠ $it", modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium) }
        }

        OutlinedTextField(
            value = question,
            onValueChange = { question = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = {
                Text(stringResource(if (turns.isEmpty()) R.string.query_placeholder else R.string.query_followup_hint))
            },
            minLines = 2,
            maxLines = 6,
        )
        Button(
            modifier = Modifier.fillMaxWidth(),
            enabled = running == null && question.isNotBlank(),
            onClick = {
                error = null
                if (!LlmRouter.hasAnyProvider(context)) {
                    error = context.getString(R.string.query_no_key)
                } else if (AskRunner.ask(context, question)) {
                    question = ""
                }
            },
        ) { Text(stringResource(R.string.query_ask), style = MaterialTheme.typography.titleMedium) }
        Text(
            stringResource(R.string.query_cloud_note),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    opened?.let { SourceDialog(it, onDismiss = { opened = null }) }
}

@Composable
private fun progressText(p: AskEngine.Progress): String = when {
    p.step == 0 -> stringResource(R.string.query_step_search)
    p.tool != null -> stringResource(R.string.query_step_tool, p.tool)
    else -> stringResource(R.string.query_step_model, p.step)
}

@Composable
private fun QuestionBubble(text: String) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier.fillMaxWidth(),
    ) { Text(text, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium) }
}

@Composable
private fun TurnCard(turn: AskResult, onOpen: (Excerpt) -> Unit) {
    QuestionBubble(turn.question)
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (turn.error != null) {
                Text(stringResource(R.string.query_failed, turn.error), style = MaterialTheme.typography.bodyMedium)
                return@Column
            }
            if (turn.looseFormat) Warning(stringResource(R.string.query_loose))
            val body = turn.answer.ifBlank { stringResource(R.string.query_not_found) }
            val text = withCitationNumbers(body, turn.citations)
            ClickableText(
                text = text,
                style = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onPrimaryContainer),
                onClick = { offset ->
                    text.getStringAnnotations(CITE, offset, offset).firstOrNull()?.item?.toIntOrNull()?.let { n ->
                        turn.citations.firstOrNull { it.number == n }?.let { onOpen(it.excerpt) }
                    }
                },
            )
            if (turn.unknownHandles.isNotEmpty()) Warning(stringResource(R.string.query_unknown_cites, turn.unknownHandles.size))
            if (turn.uncited) Warning(stringResource(R.string.query_uncited))
            if (turn.truncated) Warning(stringResource(R.string.query_truncated))
            when (turn.coverage) {
                AskTools.Coverage.PC_AND_PHONE -> Text(
                    stringResource(R.string.query_coverage_pc),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                AskTools.Coverage.PHONE_PC_UNREACHABLE -> Warning(stringResource(R.string.query_coverage_phone_only))
                AskTools.Coverage.PHONE -> {}
            }
            if (turn.citations.isNotEmpty()) {
                Text(stringResource(R.string.query_sources), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                for (c in turn.citations) SourceLine(c, onOpen)
            }
            Text(
                stringResource(R.string.query_meta, turn.toolCalls + 1, turn.excerptsShown, turn.elapsedMs / 1000.0),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun Warning(text: String) {
    Text("⚠ $text", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
}

@Composable
private fun SourceLine(c: Citation, onOpen: (Excerpt) -> Unit) {
    val context = LocalContext.current
    val tools = remember { AskTools(AacDatabase.get(context.applicationContext), RecordStore.get(context.applicationContext)) }
    val e = c.excerpt
    Text(
        "[${c.number}] ${tools.stamp(e.startMs)} · ${kindLabel(e)}:${e.text.take(80)}",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.primary,
        maxLines = 2,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onOpen(e) }
            .padding(vertical = 2.dp),
    )
}

@Composable
private fun kindLabel(e: Excerpt): String = when (e.kind) {
    Excerpt.Kind.SENTENCE -> stringResource(R.string.query_source_sentence)
    Excerpt.Kind.ITEM -> stringResource(R.string.query_source_item, AskEngine.itemKindName(e.label))
    Excerpt.Kind.NOTE -> stringResource(R.string.query_source_note, e.label.orEmpty())
    Excerpt.Kind.DAY -> stringResource(R.string.query_source_day, e.label.orEmpty())
}

private const val CITE = "cite"

/** 回答里的 [S12][S13] 换成 [1][2](可点);没给过的编号换成 [?]。 */
private fun withCitationNumbers(answer: String, citations: List<Citation>): AnnotatedString {
    val numberOf = citations.associate { it.excerpt.handle to it.number }
    val bracket = Regex("[\\[【]([^\\]】]{1,80})[\\]】]")
    val handle = Regex("\\b([SIND]\\d{1,5})\\b")
    return buildAnnotatedString {
        var last = 0
        for (m in bracket.findAll(answer)) {
            val handles = handle.findAll(m.groupValues[1].uppercase()).map { it.groupValues[1] }.toList()
            if (handles.isEmpty()) continue
            append(answer.substring(last, m.range.first))
            for (h in handles) {
                val n = numberOf[h]
                if (n == null) {
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("[?]") }
                } else {
                    pushStringAnnotation(CITE, n.toString())
                    withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = androidx.compose.ui.graphics.Color(0xFF1565C0))) { append("[$n]") }
                    pop()
                }
            }
            last = m.range.last + 1
        }
        append(answer.substring(last))
    }
}

/** 播放这一刻前后的录音(音频还在时);关掉对话框就停 */
@Composable
private fun PlayRow(atMs: Long) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val playing by ClipPlayer.playing.collectAsState()
    var available by remember(atMs) { mutableStateOf<Boolean?>(null) }
    var failed by remember(atMs) { mutableStateOf(false) }
    LaunchedEffect(atMs) { available = ClipPlayer.available(context, atMs) }
    DisposableEffect(atMs) { onDispose { ClipPlayer.stop() } }
    when (available) {
        null -> {}
        false -> Text(stringResource(R.string.query_audio_gone), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        true -> {
            if (playing == atMs) {
                OutlinedButton(onClick = { ClipPlayer.stop() }) { Text(stringResource(R.string.query_audio_stop)) }
            } else {
                OutlinedButton(onClick = {
                    failed = false
                    scope.launch { if (!ClipPlayer.play(context, atMs)) failed = true }
                }) { Text(stringResource(R.string.query_audio_play)) }
            }
            if (failed) Text(stringResource(R.string.query_audio_failed), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

/** 点出处:看那一刻前后的原话,音频还在的话可以听(NOTE-15)。记录已经不在了就说不在了。 */
@Composable
private fun SourceDialog(e: Excerpt, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val tools = remember { AskTools(AacDatabase.get(app), RecordStore.get(app)) }
    val fromPc = PcRecords.isPc(e)
    var around by remember(e) { mutableStateOf<List<SourceLineText>?>(null) }
    val stillThere = remember(e) { mutableStateOf(true) }
    LaunchedEffect(e) {
        val center = e.startMs
        val local: suspend () -> List<SourceLineText> = {
            if (e.kind == Excerpt.Kind.DAY) emptyList()
            else AacDatabase.get(app).transcriptDao().listBetween(center - 3 * 60_000L, center + 3 * 60_000L)
                .filter { (it.qwenText ?: it.text).isNotBlank() }
                .map { SourceLineText(it.absoluteStartMs, it.qwenText?.takeIf { q -> q.isNotBlank() } ?: it.text) }
        }
        if (fromPc) {
            // 这条材料是电脑上的(手机上可能早就清掉了):向电脑要那一刻前后的原话;连不上就看手机上有的
            val r = try {
                PcRecords.get(app).call(
                    "around",
                    org.json.JSONObject().put("kind", PcRecords.kindName(e.kind)).put("ref", PcRecords.pcRef(e))
                        .put("atMs", center).put("windowMs", 3 * 60_000L),
                )
            } catch (x: java.io.IOException) {
                null
            }
            if (r == null) {
                around = local()
            } else {
                stillThere.value = r.optBoolean("exists")
                val arr = r.optJSONArray("sentences") ?: org.json.JSONArray()
                around = (0 until arr.length()).map { i -> arr.getJSONObject(i).let { SourceLineText(it.optLong("startMs"), it.optString("text")) } }
            }
        } else {
            around = local()
            stillThere.value = when (e.kind) {
                Excerpt.Kind.SENTENCE -> AacDatabase.get(app).searchDao().segmentTexts(listOfNotNull(e.ref.toLongOrNull())).isNotEmpty()
                Excerpt.Kind.ITEM -> AacDatabase.get(app).noteDao().listLiveItemsByIds(listOf(e.ref.substringAfter('/'))).isNotEmpty()
                Excerpt.Kind.NOTE -> RecordStore.get(app).note(e.ref) != null
                Excerpt.Kind.DAY -> RecordStore.get(app).pageById(e.ref) != null
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.query_source_close)) } },
        title = { Text(stringResource(R.string.query_source_title, tools.stamp(e.startMs), kindLabel(e)), style = MaterialTheme.typography.titleSmall) },
        text = {
            Column(
                Modifier
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!stillThere.value) {
                    Text(stringResource(if (fromPc) R.string.query_source_gone_pc else R.string.query_source_gone), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    return@Column
                }
                if (e.kind != Excerpt.Kind.SENTENCE) {
                    Text(e.text + (e.extra?.let { "($it)" } ?: ""), style = MaterialTheme.typography.bodyMedium)
                }
                if (e.kind != Excerpt.Kind.DAY) PlayRow(e.startMs)
                val lines = around.orEmpty()
                if (lines.isNotEmpty()) {
                    Text(stringResource(R.string.query_source_context), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                    // 离这一刻最近的那句加粗
                    val nearest = lines.minByOrNull { kotlin.math.abs(it.atMs - e.startMs) }
                    for (s in lines) {
                        val t = tools.stamp(s.atMs).takeLast(5)
                        Text(
                            "$t  ${s.text}",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = if (s === nearest) FontWeight.Bold else FontWeight.Normal,
                        )
                    }
                }
            }
        },
    )
}

/** 出处框里的一行原话(手机上的或电脑上的) */
private class SourceLineText(val atMs: Long, val text: String)
