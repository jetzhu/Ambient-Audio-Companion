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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.R
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.LocaleManager
import com.jetzhu.aac.link.LinkCode
import com.jetzhu.aac.link.LinkCodeScan
import com.journeyapps.barcodescanner.ScanContract
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.query.ClaudeProvider
import com.jetzhu.aac.query.GeminiProvider
import com.jetzhu.aac.query.LocalLlmConfig
import com.jetzhu.aac.query.LocalLlmEndpoint
import com.jetzhu.aac.query.LocalLlmProvider
import com.jetzhu.aac.query.OpenRouterProvider
import com.jetzhu.aac.query.LLMProvider
import com.jetzhu.aac.stt.CloudSttProvider
import com.jetzhu.aac.stt.DashScopeAsrProvider
import com.jetzhu.aac.stt.GeminiAudioProvider
import com.jetzhu.aac.stt.TranslationManager
import com.jetzhu.aac.stt.WavEncoder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var apiKey by remember { mutableStateOf("") }
    var model by remember { mutableStateOf(ClaudeProvider.DEFAULT_MODEL) }
    var sliceChoice by remember { mutableStateOf(ApiKeyStore.SliceDuration.MEDIUM) }
    var autoStart by remember { mutableStateOf(false) }
    var keepAudio by remember { mutableStateOf(true) }
    var pauseChoice by remember { mutableStateOf(ApiKeyStore.PauseDuration.ONE_MIN) }
    var offlineSttChoice by remember { mutableStateOf(ApiKeyStore.OfflineSttModel.NONE) }
    var repassTrigger by remember { mutableStateOf(ApiKeyStore.RepassTrigger.WIFI_CHARGING) }
    var repassRunning by remember { mutableStateOf(false) }
    var realtimeCloud by remember { mutableStateOf(false) }
    var transLang by remember { mutableStateOf(ApiKeyStore.TranscriptionLanguage.AUTO) }
    var selectedProfile by remember { mutableStateOf(ApiKeyStore.Profile.CUSTOM) }
    var qwenModelExists by remember { mutableStateOf(false) }
    var showKey by remember { mutableStateOf(false) }
    var modelDropdownOpen by remember { mutableStateOf(false) }

    // 云端 LLM 兜底链:两把新 key + 各档开关 + 顺序
    var geminiKey by remember { mutableStateOf("") }
    var openrouterKey by remember { mutableStateOf("") }
    var openrouterModel by remember { mutableStateOf(OpenRouterProvider.DEFAULT_MODEL) }
    var showGeminiKey by remember { mutableStateOf(false) }
    var showOrKey by remember { mutableStateOf(false) }
    var claudeOn by remember { mutableStateOf(true) }
    var geminiOn by remember { mutableStateOf(true) }
    var openrouterOn by remember { mutableStateOf(true) }
    // 自己的模型(本地 / 自建):地址 + 模型名 + 可选 key
    var localUrl by remember { mutableStateOf("") }
    var localMore by remember { mutableStateOf(emptyList<String>()) } // 同一个模型的其它地址
    var localModel by remember { mutableStateOf("") }
    var localKey by remember { mutableStateOf("") }
    var localLink by remember { mutableStateOf("") } // 直连码(可不填)
    var localOn by remember { mutableStateOf(true) }
    // 第二个自己的模型(备用)
    var local2Url by remember { mutableStateOf("") }
    var local2More by remember { mutableStateOf(emptyList<String>()) }
    var local2Model by remember { mutableStateOf("") }
    var local2Key by remember { mutableStateOf("") }
    var local2Link by remember { mutableStateOf("") }
    var local2On by remember { mutableStateOf(true) }
    var tailscaleWake by remember { mutableStateOf(true) }
    var llmOrder by remember { mutableStateOf(ApiKeyStore.getLlmOrder(context)) }

    // 云端 STT(高质量重转):DashScope key(Gemini 复用上面的)+ 开关 + 顺序
    var dashscopeKey by remember { mutableStateOf("") }
    var showDsKey by remember { mutableStateOf(false) }
    var cloudGeminiOn by remember { mutableStateOf(true) }
    var cloudDashscopeOn by remember { mutableStateOf(true) }
    var cloudSttOrder by remember { mutableStateOf(ApiKeyStore.CloudSttProviderId.entries.toList()) }

    // 近端 PC companion(ADR-018,slice 2)
    var companionCfg by remember { mutableStateOf(ApiKeyStore.getCompanion(context)) }
    var companionOn by remember { mutableStateOf(ApiKeyStore.isCompanionEnabled(context)) }
    var showPairDialog by remember { mutableStateOf(false) }
    // 局域网配对(旧):家里的电脑现在用设备码认(「我的电脑」);只有已经配过的,或者点了"局域网配对(旧)"才显示
    var showLanPairing by remember { mutableStateOf(false) }
    var companionHealth by remember { mutableStateOf<String?>(null) }

    // B-ui 速率限制(RPM,空=自动)
    var rpmClaude by remember { mutableStateOf("") }
    var rpmGemini by remember { mutableStateOf("") }
    var rpmOpenrouter by remember { mutableStateOf("") }
    var rpmDashscope by remember { mutableStateOf("") }

    var testing by remember { mutableStateOf(false) }
    var testMessage by remember { mutableStateOf<String?>(null) }
    var testOk by remember { mutableStateOf<Boolean?>(null) }

    // 首次进入加载已存的
    LaunchedEffect(Unit) {
        apiKey = ApiKeyStore.getApiKey(context).orEmpty()
        model = ApiKeyStore.getModel(context)
        geminiKey = ApiKeyStore.getGeminiKey(context).orEmpty()
        openrouterKey = ApiKeyStore.getOpenRouterKey(context).orEmpty()
        openrouterModel = ApiKeyStore.getOpenRouterModel(context)
        claudeOn = ApiKeyStore.isLlmEnabled(context, ApiKeyStore.LlmProviderId.CLAUDE)
        geminiOn = ApiKeyStore.isLlmEnabled(context, ApiKeyStore.LlmProviderId.GEMINI)
        openrouterOn = ApiKeyStore.isLlmEnabled(context, ApiKeyStore.LlmProviderId.OPENROUTER)
        ApiKeyStore.getLocalLlmDraft(context).let {
            localUrl = it.url
            localMore = it.moreUrls
            localModel = it.model
            localKey = it.apiKey.orEmpty()
            localLink = it.linkCode.orEmpty()
        }
        localOn = ApiKeyStore.isLlmEnabled(context, ApiKeyStore.LlmProviderId.LOCAL)
        ApiKeyStore.getLocalLlmDraft(context, ApiKeyStore.LlmProviderId.LOCAL_2).let {
            local2Url = it.url
            local2More = it.moreUrls
            local2Model = it.model
            local2Key = it.apiKey.orEmpty()
            local2Link = it.linkCode.orEmpty()
        }
        local2On = ApiKeyStore.isLlmEnabled(context, ApiKeyStore.LlmProviderId.LOCAL_2)
        tailscaleWake = ApiKeyStore.getTailscaleWake(context)
        llmOrder = ApiKeyStore.getLlmOrder(context)
        dashscopeKey = ApiKeyStore.getDashScopeKey(context).orEmpty()
        cloudGeminiOn = ApiKeyStore.isCloudSttEnabled(context, ApiKeyStore.CloudSttProviderId.GEMINI)
        cloudDashscopeOn = ApiKeyStore.isCloudSttEnabled(context, ApiKeyStore.CloudSttProviderId.DASHSCOPE)
        cloudSttOrder = ApiKeyStore.getCloudSttOrder(context)
        rpmClaude = ApiKeyStore.getRpm(context, "claude").let { if (it > 0) it.toString() else "" }
        rpmGemini = ApiKeyStore.getRpm(context, "gemini").let { if (it > 0) it.toString() else "" }
        rpmOpenrouter = ApiKeyStore.getRpm(context, "openrouter").let { if (it > 0) it.toString() else "" }
        rpmDashscope = ApiKeyStore.getRpm(context, "dashscope").let { if (it > 0) it.toString() else "" }
        sliceChoice = ApiKeyStore.SliceDuration.fromMs(ApiKeyStore.getSliceDurationMs(context))
        autoStart = ApiKeyStore.getAutoStartRecording(context)
        keepAudio = ApiKeyStore.getKeepAudio(context)
        pauseChoice = ApiKeyStore.PauseDuration.fromMs(ApiKeyStore.getPauseDurationMs(context))
        offlineSttChoice = ApiKeyStore.getOfflineSttModel(context)
        repassTrigger = ApiKeyStore.getRepassTrigger(context)
        realtimeCloud = ApiKeyStore.isRealtimeSttCloud(context)
        transLang = ApiKeyStore.getTranscriptionLanguage(context)
        selectedProfile = ApiKeyStore.getSelectedProfile(context)
        qwenModelExists = com.jetzhu.aac.stt.ModelManager.findLargeModel(
            context, ApiKeyStore.SttModel.QWEN_06B_Q8.modelFileName
        ) != null
        com.jetzhu.aac.stt.ModelDownloader.refreshStatus(context)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // 固定头:标题 + 「保存并应用」(右上),滚动时常驻
        Column(
            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 4.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.nav_settings),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = {
                    ApiKeyStore.setApiKey(context, apiKey)
                    ApiKeyStore.setModel(context, model)
                    ApiKeyStore.setGeminiKey(context, geminiKey)
                    ApiKeyStore.setOpenRouterKey(context, openrouterKey)
                    ApiKeyStore.setOpenRouterModel(context, openrouterModel)
                    ApiKeyStore.setLlmEnabled(context, ApiKeyStore.LlmProviderId.CLAUDE, claudeOn)
                    ApiKeyStore.setLlmEnabled(context, ApiKeyStore.LlmProviderId.GEMINI, geminiOn)
                    ApiKeyStore.setLlmEnabled(context, ApiKeyStore.LlmProviderId.OPENROUTER, openrouterOn)
                    ApiKeyStore.setLocalLlm(context, localUrl, localModel, localKey, moreUrls = localMore, linkCode = localLink)
                    ApiKeyStore.setLlmEnabled(context, ApiKeyStore.LlmProviderId.LOCAL, localOn)
                    ApiKeyStore.setLocalLlm(
                        context, local2Url, local2Model, local2Key, ApiKeyStore.LlmProviderId.LOCAL_2, local2More, local2Link,
                    )
                    ApiKeyStore.setLlmEnabled(context, ApiKeyStore.LlmProviderId.LOCAL_2, local2On)
                    ApiKeyStore.setTailscaleWake(context, tailscaleWake)
                    ApiKeyStore.setLlmOrder(context, llmOrder)
                    ApiKeyStore.setDashScopeKey(context, dashscopeKey)
                    ApiKeyStore.setCloudSttEnabled(context, ApiKeyStore.CloudSttProviderId.GEMINI, cloudGeminiOn)
                    ApiKeyStore.setCloudSttEnabled(context, ApiKeyStore.CloudSttProviderId.DASHSCOPE, cloudDashscopeOn)
                    ApiKeyStore.setCloudSttOrder(context, cloudSttOrder)
                    ApiKeyStore.setRpm(context, "claude", rpmClaude.trim().toIntOrNull() ?: 0)
                    ApiKeyStore.setRpm(context, "gemini", rpmGemini.trim().toIntOrNull() ?: 0)
                    ApiKeyStore.setRpm(context, "openrouter", rpmOpenrouter.trim().toIntOrNull() ?: 0)
                    ApiKeyStore.setRpm(context, "dashscope", rpmDashscope.trim().toIntOrNull() ?: 0)
                    ApiKeyStore.setSliceDurationMs(context, sliceChoice.ms)
                    ApiKeyStore.setAutoStartRecording(context, autoStart)
                    ApiKeyStore.setKeepAudio(context, keepAudio)
                    ApiKeyStore.setPauseDurationMs(context, pauseChoice.ms)
                    ApiKeyStore.setOfflineSttModel(context, offlineSttChoice)
                    ApiKeyStore.setRealtimeSttCloud(context, realtimeCloud)
                    ApiKeyStore.setTranscriptionLanguage(context, transLang)
                    ApiKeyStore.setSelectedProfile(context, selectedProfile)
                    testOk = null
                    testMessage = context.getString(R.string.set_saved)
                }) { Text(stringResource(R.string.set_save_apply)) }
            }
            testMessage?.let { msg ->
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = when (testOk) {
                            true -> MaterialTheme.colorScheme.primaryContainer
                            false -> MaterialTheme.colorScheme.errorContainer
                            null -> MaterialTheme.colorScheme.surfaceVariant
                        }
                    )
                ) {
                    Text(msg, modifier = Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp)
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Spacer(Modifier.height(4.dp))

        // ============================ 区 A:用途预设(Profile)============================
        Text(
            stringResource(R.string.set_profile),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(
            stringResource(R.string.set_profile_desc),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (p in ApiKeyStore.Profile.selectable) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = selectedProfile == p,
                    onClick = {
                        // 套用预设:写工作流 pref → 刷新本地状态 + TranslationManager 流
                        ApiKeyStore.applyProfile(context, p)
                        TranslationManager.init(context)
                        realtimeCloud = ApiKeyStore.isRealtimeSttCloud(context)
                        offlineSttChoice = ApiKeyStore.getOfflineSttModel(context)
                        repassTrigger = ApiKeyStore.getRepassTrigger(context)
                        llmOrder = ApiKeyStore.getLlmOrder(context)
                        cloudSttOrder = ApiKeyStore.getCloudSttOrder(context)
                        selectedProfile = p
                        testOk = true
                        testMessage = context.getString(R.string.set_profile_applied, context.getString(p.labelRes))
                    },
                )
                Column(Modifier.padding(start = 4.dp)) {
                    Text(stringResource(p.labelRes), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(p.descRes),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (selectedProfile == ApiKeyStore.Profile.CUSTOM) {
            Text(
                "● ${stringResource(R.string.profile_custom)} — ${stringResource(R.string.profile_custom_desc)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }

        // ============================ 区 B:工作流 ============================
        Spacer(Modifier.height(20.dp))
        Text(
            stringResource(R.string.set_zone_workflow),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(
            stringResource(R.string.set_zone_workflow_desc),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // --- 采集:录音切片时长 ---
        Text(stringResource(R.string.set_slice), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.set_slice_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (opt in ApiKeyStore.SliceDuration.entries) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = sliceChoice == opt,
                    onClick = { sliceChoice = opt; selectedProfile = ApiKeyStore.Profile.CUSTOM },
                )
                Column(Modifier.padding(start = 4.dp)) {
                    Text(stringResource(opt.labelRes), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(opt.hintRes),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        // --- 采集:录音行为 ---
        Text(stringResource(R.string.set_rec_behavior), style = MaterialTheme.typography.titleSmall)
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.set_autostart), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.set_autostart_desc),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = autoStart, onCheckedChange = { autoStart = it; selectedProfile = ApiKeyStore.Profile.CUSTOM })
        }
        // 仅文字(丢音频):转写照常,不保存音频
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.set_textonly), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.set_textonly_desc),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = !keepAudio, onCheckedChange = { keepAudio = !it; selectedProfile = ApiKeyStore.Profile.CUSTOM })
        }

        Spacer(Modifier.height(12.dp))
        // --- 采集:暂停单位 ---
        Text(stringResource(R.string.set_pause_unit), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.set_pause_unit_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (opt in ApiKeyStore.PauseDuration.entries) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = pauseChoice == opt,
                    onClick = { pauseChoice = opt; selectedProfile = ApiKeyStore.Profile.CUSTOM },
                )
                Text(
                    stringResource(R.string.pause_minutes, (opt.ms / 60_000L).toInt()),
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
        }

        Spacer(Modifier.height(12.dp))
        // --- 实时转写引擎 ---
        Text(stringResource(R.string.set_engine), style = MaterialTheme.typography.titleSmall)

        // 实时转写用云端(最高质量,R1+R2+R3):关本地实时,屏亮近实时云端、熄屏>1min延后
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.set_realtime_cloud), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.set_realtime_cloud_desc),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = realtimeCloud, onCheckedChange = { realtimeCloud = it; selectedProfile = ApiKeyStore.Profile.CUSTOM })
        }

        val deviceSummary = remember { com.jetzhu.aac.stt.DeviceCapability.deviceSummary() }
        Card(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
            ),
        ) {
            Column(Modifier.padding(12.dp)) {
                Text(stringResource(R.string.set_engine_sherpa), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    stringResource(R.string.set_engine_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                Text(deviceSummary, style = MaterialTheme.typography.labelSmall)

                // --- 模型下载状态 ---
                val dlStatus by com.jetzhu.aac.stt.ModelDownloader.sherpa.collectAsState()
                Spacer(Modifier.height(8.dp))
                val statusText = when (val s = dlStatus) {
                    is com.jetzhu.aac.stt.ModelDownloader.Status.Ready -> stringResource(R.string.mdl_ready)
                    is com.jetzhu.aac.stt.ModelDownloader.Status.Pending -> stringResource(R.string.mdl_pending)
                    is com.jetzhu.aac.stt.ModelDownloader.Status.WaitingWifi -> stringResource(R.string.mdl_waitwifi)
                    is com.jetzhu.aac.stt.ModelDownloader.Status.Downloading -> stringResource(R.string.mdl_downloading, s.pct, s.source)
                    is com.jetzhu.aac.stt.ModelDownloader.Status.Extracting -> stringResource(R.string.mdl_extracting)
                    is com.jetzhu.aac.stt.ModelDownloader.Status.Failed -> stringResource(R.string.mdl_failed, s.msg)
                }
                Text(
                    statusText,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (dlStatus is com.jetzhu.aac.stt.ModelDownloader.Status.Failed)
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
                val showDownloadBtn = dlStatus is com.jetzhu.aac.stt.ModelDownloader.Status.Pending ||
                    dlStatus is com.jetzhu.aac.stt.ModelDownloader.Status.WaitingWifi ||
                    dlStatus is com.jetzhu.aac.stt.ModelDownloader.Status.Failed
                if (showDownloadBtn) {
                    Spacer(Modifier.height(4.dp))
                    OutlinedButton(onClick = {
                        scope.launch {
                            com.jetzhu.aac.stt.ModelDownloader.ensureSherpa(context, userInitiated = true)
                        }
                    }) { Text(stringResource(R.string.set_dl_model)) }
                }

                // --- Google SODA bootstrap/fallback ---
                Spacer(Modifier.height(8.dp))
                val googleAvail = remember { com.jetzhu.aac.stt.GoogleLiveTranscriber.isAvailable(context) }
                Text(
                    if (googleAvail) stringResource(R.string.google_avail) else stringResource(R.string.google_unavail),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (googleAvail) {
                    OutlinedButton(onClick = {
                        com.jetzhu.aac.stt.GoogleLiveTranscriber.ensureLanguageModel(context, "zh-CN")
                    }) { Text(stringResource(R.string.google_zh_pack)) }
                }
            }
        }

        Spacer(Modifier.height(12.dp))
        // --- 转写语言(zh/en/auto):云端 STT / Google SODA 主语言提示;sherpa 双语可忽略 ---
        Text(stringResource(R.string.set_stt_lang), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.set_stt_lang_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (opt in ApiKeyStore.TranscriptionLanguage.entries) {
            val lbl = when (opt) {
                ApiKeyStore.TranscriptionLanguage.CHINESE -> R.string.stt_lang_zh
                ApiKeyStore.TranscriptionLanguage.ENGLISH -> R.string.stt_lang_en
                ApiKeyStore.TranscriptionLanguage.AUTO -> R.string.stt_lang_auto
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = transLang == opt, onClick = { transLang = opt; selectedProfile = ApiKeyStore.Profile.CUSTOM })
                Text(stringResource(lbl), modifier = Modifier.padding(start = 4.dp))
            }
        }

        Spacer(Modifier.height(12.dp))
        // --- 高质量重转:句子级断句(标点模型) ---
        Text(stringResource(R.string.set_punct), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.set_punct_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val punctDl by com.jetzhu.aac.stt.ModelDownloader.punct.collectAsState()
        val punctMsg = when (val s = punctDl) {
            is com.jetzhu.aac.stt.ModelDownloader.Status.Ready -> stringResource(R.string.punct_ready)
            is com.jetzhu.aac.stt.ModelDownloader.Status.Downloading -> stringResource(R.string.punct_downloading, s.pct, s.source)
            is com.jetzhu.aac.stt.ModelDownloader.Status.Extracting -> stringResource(R.string.punct_extracting)
            is com.jetzhu.aac.stt.ModelDownloader.Status.Failed -> stringResource(R.string.punct_failed, s.msg)
            else -> stringResource(R.string.punct_pending)
        }
        Text(
            punctMsg,
            style = MaterialTheme.typography.bodySmall,
            color = if (punctDl is com.jetzhu.aac.stt.ModelDownloader.Status.Failed)
                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
        )
        if (punctDl !is com.jetzhu.aac.stt.ModelDownloader.Status.Ready &&
            punctDl !is com.jetzhu.aac.stt.ModelDownloader.Status.Downloading &&
            punctDl !is com.jetzhu.aac.stt.ModelDownloader.Status.Extracting) {
            OutlinedButton(onClick = {
                scope.launch { com.jetzhu.aac.stt.ModelDownloader.ensurePunct(context) }
            }) { Text(stringResource(R.string.set_dl_punct)) }
        }

        Spacer(Modifier.height(12.dp))
        // --- 高质量重转:离线重转模型 ---
        Text(stringResource(R.string.set_offline), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.set_offline_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        for (opt in ApiKeyStore.OfflineSttModel.entries) {
            val needsQwenMissing = opt == ApiKeyStore.OfflineSttModel.QWEN_06B && !qwenModelExists
            val needsCompanion = opt == ApiKeyStore.OfflineSttModel.PC_ONLY && companionCfg == null
            val disabled = needsQwenMissing || needsCompanion
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = offlineSttChoice == opt,
                    onClick = { if (!disabled) { offlineSttChoice = opt; selectedProfile = ApiKeyStore.Profile.CUSTOM } },
                    enabled = !disabled,
                )
                Text(
                    when {
                        needsQwenMissing -> "${stringResource(opt.labelRes)} ${stringResource(R.string.set_not_downloaded)}"
                        needsCompanion -> "${stringResource(opt.labelRes)} ${stringResource(R.string.offline_pc_only_need_pair)}"
                        else -> stringResource(opt.labelRes)
                    },
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
        }
        // --- Qwen 模型下载(opt-in,1.35GB)---
        val qwenDl by com.jetzhu.aac.stt.ModelDownloader.qwen.collectAsState()
        val qwenText = when (val s = qwenDl) {
            is com.jetzhu.aac.stt.ModelDownloader.Status.Ready -> stringResource(R.string.qwen_ready)
            is com.jetzhu.aac.stt.ModelDownloader.Status.Downloading -> stringResource(R.string.qwen_downloading, s.pct, s.source)
            is com.jetzhu.aac.stt.ModelDownloader.Status.Failed -> stringResource(R.string.qwen_failed, s.msg)
            else -> stringResource(R.string.qwen_pending)
        }
        Text(qwenText, style = MaterialTheme.typography.bodySmall,
            color = if (qwenDl is com.jetzhu.aac.stt.ModelDownloader.Status.Failed)
                MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
        if (qwenDl !is com.jetzhu.aac.stt.ModelDownloader.Status.Ready &&
            qwenDl !is com.jetzhu.aac.stt.ModelDownloader.Status.Downloading) {
            OutlinedButton(onClick = {
                scope.launch { com.jetzhu.aac.stt.ModelDownloader.ensureQwen(context) }
            }) { Text(stringResource(R.string.set_dl_qwen)) }
        }

        // --- 重转触发时机(3d-ii)+ 立即重转 ---
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.repass_trigger_title), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.repass_trigger_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val repassDisabled = offlineSttChoice == ApiKeyStore.OfflineSttModel.NONE
        for (opt in ApiKeyStore.RepassTrigger.entries) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = repassTrigger == opt,
                    enabled = !repassDisabled,
                    onClick = {
                        repassTrigger = opt
                        ApiKeyStore.setRepassTrigger(context, opt)
                        selectedProfile = ApiKeyStore.Profile.CUSTOM
                    },
                )
                Column(Modifier.padding(start = 4.dp)) {
                    Text(stringResource(opt.labelRes), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(opt.hintRes),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        OutlinedButton(
            enabled = !repassDisabled && !repassRunning,
            onClick = {
                repassRunning = true
                scope.launch {
                    try {
                        val n = com.jetzhu.aac.stt.QwenReprocessor(context).drain()
                        testOk = true; testMessage = context.getString(R.string.repass_now_done, n)
                    } catch (e: Throwable) {
                        testOk = false; testMessage = "重转失败: ${e.message}"
                    } finally { repassRunning = false }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (repassRunning) stringResource(R.string.repass_now_running) else stringResource(R.string.repass_now)) }

        Spacer(Modifier.height(12.dp))
        // --- 翻译 ---
        Text(stringResource(R.string.set_trans), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.set_trans_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val transEnabled by TranslationManager.enabled.collectAsState()
        val transModel by TranslationManager.model.collectAsState()
        Row(
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.set_trans_enable), style = MaterialTheme.typography.bodyMedium)
                Text(
                    stringResource(R.string.set_trans_enable_desc),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(checked = transEnabled, onCheckedChange = { TranslationManager.setEnabled(context, it); selectedProfile = ApiKeyStore.Profile.CUSTOM })
        }
        if (transEnabled) {
            // 目标语言已并入时间线顶栏的「显示」模式选择(原文/译·中/译·英/双语·中/双语·英)
            val transBackend by TranslationManager.backend.collectAsState()
            Text(stringResource(R.string.set_trans_backend), style = MaterialTheme.typography.labelMedium)
            for (b in ApiKeyStore.TransBackend.entries) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = transBackend == b,
                        onClick = { TranslationManager.setBackend(context, b); selectedProfile = ApiKeyStore.Profile.CUSTOM },
                    )
                    Text(stringResource(b.labelRes), modifier = Modifier.padding(start = 4.dp))
                }
            }
            if (transBackend == ApiKeyStore.TransBackend.CLAUDE) {
                Text(
                    stringResource(R.string.set_trans_claude_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                // ML Kit(及暂回退到它的 Qwen)需要端侧语言模型
                val mStatus = transModel
                val msg = when (mStatus) {
                    TranslationManager.ModelStatus.READY -> stringResource(R.string.trans_mdl_ready)
                    TranslationManager.ModelStatus.DOWNLOADING -> stringResource(R.string.trans_mdl_downloading)
                    TranslationManager.ModelStatus.FAILED -> stringResource(R.string.trans_mdl_failed)
                    TranslationManager.ModelStatus.UNKNOWN -> stringResource(R.string.trans_mdl_unknown)
                }
                Text(
                    msg,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (mStatus == TranslationManager.ModelStatus.FAILED)
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                )
                OutlinedButton(onClick = { scope.launch { TranslationManager.ensureModel() } }) {
                    Text(stringResource(R.string.set_trans_dl))
                }
            }
        }

        // ============================ 区 C:系统与凭据 ============================
        Spacer(Modifier.height(24.dp))
        Text(
            stringResource(R.string.set_zone_system),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
        )
        Text(
            stringResource(R.string.set_zone_system_desc),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // --- 界面语言 ---
        Text(stringResource(R.string.set_ui_lang), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.set_ui_lang_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val curLang = remember { LocaleManager.getLang(context) }
        for ((code, labelRes) in listOf(
            LocaleManager.SYSTEM to R.string.lang_system,
            "zh" to R.string.lang_chinese,
            "en" to R.string.lang_english,
        )) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(
                    selected = curLang == code,
                    onClick = {
                        if (curLang != code) {
                            LocaleManager.setLang(context, code)
                            (context as? android.app.Activity)?.recreate()
                        }
                    },
                )
                Text(stringResource(labelRes), modifier = Modifier.padding(start = 4.dp))
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            stringResource(R.string.set_intro),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // --- API key(Anthropic / Claude)---
        Text(stringResource(R.string.set_api_key), style = MaterialTheme.typography.titleSmall)
        OutlinedTextField(
            value = apiKey,
            onValueChange = { apiKey = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text("sk-ant-…") },
            singleLine = true,
            visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
            trailingIcon = {
                IconButton(onClick = { showKey = !showKey }) {
                    Icon(
                        if (showKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = if (showKey) "隐藏" else "显示",
                    )
                }
            }
        )

        // --- Claude 模型 ---
        Text(stringResource(R.string.set_model), style = MaterialTheme.typography.titleSmall)
        Box(modifier = Modifier.fillMaxWidth()) {
            OutlinedButton(
                onClick = { modelDropdownOpen = true },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = model,
                    modifier = Modifier.weight(1f),
                )
                Icon(Icons.Default.ArrowDropDown, contentDescription = "展开")
            }
            DropdownMenu(
                expanded = modelDropdownOpen,
                onDismissRequest = { modelDropdownOpen = false },
            ) {
                ClaudeProvider.AVAILABLE_MODELS.forEach { m ->
                    DropdownMenuItem(
                        text = { Text(m) },
                        onClick = {
                            model = m
                            modelDropdownOpen = false
                        }
                    )
                }
            }
        }

        // --- 测试连接(保存改到右上「保存并应用」)---
        OutlinedButton(
            onClick = {
                if (apiKey.isBlank()) {
                    testOk = false
                    testMessage = context.getString(R.string.set_need_key)
                    return@OutlinedButton
                }
                testing = true
                testOk = null
                testMessage = null
                scope.launch {
                    val provider = ClaudeProvider(apiKey.trim(), model)
                    when (val r = provider.ask(
                        systemPrompt = "你是连通性测试。",
                        userMessage = "请用一个字回复:好",
                        model = model,
                    )) {
                        is AacResult.Success -> {
                            testOk = true
                            testMessage = context.getString(R.string.set_test_ok, r.value.trim().take(60))
                        }
                        is AacResult.Failure -> {
                            testOk = false
                            testMessage = "✗ ${r.error.message}"
                        }
                    }
                    testing = false
                }
            },
            enabled = !testing,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(if (testing) stringResource(R.string.set_testing) else stringResource(R.string.set_test)) }

        Spacer(Modifier.height(16.dp))

        // --- 云端 LLM 兜底链(翻译 / 问答):Gemini + OpenRouter key + 开关 + 顺序 ---
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.set_cloud_llm), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(R.string.set_cloud_llm_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // Gemini key + 测试
            Text(stringResource(R.string.set_gemini_key), style = MaterialTheme.typography.labelMedium)
            OutlinedTextField(
                value = geminiKey,
                onValueChange = { geminiKey = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("AIza…") },
                singleLine = true,
                visualTransformation = if (showGeminiKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showGeminiKey = !showGeminiKey }) {
                        Icon(
                            if (showGeminiKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = null,
                        )
                    }
                },
            )
            OutlinedButton(
                enabled = !testing,
                onClick = {
                    if (geminiKey.isBlank()) { testOk = false; testMessage = context.getString(R.string.set_need_key); return@OutlinedButton }
                    testProviderConnectivity(scope, GeminiProvider(geminiKey.trim()), context,
                        onStart = { testing = true; testOk = null; testMessage = null },
                        onResult = { ok, msg -> testOk = ok; testMessage = msg; testing = false })
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (testing) stringResource(R.string.set_testing) else "${stringResource(R.string.set_test)} · Gemini") }

            // OpenRouter key + 测试
            Text(stringResource(R.string.set_openrouter_key), style = MaterialTheme.typography.labelMedium)
            OutlinedTextField(
                value = openrouterKey,
                onValueChange = { openrouterKey = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("sk-or-…") },
                singleLine = true,
                visualTransformation = if (showOrKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showOrKey = !showOrKey }) {
                        Icon(
                            if (showOrKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = null,
                        )
                    }
                },
            )
            // OpenRouter 模型 slug(自由填;OpenRouter 有数百模型)
            Text(stringResource(R.string.set_openrouter_model), style = MaterialTheme.typography.labelMedium)
            OutlinedTextField(
                value = openrouterModel,
                onValueChange = { openrouterModel = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text(OpenRouterProvider.DEFAULT_MODEL) },
                singleLine = true,
                supportingText = {
                    Text(
                        stringResource(R.string.set_openrouter_model_hint),
                        style = MaterialTheme.typography.labelSmall,
                    )
                },
            )
            OutlinedButton(
                enabled = !testing,
                onClick = {
                    if (openrouterKey.isBlank()) { testOk = false; testMessage = context.getString(R.string.set_need_key); return@OutlinedButton }
                    val m = openrouterModel.trim().ifBlank { OpenRouterProvider.DEFAULT_MODEL }
                    testProviderConnectivity(scope, OpenRouterProvider(openrouterKey.trim(), m), context,
                        onStart = { testing = true; testOk = null; testMessage = null },
                        onResult = { ok, msg -> testOk = ok; testMessage = msg; testing = false })
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (testing) stringResource(R.string.set_testing) else "${stringResource(R.string.set_test)} · OpenRouter") }

            // 自己的模型(两档):地址 + 模型名 + 可选 key + 测试。文本只发到用户填的这个地址。
            val testOwnModel = { url: String, more: List<String>, modelName: String, key: String, link: String ->
                // 和真正调用走同一条路:先看哪个地址连得上;都不通时试直连;在 Tailscale 里且没连着时再请它连接(此时我们在前台,最可靠)
                val cfg = LocalLlmConfig(url, modelName, key.ifBlank { null }, more, link.ifBlank { null })
                val p = LocalLlmProvider.from(context, cfg, interactive = true, wakeTailscale = tailscaleWake)
                if (p == null) {
                    testOk = false
                    testMessage = context.getString(R.string.set_local_llm_need)
                } else {
                    testProviderConnectivity(scope, p, context,
                        onStart = { testing = true; testOk = null; testMessage = null },
                        onResult = { ok, msg ->
                            testOk = ok
                            // 有几条路(几个地址,或者还有直连)时,告诉用户这次走的是哪一条
                            val paths = cfg.addresses.size + if (LinkCode.parse(cfg.linkCode) != null) 1 else 0
                            val used = when {
                                p.usedRelay -> context.getString(R.string.set_local_llm_used_relay)
                                p.usedLink -> context.getString(R.string.set_local_llm_used_link)
                                else -> p.usedAddress
                            }
                                ?.takeIf { ok && paths > 1 }
                            testMessage = if (used != null) context.getString(R.string.set_local_llm_used, msg, used) else msg
                            testing = false
                            // 设备码:再问一句前门"我是谁",写明连到了哪台电脑、算在谁名下
                            val code = LinkCode.parse(cfg.linkCode)
                            if (ok && code?.version == 2) {
                                scope.launch {
                                    val who = com.jetzhu.aac.query.Whoami.overLink(context, code)
                                    testMessage = (testMessage ?: "") + "\n" + if (who != null)
                                        context.getString(R.string.set_local_llm_whoami, who.computer, who.person)
                                    else context.getString(R.string.set_local_llm_whoami_unknown)
                                }
                            }
                        })
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.set_local_llm), style = MaterialTheme.typography.labelMedium)
            Text(
                stringResource(R.string.set_local_llm_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OwnModelFields(
                url = localUrl, onUrl = { localUrl = it },
                moreUrls = localMore, onMoreUrls = { localMore = it },
                model = localModel, onModel = { localModel = it },
                key = localKey, onKey = { localKey = it },
                link = localLink, onLink = { localLink = it },
            )
            val localReady = ownModelReady(localUrl, localMore, localModel, localLink)
            OutlinedButton(
                enabled = !testing,
                onClick = { testOwnModel(localUrl, localMore, localModel, localKey, localLink) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (testing) stringResource(R.string.set_testing)
                    else "${stringResource(R.string.set_test)} · ${stringResource(R.string.llm_local)}"
                )
            }

            // 第二个自己的模型:第一个连不上时轮到它(顺序在下面可调),可以是 Tailscale 里的另一台机器
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.set_local_llm_2), style = MaterialTheme.typography.labelMedium)
            Text(
                stringResource(R.string.set_local_llm_2_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OwnModelFields(
                url = local2Url, onUrl = { local2Url = it },
                moreUrls = local2More, onMoreUrls = { local2More = it },
                model = local2Model, onModel = { local2Model = it },
                key = local2Key, onKey = { local2Key = it },
                link = local2Link, onLink = { local2Link = it },
            )
            val local2Ready = ownModelReady(local2Url, local2More, local2Model, local2Link)
            OutlinedButton(
                enabled = !testing,
                onClick = { testOwnModel(local2Url, local2More, local2Model, local2Key, local2Link) },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (testing) stringResource(R.string.set_testing)
                    else "${stringResource(R.string.set_test)} · ${stringResource(R.string.llm_local_2)}"
                )
            }

            // 地址在 Tailscale 里而 Tailscale 没连着时,自动请它连接(两个自己的模型共用)
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.set_tailscale_wake), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        stringResource(R.string.set_tailscale_wake_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = tailscaleWake, onCheckedChange = { tailscaleWake = it })
            }

            // 兜底顺序 + 各档开关
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.set_fallback_order), style = MaterialTheme.typography.labelMedium)
            llmOrder.forEachIndexed { i, id ->
                val enabled = when (id) {
                    ApiKeyStore.LlmProviderId.CLAUDE -> claudeOn
                    ApiKeyStore.LlmProviderId.GEMINI -> geminiOn
                    ApiKeyStore.LlmProviderId.OPENROUTER -> openrouterOn
                    ApiKeyStore.LlmProviderId.LOCAL -> localOn
                    ApiKeyStore.LlmProviderId.LOCAL_2 -> local2On
                }
                val hasKey = when (id) {
                    ApiKeyStore.LlmProviderId.CLAUDE -> apiKey.isNotBlank()
                    ApiKeyStore.LlmProviderId.GEMINI -> geminiKey.isNotBlank()
                    ApiKeyStore.LlmProviderId.OPENROUTER -> openrouterKey.isNotBlank()
                    ApiKeyStore.LlmProviderId.LOCAL -> localReady
                    ApiKeyStore.LlmProviderId.LOCAL_2 -> local2Ready
                }
                val noKeyLabel = if (id.isOwnModel) R.string.set_local_llm_not_set else R.string.set_no_key_dim
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("${i + 1}. ", style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(id.labelRes), style = MaterialTheme.typography.bodyMedium)
                    if (!hasKey) {
                        Text(
                            " ${stringResource(noKeyLabel)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(
                        onClick = { if (i > 0) llmOrder = llmOrder.toMutableList().also { it[i] = it[i - 1]; it[i - 1] = id } },
                        enabled = i > 0,
                    ) { Icon(Icons.Default.KeyboardArrowUp, contentDescription = stringResource(R.string.set_move_up)) }
                    IconButton(
                        onClick = { if (i < llmOrder.lastIndex) llmOrder = llmOrder.toMutableList().also { it[i] = it[i + 1]; it[i + 1] = id } },
                        enabled = i < llmOrder.lastIndex,
                    ) { Icon(Icons.Default.KeyboardArrowDown, contentDescription = stringResource(R.string.set_move_down)) }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { on ->
                            when (id) {
                                ApiKeyStore.LlmProviderId.CLAUDE -> claudeOn = on
                                ApiKeyStore.LlmProviderId.GEMINI -> geminiOn = on
                                ApiKeyStore.LlmProviderId.OPENROUTER -> openrouterOn = on
                                ApiKeyStore.LlmProviderId.LOCAL -> localOn = on
                                ApiKeyStore.LlmProviderId.LOCAL_2 -> local2On = on
                            }
                        },
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // --- 云端 STT(高质量重转兜底链):DashScope key + 开关 + 顺序 ---
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.set_cloud_stt), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(R.string.set_cloud_stt_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(R.string.set_gemini_reuse_note),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // DashScope key + 测试(Gemini 不再单列 key,复用云端 LLM 的)
            Text(stringResource(R.string.set_dashscope_key), style = MaterialTheme.typography.labelMedium)
            OutlinedTextField(
                value = dashscopeKey,
                onValueChange = { dashscopeKey = it },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("sk-…") },
                singleLine = true,
                visualTransformation = if (showDsKey) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = {
                    IconButton(onClick = { showDsKey = !showDsKey }) {
                        Icon(
                            if (showDsKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = null,
                        )
                    }
                },
            )
            Text(
                stringResource(R.string.set_dashscope_warn),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.error,
            )
            OutlinedButton(
                enabled = !testing,
                onClick = {
                    if (dashscopeKey.isBlank()) { testOk = false; testMessage = context.getString(R.string.set_need_key); return@OutlinedButton }
                    testCloudSttConnectivity(scope, DashScopeAsrProvider(dashscopeKey.trim()), context,
                        onStart = { testing = true; testOk = null; testMessage = null },
                        onResult = { ok, msg -> testOk = ok; testMessage = msg; testing = false })
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (testing) stringResource(R.string.set_testing) else "${stringResource(R.string.set_test)} · DashScope") }
            OutlinedButton(
                enabled = !testing,
                onClick = {
                    if (geminiKey.isBlank()) { testOk = false; testMessage = context.getString(R.string.set_need_key); return@OutlinedButton }
                    testCloudSttConnectivity(scope, GeminiAudioProvider(geminiKey.trim()), context,
                        onStart = { testing = true; testOk = null; testMessage = null },
                        onResult = { ok, msg -> testOk = ok; testMessage = msg; testing = false })
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text(if (testing) stringResource(R.string.set_testing) else "${stringResource(R.string.set_test)} · Gemini-audio") }

            // 顺序 + 各档开关
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.set_fallback_order), style = MaterialTheme.typography.labelMedium)
            cloudSttOrder.forEachIndexed { i, id ->
                val enabled = when (id) {
                    ApiKeyStore.CloudSttProviderId.GEMINI -> cloudGeminiOn
                    ApiKeyStore.CloudSttProviderId.DASHSCOPE -> cloudDashscopeOn
                }
                val hasKey = when (id) {
                    ApiKeyStore.CloudSttProviderId.GEMINI -> geminiKey.isNotBlank()
                    ApiKeyStore.CloudSttProviderId.DASHSCOPE -> dashscopeKey.isNotBlank()
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("${i + 1}. ", style = MaterialTheme.typography.bodyMedium)
                    Text(stringResource(id.labelRes), style = MaterialTheme.typography.bodyMedium)
                    if (!hasKey) {
                        Text(
                            " ${stringResource(R.string.set_no_key_dim)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(
                        onClick = { if (i > 0) cloudSttOrder = cloudSttOrder.toMutableList().also { it[i] = it[i - 1]; it[i - 1] = id } },
                        enabled = i > 0,
                    ) { Icon(Icons.Default.KeyboardArrowUp, contentDescription = stringResource(R.string.set_move_up)) }
                    IconButton(
                        onClick = { if (i < cloudSttOrder.lastIndex) cloudSttOrder = cloudSttOrder.toMutableList().also { it[i] = it[i + 1]; it[i + 1] = id } },
                        enabled = i < cloudSttOrder.lastIndex,
                    ) { Icon(Icons.Default.KeyboardArrowDown, contentDescription = stringResource(R.string.set_move_down)) }
                    Switch(
                        checked = enabled,
                        onCheckedChange = { on ->
                            when (id) {
                                ApiKeyStore.CloudSttProviderId.GEMINI -> cloudGeminiOn = on
                                ApiKeyStore.CloudSttProviderId.DASHSCOPE -> cloudDashscopeOn = on
                            }
                        },
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))
        // --- 我的电脑:设备码认电脑,同步和问答都经直连走(2026-12-10)---
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            ComputerSettingsSection()
        }

        Spacer(Modifier.height(16.dp))
        if (companionCfg == null && !showLanPairing) {
            TextButton(onClick = { showLanPairing = true }) { Text(stringResource(R.string.companion_lan_show)) }
        } else
        // --- 近端 PC companion(ADR-018,slice 2):mDNS 发现 + 一次性配对 ---
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.set_companion), style = MaterialTheme.typography.titleSmall)
            Text(
                stringResource(R.string.set_companion_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            val cfg = companionCfg
            if (cfg == null) {
                OutlinedButton(onClick = { showPairDialog = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.companion_search_pair))
                }
            } else {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${cfg.name}", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "${cfg.host}:${cfg.port}" + (companionHealth?.let { "  ·  $it" } ?: ""),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = companionOn,
                        onCheckedChange = { on ->
                            companionOn = on
                            ApiKeyStore.setCompanionEnabled(context, on)
                            // 启停近端 PC → 最省/隐私 重评估离线重转档(PC_ONLY ↔ NONE/Qwen)
                            if (ApiKeyStore.reapplyOfflineForProfile(context)) {
                                offlineSttChoice = ApiKeyStore.getOfflineSttModel(context)
                            }
                        },
                    )
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            companionHealth = context.getString(R.string.companion_checking)
                            scope.launch {
                                companionHealth = when (val r = com.jetzhu.aac.companion.CompanionClient.health(cfg)) {
                                    is com.jetzhu.aac.core.AacResult.Success ->
                                        "${context.getString(R.string.companion_ok)} · ${r.value.engine ?: "?"}"
                                    is com.jetzhu.aac.core.AacResult.Failure ->
                                        "${context.getString(R.string.companion_unreachable)}: ${r.error.message}"
                                }
                            }
                        },
                    ) { Text(stringResource(R.string.companion_test)) }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            ApiKeyStore.clearCompanion(context); companionCfg = null; companionHealth = null
                            // 取消配对 → 最省/隐私 退回 NONE/端侧 Qwen
                            if (ApiKeyStore.reapplyOfflineForProfile(context)) {
                                offlineSttChoice = ApiKeyStore.getOfflineSttModel(context)
                            }
                        },
                    ) { Text(stringResource(R.string.companion_unpair)) }
                }
                TextButton(onClick = { showPairDialog = true }) {
                    Text(stringResource(R.string.companion_research))
                }
            }
        }

        if (showPairDialog) {
            CompanionPairingDialog(
                pairedId = companionCfg?.id,
                onDismiss = { showPairDialog = false },
                onPaired = { cfg ->
                    ApiKeyStore.setCompanion(context, cfg)
                    companionCfg = cfg
                    companionOn = true
                    showPairDialog = false
                    // 最省/隐私:配对后自动切到 PC_ONLY(动态重评估)
                    if (ApiKeyStore.reapplyOfflineForProfile(context)) {
                        offlineSttChoice = ApiKeyStore.getOfflineSttModel(context)
                    }
                },
            )
        }

        Spacer(Modifier.height(16.dp))
        // --- 速率限制(RPM,留空=自动;B-ui)---
        Text(stringResource(R.string.set_rpm), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.set_rpm_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        RpmField(R.string.llm_claude, "claude", rpmClaude) { rpmClaude = it }
        RpmField(R.string.llm_gemini, "gemini", rpmGemini) { rpmGemini = it }
        RpmField(R.string.llm_openrouter, "openrouter", rpmOpenrouter) { rpmOpenrouter = it }
        RpmField(R.string.stt_dashscope, "dashscope", rpmDashscope) { rpmDashscope = it }

        Spacer(Modifier.height(24.dp))
        // --- 笔记(允不允许云端模型写笔记)---
        NotesSettingsSection(refreshKey = selectedProfile)

        Spacer(Modifier.height(24.dp))
        // --- 发给模型的记录(COST-1)---
        ModelCallsSection()

        Spacer(Modifier.height(24.dp))
        // --- 存储与清理(音频保留期 / 文字空间上限)---
        StorageSettingsSection()

        Spacer(Modifier.height(24.dp))
        // --- 数据 ---
        Text(stringResource(R.string.set_data), style = MaterialTheme.typography.titleSmall)

        OutlinedButton(
            onClick = {
                scope.launch {
                    try {
                        val intent = com.jetzhu.aac.query.TranscriptExporter
                            .exportToShareIntent(context)
                        context.startActivity(intent)
                    } catch (e: Throwable) {
                        testOk = false
                        testMessage = context.getString(R.string.set_export_fail, e.message ?: "")
                    }
                }
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.set_export))
        }

        OutlinedButton(
            onClick = {
                ApiKeyStore.clearAll(context)
                apiKey = ""
                model = ClaudeProvider.DEFAULT_MODEL
                geminiKey = ""
                openrouterKey = ""
                openrouterModel = OpenRouterProvider.DEFAULT_MODEL
                keepAudio = true
                claudeOn = true; geminiOn = true; openrouterOn = true
                localUrl = ""; localMore = emptyList(); localModel = ""; localKey = ""; localLink = ""; localOn = true
                tailscaleWake = true
                local2Url = ""; local2More = emptyList(); local2Model = ""; local2Key = ""; local2Link = ""; local2On = true
                llmOrder = ApiKeyStore.getLlmOrder(context)
                dashscopeKey = ""
                cloudGeminiOn = true; cloudDashscopeOn = true
                cloudSttOrder = ApiKeyStore.CloudSttProviderId.entries.toList()
                rpmClaude = ""; rpmGemini = ""; rpmOpenrouter = ""; rpmDashscope = ""
                selectedProfile = ApiKeyStore.Profile.CUSTOM
                testMessage = context.getString(R.string.set_cleared)
                testOk = null
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(stringResource(R.string.set_clear))
        }
    }
    }
}

/** RPM 输入框(留空=自动;supportingText 显示当前学到的速率)。 */
/** 一个"自己的模型"是不是填好了:有模型名,并且至少有一个可用的地址或者一个认得出来的直连码。 */
private fun ownModelReady(url: String, moreUrls: List<String>, model: String, link: String): Boolean =
    LocalLlmProvider.isUsable(LocalLlmConfig(url, model, null, moreUrls, link.ifBlank { null }))

/** 第 2、3 个地址输入框里的示例:顺着"家里 → Tailscale → 公网"的常见排法 */
private val MORE_ADDRESS_EXAMPLES = listOf("http://100.x.y.z:11434", "https://pc.example.com")

/**
 * 一个"自己的模型"的输入框:地址(可以填几个,见 [LocalLlmConfig.moreUrls])、模型名、可选的 key、可选的直连码。
 * 后面的地址框只在前一个填了之后才出现,不填的人看不到多余的框。
 */
@Composable
private fun OwnModelFields(
    url: String, onUrl: (String) -> Unit,
    moreUrls: List<String>, onMoreUrls: (List<String>) -> Unit,
    model: String, onModel: (String) -> Unit,
    key: String, onKey: (String) -> Unit,
    link: String, onLink: (String) -> Unit,
) {
    var showKey by remember { mutableStateOf(false) }
    var showLink by remember { mutableStateOf(false) }
    // 扫码填直连码:扫到的不是直连码时,在下面说一句(扫到的内容本身不显示、不记)
    var scanProblem by remember { mutableStateOf(false) }
    val scanPrompt = stringResource(R.string.set_local_llm_link_scan_prompt)
    val scanner = androidx.activity.compose.rememberLauncherForActivityResult(ScanContract()) { result ->
        val scanned = result.contents ?: return@rememberLauncherForActivityResult      // 没扫就退出来了
        val code = LinkCodeScan.accept(scanned)
        scanProblem = code == null
        if (code != null) onLink(code)
    }
    val extraSlots = LocalLlmConfig.MAX_ADDRESSES - 1
    val more = List(extraSlots) { moreUrls.getOrElse(it) { "" } }
    AddressField(
        value = url, onChange = onUrl,
        label = stringResource(R.string.set_local_llm_url),
        example = if (more.any { it.isNotBlank() }) "http://192.168.1.20:11434" else "http://100.x.y.z:11434",
    )
    for (i in 0 until extraSlots) {
        val previous = if (i == 0) url else more[i - 1]
        if (previous.isBlank() && more.drop(i).all { it.isBlank() }) break
        AddressField(
            value = more[i],
            onChange = { typed -> onMoreUrls(more.toMutableList().also { it[i] = typed }) },
            label = stringResource(R.string.set_local_llm_url_more, i + 2),
            example = MORE_ADDRESS_EXAMPLES.getOrElse(i) { "" },
        )
    }
    OutlinedTextField(
        value = model,
        onValueChange = onModel,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.set_local_llm_model)) },
        placeholder = { Text("qwen2.5:14b") },
        singleLine = true,
    )
    OutlinedTextField(
        value = key,
        onValueChange = onKey,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.set_local_llm_key)) },
        singleLine = true,
        visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { showKey = !showKey }) {
                Icon(
                    if (showKey) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = null,
                )
            }
        },
    )
    // 直连码:它就是钥匙,和 key 一样默认遮住
    OutlinedTextField(
        value = link,
        onValueChange = { onLink(it.trim()) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.set_local_llm_link)) },
        placeholder = { Text(LinkCode.PREFIX + "…") },
        singleLine = true,
        visualTransformation = if (showLink) VisualTransformation.None else PasswordVisualTransformation(),
        trailingIcon = {
            IconButton(onClick = { showLink = !showLink }) {
                Icon(
                    if (showLink) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                    contentDescription = null,
                )
            }
        },
    )
    Row {
        TextButton(onClick = { scanProblem = false; scanner.launch(LinkCodeScan.options(scanPrompt)) }) {
            Text(stringResource(R.string.set_local_llm_link_scan))
        }
        // 已经认下了「我的电脑」:同一个设备码也能经电脑的前门用它的模型,不用再扫一次
        val ctx = LocalContext.current
        val computerCode = remember { ApiKeyStore.getComputerLink(ctx) }
        if (computerCode != null && computerCode != link) {
            TextButton(onClick = { onLink(computerCode) }) { Text(stringResource(R.string.set_local_llm_use_computer)) }
        }
    }
    if (scanProblem) {
        Text(
            stringResource(R.string.set_local_llm_link_scan_bad),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
    }
    if (link.isNotBlank()) {
        val parsed = remember(link) { LinkCode.parse(link) }
        Text(
            if (parsed != null && parsed.invite != null) stringResource(R.string.set_local_llm_link_ok_relay, parsed.mailboxHost)
            else if (parsed != null) stringResource(R.string.set_local_llm_link_ok, parsed.mailboxHost)
            else stringResource(R.string.set_local_llm_link_bad),
            style = MaterialTheme.typography.bodySmall,
            color = if (parsed != null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
        )
    }
}

/** 一个地址输入框:边填边提示会调用哪里、哪里不对。 */
@Composable
private fun AddressField(value: String, onChange: (String) -> Unit, label: String, example: String) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(label) },
        placeholder = { Text(example) },
        singleLine = true,
    )
    when (val parsed = LocalLlmEndpoint.parse(value)) {
        is LocalLlmEndpoint.Parsed.Ok -> Text(
            stringResource(
                if (parsed.cleartext) R.string.set_local_llm_will_call_http else R.string.set_local_llm_will_call,
                parsed.chatUrl,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        is LocalLlmEndpoint.Parsed.Bad -> when (parsed.problem) {
            LocalLlmEndpoint.Problem.EMPTY -> {}
            LocalLlmEndpoint.Problem.NOT_A_URL -> Text(
                stringResource(R.string.set_local_llm_bad_url),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
            LocalLlmEndpoint.Problem.PUBLIC_CLEARTEXT -> Text(
                stringResource(R.string.set_local_llm_public_http),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

@Composable
private fun RpmField(labelRes: Int, rlKey: String, value: String, onValue: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { onValue(it.filter { c -> c.isDigit() }.take(5)) },
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(labelRes)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        supportingText = {
            Text(
                stringResource(R.string.set_rpm_hint, com.jetzhu.aac.core.RateLimiter.currentRpm(rlKey).toInt()),
                style = MaterialTheme.typography.labelSmall,
            )
        },
    )
}

/**
 * 连通性测试:用给定 provider 发一条极短问答,回填结果。非 composable(在 onClick 里调)。
 */
private fun testProviderConnectivity(
    scope: CoroutineScope,
    provider: LLMProvider,
    context: android.content.Context,
    onStart: () -> Unit,
    onResult: (Boolean, String) -> Unit,
) {
    onStart()
    scope.launch {
        when (val r = provider.ask("你是连通性测试。", "请用一个字回复:好")) {
            is AacResult.Success -> onResult(true, context.getString(R.string.set_test_ok, r.value.trim().take(60)))
            is AacResult.Failure -> onResult(false, "✗ ${r.error.message}")
        }
    }
}

/**
 * 云端 STT 连通性测试:用 0.5s 静音 WAV 发一次,HTTP 成功即视为连通(转写为空属正常)。
 */
private fun testCloudSttConnectivity(
    scope: CoroutineScope,
    provider: CloudSttProvider,
    context: android.content.Context,
    onStart: () -> Unit,
    onResult: (Boolean, String) -> Unit,
) {
    onStart()
    scope.launch {
        val silent = WavEncoder.pcm16Wav(FloatArray(8_000), 16_000) // 0.5s 静音
        when (val r = provider.transcribe(silent, "auto")) {
            is AacResult.Success ->
                onResult(true, context.getString(R.string.set_test_ok, r.value.trim().take(60).ifBlank { "OK" }))
            is AacResult.Failure -> onResult(false, "✗ ${r.error.message}")
        }
    }
}
