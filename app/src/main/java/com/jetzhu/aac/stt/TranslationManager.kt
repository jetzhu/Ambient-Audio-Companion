package com.jetzhu.aac.stt

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * ②输出翻译 —— ML Kit 端侧翻译(默认关)。翻译是**显示层**的事:对可见段实时翻译、按段缓存,
 * 不入库、免 DB 迁移。目标语言固定(en/zh),只需把"另一种语言"的段译过去;已是目标语言的段不译。
 *
 * StateFlow 驱动 UI:顶栏 [原文▾] 和转写区都观察 [enabled]/[display]/[target],改了即时生效。
 * 模型 zh↔en 各 ~30MB,首次按需下(Settings 可手动预下)。无 GMS 设备可能不可用 → 翻译失败回退原文。
 */
object TranslationManager {
    private const val TAG = "TranslationManager"

    enum class ModelStatus { UNKNOWN, DOWNLOADING, READY, FAILED }

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _display = MutableStateFlow(ApiKeyStore.TranslationDisplay.ORIGINAL)
    val display: StateFlow<ApiKeyStore.TranslationDisplay> = _display.asStateFlow()

    /** 目标语言 "en"/"zh"。 */
    private val _target = MutableStateFlow("en")
    val target: StateFlow<String> = _target.asStateFlow()

    private val _model = MutableStateFlow(ModelStatus.UNKNOWN)
    val model: StateFlow<ModelStatus> = _model.asStateFlow()

    @Volatile private var translator: Translator? = null
    @Volatile private var translatorTarget: String = ""
    private val cache = ConcurrentHashMap<String, String>()

    fun init(context: Context) {
        _enabled.value = ApiKeyStore.isTranslationEnabled(context)
        _display.value = ApiKeyStore.getTranslationDisplay(context)
        _target.value = ApiKeyStore.getTranslationTargetLang(context)
    }

    fun setEnabled(context: Context, b: Boolean) {
        ApiKeyStore.setTranslationEnabled(context, b)
        _enabled.value = b
    }

    fun setDisplay(context: Context, d: ApiKeyStore.TranslationDisplay) {
        ApiKeyStore.setTranslationDisplay(context, d)
        _display.value = d
    }

    fun setTarget(context: Context, lang: String) {
        if (lang == _target.value) return
        ApiKeyStore.setTranslationTargetLang(context, lang)
        _target.value = lang
        // 目标变了:旧 translator/缓存/模型状态作废
        try { translator?.close() } catch (_: Throwable) {}
        translator = null
        translatorTarget = ""
        cache.clear()
        _model.value = ModelStatus.UNKNOWN
    }

    private fun mlLang(code: String) =
        if (code == "zh") TranslateLanguage.CHINESE else TranslateLanguage.ENGLISH

    /** 取/建当前 target 的 translator(source = 另一种语言)。 */
    private fun getTranslator(): Translator {
        val tgt = _target.value
        translator?.let { if (translatorTarget == tgt) return it }
        try { translator?.close() } catch (_: Throwable) {}
        val source = if (tgt == "en") "zh" else "en"
        val opts = TranslatorOptions.Builder()
            .setSourceLanguage(mlLang(source))
            .setTargetLanguage(mlLang(tgt))
            .build()
        return Translation.getClient(opts).also {
            translator = it
            translatorTarget = tgt
        }
    }

    /** 下载/确认当前 target 的翻译模型。Settings 手动调用。 */
    suspend fun ensureModel(requireWifi: Boolean = false): Boolean {
        return try {
            _model.value = ModelStatus.DOWNLOADING
            val cond = DownloadConditions.Builder().apply { if (requireWifi) requireWifi() }.build()
            getTranslator().downloadModelIfNeeded(cond).await()
            _model.value = ModelStatus.READY
            Logger.i(TAG, "翻译模型就位 (target=${_target.value})")
            true
        } catch (e: Throwable) {
            Logger.e(TAG, "翻译模型下载失败", e)
            _model.value = ModelStatus.FAILED
            false
        }
    }

    /**
     * 把 [text] 译成目标语言。[sourceLang] 是该段语言(zh/en);已是目标语言返回 null(无需译)。
     * 模型未就位会触发按需下载(无网则失败 → 返回 null,UI 回退原文)。结果按 target+原文缓存。
     */
    suspend fun translate(text: String, sourceLang: String): String? {
        val tgt = _target.value
        if (text.isBlank() || sourceLang == tgt) return null
        val key = "$tgt:$text"
        cache[key]?.let { return it }
        return try {
            val t = getTranslator()
            if (_model.value != ModelStatus.READY) {
                t.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
                _model.value = ModelStatus.READY
            }
            val out = t.translate(text).await()
            cache[key] = out
            out
        } catch (e: Throwable) {
            Logger.w(TAG, "翻译失败: ${e.message}")
            null
        }
    }

    // ---- Task.await() 手动包装,免引 kotlinx-coroutines-play-services ----
    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { cont.resume(it) }
        addOnFailureListener { cont.resumeWithException(it) }
        addOnCanceledListener { cont.cancel() }
    }
}
