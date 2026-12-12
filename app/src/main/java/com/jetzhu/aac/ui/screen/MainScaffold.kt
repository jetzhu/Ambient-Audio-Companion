package com.jetzhu.aac.ui.screen

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.QuestionAnswer
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Translate
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.navigation.NavGraph.Companion.findStartDestination
import com.jetzhu.aac.R
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.jetzhu.aac.audio.RecordingController
import com.jetzhu.aac.audio.RecordingState
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.stt.GoogleLiveTranscriber
import com.jetzhu.aac.stt.ModelDownloader
import com.jetzhu.aac.stt.TranslationManager
import kotlinx.coroutines.launch

private enum class Tab(
    val route: String,
    val labelRes: Int,
    val icon: ImageVector,
) {
    TIMELINE("timeline", R.string.nav_timeline, Icons.Default.Mic),
    NOTES("notes", R.string.nav_notes, Icons.Default.EditNote),
    QUERY("query", R.string.nav_query, Icons.Default.QuestionAnswer),
    SETTINGS("settings", R.string.nav_settings, Icons.Default.Settings),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScaffold() {
    val context = LocalContext.current
    val app = remember(context) { context.applicationContext }
    val navController = rememberNavController()
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = backStack?.destination?.route ?: Tab.TIMELINE.route
    val recState by RecordingController.state.collectAsState()

    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    // 录音所需权限(RECORD_AUDIO 硬必需;通知/来电监听缺了仅功能降级)
    val requiredPerms = remember {
        buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
            add(Manifest.permission.READ_PHONE_STATE)
        }.toTypedArray()
    }
    var pendingStart by remember { mutableStateOf(false) }
    var pendingConversation by remember { mutableStateOf(false) }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        val granted = result[Manifest.permission.RECORD_AUDIO] == true
        if (granted && pendingConversation) {
            pendingConversation = false; pendingStart = false
            com.jetzhu.aac.converse.ConversationController.start(app)
        } else if (granted && pendingStart) {
            pendingStart = false
            RecordingController.start(app)
        } else if (!granted) {
            pendingStart = false; pendingConversation = false
            val msg = context.getString(R.string.perm_mic_needed)
            scope.launch { snackbarHostState.showSnackbar(msg) }
        }
    }
    val onStart: () -> Unit = onStart@{
        val missing = requiredPerms.any {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing) {
            pendingStart = true
            permLauncher.launch(requiredPerms)
            return@onStart
        }
        RecordingController.start(app)
    }

    // 开始对话(CONV-3):没在录要先有麦克风权限,和时间线上的按钮同一条路
    val onStartConversation: () -> Unit = conv@{
        val missing = requiredPerms.any {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingConversation = true
            permLauncher.launch(requiredPerms)
            return@conv
        }
        com.jetzhu.aac.converse.ConversationController.start(app)
    }

    val showStartFab = currentRoute == Tab.TIMELINE.route &&
        (recState is RecordingState.Idle || recState is RecordingState.Error)

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = when (currentRoute) {
                            Tab.TIMELINE.route -> stringResource(R.string.app_title)
                            Tab.NOTES.route -> stringResource(R.string.nav_notes)
                            Tab.QUERY.route -> stringResource(R.string.nav_query)
                            else -> stringResource(R.string.nav_settings)
                        },
                        fontWeight = FontWeight.Bold,
                    )
                },
                actions = {
                    if (currentRoute == Tab.TIMELINE.route) TimelineTopBarActions(context)
                    if (currentRoute == Tab.TIMELINE.route || currentRoute == Tab.NOTES.route) {
                        MoreMenu(context, withInputLanguage = currentRoute == Tab.TIMELINE.route)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                ),
            )
        },
        bottomBar = {
            Column {
                RecordCapsule(
                    state = recState,
                    entryUnitMs = ApiKeyStore.getPauseDurationMs(context),
                    onPauseEntry = { RecordingController.pause(app, ApiKeyStore.getPauseDurationMs(context)) },
                    onResume = { RecordingController.resume(app) },
                    onStop = { RecordingController.stop(app) },
                    onAdjust = { delta ->
                        if (delta >= 0) RecordingController.pause(app, delta)
                        else RecordingController.reducePause(app, -delta)
                    },
                    onVoice = { RecordingController.voicePause(app) },
                )
                NavigationBar {
                    Tab.entries.forEach { tab ->
                        NavigationBarItem(
                            selected = currentRoute == tab.route,
                            onClick = {
                                if (currentRoute != tab.route) {
                                    navController.navigate(tab.route) {
                                        popUpTo(navController.graph.findStartDestination().id) {
                                            saveState = true
                                        }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                            },
                            icon = { Icon(tab.icon, contentDescription = stringResource(tab.labelRes)) },
                            label = { Text(stringResource(tab.labelRes)) },
                        )
                    }
                }
            }
        },
        floatingActionButton = {
            if (showStartFab) {
                ExtendedFloatingActionButton(
                    onClick = onStart,
                    icon = { Icon(Icons.Default.Mic, contentDescription = null) },
                    text = { Text(stringResource(R.string.rec_start)) },
                )
            }
        },
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = Tab.TIMELINE.route,
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            composable(Tab.TIMELINE.route) { HomeScreen() }
            composable(Tab.NOTES.route) { NotesScreen() }
            composable(Tab.QUERY.route) { QueryScreen(onStartConversation) }
            composable(Tab.SETTINGS.route) { SettingsScreen() }
        }
    }

    // 「忘掉一段」的对话框:从通知、顶栏菜单、笔记卡片、设置页都能打开(见 ForgetUi)
    ForgetDialogHost()
}

/**
 * 时间线顶栏右侧:`[原文▾]` 输出翻译显示切换 —— 仅"翻译已启用"时出现(默认关 → 不显示,占位待 ML Kit)。
 */
@Composable
private fun TimelineTopBarActions(context: android.content.Context) {
    // 输出翻译显示模式(扁平 5 选项,目标语言显式;仅启用时出现)
    val transEnabled by TranslationManager.enabled.collectAsState()
    val mode by TranslationManager.mode.collectAsState()
    if (transEnabled) {
        var open by remember { mutableStateOf(false) }
        TextButton(onClick = { open = true }) {
            Icon(Icons.Default.Translate, contentDescription = null, modifier = Modifier.padding(end = 4.dp))
            Text(stringResource(mode.labelRes))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            ApiKeyStore.TransMode.entries.forEach { m ->
                val label = stringResource(m.labelRes)
                DropdownMenuItem(
                    text = { Text(if (m == mode) "$label ✓" else label) },
                    onClick = {
                        TranslationManager.setMode(context, m)
                        open = false
                    },
                )
            }
        }
    }

}

/**
 * 顶栏的 `⋮`(时间线和笔记页):
 * - 「忘掉一段…」(FGT-1)。
 * - [withInputLanguage] 且当前引擎为 Google SODA(sherpa 未就位且 Google 可用)时:选输入识别语言。
 */
@Composable
private fun MoreMenu(context: android.content.Context, withInputLanguage: Boolean) {
    val googleActive = remember(context) {
        !ModelDownloader.isSherpaReady(context) && GoogleLiveTranscriber.isAvailable(context)
    }
    var open by remember { mutableStateOf(false) }
    var locale by remember { mutableStateOf(ApiKeyStore.getSttInputLocale(context)) }
    IconButton(onClick = { open = true }, modifier = Modifier.testTag("more_menu")) {
        Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.menu_more))
    }
    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
        DropdownMenuItem(
            text = { Text(stringResource(R.string.forget_menu)) },
            modifier = Modifier.testTag("menu_forget"),
            onClick = {
                open = false
                ForgetUi.open()
            },
        )
        if (withInputLanguage && googleActive) {
            Text(
                stringResource(R.string.google_input_lang),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            INPUT_LOCALES.forEach { (code, labelRes) ->
                val label = stringResource(labelRes)
                DropdownMenuItem(
                    text = { Text(if (locale == code) "$label ✓" else label) },
                    onClick = {
                        locale = code
                        ApiKeyStore.setSttInputLocale(context, code)
                        GoogleLiveTranscriber.ensureLanguageModel(context, code)
                        open = false
                    },
                )
            }
        }
    }
}

private val INPUT_LOCALES = listOf(
    "en-US" to R.string.lang_en,
    "zh-CN" to R.string.lang_zh,
)
