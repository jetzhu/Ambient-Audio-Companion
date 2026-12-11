package com.jetzhu.aac.ui.screen

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.BuildConfig
import com.jetzhu.aac.R
import com.jetzhu.aac.core.LocaleManager
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.stt.ModelDownloader
import com.jetzhu.aac.stt.TranslationManager
import kotlinx.coroutines.launch

// 设置的几组(2026-12-10 改版):录音、转写、笔记和问答、隐私和数据、通用。每个改动马上存。

@Composable
fun RecordingSettingsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    var slice by remember { mutableStateOf(ApiKeyStore.SliceDuration.fromMs(ApiKeyStore.getSliceDurationMs(context))) }
    var autoStart by remember { mutableStateOf(ApiKeyStore.getAutoStartRecording(context)) }
    var onBoot by remember { mutableStateOf(ApiKeyStore.getStartOnBoot(context)) }
    // 「显示在其他应用上层」在系统设置里给;从那边回来时重新看一眼
    var overlayOk by remember { mutableStateOf(com.jetzhu.aac.audio.AutoStart.canStartUnattended(context)) }
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    androidx.compose.runtime.DisposableEffect(lifecycle) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
            if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) overlayOk = com.jetzhu.aac.audio.AutoStart.canStartUnattended(context)
        }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    var keepAudio by remember { mutableStateOf(ApiKeyStore.getKeepAudio(context)) }
    var pause by remember { mutableStateOf(ApiKeyStore.PauseDuration.fromMs(ApiKeyStore.getPauseDurationMs(context))) }

    SettingsPageFrame(stringResource(R.string.grp_recording), onBack) {
        SettingsSwitchRow(stringResource(R.string.set_autostart), stringResource(R.string.set_autostart_desc), autoStart, {
            autoStart = it; ApiKeyStore.setAutoStartRecording(context, it); markCustomProfile(context)
        }, tag = "set_autostart")
        SettingsSwitchRow(stringResource(R.string.set_onboot), stringResource(R.string.set_onboot_desc), onBoot, {
            onBoot = it; ApiKeyStore.setStartOnBoot(context, it)
        }, tag = "set_onboot")
        if (onBoot) {
            val line = when {
                !autoStart -> stringResource(R.string.set_onboot_no_record)
                overlayOk -> stringResource(R.string.set_onboot_ready)
                else -> stringResource(R.string.set_onboot_need_overlay)
            }
            Text(line, style = MaterialTheme.typography.bodySmall,
                color = if (autoStart && !overlayOk) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("onboot_state"))
            if (autoStart && !overlayOk) {
                OutlinedButton(onClick = {
                    try {
                        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            android.net.Uri.parse("package:" + context.packageName)).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (_: Exception) {
                        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }, modifier = Modifier.padding(horizontal = 16.dp).testTag("onboot_overlay")) {
                    Text(stringResource(R.string.set_onboot_overlay_button))
                }
            }
        }
        SettingsSwitchRow(stringResource(R.string.set_textonly), stringResource(R.string.set_textonly_desc), !keepAudio, {
            keepAudio = !it; ApiKeyStore.setKeepAudio(context, !it); markCustomProfile(context)
        }, tag = "set_textonly")

        SettingsHeading(stringResource(R.string.set_slice), stringResource(R.string.set_slice_desc))
        for (opt in ApiKeyStore.SliceDuration.entries) {
            SettingsRadioRow(stringResource(opt.labelRes), stringResource(opt.hintRes), slice == opt, {
                slice = opt; ApiKeyStore.setSliceDurationMs(context, opt.ms); markCustomProfile(context)
            })
        }

        SettingsHeading(stringResource(R.string.set_pause_unit), stringResource(R.string.set_pause_unit_desc))
        for (opt in ApiKeyStore.PauseDuration.entries) {
            SettingsRadioRow(stringResource(R.string.pause_minutes, (opt.ms / 60_000L).toInt()), null, pause == opt, {
                pause = opt; ApiKeyStore.setPauseDurationMs(context, opt.ms); markCustomProfile(context)
            })
        }
    }
}

@Composable
fun TranscriptionSettingsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val message = remember { PageMessage() }
    var profile by remember { mutableStateOf(ApiKeyStore.getSelectedProfile(context)) }
    var realtimeCloud by remember { mutableStateOf(ApiKeyStore.isRealtimeSttCloud(context)) }
    var lang by remember { mutableStateOf(ApiKeyStore.getTranscriptionLanguage(context)) }
    var offline by remember { mutableStateOf(ApiKeyStore.getOfflineSttModel(context)) }
    var trigger by remember { mutableStateOf(ApiKeyStore.getRepassTrigger(context)) }
    var repassRunning by remember { mutableStateOf(false) }
    val qwenExists = remember {
        com.jetzhu.aac.stt.ModelManager.findLargeModel(context, ApiKeyStore.SttModel.QWEN_06B_Q8.modelFileName) != null
    }
    val companionPaired = remember { ApiKeyStore.getCompanion(context) != null }
    fun custom() { profile = ApiKeyStore.Profile.CUSTOM; markCustomProfile(context) }

    SettingsPageFrame(stringResource(R.string.grp_transcription), onBack, message) {
        // ---- 用途预设:一次改好转写、重转、翻译和模型顺序 ----
        SettingsHeading(stringResource(R.string.set_profile), stringResource(R.string.set_profile_desc))
        for (p in ApiKeyStore.Profile.selectable) {
            SettingsRadioRow(stringResource(p.labelRes), stringResource(p.descRes), profile == p, {
                ApiKeyStore.applyProfile(context, p)
                TranslationManager.init(context)
                profile = p
                realtimeCloud = ApiKeyStore.isRealtimeSttCloud(context)
                offline = ApiKeyStore.getOfflineSttModel(context)
                trigger = ApiKeyStore.getRepassTrigger(context)
                message.show(true, context.getString(R.string.set_profile_applied, context.getString(p.labelRes)))
            })
        }
        if (profile == ApiKeyStore.Profile.CUSTOM) {
            Text(
                "● ${stringResource(R.string.profile_custom)} — ${stringResource(R.string.profile_custom_desc)}",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary,
            )
        }

        // ---- 转写语言 ----
        SettingsHeading(stringResource(R.string.set_stt_lang), stringResource(R.string.set_stt_lang_desc))
        for (opt in ApiKeyStore.TranscriptionLanguage.entries) {
            val lbl = when (opt) {
                ApiKeyStore.TranscriptionLanguage.CHINESE -> R.string.stt_lang_zh
                ApiKeyStore.TranscriptionLanguage.ENGLISH -> R.string.stt_lang_en
                ApiKeyStore.TranscriptionLanguage.AUTO -> R.string.stt_lang_auto
            }
            SettingsRadioRow(stringResource(lbl), null, lang == opt, {
                lang = opt; ApiKeyStore.setTranscriptionLanguage(context, opt); custom()
            })
        }

        // ---- 实时转写 ----
        SettingsHeading(stringResource(R.string.set_engine))
        SettingsSwitchRow(stringResource(R.string.set_realtime_cloud), stringResource(R.string.set_realtime_cloud_desc), realtimeCloud, {
            realtimeCloud = it; ApiKeyStore.setRealtimeSttCloud(context, it); custom()
        })
        LiveEngineCard()

        // ---- 高质量重转 ----
        SettingsHeading(stringResource(R.string.set_offline), stringResource(R.string.set_offline_desc))
        for (opt in ApiKeyStore.OfflineSttModel.entries) {
            val needsQwen = opt == ApiKeyStore.OfflineSttModel.QWEN_06B && !qwenExists
            val needsPc = opt == ApiKeyStore.OfflineSttModel.PC_ONLY && !companionPaired
            val label = when {
                needsQwen -> "${stringResource(opt.labelRes)} ${stringResource(R.string.set_not_downloaded)}"
                needsPc -> "${stringResource(opt.labelRes)} ${stringResource(R.string.offline_pc_only_need_pair)}"
                else -> stringResource(opt.labelRes)
            }
            SettingsRadioRow(label, null, offline == opt, {
                offline = opt; ApiKeyStore.setOfflineSttModel(context, opt); custom()
            }, enabled = !needsQwen && !needsPc)
        }
        val qwenDl by ModelDownloader.qwen.collectAsState()
        DownloadLine(
            when (val s = qwenDl) {
                is ModelDownloader.Status.Ready -> stringResource(R.string.qwen_ready)
                is ModelDownloader.Status.Downloading -> stringResource(R.string.qwen_downloading, s.pct, s.source)
                is ModelDownloader.Status.Failed -> stringResource(R.string.qwen_failed, s.msg)
                else -> stringResource(R.string.qwen_pending)
            },
            failed = qwenDl is ModelDownloader.Status.Failed,
            button = stringResource(R.string.set_dl_qwen).takeIf {
                qwenDl !is ModelDownloader.Status.Ready && qwenDl !is ModelDownloader.Status.Downloading
            },
            onClick = { scope.launch { ModelDownloader.ensureQwen(context) } },
        )

        SettingsHeading(stringResource(R.string.repass_trigger_title), stringResource(R.string.repass_trigger_desc))
        val repassOff = offline == ApiKeyStore.OfflineSttModel.NONE
        for (opt in ApiKeyStore.RepassTrigger.entries) {
            SettingsRadioRow(stringResource(opt.labelRes), stringResource(opt.hintRes), trigger == opt, {
                trigger = opt; ApiKeyStore.setRepassTrigger(context, opt); custom()
            }, enabled = !repassOff)
        }
        OutlinedButton(
            enabled = !repassOff && !repassRunning,
            onClick = {
                repassRunning = true
                scope.launch {
                    try {
                        val n = com.jetzhu.aac.stt.QwenReprocessor(context).drain()
                        message.show(true, context.getString(R.string.repass_now_done, n))
                    } catch (e: Throwable) {
                        message.show(false, context.getString(R.string.repass_now_failed, e.message ?: ""))
                    } finally {
                        repassRunning = false
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(if (repassRunning) R.string.repass_now_running else R.string.repass_now)) }

        // ---- 句子级断句 ----
        SettingsHeading(stringResource(R.string.set_punct), stringResource(R.string.set_punct_desc))
        val punctDl by ModelDownloader.punct.collectAsState()
        DownloadLine(
            when (val s = punctDl) {
                is ModelDownloader.Status.Ready -> stringResource(R.string.punct_ready)
                is ModelDownloader.Status.Downloading -> stringResource(R.string.punct_downloading, s.pct, s.source)
                is ModelDownloader.Status.Extracting -> stringResource(R.string.punct_extracting)
                is ModelDownloader.Status.Failed -> stringResource(R.string.punct_failed, s.msg)
                else -> stringResource(R.string.punct_pending)
            },
            failed = punctDl is ModelDownloader.Status.Failed,
            button = stringResource(R.string.set_dl_punct).takeIf {
                punctDl !is ModelDownloader.Status.Ready && punctDl !is ModelDownloader.Status.Downloading &&
                    punctDl !is ModelDownloader.Status.Extracting
            },
            onClick = { scope.launch { ModelDownloader.ensurePunct(context) } },
        )
    }
}

/** 本机实时转写引擎的现状:模型下没下好、Google 的备用 */
@Composable
private fun LiveEngineCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val deviceSummary = remember { com.jetzhu.aac.stt.DeviceCapability.deviceSummary() }
    remember { ModelDownloader.refreshStatus(context); 0 }
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(stringResource(R.string.set_engine_sherpa), style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.set_engine_desc), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(4.dp))
            Text(deviceSummary, style = MaterialTheme.typography.labelSmall)
            val dl by ModelDownloader.sherpa.collectAsState()
            Spacer(Modifier.height(8.dp))
            DownloadLine(
                when (val s = dl) {
                    is ModelDownloader.Status.Ready -> stringResource(R.string.mdl_ready)
                    is ModelDownloader.Status.Pending -> stringResource(R.string.mdl_pending)
                    is ModelDownloader.Status.WaitingWifi -> stringResource(R.string.mdl_waitwifi)
                    is ModelDownloader.Status.Downloading -> stringResource(R.string.mdl_downloading, s.pct, s.source)
                    is ModelDownloader.Status.Extracting -> stringResource(R.string.mdl_extracting)
                    is ModelDownloader.Status.Failed -> stringResource(R.string.mdl_failed, s.msg)
                },
                failed = dl is ModelDownloader.Status.Failed,
                button = stringResource(R.string.set_dl_model).takeIf {
                    dl is ModelDownloader.Status.Pending || dl is ModelDownloader.Status.WaitingWifi || dl is ModelDownloader.Status.Failed
                },
                onClick = { scope.launch { ModelDownloader.ensureSherpa(context, userInitiated = true) } },
            )
            Spacer(Modifier.height(8.dp))
            val googleAvail = remember { com.jetzhu.aac.stt.GoogleLiveTranscriber.isAvailable(context) }
            Text(
                stringResource(if (googleAvail) R.string.google_avail else R.string.google_unavail),
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (googleAvail) {
                OutlinedButton(onClick = { com.jetzhu.aac.stt.GoogleLiveTranscriber.ensureLanguageModel(context, "zh-CN") }) {
                    Text(stringResource(R.string.google_zh_pack))
                }
            }
        }
    }
}

/** 一个要下载的模型:现状一句,没下好时一个按钮 */
@Composable
private fun DownloadLine(status: String, failed: Boolean, button: String?, onClick: () -> Unit) {
    Text(
        status, style = MaterialTheme.typography.bodySmall,
        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
    )
    if (button != null) OutlinedButton(onClick = onClick) { Text(button) }
}

@Composable
fun NotesAnswersSettingsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    SettingsPageFrame(stringResource(R.string.grp_notes), onBack) {
        NotesSettingsSection(refreshKey = Unit)

        SettingsHeading(stringResource(R.string.set_trans), stringResource(R.string.set_trans_desc))
        val enabled by TranslationManager.enabled.collectAsState()
        val modelStatus by TranslationManager.model.collectAsState()
        SettingsSwitchRow(stringResource(R.string.set_trans_enable), stringResource(R.string.set_trans_enable_desc), enabled, {
            TranslationManager.setEnabled(context, it); markCustomProfile(context)
        })
        if (enabled) {
            val backend by TranslationManager.backend.collectAsState()
            Text(stringResource(R.string.set_trans_backend), style = MaterialTheme.typography.labelMedium)
            for (b in ApiKeyStore.TransBackend.entries) {
                SettingsRadioRow(stringResource(b.labelRes), null, backend == b, {
                    TranslationManager.setBackend(context, b); markCustomProfile(context)
                })
            }
            if (backend == ApiKeyStore.TransBackend.CLAUDE) {
                Text(stringResource(R.string.set_trans_claude_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                DownloadLine(
                    stringResource(
                        when (modelStatus) {
                            TranslationManager.ModelStatus.READY -> R.string.trans_mdl_ready
                            TranslationManager.ModelStatus.DOWNLOADING -> R.string.trans_mdl_downloading
                            TranslationManager.ModelStatus.FAILED -> R.string.trans_mdl_failed
                            TranslationManager.ModelStatus.UNKNOWN -> R.string.trans_mdl_unknown
                        },
                    ),
                    failed = modelStatus == TranslationManager.ModelStatus.FAILED,
                    button = stringResource(R.string.set_trans_dl),
                    onClick = { scope.launch { TranslationManager.ensureModel() } },
                )
            }
        }
    }
}

@Composable
fun PrivacySettingsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val message = remember { PageMessage() }
    SettingsPageFrame(stringResource(R.string.grp_privacy), onBack, message) {
        StorageSettingsSection()
        Spacer(Modifier.height(16.dp))
        ModelCallsSection()
        SettingsHeading(stringResource(R.string.set_data))
        OutlinedButton(
            onClick = {
                scope.launch {
                    try {
                        context.startActivity(com.jetzhu.aac.query.TranscriptExporter.exportToShareIntent(context))
                    } catch (e: Throwable) {
                        message.show(false, context.getString(R.string.set_export_fail, e.message ?: ""))
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.set_export)) }
    }
}

@Composable
fun GeneralSettingsPage(onBack: () -> Unit) {
    val context = LocalContext.current
    SettingsPageFrame(stringResource(R.string.grp_general), onBack) {
        SettingsHeading(stringResource(R.string.set_ui_lang), stringResource(R.string.set_ui_lang_desc))
        val cur = remember { LocaleManager.getLang(context) }
        for ((code, label) in listOf(LocaleManager.SYSTEM to R.string.lang_system, "zh" to R.string.lang_chinese, "en" to R.string.lang_english)) {
            SettingsRadioRow(stringResource(label), null, cur == code, {
                if (cur != code) {
                    LocaleManager.setLang(context, code)
                    (context as? android.app.Activity)?.recreate()
                }
            })
        }

        SettingsHeading(stringResource(R.string.set_about))
        Text(stringResource(R.string.set_version, BuildConfig.VERSION_NAME), style = MaterialTheme.typography.bodySmall)
    }
}
