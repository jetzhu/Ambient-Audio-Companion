package com.jetzhu.aac.ui.screen

import androidx.compose.material3.Icon
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.Icons
import com.jetzhu.aac.converse.ConversationController
import androidx.compose.foundation.clickable
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.ask.AskModels
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.layout.Box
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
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
import com.jetzhu.aac.ui.text.ReadingAnchor
import com.jetzhu.aac.ui.text.ReadingChrome
import com.jetzhu.aac.ui.text.ReadingTextScope
import com.jetzhu.aac.ui.text.ReadingZoomChip
import com.jetzhu.aac.ui.text.readingZoomScroll
import com.jetzhu.aac.ui.text.rememberReadingAnchor
import com.jetzhu.aac.ui.text.rememberReadingZoom

/**
 * 问答(第 3 步):在手机持有的记录里找答案,回答带出处,点出处看原话(QA-1、QA-4、QA-5、NOTE-15 的看原话部分)。
 *
 * 文字大小(2026-12-22):一问一答(问题、回答、边出边显示的回答、出处、提醒、谁答的)按「阅读文字大小」放大,
 * 和时间线、笔记共用一个,两根手指捏也能调(见 ReadingText)。不放大的是界面部件:顶上的模型选择和「新对话」、
 * 说明文字、对话开关那张卡、「念不出来」的提示、输入框和「问」按钮、回答卡片里的「查了再答」「念」按钮、看原话的对话框。
 */
@Composable
fun QueryScreen(onStartConversation: () -> Unit = {}) {
    val context = LocalContext.current
    val turns by AskRunner.turns.collectAsState()
    val running by AskRunner.running.collectAsState()
    var question by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var opened by remember { mutableStateOf<Excerpt?>(null) }
    val scroll = rememberScrollState()
    val zoom = rememberReadingZoom(scroll, "Ask")

    // 有新的一问、回答又出了几个字:滚到最底下。正在用两根手指缩放时、手抬起来后临时垫的空白还在收的时候先等一等:
    // 捏的时候和"手指下面的字不动"打架;收空白时 maxValue 里还算着空白,会滚进空白、再被拉回来
    LaunchedEffect(turns.size, running) {
        snapshotFlow { zoom.busy }.first { !it }
        scroll.animateScrollTo(scroll.maxValue)
    }
    // 进页面就叫醒选的那个自己的模型(路打开、冷着的模型载入),第一问不至于因为慢被换掉(CONV-9)
    LaunchedEffect(Unit) {
        AskRunner.warm(context)
        // 设置里开着「进这一页就开始」(默认关)
        if (ApiKeyStore.isConvStartOnOpen(context) && !ConversationController.isOn) onStartConversation()
    }

  Box(Modifier.fillMaxSize()) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            // = verticalScroll(scroll),再接上双指缩放文字(整页都能捏,按手指下面的字定位)
            .readingZoomScroll(zoom, scroll)
            // (捏的时候在开头 / 末尾临时垫的空白由 readingZoomScroll 加在这层留白外面,平时 0)
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 页面标题在顶栏上;这里放模型选择和"新对话"
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            ModelPicker(Modifier.weight(1f))
            if (turns.isNotEmpty()) {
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

        // 一问一答:按阅读文字大小放大(ReadingTextScope 不另起一层布局,里面的卡片照样是这一列里的一项)
        ReadingTextScope(zoom) {
            // 每一轮的文字登记给双指缩放时用的 key:第几轮(新对话会清空、只往后加,序号不会错位)
            turns.forEachIndexed { i, turn ->
                TurnCard(turn, key = "turn$i", onOpen = { opened = it },
                    onLookupAgain = { if (running == null) AskRunner.askAgainWithLookup(context, turn) })
            }

            running?.let { r ->
                QuestionBubble(r.question, r.spoken, rememberReadingAnchor(RUNNING_KEY, 0))
                if (r.partial.isNotBlank()) {
                    // 回答边出边显示(出处编号最后才换成能点的)
                    val a = rememberReadingAnchor(RUNNING_KEY, 1)
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(r.partial, modifier = Modifier.padding(14.dp).testTag("conv_partial").then(a.modifier),
                            style = MaterialTheme.typography.bodyMedium, onTextLayout = a.onTextLayout)
                    }
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(progressText(r.progress), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }

            error?.let {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("⚠ $it", modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium) }
            }
        }

        // 念不出来(缺这种语言的离线语音、语音引擎用不了):写明,给「打开语音设置」
        VoiceNotices()

        ConversationBar(onStartConversation)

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
    // 捏的时候顶上中间的百分比(不放大;浮在内容上面)
    ReadingZoomChip(zoom, Modifier.align(Alignment.TopCenter).padding(top = 12.dp))
  }

    opened?.let { SourceDialog(it, onDismiss = { opened = null }) }
}

/** 正在回答的那一轮登记文字用的 key */
private const val RUNNING_KEY = "running"

@Composable
private fun progressText(p: AskEngine.Progress): String = when {
    p.tool != null -> stringResource(R.string.query_step_search)
    else -> stringResource(R.string.query_step_model, p.step)
}

@Composable
private fun QuestionBubble(text: String, spoken: Boolean = false, anchor: ReadingAnchor = ReadingAnchor.NONE) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.Top) {
            // 说的还是打的(CONV-1:两种在同一条线里)
            Text("[" + stringResource(if (spoken) R.string.conv_spoken else R.string.conv_typed) + "] ",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(text, style = MaterialTheme.typography.bodyMedium, modifier = anchor.modifier, onTextLayout = anchor.onTextLayout)
        }
    }
}

@Composable
private fun TurnCard(turn: AskResult, key: String, onOpen: (Excerpt) -> Unit, onLookupAgain: () -> Unit) {
    QuestionBubble(turn.question, turn.spoken, rememberReadingAnchor(key, 0))
    val answerAnchor = rememberReadingAnchor(key, 1)
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (turn.error != null) {
                Text(stringResource(R.string.query_failed, turn.error), style = MaterialTheme.typography.bodyMedium)
                return@Column
            }
            if (turn.stopped && turn.answer.isBlank()) {
                // 还没出字就被停下了(说的一轮,用户让 AAC 停下或者对话结束了):只写一句,不是"没找到"
                Text(stringResource(R.string.query_stopped_blank), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("conv_stopped_mark"))
                return@Column
            }
            if (turn.looseFormat) Warning(stringResource(R.string.query_loose))
            val body = turn.answer.ifBlank { stringResource(R.string.query_not_found) }
            val text = withCitationNumbers(body, turn.citations)
            ClickableText(
                text = text,
                style = MaterialTheme.typography.bodyMedium.copy(color = MaterialTheme.colorScheme.onPrimaryContainer),
                modifier = answerAnchor.modifier,
                onTextLayout = answerAnchor.onTextLayout,
                onClick = { offset ->
                    text.getStringAnnotations(CITE, offset, offset).firstOrNull()?.item?.toIntOrNull()?.let { n ->
                        turn.citations.firstOrNull { it.number == n }?.let { onOpen(it.excerpt) }
                    }
                },
            )
            // 没出完就被停下的:写明(下面的出处、谁答的照常)
            if (turn.stopped) Text(stringResource(R.string.query_stopped), style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("conv_stopped_mark"))
            if (turn.unknownHandles.isNotEmpty()) Warning(stringResource(R.string.query_unknown_cites, turn.unknownHandles.size))
            if (turn.uncited) Warning(stringResource(R.string.query_uncited))
            if (turn.onlyAacSources) Warning(stringResource(R.string.query_only_aac_sources))
            if (turn.truncated) Warning(stringResource(R.string.query_truncated))
            if (turn.lookedUp) when (turn.coverage) {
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
            // 查没查过记录(CONV-10);没查的可以要求查了再答
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (turn.lookedUp) stringResource(R.string.conv_looked_up, turn.citations.size) else stringResource(R.string.conv_not_looked_up),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f).testTag("conv_lookup_mark"),
                )
                // 按钮不跟着阅读文字放大
                if (!turn.lookedUp) ReadingChrome {
                    TextButton(onClick = onLookupAgain, modifier = Modifier.testTag("conv_lookup_again")) {
                        Text(stringResource(R.string.conv_lookup_again), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { AnsweredBy(turn) }
                // 「念」:把这一条念出来(CONV-13)
                if (turn.answer.isNotBlank()) ReadingChrome {
                    val ctx = LocalContext.current
                    TextButton(onClick = { com.jetzhu.aac.converse.SpeechOut.sayAll(ctx, turn.answer) }, modifier = Modifier.testTag("conv_read_aloud")) {
                        Text(stringResource(R.string.conv_read_aloud), style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
}

/** 每个回答下面:谁答的,换过没有(CONV-9) */
@Composable
private fun AnsweredBy(turn: AskResult) {
    val by = turn.answeredBy ?: return
    val text = if (turn.fallbackFrom.isEmpty()) stringResource(R.string.ask_answered_by, by)
        else stringResource(R.string.ask_fallback, turn.fallbackFrom.joinToString("、"), by)
    Text(text, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.testTag("ask_answered_by"))
}

/**
 * 问答页顶上的模型选择(CONV-9):配好的、远程开关允许的每一个,加「无」(跟设置里的顺序)。选了就记住。
 * 选的那个后来用不了了:当成「无」,并写明。
 */
@Composable
private fun ModelPicker(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var open by remember { mutableStateOf(false) }
    var version by remember { mutableIntStateOf(0) }
    val choices = remember(version) { AskModels.choices(context) }
    val pick = remember(version) { AskModels.pick(context) }
    val gone = remember(version) { AskModels.pickUnavailable(context) }
    val none = stringResource(R.string.ask_model_none)
    Column(modifier) {
        Box {
            OutlinedButton(onClick = { version++; open = true }, modifier = Modifier.testTag("ask_model_picker")) {
                Text(stringResource(R.string.ask_model_label, pick?.let { AskModels.label(context, it) } ?: stringResource(R.string.ask_model_none_short)),
                    maxLines = 1, style = MaterialTheme.typography.labelLarge)
            }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                DropdownMenuItem(text = { Text(none) }, onClick = {
                    ApiKeyStore.setAskPick(context, null); open = false; version++
                })
                for (id in choices) {
                    DropdownMenuItem(text = { Text(AskModels.label(context, id)) }, onClick = {
                        ApiKeyStore.setAskPick(context, id); open = false; version++
                        AskRunner.warm(context)
                    })
                }
            }
        }
        if (gone != null) {
            Text(stringResource(R.string.ask_model_unavailable, AskModels.label(context, gone)),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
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
    Excerpt.Kind.ASSISTANT -> stringResource(R.string.query_source_aac)
}

private const val CITE = "cite"

/** 回答里的 [S12][S13] 换成 [1][2](可点);没给过的编号换成 [?]。 */
private fun withCitationNumbers(answer: String, citations: List<Citation>): AnnotatedString {
    val numberOf = citations.associate { it.excerpt.handle to it.number }
    return buildAnnotatedString {
        var last = 0
        // 哪些算出处编号由 AskEngine.cites 定(和核对出处用的是同一个规则,AAC 自己的回答 [A1] 也在里面)
        for (m in AskEngine.cites(answer)) {
            append(answer.substring(last, m.range.first))
            for (h in m.handles) {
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
                Excerpt.Kind.ASSISTANT -> AacDatabase.get(app).assistantTurnDao().getById(e.ref) != null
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


/**
 * 「念不出来」的提示(CONV-13):回答的那种语言手机上没有离线语音,或者语音引擎整个用不了。
 * 每种缺的语言一张卡;× 关掉后这种语言不再提示,直到下一次对话或点「念」。文字不会送去网上合成(这一条不变)。
 */
@Composable
private fun VoiceNotices() {
    val context = LocalContext.current
    val issues by com.jetzhu.aac.converse.SpeechOut.voiceIssues.collectAsState()
    // 从语音设置回来(或者别的时候回到前台):再查一遍,装好了的提示就收起来
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) com.jetzhu.aac.converse.SpeechOut.recheckVoiceIssues(context)
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    // 语言名用界面文字的语言写(跟随系统、系统是法语时界面是中文,语言名也要中文)
    val shown = java.util.Locale.forLanguageTag(stringResource(R.string.ui_locale_tag))
    for (issue in issues) {
        val noEngine = issue is com.jetzhu.aac.converse.SpeechOut.VoiceIssue.NoEngine
        val langName = (issue as? com.jetzhu.aac.converse.SpeechOut.VoiceIssue.MissingVoice)?.let {
            java.util.Locale.forLanguageTag(it.lang).getDisplayLanguage(shown).ifBlank { it.lang }
        }
        val text = if (langName != null) stringResource(R.string.conv_voice_missing, langName) else stringResource(R.string.conv_voice_no_engine)
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
            modifier = Modifier.fillMaxWidth().testTag("conv_voice_notice"),
        ) {
            Row(Modifier.padding(start = 12.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f).padding(top = 8.dp)) {
                    // 对话时多半没看屏幕:读屏软件出来时念一下
                    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    TextButton(
                        onClick = { com.jetzhu.aac.converse.SpeechOut.openVoiceSettings(context, engineMissing = noEngine,
                            lang = (issue as? com.jetzhu.aac.converse.SpeechOut.VoiceIssue.MissingVoice)?.lang) },
                        modifier = Modifier.testTag("conv_voice_open_settings"),
                    ) { Text(stringResource(R.string.conv_voice_open_settings)) }
                }
                androidx.compose.material3.IconButton(
                    onClick = { com.jetzhu.aac.converse.SpeechOut.dismissVoiceIssue(issue) },
                    modifier = Modifier.testTag("conv_voice_close"),
                ) {
                    Icon(Icons.Default.Close, contentDescription =
                        if (langName != null) stringResource(R.string.conv_voice_close, langName) else stringResource(R.string.conv_voice_close_engine))
                }
            }
        }
    }
}

/** 说话对话的开关和状态(CONV-16、CONV-17):没在对话时是「开始对话」,在对话时写明在听 / 在想 / 在说,带「结束」 */
@Composable
private fun ConversationBar(onStart: () -> Unit) {
    val st by ConversationController.state.collectAsState()
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer),
        modifier = Modifier.fillMaxWidth().testTag("conv_bar"),
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            when (val s = st) {
                is ConversationController.State.Off, is ConversationController.State.Unavailable -> {
                    val note = when (s) {
                        is ConversationController.State.Unavailable -> when (s.why) {
                            ConversationController.Why.NO_RECOGNISER -> stringResource(R.string.conv_unavail_recogniser)
                            ConversationController.Why.NO_MODEL -> stringResource(R.string.conv_unavail_model)
                            ConversationController.Why.NO_MIC_PERMISSION -> stringResource(R.string.conv_unavail_mic)
                        }
                        is ConversationController.State.Off -> when (s.reason) {
                            null -> null
                            ConversationController.EndReason.NO_SPEECH -> stringResource(R.string.conv_ended_no_speech)
                            ConversationController.EndReason.USER -> stringResource(R.string.conv_ended_user)
                            ConversationController.EndReason.RECORDING_STOPPED -> stringResource(R.string.conv_ended_recording)
                            ConversationController.EndReason.FORGOTTEN -> stringResource(R.string.conv_ended_forgotten)
                            ConversationController.EndReason.SCREEN_OFF_TOO_LONG -> stringResource(R.string.conv_ended_screen_off)
                            ConversationController.EndReason.NOT_RECORDING -> stringResource(R.string.conv_ended_not_recording)
                        }
                        else -> null
                    }
                    Button(onClick = onStart, modifier = Modifier.fillMaxWidth().testTag("conv_start")) {
                        Icon(Icons.Default.Mic, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.conv_start))
                    }
                    note?.let { Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("conv_note")) }
                    HotWordSwitch()
                }
                else -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            conversationStateText(s),
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 3,
                            modifier = Modifier.weight(1f).testTag("conv_state"),
                        )
                        // 在想、在查记录时也有:那时按「停」是不要这一轮了(CONV-4)。只在"在说"时有的话,
                        // 查记录那十几秒、两句之间的空当里按钮会不见
                        if (s == ConversationController.State.Speaking || s == ConversationController.State.Thinking ||
                            s == ConversationController.State.LookingUp) {
                            TextButton(onClick = { ConversationController.stopSpeaking() }, modifier = Modifier.testTag("conv_stop_speaking")) {
                                Text(stringResource(R.string.conv_stop_speaking))
                            }
                        }
                        TextButton(onClick = { ConversationController.stop() }, modifier = Modifier.testTag("conv_end")) {
                            Text(stringResource(R.string.conv_end))
                        }
                    }
                    if (s is ConversationController.State.Hearing) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { ConversationController.sendNow() }, modifier = Modifier.testTag("conv_send_now")) {
                                Text(stringResource(R.string.conv_send_now))
                            }
                            TextButton(onClick = { ConversationController.dropTurn() }, modifier = Modifier.testTag("conv_drop")) {
                                Text(stringResource(R.string.conv_drop))
                            }
                        }
                    }
                    // 按读音相近的唤醒词开始的:写明听到了什么(只在屏幕上,不写日志、不存)
                    val heard by com.jetzhu.aac.converse.HotWordWatch.heard.collectAsState()
                    heard?.takeIf { it.isNotBlank() }?.let {
                        Text(stringResource(R.string.conv_heard_by_sound, it), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.testTag("conv_heard"))
                    }
                    Text(stringResource(R.string.conv_timeline_note), style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** 唤醒词开关(CONV-18;jet 定的:就在「对话」页上,默认关) */
@Composable
private fun HotWordSwitch() {
    val context = androidx.compose.ui.platform.LocalContext.current
    var on by remember { mutableStateOf(ApiKeyStore.isConvHotWordOn(context)) }
    var trying by remember { mutableStateOf(false) }
    var name by remember { mutableStateOf(ApiKeyStore.getConvHotWordName(context)) }
    if (trying) com.jetzhu.aac.ui.screen.HotWordTryDialog(onDismiss = { trying = false; name = ApiKeyStore.getConvHotWordName(context) })
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.conv_hotword, name), style = MaterialTheme.typography.bodyMedium)
            Text(stringResource(if (on) R.string.conv_hotword_on_hint else R.string.conv_hotword_off_hint),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = { trying = true }, modifier = Modifier.testTag("conv_hotword_try")) {
            Text(stringResource(R.string.hw_try_button))
        }
        androidx.compose.material3.Switch(
            checked = on,
            onCheckedChange = { v ->
                ApiKeyStore.setConvHotWordOn(context, v); on = v
                com.jetzhu.aac.converse.HotWordWatch.refresh(context)
            },
            modifier = Modifier.testTag("conv_hotword_switch"),
        )
    }
}

@Composable
fun conversationStateText(s: ConversationController.State): String = when (s) {
    ConversationController.State.Starting -> stringResource(R.string.conv_state_starting)
    ConversationController.State.Listening -> stringResource(R.string.conv_state_listening)
    is ConversationController.State.Hearing -> if (s.interim.isBlank()) stringResource(R.string.conv_state_listening)
        else stringResource(R.string.conv_state_hearing, s.interim)
    ConversationController.State.Thinking -> stringResource(R.string.conv_state_thinking)
    ConversationController.State.LookingUp -> stringResource(R.string.conv_state_looking_up)
    ConversationController.State.Speaking -> stringResource(R.string.conv_state_speaking)
    else -> ""
}
