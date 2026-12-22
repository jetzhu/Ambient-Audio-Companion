package com.jetzhu.aac.ui.screen

import android.text.format.DateUtils
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.jetzhu.aac.BuildConfig
import com.jetzhu.aac.R
import com.jetzhu.aac.core.LocaleManager
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.stt.TranslationManager
import com.jetzhu.aac.sync.SyncRunner

/**
 * 设置(2026-12-10 改版,jet 定):首页是几组的清单,每行一句现状;点进去是那一组的一页,返回回到清单。
 * 改了就生效,没有"保存并应用"。组和页:
 *   录音 · 转写 · 笔记和问答 · 我的电脑(其中的「网页访问」单独一页,局域网配对收在「其他连接方式」)·
 *   隐私和数据 · 模型和服务(速率限制和云端转写的顺序收在「高级」)· 显示(2026-12-22:阅读文字大小、双指缩放)· 通用
 */
enum class SettingsPage(val key: String, val parent: String?) {
    RECORDING("recording", null),
    TRANSCRIPTION("transcription", null),
    NOTES("notes", null),
    COMPUTER("computer", null),
    WEB("web", "computer"),
    PRIVACY("privacy", null),
    MODELS("models", null),
    DISPLAY("display", null),
    GENERAL("general", null);

    companion object {
        fun of(key: String?): SettingsPage? = entries.find { it.key == key }
    }
}

@Composable
fun SettingsScreen() {
    var pageKey by rememberSaveable { mutableStateOf<String?>(null) }
    val page = SettingsPage.of(pageKey)
    val back = { pageKey = page?.parent }
    when (page) {
        null -> SettingsHome(open = { pageKey = it.key })
        SettingsPage.RECORDING -> RecordingSettingsPage(onBack = back)
        SettingsPage.TRANSCRIPTION -> TranscriptionSettingsPage(onBack = back)
        SettingsPage.NOTES -> NotesAnswersSettingsPage(onBack = back)
        SettingsPage.COMPUTER -> ComputerSettingsPage(onBack = back, openWeb = { pageKey = SettingsPage.WEB.key })
        SettingsPage.WEB -> WebAccessSettingsPage(onBack = back)
        SettingsPage.PRIVACY -> PrivacySettingsPage(onBack = back)
        SettingsPage.MODELS -> ModelsSettingsPage(onBack = back)
        SettingsPage.DISPLAY -> DisplaySettingsPage(onBack = back)
        SettingsPage.GENERAL -> GeneralSettingsPage(onBack = back)
    }
}

/** 首页:每组一行(标题 + 现状),点进去 */
@Composable
private fun SettingsHome(open: (SettingsPage) -> Unit) {
    val context = LocalContext.current
    var computerLine by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        computerLine = try {
            val s = SyncRunner.status(context)
            val id = SyncRunner.codeIdentity(context)
            val name = s.computer ?: id?.first
            if (name == null) context.getString(R.string.sum_no_computer)
            else listOfNotNull(
                name,
                s.lastSuccessAt.takeIf { it > 0 }?.let {
                    context.getString(R.string.sum_last_sync, DateUtils.getRelativeTimeSpanString(it).toString())
                },
            ).joinToString(" · ")
        } catch (e: Throwable) {
            null
        }
    }
    val rows = listOf(
        Triple(SettingsPage.RECORDING, R.string.grp_recording, recordingSummary(context)),
        Triple(SettingsPage.TRANSCRIPTION, R.string.grp_transcription, transcriptionSummary(context)),
        Triple(SettingsPage.NOTES, R.string.grp_notes, notesSummary(context)),
        Triple(SettingsPage.COMPUTER, R.string.computer_title, computerLine ?: ""),
        Triple(SettingsPage.PRIVACY, R.string.grp_privacy, privacySummary(context)),
        Triple(SettingsPage.MODELS, R.string.grp_models, modelsSummary(context)),
        Triple(SettingsPage.DISPLAY, R.string.grp_display, displaySummary(context)),
        Triple(SettingsPage.GENERAL, R.string.grp_general, generalSummary(context)),
    )
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        // 标题在 App 顶栏上(「设置」),这里不再写一遍
        for ((p, title, summary) in rows) {
            Row(
                modifier = Modifier.fillMaxWidth().clickable { open(p) }.testTag("settings_row_${p.key}")
                    .padding(horizontal = 24.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
                    if (summary.isNotEmpty()) {
                        Text(
                            summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
            }
            HorizontalDivider(modifier = Modifier.padding(horizontal = 24.dp))
        }
        Text(
            stringResource(R.string.set_autosave_note),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(24.dp),
        )
    }
}

// ---- 首页每行的现状(只读设置,不连网)----

private fun recordingSummary(c: android.content.Context): String = listOfNotNull(
    c.getString(R.string.sum_autostart).takeIf { ApiKeyStore.getAutoStartRecording(c) },
    c.getString(R.string.sum_slice, (ApiKeyStore.getSliceDurationMs(c) / 60_000L).toInt()),
    c.getString(R.string.sum_pause, (ApiKeyStore.getPauseDurationMs(c) / 60_000L).toInt()),
    c.getString(if (ApiKeyStore.getKeepAudio(c)) R.string.sum_keep_audio else R.string.sum_text_only),
).joinToString(" · ")

private fun transcriptionSummary(c: android.content.Context): String = listOf(
    c.getString(ApiKeyStore.getSelectedProfile(c).labelRes),
    c.getString(
        when (ApiKeyStore.getTranscriptionLanguage(c)) {
            ApiKeyStore.TranscriptionLanguage.CHINESE -> R.string.stt_lang_zh
            ApiKeyStore.TranscriptionLanguage.ENGLISH -> R.string.stt_lang_en
            ApiKeyStore.TranscriptionLanguage.AUTO -> R.string.stt_lang_auto
        },
    ),
    c.getString(if (ApiKeyStore.isRealtimeSttCloud(c)) R.string.sum_live_cloud else R.string.sum_live_local),
    c.getString(ApiKeyStore.getOfflineSttModel(c).labelRes),
).joinToString(" · ")

private fun notesSummary(c: android.content.Context): String = listOf(
    c.getString(if (ApiKeyStore.isNotesRemoteAllowed(c)) R.string.sum_notes_remote_on else R.string.sum_notes_remote_off),
    c.getString(if (TranslationManager.enabled.value) R.string.sum_trans_on else R.string.sum_trans_off),
).joinToString(" · ")

private fun privacySummary(c: android.content.Context): String =
    c.getString(R.string.sum_audio_keep, c.getString(ApiKeyStore.getAudioRetention(c).labelRes)) + " · " + c.getString(R.string.sum_privacy_items)

/** 模型和服务:按顺序第一个开着、又填好了的 */
private fun modelsSummary(c: android.content.Context): String {
    val first = ApiKeyStore.getLlmOrder(c).firstOrNull { id ->
        ApiKeyStore.isLlmEnabled(c, id) && when (id) {
            ApiKeyStore.LlmProviderId.CLAUDE -> !ApiKeyStore.getApiKey(c).isNullOrBlank()
            ApiKeyStore.LlmProviderId.GEMINI -> !ApiKeyStore.getGeminiKey(c).isNullOrBlank()
            ApiKeyStore.LlmProviderId.OPENROUTER -> !ApiKeyStore.getOpenRouterKey(c).isNullOrBlank()
            ApiKeyStore.LlmProviderId.LOCAL, ApiKeyStore.LlmProviderId.LOCAL_2 ->
                ApiKeyStore.getLocalLlmDraft(c, id).let { ownModelReady(it.url, it.moreUrls, it.model, it.linkCode.orEmpty()) }
        }
    }
    return if (first == null) c.getString(R.string.sum_models_none) else c.getString(R.string.sum_models_first, c.getString(first.labelRes))
}

/** 显示:文字多大、双指缩放开没开(读 Compose 状态:在别的页捏过,回到这里就是新的) */
private fun displaySummary(c: android.content.Context): String = listOf(
    c.getString(R.string.sum_text_size, com.jetzhu.aac.ui.text.ReadingText.percent()),
    c.getString(if (com.jetzhu.aac.ui.text.ReadingText.pinchEnabled) R.string.sum_pinch_on else R.string.sum_pinch_off),
).joinToString(" · ")

private fun generalSummary(c: android.content.Context): String = c.getString(
    when (LocaleManager.getLang(c)) {
        "zh" -> R.string.lang_chinese
        "en" -> R.string.lang_english
        else -> R.string.lang_system
    },
) + " · " + c.getString(R.string.set_version, BuildConfig.VERSION_NAME)
