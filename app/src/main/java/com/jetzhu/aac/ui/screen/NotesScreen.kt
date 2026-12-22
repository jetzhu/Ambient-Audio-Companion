package com.jetzhu.aac.ui.screen

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.NoteItemEntity
import com.jetzhu.aac.data.NoteWithItems
import com.jetzhu.aac.data.PageEntity
import com.jetzhu.aac.data.TranscriptWithTime
import com.jetzhu.aac.notes.DayPlan
import com.jetzhu.aac.notes.DayReport
import com.jetzhu.aac.notes.DigestResult
import com.jetzhu.aac.notes.MiniMarkdown
import com.jetzhu.aac.notes.NotesRunner
import com.jetzhu.aac.notes.SectionState
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.records.DayClock
import com.jetzhu.aac.records.NoteItemKind
import com.jetzhu.aac.records.PageKind
import com.jetzhu.aac.records.RecordStore
import com.jetzhu.aac.ui.text.ReadingAnchor
import com.jetzhu.aac.ui.text.ReadingChrome
import com.jetzhu.aac.ui.text.ReadingText
import com.jetzhu.aac.ui.text.ReadingTextScope
import com.jetzhu.aac.ui.text.ReadingZoomChip
import com.jetzhu.aac.ui.text.currentReadingScale
import com.jetzhu.aac.ui.text.contentPadding
import com.jetzhu.aac.ui.text.readingPinchZoom
import com.jetzhu.aac.ui.text.rememberReadingAnchor
import com.jetzhu.aac.ui.text.rememberReadingZoom
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private const val TAG = "NotesScreen"

/** 条目在卡片里按这个顺序分组显示 */
private val KIND_ORDER = listOf(
    NoteItemKind.ACTION to R.string.notes_kind_action,
    NoteItemKind.DECISION to R.string.notes_kind_decision,
    NoteItemKind.PERSON to R.string.notes_kind_person,
    NoteItemKind.FACT to R.string.notes_kind_fact,
)

private val HOUR_MINUTE: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")
private val HOUR_MINUTE_SECOND: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss")

private fun todayKey(): String = DayClock.dayKey(System.currentTimeMillis(), ZoneId.systemDefault())

private fun clock(ms: Long, zone: ZoneId, format: DateTimeFormatter = HOUR_MINUTE): String =
    Instant.ofEpochMilli(ms).atZone(zone).format(format)

/**
 * 笔记 tab:按天看 App 写的笔记和这一天的摘要(NOTE-1 到 NOTE-4)。
 * 怎么切段、什么时候写、用户改过的怎么保留,都在 notes/NoteGenerator 和 records/RecordStore;
 * 这里只管显示,并把用户的操作(勾待办、改 / 删条目、删笔记、现在写)交过去。
 *
 * 文字大小(2026-12-22):列表里的字按「阅读文字大小」放大(和时间线、问答共用一个,两根手指捏也能调,见 ReadingText)。
 * 放大的是要读的东西:摘要、笔记的标题 / 概要 / 条目、这一天的状况说明。不放大的是界面部件:顶上选哪一天那一排、
 * 「现在写」按钮、卡片上的「⋮」菜单、勾选框、各个对话框(它们跟着系统字体大小)。
 */
@Composable
fun NotesScreen() {
    val context = LocalContext.current
    val app = remember(context) { context.applicationContext }
    val scope = rememberCoroutineScope()
    val store = remember(app) { RecordStore.get(app) }
    val db = remember(app) { AacDatabase.get(app) }
    val locale = LocalConfiguration.current.locales[0] ?: Locale.getDefault()

    var today by remember { mutableStateOf(todayKey()) }
    var dayKey by rememberSaveable { mutableStateOf(todayKey()) }
    var plan by remember { mutableStateOf<DayPlan?>(null) }
    var prevDay by remember { mutableStateOf<String?>(null) }
    var nextDay by remember { mutableStateOf<String?>(null) }
    var blocker by remember { mutableStateOf(NotesRunner.Blocker.NONE) }
    var trigger by remember { mutableStateOf(ApiKeyStore.RepassTrigger.ASAP) }
    var message by remember { mutableStateOf<String?>(null) }
    val running by NotesRunner.running.collectAsState()
    val progress by NotesRunner.progress.collectAsState()

    var deletingNote by remember { mutableStateOf<NoteWithItems?>(null) }
    var deletingDigest by remember { mutableStateOf<PageEntity?>(null) }
    var editingItem by remember { mutableStateOf<NoteItemEntity?>(null) }
    var sourceOf by remember { mutableStateOf<NoteWithItems?>(null) }
    // 双指缩放文字要拿着列表的滚动状态,所以提到这里。以前列表在"读这一天"时整个拿掉、读完重建,换一天自然回到顶上;
    // 现在状态留着,换一天时自己滚回顶上。
    // 注意:切到别的 tab 再回来时,这一天要重新读(先显示转圈、列表是空的),滚动位置会被夹回顶上 —— 和以前一样,不保留
    val listState = rememberLazyListState()
    val zoom = rememberReadingZoom(listState, "Notes")
    var shownDay by rememberSaveable { mutableStateOf(dayKey) }
    LaunchedEffect(dayKey) {
        if (shownDay != dayKey) { shownDay = dayKey; listState.scrollToItem(0) }
    }

    // 打开笔记页时看一眼有没有该写的(受触发时机设置约束,自己限频)
    LaunchedEffect(Unit) {
        NotesRunner.maybeRun(app, "notes-page")
    }

    // 这一天的内容:笔记或摘要变了、一轮写完了、每过一分钟(有的段到时间了),都重新看一遍
    LaunchedEffect(dayKey) {
        plan = null
        message = null
        val (wideStart, wideEnd) = DayClock.widest(dayKey)
        val everyMinute = flow {
            while (true) {
                emit(Unit)
                delay(60_000)
            }
        }
        combine(
            store.observeNotesBetween(wideStart, wideEnd),
            store.observePagesOfKind(PageKind.DAY, 1),
            NotesRunner.running,
            everyMinute,
            db.forgetDao().observeCount(),   // 忘掉了一段:哪怕那一段里没有笔记,"这一天忘掉了的时间"也要跟着变
        ) { _, _, _, _, _ -> }.collectLatest {
            try {
                today = todayKey()
                val zone = ZoneId.systemDefault()
                val (dayStart, dayEnd) = DayClock.range(dayKey, zone)
                val loaded = NotesRunner.plan(app, dayKey)
                val (b, t) = withContext(Dispatchers.IO) { NotesRunner.blocker(app) to ApiKeyStore.getRepassTrigger(app) }
                val before = db.recordingDao().latestWithTextBefore(dayStart)
                val after = db.recordingDao().earliestWithTextFrom(dayEnd)
                // 前一天 / 后一天:跳到最近的有录音的那一天,中间空着的日子不用一天天翻
                prevDay = before?.let { c ->
                    DayClock.dayKey(c.startTime, DayClock.zone(c.timeZone, zone)).takeIf { it < dayKey } ?: DayClock.shift(dayKey, -1)
                }
                nextDay = if (dayKey >= today) null else {
                    (after?.let { c -> DayClock.dayKey(c.startTime, DayClock.zone(c.timeZone, zone)) }?.takeIf { it > dayKey } ?: today)
                        .coerceAtMost(today)
                }
                blocker = b
                trigger = t
                plan = loaded
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Logger.w(TAG, "读这一天的笔记失败", e)
            }
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // --- 哪一天 ---
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(enabled = prevDay != null, onClick = { prevDay?.let { dayKey = it } }) {
                Icon(Icons.Default.ChevronLeft, contentDescription = stringResource(R.string.notes_prev_day))
            }
            Text(
                text = if (dayKey == today) {
                    stringResource(R.string.notes_today) + " · " + dayLabel(dayKey, stringResource(R.string.notes_date_pattern), locale)
                } else {
                    dayLabel(dayKey, stringResource(R.string.notes_date_pattern), locale)
                },
                modifier = Modifier.weight(1f).testTag("notes_day"),
                textAlign = TextAlign.Center,
                style = MaterialTheme.typography.titleMedium,
            )
            if (dayKey != today) {
                TextButton(onClick = { dayKey = today }) { Text(stringResource(R.string.notes_today)) }
            }
            IconButton(enabled = nextDay != null, onClick = { nextDay?.let { dayKey = it } }) {
                Icon(Icons.Default.ChevronRight, contentDescription = stringResource(R.string.notes_next_day))
            }
        }

        val p = plan
        if (p == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Column
        }

        // 左右的留白放进 contentPadding(不用 Modifier.padding):整个宽度都能捏,手指按在边上也算
      Box(Modifier.fillMaxSize()) {
       ReadingTextScope(zoom) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize().readingPinchZoom(zoom),
            // 左右留白 + 捏的时候在开头 / 末尾临时垫的空白(平时 0;排版时才读,见 ReadingZoom.startSlackPx)
            contentPadding = zoom.contentPadding(PaddingValues(horizontal = 16.dp)),
            // 卡片之间的空隙跟着字放大,但慢一些(和时间线一样,见 ReadingText.spacing)
            verticalArrangement = Arrangement.spacedBy(ReadingText.spacing(12.dp)),
        ) {
            item(key = "status") {
                StatusBlock(
                    plan = p,
                    blocker = blocker,
                    trigger = trigger,
                    running = running,
                    progress = progress?.takeIf { it.dayKey == dayKey },
                    message = message,
                    onWrite = {
                        message = null
                        val job = NotesRunner.startDay(app, dayKey)
                        scope.launch {
                            val report = job.await()
                            message = if (report == null) context.getString(R.string.notes_busy) else describe(context, report)
                        }
                    },
                )
            }
            p.digest?.let { page ->
                item(key = DIGEST_KEY) {
                    DigestCard(page = page, stale = p.digestStale, onDelete = { deletingDigest = page })
                }
            }
            items(p.notes, key = { it.note.id }) { note ->
                NoteCard(
                    note = note,
                    zone = p.zoneAt(note.note.startMs),
                    onToggle = { item, done -> scope.launch { store.setItemDone(item.id, done) } },
                    onEditItem = { editingItem = it },
                    onSource = { sourceOf = note },
                    // 这条笔记的时间 = 它那一段第一句话的开始到最后一句话的结束;+1 让正好在结束那一毫秒开始的话也算在里面
                    onForget = { ForgetUi.openSpan(note.note.startMs, note.note.endMs + 1) },
                    onDelete = { deletingNote = note },
                )
            }
            item(key = "end") { Spacer(Modifier.height(24.dp)) }
        }
       }
        // 捏的时候顶上中间的百分比(不放大,不挡选日期那一排:它在列表外面、上面)
        ReadingZoomChip(zoom, Modifier.align(Alignment.TopCenter).padding(top = 12.dp))
      }
    }

    // --- 对话框 ---
    deletingNote?.let { note ->
        ConfirmDialog(
            title = stringResource(R.string.notes_delete_title),
            body = stringResource(R.string.notes_delete_body),
            onConfirm = {
                deletingNote = null
                scope.launch { store.deleteNote(note.note.id) }
            },
            onDismiss = { deletingNote = null },
        )
    }
    deletingDigest?.let { page ->
        ConfirmDialog(
            title = stringResource(R.string.notes_digest_delete_title),
            body = stringResource(R.string.notes_digest_delete_body),
            onConfirm = {
                deletingDigest = null
                scope.launch { store.deletePage(page.id) }
            },
            onDismiss = { deletingDigest = null },
        )
    }
    editingItem?.let { item ->
        EditItemDialog(
            item = item,
            onSave = { text ->
                editingItem = null
                scope.launch { store.editItemText(item.id, text) }
            },
            onRemove = {
                editingItem = null
                scope.launch { store.dismissItem(item.id) }
            },
            onDismiss = { editingItem = null },
        )
    }
    sourceOf?.let { note ->
        SourceDialog(note = note, zone = plan?.zoneAt?.invoke(note.note.startMs) ?: ZoneId.systemDefault(), db = db, onDismiss = { sourceOf = null })
    }
}

private fun dayLabel(dayKey: String, pattern: String, locale: Locale): String = try {
    LocalDate.parse(dayKey).format(DateTimeFormatter.ofPattern(pattern, locale))
} catch (e: Exception) {
    dayKey
}

/** 一轮「现在写」的结果,说成一句话。 */
private fun describe(context: Context, r: DayReport): String {
    val parts = ArrayList<String>()
    if (r.written > 0) parts += context.getString(R.string.notes_result_written, r.written)
    if (r.empty > 0) parts += context.getString(R.string.notes_result_empty, r.empty)
    if (r.kept > 0) parts += context.getString(R.string.notes_result_kept, r.kept)
    when (r.digest) {
        DigestResult.WRITTEN -> parts += context.getString(R.string.notes_result_digest)
        DigestResult.FAILED -> parts += context.getString(R.string.notes_result_digest_failed)
        else -> Unit
    }
    r.stoppedBy?.let { parts += context.getString(R.string.notes_result_stopped, it) }
    return if (parts.isEmpty() && r.failed == 0) context.getString(R.string.notes_result_nothing) else parts.joinToString(" ")
}

/** 这一天的状况:写不了的原因、还有几段没写、「现在写」和进度。没什么可说时什么都不画。 */
@Composable
private fun StatusBlock(
    plan: DayPlan,
    blocker: NotesRunner.Blocker,
    trigger: ApiKeyStore.RepassTrigger,
    running: Boolean,
    progress: NotesRunner.Progress?,
    message: String?,
    onWrite: () -> Unit,
) {
    val pending = plan.todo + plan.waiting
    val open = plan.sections.any { it.state == SectionState.OPEN }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
        // 这一天有什么
        when {
            plan.notes.isNotEmpty() -> Unit
            !plan.hasSpeech -> Text(stringResource(R.string.notes_no_speech), color = quiet)
            plan.sections.all { it.state == SectionState.SHORT || it.state == SectionState.EMPTY } ->
                Text(stringResource(R.string.notes_nothing_to_note), color = quiet)
            else -> Text(stringResource(R.string.notes_none_yet), color = quiet)
        }
        // 还有什么没写
        if (plan.todo > 0) Text(stringResource(R.string.notes_pending, plan.todo), style = MaterialTheme.typography.bodySmall)
        if (plan.waiting > 0) {
            val why = plan.sections.firstOrNull { it.state == SectionState.WAITING }?.detail?.takeIf { it.isNotBlank() }
                ?.let { stringResource(R.string.notes_waiting_why, it) }.orEmpty()
            Text(stringResource(R.string.notes_waiting, plan.waiting, why), style = MaterialTheme.typography.bodySmall)
        }
        if (open) Text(stringResource(R.string.notes_open), style = MaterialTheme.typography.bodySmall, color = quiet)
        val onPc = plan.sections.count { it.state == SectionState.ON_PC }
        if (onPc > 0) Text(stringResource(R.string.notes_on_pc, onPc), style = MaterialTheme.typography.bodySmall, color = quiet)
        // 这一天里忘掉了的时间:只有时间。让人知道这里本来有过东西、是自己删的,不是没录上
        if (plan.forgotten.isNotEmpty()) {
            val spans = plan.forgotten.joinToString("、") { (s, e) -> clock(s, plan.zone) + "–" + clock(e, plan.zone) }
            Text(
                stringResource(R.string.notes_forgotten, spans),
                style = MaterialTheme.typography.bodySmall,
                color = quiet,
                modifier = Modifier.testTag("notes_forgotten"),
            )
        }
        if (plan.digest != null && plan.digestStale && pending == 0) {
            Text(stringResource(R.string.notes_digest_stale), style = MaterialTheme.typography.bodySmall, color = quiet)
        }

        val somethingToWrite = pending > 0 || plan.digestStale
        when {
            running -> {
                Text(
                    if (progress != null && progress.total > 0) {
                        stringResource(R.string.notes_writing, progress.done, progress.total)
                    } else {
                        stringResource(R.string.notes_writing_plain)
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                if (progress != null && progress.total > 0) {
                    LinearProgressIndicator(progress = { progress.done.toFloat() / progress.total }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            !somethingToWrite -> Unit
            // 写不了:说清楚是哪个设置(NOTE-13)
            blocker == NotesRunner.Blocker.NO_MODEL ->
                Text(stringResource(R.string.notes_blocker_no_model), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            blocker == NotesRunner.Blocker.REMOTE_OFF ->
                Text(stringResource(R.string.notes_blocker_remote_off), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            else -> {
                when (trigger) {
                    ApiKeyStore.RepassTrigger.MANUAL ->
                        Text(stringResource(R.string.notes_trigger_manual), style = MaterialTheme.typography.bodySmall, color = quiet)
                    ApiKeyStore.RepassTrigger.WIFI_CHARGING ->
                        Text(stringResource(R.string.notes_trigger_wifi), style = MaterialTheme.typography.bodySmall, color = quiet)
                    ApiKeyStore.RepassTrigger.ASAP -> Unit
                }
                // 按钮是界面部件:不跟着阅读文字放大
                ReadingChrome {
                    Button(onClick = onWrite, modifier = Modifier.testTag("notes_write_now")) {
                        Text(stringResource(R.string.notes_write_now))
                    }
                }
            }
        }
        message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

@Composable
private fun DigestCard(page: PageEntity, stale: Boolean, onDelete: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().testTag("notes_digest"),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.notes_digest_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                OverflowMenu(listOf(stringResource(R.string.notes_digest_delete) to onDelete))
            }
            SelectionContainer {
                Column(modifier = Modifier.padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    // 每一块登记给双指缩放(按手指下的那个字定位);key 和列表里这一项的 key 一样
                    MiniMarkdown.blocks(page.body).forEachIndexed { i, block ->
                        val a = rememberReadingAnchor(DIGEST_KEY, i + 1)
                        when (block) {
                            is MiniMarkdown.Block.Heading -> Text(
                                rich(block.text),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(top = 6.dp).then(a.modifier),
                                onTextLayout = a.onTextLayout,
                            )
                            is MiniMarkdown.Block.Bullet -> Row {
                                Text("•", modifier = Modifier.width(bulletWidth()), style = MaterialTheme.typography.bodyMedium)
                                Text(rich(block.text), style = MaterialTheme.typography.bodyMedium, modifier = a.modifier, onTextLayout = a.onTextLayout)
                            }
                            is MiniMarkdown.Block.Paragraph ->
                                Text(rich(block.text), style = MaterialTheme.typography.bodyMedium, modifier = a.modifier, onTextLayout = a.onTextLayout)
                        }
                    }
                }
            }
            page.generator?.let { WrittenBy(it) }
        }
    }
}

/** 列表里摘要那一项的 key(双指缩放登记文字时也用它) */
private const val DIGEST_KEY = "digest"

/**
 * 圆点那一列的宽度:跟着阅读文字放大(250% 时 35sp 的圆点放不进 16dp,会把字挤歪)。
 * 设置里的字号(系统字体大小)本来就没让它跟着变,这里也只乘阅读文字的倍数。
 */
@Composable
private fun bulletWidth() = 16.dp * currentReadingScale()

private fun rich(text: String): AnnotatedString = buildAnnotatedString {
    for ((piece, bold) in MiniMarkdown.spans(text)) {
        if (bold) withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(piece) } else append(piece)
    }
}

@Composable
private fun WrittenBy(generator: String) {
    Text(
        stringResource(R.string.notes_written_by, generator),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp),
    )
}

@Composable
private fun NoteCard(
    note: NoteWithItems,
    zone: ZoneId,
    onToggle: (NoteItemEntity, Boolean) -> Unit,
    onEditItem: (NoteItemEntity) -> Unit,
    onSource: () -> Unit,
    onForget: () -> Unit,
    onDelete: () -> Unit,
) {
    val n = note.note
    val items = note.sortedItems
    Card(modifier = Modifier.fillMaxWidth().testTag("notes_card")) {
        Column(modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    clock(n.startMs, zone) + " – " + clock(n.endMs, zone),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                OverflowMenu(
                    listOf(
                        stringResource(R.string.notes_menu_source) to onSource,
                        // 两种删法分开写(FGT-3):删这条笔记只动笔记;忘掉这段时间连转写和录音一起删
                        stringResource(R.string.notes_menu_delete) to onDelete,
                        stringResource(R.string.notes_menu_forget) to onForget,
                    )
                )
            }
            Column(modifier = Modifier.padding(end = 12.dp)) {
                // 标题、概要、每一条都登记给双指缩放(key = 列表里这张卡的 key;条目按它在这张卡里的先后编号)
                val titleAnchor = rememberReadingAnchor(n.id, 0)
                Text(n.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
                    modifier = titleAnchor.modifier, onTextLayout = titleAnchor.onTextLayout)
                if (n.summary.isNotBlank()) {
                    val a = rememberReadingAnchor(n.id, 1)
                    Text(n.summary, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp).then(a.modifier),
                        onTextLayout = a.onTextLayout)
                }
                for ((kind, label) in KIND_ORDER) {
                    val ofKind = items.filter { it.kind == kind }
                    if (ofKind.isEmpty()) continue
                    Text(
                        stringResource(label),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                    for (item in ofKind) {
                        val a = rememberReadingAnchor(n.id, 2 + items.indexOf(item))
                        ItemRow(item = item, anchor = a, onToggle = { onToggle(item, it) }, onEdit = { onEditItem(item) })
                    }
                }
                n.generator?.let { WrittenBy(it) }
            }
        }
    }
}

@Composable
private fun ItemRow(item: NoteItemEntity, anchor: ReadingAnchor, onToggle: (Boolean) -> Unit, onEdit: () -> Unit) {
    val action = item.kind == NoteItemKind.ACTION
    Row(verticalAlignment = if (action) Alignment.CenterVertically else Alignment.Top, modifier = Modifier.fillMaxWidth()) {
        if (action) {
            Checkbox(checked = item.done, onCheckedChange = onToggle)
        } else {
            // 圆点对着第一行字,不是对着整条的中间
            Text("•", modifier = Modifier.width(bulletWidth()).padding(top = 4.dp), style = MaterialTheme.typography.bodyMedium)
        }
        Column(modifier = Modifier.weight(1f).clickable(onClick = onEdit).padding(vertical = 4.dp)) {
            Text(
                item.text,
                style = MaterialTheme.typography.bodyMedium,
                textDecoration = if (item.done) TextDecoration.LineThrough else null,
                color = if (item.done) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                modifier = anchor.modifier,
                onTextLayout = anchor.onTextLayout,
            )
            val extra = listOfNotNull(
                item.owner?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.notes_action_owner, it) },
                item.due?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.notes_action_due, it) },
            )
            if (extra.isNotEmpty()) {
                Text(extra.joinToString("  ·  "), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun OverflowMenu(entries: List<Pair<String, () -> Unit>>) = ReadingChrome {
    // 「⋮」和弹出来的菜单是界面部件:不跟着阅读文字放大(菜单弹在别处,但字体是从这里带过去的)
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { open = true }) {
            Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.menu_more))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            for ((label, action) in entries) {
                DropdownMenuItem(text = { Text(label) }, onClick = { open = false; action() })
            }
        }
    }
}

@Composable
private fun ConfirmDialog(title: String, body: String, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(R.string.notes_delete), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** 改一条的文字,或者删掉这一条。改过 / 删掉的条目以后重新生成时照用户的来(REC-5a)。 */
@Composable
private fun EditItemDialog(item: NoteItemEntity, onSave: (String) -> Unit, onRemove: () -> Unit, onDismiss: () -> Unit) {
    var text by remember(item.id) { mutableStateOf(item.text) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.notes_item_edit_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = text, onValueChange = { text = it }, modifier = Modifier.fillMaxWidth(), maxLines = 6)
                Text(
                    stringResource(R.string.notes_item_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TextButton(onClick = onRemove) {
                    Text(stringResource(R.string.notes_item_remove), color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            TextButton(enabled = text.isNotBlank() && text.trim() != item.text, onClick = { onSave(text.trim()) }) {
                Text(stringResource(R.string.set_save))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) } },
    )
}

/** 这条笔记是照哪些话写的:它覆盖的那段时间里的转写。 */
@Composable
private fun SourceDialog(note: NoteWithItems, zone: ZoneId, db: AacDatabase, onDismiss: () -> Unit) {
    var lines by remember(note.note.id) { mutableStateOf<List<TranscriptWithTime>?>(null) }
    LaunchedEffect(note.note.id) {
        lines = try {
            db.transcriptDao().listBetween(note.note.startMs, note.note.endMs)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            emptyList()
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.notes_source_title)) },
        text = {
            val shown = lines?.mapNotNull { l ->
                (l.qwenText?.takeIf { it.isNotBlank() } ?: l.text).takeIf { it.isNotBlank() }?.let { l.absoluteStartMs to it }
            }
            when {
                shown == null -> CircularProgressIndicator()
                shown.isEmpty() -> Text(stringResource(R.string.notes_source_empty))
                else -> SelectionContainer {
                    Column(
                        modifier = Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        for ((at, text) in shown) {
                            Column {
                                Text(
                                    clock(at, zone, HOUR_MINUTE_SECOND),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(text, style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.notes_close)) } },
    )
}
