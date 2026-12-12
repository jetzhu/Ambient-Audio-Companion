package com.jetzhu.aac.ui.screen

import android.content.Context
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.audio.RecordingController
import com.jetzhu.aac.audio.RecordingState
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.records.EraseCounts
import com.jetzhu.aac.records.ForgetPreview
import com.jetzhu.aac.records.ForgetResult
import com.jetzhu.aac.records.ForgetRunner
import java.time.Instant
import com.jetzhu.aac.sync.SyncError
import com.jetzhu.aac.sync.SyncHello
import com.jetzhu.aac.sync.SyncRunner
import com.jetzhu.aac.sync.SyncStatus
import java.time.LocalDate
import java.util.Date
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * "忘掉一段"(FGT-1)的对话框从好几个地方打开:录音通知上的按钮(经 MainActivity)、时间线和笔记页的顶栏菜单、
 * 笔记卡片、设置页。它们都只是往这里放一个请求;对话框本身由 [MainScaffold] 托管([ForgetDialogHost])。
 *
 * 正在删、删完了的状态也放在这里,不放在对话框自己的 remember 里:屏幕转了、Activity 重建了,不会回到第一步。
 * 删除本身在 [ForgetRunner] 自己的协程里跑,界面没了也会删完。
 */
object ForgetUi {
    sealed interface Request {
        /** 让用户自己选:最近 10 分钟 / 最近 1 小时 / 自己选一段 */
        data object Choose : Request

        /** 已经定好的一段(一条笔记的时间),直接到确认那一步 */
        data class Span(val startMs: Long, val endMs: Long) : Request
    }

    sealed interface Outcome {
        data class Forgot(val result: ForgetResult) : Outcome
        data class Failed(val message: String) : Outcome
    }

    private const val TAG = "ForgetUi"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _request = MutableStateFlow<Request?>(null)
    val request: StateFlow<Request?> = _request.asStateFlow()

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    private val _outcome = MutableStateFlow<Outcome?>(null)
    val outcome: StateFlow<Outcome?> = _outcome.asStateFlow()

    fun open() {
        _request.value = Request.Choose
    }

    fun openSpan(startMs: Long, endMs: Long) {
        _request.value = Request.Span(startMs, endMs)
    }

    /** 关掉对话框(也收起上一次的结果)。正在删的不受影响。 */
    fun close() {
        _request.value = null
        _outcome.value = null
    }

    /**
     * 用户确认了:忘掉 [[startMs], [endMs])。[endMs] 给 [UNTIL_NOW] = 到动手的那一刻为止。
     * 已经有一次在跑时什么都不做。
     */
    fun run(context: Context, startMs: Long, endMs: Long) {
        if (!_running.compareAndSet(expect = false, update = true)) return
        val app = context.applicationContext
        _outcome.value = null
        scope.launch {
            _outcome.value = try {
                Outcome.Forgot(ForgetRunner.forget(app, startMs, endMs))
            } catch (e: Throwable) {
                Logger.w(TAG, "忘掉一段没有做成", e)
                Outcome.Failed(e.message ?: e.javaClass.simpleName)
            }
            _running.value = false
        }
    }

    /** "到现在为止":结束时间由 [ForgetRunner] 在动手的那一刻定 */
    const val UNTIL_NOW = Long.MAX_VALUE
}

private enum class Preset(val labelRes: Int, val minutes: Long?) {
    LAST_10(R.string.forget_last_10, 10),
    LAST_60(R.string.forget_last_60, 60),
    CUSTOM(R.string.forget_custom, null),
}

/** 放在 [MainScaffold] 里:有请求 / 正在删 / 刚删完时画出对应的对话框,否则什么都不画。 */
@Composable
fun ForgetDialogHost() {
    val request by ForgetUi.request.collectAsState()
    val running by ForgetUi.running.collectAsState()
    val outcome by ForgetUi.outcome.collectAsState()
    val o = outcome
    val r = request
    when {
        running -> AlertDialog(
            onDismissRequest = {},  // 删到一半不让关(关了也会删完,但用户看不到结果)
            confirmButton = {},
            title = { Text(stringResource(R.string.forget_title)) },
            text = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    Text(stringResource(R.string.forget_running), modifier = Modifier.padding(start = 16.dp))
                }
            },
        )
        o != null -> OutcomeDialog(o, onClose = ForgetUi::close)
        r != null -> key(r) { ForgetDialog(r, onClose = ForgetUi::close) }
    }
}

@Composable
private fun OutcomeDialog(outcome: ForgetUi.Outcome, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.forget_title)) },
        text = {
            Column(modifier = Modifier.testTag("forget_outcome")) {
                when (outcome) {
                    is ForgetUi.Outcome.Forgot -> {
                        val r = outcome.result
                        Text(stringResource(R.string.forget_done, r.segments, r.notes, r.audioFiles))
                        if (r.days.isNotEmpty()) {
                            Text(stringResource(R.string.forget_done_notes), style = MaterialTheme.typography.bodySmall)
                        }
                        if (r.audioFailed > 0) {
                            Text(
                                stringResource(R.string.forget_done_audio_failed, r.audioFailed),
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    is ForgetUi.Outcome.Failed ->
                        Text(stringResource(R.string.forget_failed, outcome.message), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.notes_close)) } },
    )
}

@Composable
private fun ForgetDialog(request: ForgetUi.Request, onClose: () -> Unit) {
    val context = LocalContext.current
    val zone = remember { ZoneId.systemDefault() }
    // "最近 10 分钟"从打开对话框的那一刻往前算:用户看确认页花掉的时间不会让开头往后挪
    val openedAt = remember { System.currentTimeMillis() }

    // 第二步要确认的一段;null = 还在第一步。结束时间 null = 到现在为止
    var chosen by remember {
        mutableStateOf<Pair<Long, Long?>?>(
            when (request) {
                ForgetUi.Request.Choose -> null
                is ForgetUi.Request.Span -> request.startMs to request.endMs
            }
        )
    }
    var preset by remember { mutableStateOf(Preset.LAST_10) }
    var from by remember {
        mutableStateOf(LocalDateTime.ofInstant(Instant.ofEpochMilli(openedAt - 30 * 60_000L), zone).truncatedTo(ChronoUnit.MINUTES))
    }
    var to by remember { mutableStateOf<LocalDateTime?>(null) }
    var problem by remember { mutableStateOf<Int?>(null) }

    val span = chosen
    if (span != null) {
        ConfirmStep(
            startMs = span.first,
            endMs = span.second,
            onCancel = onClose,
            onConfirm = { ForgetUi.run(context, span.first, span.second ?: ForgetUi.UNTIL_NOW) },
        )
        return
    }

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.forget_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(stringResource(R.string.forget_intro), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(8.dp))
                for (p in Preset.entries) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .selectable(selected = preset == p, onClick = { preset = p; problem = null }),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = preset == p, onClick = { preset = p; problem = null })
                        Text(stringResource(p.labelRes))
                    }
                }
                if (preset == Preset.CUSTOM) {
                    val nowMinute = LocalDateTime.now(zone).truncatedTo(ChronoUnit.MINUTES)
                    MomentRow(
                        label = stringResource(R.string.forget_from),
                        value = from,
                        zone = zone,
                        timeText = null,
                        onChange = { from = it; problem = null },
                    )
                    MomentRow(
                        label = stringResource(R.string.forget_to),
                        value = to ?: nowMinute,
                        zone = zone,
                        timeText = if (to == null) stringResource(R.string.forget_now) else null,
                        onChange = { to = it; problem = null },
                    )
                }
                problem?.let {
                    Text(stringResource(it), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                modifier = Modifier.testTag("forget_next"),
                onClick = {
                    val now = System.currentTimeMillis()
                    val minutes = preset.minutes
                    val start = if (minutes != null) openedAt - minutes * 60_000L else from.atZone(zone).toInstant().toEpochMilli()
                    // 结束时间选在将来 = 到现在为止(还没发生的不能忘)
                    val end = if (minutes != null) null else to?.atZone(zone)?.toInstant()?.toEpochMilli()?.takeIf { it < now }
                    problem = when {
                        start >= now -> R.string.forget_range_future
                        end != null && end <= start -> R.string.forget_range_invalid
                        else -> null
                    }
                    if (problem == null) chosen = start to end
                },
            ) { Text(stringResource(R.string.forget_next)) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.cancel)) } },
    )
}

/** 一行"从 / 到":日期和时间各一个按钮,点了弹系统的选择框。 */
@Composable
private fun MomentRow(label: String, value: LocalDateTime, zone: ZoneId, timeText: String?, onChange: (LocalDateTime) -> Unit) {
    val context = LocalContext.current
    val ms = value.atZone(zone).toInstant().toEpochMilli()
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, modifier = Modifier.width(36.dp))
        TextButton(onClick = {
            android.app.DatePickerDialog(
                context,
                { _, y, m, d -> onChange(LocalDateTime.of(LocalDate.of(y, m + 1, d), value.toLocalTime())) },
                value.year, value.monthValue - 1, value.dayOfMonth,
            ).apply { datePicker.maxDate = System.currentTimeMillis() }.show()
        }) {
            Text(DateUtils.formatDateTime(context, ms, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_ALL))
        }
        TextButton(onClick = {
            android.app.TimePickerDialog(
                context,
                { _, h, min -> onChange(LocalDateTime.of(value.toLocalDate(), LocalTime.of(h, min))) },
                value.hour, value.minute, DateFormat.is24HourFormat(context),
            ).show()
        }) {
            Text(timeText ?: DateUtils.formatDateTime(context, ms, DateUtils.FORMAT_SHOW_TIME))
        }
    }
}

/** 某一刻怎么写:今天的只写时间,别的日子带上日期。 */
private fun moment(context: Context, ms: Long): String =
    if (DateUtils.isToday(ms)) {
        DateUtils.formatDateTime(context, ms, DateUtils.FORMAT_SHOW_TIME)
    } else {
        DateUtils.formatDateTime(context, ms, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL)
    }

private fun duration(context: Context, ms: Long): String =
    if (ms < 90_000L) {
        context.getString(R.string.forget_dur_seconds, ((ms + 999) / 1000).toInt())
    } else {
        context.getString(R.string.forget_dur_minutes, ((ms + 30_000) / 60_000).toInt())
    }

/**
 * 第二步:说清楚会删掉什么、删了不能恢复、哪些够不着,用户再点一次才删。
 * @param endMs null = 到现在为止(到用户点下"忘掉"的那一刻)
 */
@Composable
private fun ConfirmStep(startMs: Long, endMs: Long?, onCancel: () -> Unit, onConfirm: () -> Unit) {
    val context = LocalContext.current
    val app = remember(context) { context.applicationContext }
    val rec by RecordingController.state.collectAsState()
    var preview by remember { mutableStateOf<ForgetPreview?>(null) }
    var failed by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(startMs, endMs) {
        try {
            preview = ForgetRunner.preview(app, startMs, endMs ?: ForgetUi.UNTIL_NOW)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            failed = e.message ?: e.javaClass.simpleName
        }
    }
    // 这一段碰到了正在录的那一片:它还没落盘,上面数不到它,要单独说一句
    val live = (rec as? RecordingState.Recording)?.let { (endMs ?: Long.MAX_VALUE) > it.currentSliceStartMs } == true
    val small = MaterialTheme.typography.bodySmall

    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(stringResource(R.string.forget_confirm_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()).testTag("forget_confirm")) {
                Text(
                    stringResource(
                        R.string.forget_confirm_range,
                        moment(context, startMs),
                        endMs?.let { moment(context, it) } ?: stringResource(R.string.forget_now),
                    ),
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(8.dp))
                val p = preview
                when {
                    failed != null -> Text(stringResource(R.string.forget_failed, failed.orEmpty()), color = MaterialTheme.colorScheme.error)
                    p == null -> Text(stringResource(R.string.forget_preview_loading), style = small)
                    else -> {
                        if (p.isEmpty) {
                            if (!live) Text(stringResource(R.string.forget_preview_nothing))
                        } else {
                            Text(
                                stringResource(
                                    R.string.forget_preview_counts,
                                    p.segments, p.notes, p.audioFiles, Formatter.formatShortFileSize(context, p.audioBytes),
                                )
                            )
                        }
                        if (p.aacTurns > 0) Text(stringResource(R.string.forget_preview_aac, p.aacTurns), style = small)
                        if (p.pages > 0) Text(stringResource(R.string.forget_preview_digest), style = small)
                        if (p.extraAudioMs >= 1000) {
                            Text(stringResource(R.string.forget_preview_extra_audio, duration(context, p.extraAudioMs)), style = small)
                        }
                        if (p.untranscribedOutside > 0) {
                            Text(
                                stringResource(R.string.forget_preview_untranscribed, p.untranscribedOutside),
                                style = small,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                }
                if (live) Text(stringResource(R.string.forget_preview_live), style = small)
                Spacer(Modifier.height(8.dp))
                Text(stringResource(R.string.forget_irreversible), color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.forget_limits), style = small, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        },
        confirmButton = {
            // 红色只在能点的时候用:不能点时用按钮自己的灰色,看得出来还不能点
            val ready = preview != null
            TextButton(enabled = ready, onClick = onConfirm, modifier = Modifier.testTag("forget_confirm_button")) {
                Text(stringResource(R.string.forget_confirm_button), color = if (ready) MaterialTheme.colorScheme.error else Color.Unspecified)
            }
        },
        dismissButton = { TextButton(onClick = onCancel) { Text(stringResource(R.string.cancel)) } },
    )
}

/**
 * 抹掉这部手机上的全部记录(HH-12)。和"忘掉一段"是两回事,入口只在设置页。
 * 第二步是打字:要输入指定的那个词,按钮才能点。只有没在录音时能做。
 *
 * 警告按实际情况说(HH-12):电脑上有这个人的归档时,说是哪台电脑、还有多少没交过去(那部分只在手机上);
 * 没有时说"这是唯一的一份"。
 *
 * @param onDone 抹完了,带一句给用户看的结果
 */
@Composable
fun EraseDialog(onDismiss: () -> Unit, onDone: (String) -> Unit) {
    val context = LocalContext.current
    val app = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    val rec by RecordingController.state.collectAsState()
    val idle = rec is RecordingState.Idle || rec is RecordingState.Error
    var counts by remember { mutableStateOf<EraseCounts?>(null) }
    var sync by remember { mutableStateOf<SyncStatus?>(null) }
    var typed by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val word = stringResource(R.string.erase_type_word)

    LaunchedEffect(Unit) {
        try {
            counts = ForgetRunner.eraseCounts(app)
            sync = SyncRunner.status(app)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            error = e.message ?: e.javaClass.simpleName
        }
    }
    val c = counts
    val small = MaterialTheme.typography.bodySmall

    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text(stringResource(R.string.erase_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()).testTag("erase_dialog")) {
                when {
                    c == null -> Text(stringResource(R.string.erase_loading), style = small)
                    c.isEmpty -> Text(stringResource(R.string.erase_nothing))
                    else -> {
                        Text(
                            stringResource(
                                R.string.erase_body_counts,
                                c.audioFiles, Formatter.formatShortFileSize(context, c.audioBytes), c.segments, c.notes, c.pages,
                            )
                        )
                        if (c.aacTurns > 0) Text(stringResource(R.string.erase_body_aac, c.aacTurns), style = small)
                        Spacer(Modifier.height(8.dp))
                        val sy = sync
                        if (sy?.computer != null && sy.pcKept != false) {
                            Text(stringResource(R.string.erase_body_pc_copy, sy.computer))
                            if (sy.pendingCaptures + sy.pendingNotes + sy.pendingAudio > 0) {
                                Text(
                                    stringResource(R.string.erase_body_pc_pending, sy.pendingCaptures, sy.pendingNotes, sy.pendingAudio),
                                    color = MaterialTheme.colorScheme.error,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        } else {
                            Text(
                                stringResource(R.string.erase_body_only_copy),
                                color = MaterialTheme.colorScheme.error,
                                fontWeight = FontWeight.Bold,
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.erase_body_kept), style = small)
                        Text(stringResource(R.string.forget_limits), style = small, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(8.dp))
                        if (!idle) {
                            Text(stringResource(R.string.erase_stop_first), color = MaterialTheme.colorScheme.error)
                        } else if (running) {
                            Text(stringResource(R.string.erase_running))
                        } else {
                            Text(stringResource(R.string.erase_type_prompt, word))
                            OutlinedTextField(
                                value = typed,
                                onValueChange = { typed = it },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("erase_word"),
                            )
                        }
                    }
                }
                error?.let { Text(stringResource(R.string.forget_failed, it), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            val ready = idle && !running && c != null && !c.isEmpty && typed.trim().equals(word, ignoreCase = true)
            TextButton(
                enabled = ready,
                modifier = Modifier.testTag("erase_button"),
                onClick = {
                    running = true
                    error = null
                    scope.launch {
                        try {
                            val r = ForgetRunner.eraseAll(app)
                            onDone(
                                if (r.audioFailed > 0) {
                                    context.getString(R.string.erase_done_failed, r.audioFailed)
                                } else {
                                    context.getString(R.string.erase_done)
                                }
                            )
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Throwable) {
                            error = e.message ?: e.javaClass.simpleName
                            running = false
                        }
                    }
                },
            ) { Text(stringResource(R.string.erase_button), color = if (ready) MaterialTheme.colorScheme.error else Color.Unspecified) }
        },
        dismissButton = {
            TextButton(enabled = !running, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}


/**
 * HH-12「抹掉我在家里电脑上的归档」:先连电脑问清楚那边有多少,说清楚删什么、留什么、哪些从此哪里都没有;
 * 第二步是打字。要连着电脑才做,电脑答了才算;连不上就不做,也不排队。做完这部手机改成"只处理不留"。
 */
@Composable
fun PcEraseDialog(computer: String, onDismiss: () -> Unit, onDone: (String) -> Unit) {
    val context = LocalContext.current
    val app = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    var info by remember { mutableStateOf<Result<SyncHello>?>(null) }
    var phoneFrom by remember { mutableStateOf<Long?>(null) }
    var typed by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val word = stringResource(R.string.erase_type_word)
    val small = MaterialTheme.typography.bodySmall

    LaunchedEffect(Unit) {
        phoneFrom = SyncRunner.oldestLocalRecordStart(app)
        info = SyncRunner.pcArchiveInfo(app)
    }
    fun day(ms: Long): String = DateFormat.getMediumDateFormat(context).format(Date(ms))
    val hello = info?.getOrNull()
    val stats = hello?.stats?.takeIf { hello.kept }

    AlertDialog(
        onDismissRequest = { if (!running) onDismiss() },
        title = { Text(stringResource(R.string.pc_erase_title)) },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState()).testTag("pc_erase_dialog")) {
                val r = info
                when {
                    r == null -> Text(stringResource(R.string.pc_erase_loading), style = small)
                    r.isFailure -> Text(
                        stringResource(R.string.pc_erase_unreachable, computer,
                            syncResultTextOf(context, (r.exceptionOrNull() as? SyncError)?.code)),
                        color = MaterialTheme.colorScheme.error,
                    )
                    stats == null -> Text(stringResource(R.string.pc_erase_nothing, hello?.computer ?: computer))
                    else -> {
                        Text(
                            stringResource(
                                R.string.pc_erase_counts, hello.computer, stats.captures, stats.audio,
                                Formatter.formatShortFileSize(context, stats.audioBytes), stats.segments, stats.notes,
                                stats.firstMs?.let(::day) ?: "–", stats.lastMs?.let(::day) ?: "–",
                            ),
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            phoneFrom?.let { stringResource(R.string.pc_erase_phone_from, day(it), stats.firstMs?.let(::day) ?: "–") }
                                ?: stringResource(R.string.pc_erase_phone_none),
                            color = MaterialTheme.colorScheme.error,
                            fontWeight = FontWeight.Bold,
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.pc_erase_kept), style = small)
                        Text(stringResource(R.string.pc_erase_after), style = small)
                        Spacer(Modifier.height(8.dp))
                        if (running) {
                            Text(stringResource(R.string.pc_erase_running))
                        } else {
                            Text(stringResource(R.string.erase_type_prompt, word))
                            OutlinedTextField(
                                value = typed,
                                onValueChange = { typed = it },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth().testTag("pc_erase_word"),
                            )
                        }
                    }
                }
                error?.let { Text(stringResource(R.string.pc_erase_failed, it), color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            val ready = !running && stats != null && typed.trim().equals(word, ignoreCase = true)
            TextButton(
                enabled = ready,
                modifier = Modifier.testTag("pc_erase_button"),
                onClick = {
                    running = true
                    error = null
                    scope.launch {
                        SyncRunner.erasePcArchive(app).onSuccess { res ->
                            val s = res.stats
                            onDone(
                                if (res.existed && s != null) {
                                    context.getString(R.string.pc_erase_done, hello?.computer ?: computer, s.captures, s.segments, s.notes)
                                } else {
                                    context.getString(R.string.pc_erase_done_none, hello?.computer ?: computer)
                                }
                            )
                        }.onFailure { e ->
                            error = syncResultTextOf(context, (e as? SyncError)?.code)
                            running = false
                        }
                    }
                },
            ) { Text(stringResource(R.string.pc_erase_button), color = if (ready) MaterialTheme.colorScheme.error else Color.Unspecified) }
        },
        dismissButton = {
            TextButton(enabled = !running, onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
