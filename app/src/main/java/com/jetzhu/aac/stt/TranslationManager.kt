package com.jetzhu.aac.stt

import android.content.Context
import com.google.android.gms.tasks.Task
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.query.LlmRouter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * ②输出翻译 —— ML Kit 端侧翻译(默认关)。翻译是**显示层**的事:对可见段实时翻译、按段缓存,
 * 不入库、免 DB 迁移。
 *
 * 显示模式扁平 5 选项(见 [ApiKeyStore.TransMode]),目标语言**显式**:原文 / 译·中 / 译·英 /
 * 双语·中 / 双语·英。已是目标语言的段不译(原样)。zh、en 两个语言模型各 ~30MB,下一次即覆盖所有方向。
 *
 * StateFlow 驱动 UI:顶栏 [显示▾] 和转写区都观察 [enabled]/[mode],改了即时生效。
 * 无 GMS 设备可能不支持 → 翻译失败回退原文。
 */
object TranslationManager {
    private const val TAG = "TranslationManager"

    // 阶段A 批量翻译:合并窗 + 单次最多段数(防 TPM 过大)
    private const val BATCH_WINDOW_MS = 400L
    private const val MAX_BATCH = 20
    private val batchScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val batchMutex = Mutex()
    private data class TReq(val text: String, val deferred: CompletableDeferred<String?>)
    private val pending = HashMap<String, MutableList<TReq>>()  // target -> 本窗排队请求

    enum class ModelStatus { UNKNOWN, DOWNLOADING, READY, FAILED }

    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()

    private val _mode = MutableStateFlow(ApiKeyStore.TransMode.ORIGINAL)
    val mode: StateFlow<ApiKeyStore.TransMode> = _mode.asStateFlow()

    private val _backend = MutableStateFlow(ApiKeyStore.TransBackend.MLKIT)
    val backend: StateFlow<ApiKeyStore.TransBackend> = _backend.asStateFlow()

    @Volatile private var appContext: Context? = null

    /** zh、en 语言模型是否就位(共享,任一方向下完即全有)。 */
    private val _model = MutableStateFlow(ModelStatus.UNKNOWN)
    val model: StateFlow<ModelStatus> = _model.asStateFlow()

    // 每目标语言一个 translator(source=另一种);模型共享,按需懒建
    private val translators = ConcurrentHashMap<String, Translator>()
    private val cache = ConcurrentHashMap<String, String>()  // key "$target:$text"

    fun init(context: Context) {
        appContext = context.applicationContext
        _enabled.value = ApiKeyStore.isTranslationEnabled(context)
        _mode.value = ApiKeyStore.getTransMode(context)
        _backend.value = ApiKeyStore.getTransBackend(context)
    }

    fun setEnabled(context: Context, b: Boolean) {
        ApiKeyStore.setTranslationEnabled(context, b)
        _enabled.value = b
    }

    fun setMode(context: Context, m: ApiKeyStore.TransMode) {
        ApiKeyStore.setTransMode(context, m)
        _mode.value = m
    }

    fun setBackend(context: Context, b: ApiKeyStore.TransBackend) {
        ApiKeyStore.setTransBackend(context, b)
        _backend.value = b
    }

    /**
     * 当前生效的翻译目标语言(开启翻译 + 模式需翻译)→ "zh"/"en",否则 null。
     */
    fun activeTarget(): String? =
        if (_enabled.value && _mode.value.translate) _mode.value.target else null

    /**
     * 「一次调用合并」目标语言(R2 合并规则):仅当翻译后端 = **云端 LLM(CLAUDE)** 时返回
     * [activeTarget],否则 null。即只有「高质量STT 与 翻译同指云端 LLM」才让 STT 一次出译文;
     * 后端是 ML Kit / Qwen 端侧时返回 null → STT 只转写,显示层按所选后端单独翻译,不越过用户选择。
     */
    fun oneCallTarget(): String? =
        if (_backend.value == ApiKeyStore.TransBackend.CLAUDE) activeTarget() else null

    /**
     * 把一次调用(云端转写+翻译)拿到的译文**注入缓存**,使显示层直接命中、不再二次调用。
     * 按当前后端 key 存(与 [translate] 取 key 一致)。
     */
    fun seedTranslation(target: String, source: String, translated: String) {
        if (source.isBlank() || translated.isBlank()) return
        cache["${_backend.value.name}:$target:$source"] = translated
    }

    /** 清空译文缓存(键里带着原文)。用户忘掉一段 / 抹掉记录时调:被删掉的话不该还留在内存里。 */
    fun clearCache() = cache.clear()

    private fun mlLang(code: String) =
        if (code == "zh") TranslateLanguage.CHINESE else TranslateLanguage.ENGLISH

    /** 取/建译到 [target] 的 translator(source = 另一种语言)。 */
    private fun getTranslator(target: String): Translator = translators.getOrPut(target) {
        val source = if (target == "en") "zh" else "en"
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(mlLang(source))
                .setTargetLanguage(mlLang(target))
                .build()
        )
    }

    /**
     * 下载/确认 zh↔en 语言模型(Settings 手动调用)。任一方向的 translator 下载即拉齐两套语言模型,
     * 覆盖全部 4 种 译/双语 组合。
     */
    suspend fun ensureModel(requireWifi: Boolean = false): Boolean {
        return try {
            _model.value = ModelStatus.DOWNLOADING
            val cond = DownloadConditions.Builder().apply { if (requireWifi) requireWifi() }.build()
            getTranslator("en").downloadModelIfNeeded(cond).await()  // 拉 zh+en 两套
            _model.value = ModelStatus.READY
            Logger.i(TAG, "翻译模型就位 (zh↔en)")
            true
        } catch (e: Throwable) {
            Logger.e(TAG, "翻译模型下载失败", e)
            _model.value = ModelStatus.FAILED
            false
        }
    }

    /**
     * 把 [text] 译成 [target]。[sourceLang] 是该段语言(zh/en);已是目标语言返回 null(无需译)。
     * 模型未就位会触发按需下载(无网则失败 → 返回 null,UI 回退原文)。结果按 target+原文缓存。
     */
    suspend fun translate(text: String, sourceLang: String, target: String): String? {
        if (text.isBlank() || sourceLang == target) return null
        val backend = _backend.value
        val key = "${backend.name}:$target:$text"
        cache[key]?.let { return it }
        val out = when (backend) {
            // 云端 LLM:批量化(合并窗内多段一次调用);失败/无 provider → 回退 ML Kit
            ApiKeyStore.TransBackend.CLAUDE -> cloudTranslateBatched(text, target) ?: mlkitTranslate(text, target)
            // MLKIT 直接走;QWEN_LOCAL 端侧 LLM 未实现 → 暂回退 ML Kit
            else -> mlkitTranslate(text, target)
        }
        if (out != null) cache[key] = out
        return out
    }

    /** ML Kit 端侧 NMT(快,质量中)。 */
    private suspend fun mlkitTranslate(text: String, target: String): String? = try {
        val t = getTranslator(target)
        if (_model.value != ModelStatus.READY) {
            t.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
            _model.value = ModelStatus.READY
        }
        t.translate(text).await()
    } catch (e: Throwable) {
        Logger.w(TAG, "ML Kit 翻译失败: ${e.message}")
        null
    }

    /**
     * 云端 LLM 翻译(批量化,阶段A)。同一目标语言在 [BATCH_WINDOW_MS] 合并窗内的多段攒成**一次**
     * LLM 调用(N 段→1 次,RPM 大降),走 [LlmRouter] 兜底链。无 provider → null(调用方回退 ML Kit)。
     */
    private suspend fun cloudTranslateBatched(text: String, target: String): String? {
        val ctx = appContext ?: return null
        if (!LlmRouter.hasAnyProvider(ctx)) return null
        val d = CompletableDeferred<String?>()
        val first: Boolean
        batchMutex.withLock {
            val list = pending.getOrPut(target) { mutableListOf() }
            list.add(TReq(text, d))
            first = list.size == 1  // 本窗首个请求负责调度刷新
        }
        if (first) batchScope.launch { flushAfterWindow(target) }
        return d.await()
    }

    /** 等合并窗后取出该 target 的整批,分块(≤MAX_BATCH)各发一次调用。 */
    private suspend fun flushAfterWindow(target: String) {
        delay(BATCH_WINDOW_MS)
        val batch: List<TReq>
        batchMutex.withLock { batch = pending.remove(target) ?: return }
        for (chunk in batch.chunked(MAX_BATCH)) {
            try {
                translateChunk(target, chunk)
            } catch (e: Throwable) {
                Logger.w(TAG, "批量翻译块异常", e)
                chunk.forEach { if (!it.deferred.isCompleted) it.deferred.complete(null) }
            }
        }
    }

    private suspend fun translateChunk(target: String, chunk: List<TReq>) {
        val ctx = appContext
        if (ctx == null) { chunk.forEach { it.deferred.complete(null) }; return }
        val tgtName = if (target == "zh") "Simplified Chinese" else "English"
        if (chunk.size == 1) {
            chunk[0].deferred.complete(cloudTranslateOne(ctx, chunk[0].text, tgtName))
            return
        }
        val sys = "You are a professional translator. Translate EACH numbered line below to $tgtName. " +
            "Input may be noisy speech-to-text — infer intended meaning, produce natural fluent output. " +
            "Return EXACTLY ${chunk.size} lines in the same order, each formatted as `<number><TAB><translation>`, " +
            "each translation on a single line (replace internal newlines with spaces), no extra text."
        val user = chunk.mapIndexed { i, r -> "${i + 1}\t${r.text.replace("\n", " ")}" }.joinToString("\n")
        when (val r = LlmRouter.ask(ctx, sys, user, bulk = true, tag = com.jetzhu.aac.query.CallTag(com.jetzhu.aac.query.CallTag.TRANSLATE))) {  // 翻译=批量,为问答留余量
            is AacResult.Success -> {
                val res = parseNumbered(r.value, chunk.size)
                chunk.forEachIndexed { i, req -> req.deferred.complete(res[i]?.ifBlank { null }) }
            }
            is AacResult.Failure -> {
                Logger.w(TAG, "批量云端翻译失败: ${r.error.message}")
                chunk.forEach { it.deferred.complete(null) }
            }
        }
    }

    /** 单段云端翻译(批内仅一段时直走,省解析)。 */
    private suspend fun cloudTranslateOne(ctx: Context, text: String, tgtName: String): String? {
        val sys = "You are a professional translator. Translate the user's text to $tgtName. " +
            "The input may be noisy speech-to-text; infer the intended meaning and produce a natural, fluent translation. " +
            "Output ONLY the translation — no quotes, no notes, no original text."
        return when (val r = LlmRouter.ask(ctx, sys, text, bulk = true, tag = com.jetzhu.aac.query.CallTag(com.jetzhu.aac.query.CallTag.TRANSLATE))) {  // 翻译=批量
            is AacResult.Success -> r.value.trim().ifBlank { null }
            is AacResult.Failure -> { Logger.w(TAG, "云端翻译失败: ${r.error.message}"); null }
        }
    }

    /**
     * 解析批量输出为 n 个译文(按位)。优先认行首编号(`N<tab/./)/:>`),映射到对应序号;
     * 无编号则按出现顺序兜底。返回长度 n、可空(缺失→null,调用方回退 ML Kit)。
     */
    private fun parseNumbered(s: String, n: Int): List<String?> {
        val byNum = HashMap<Int, String>()
        val ordered = ArrayList<String>()
        val re = Regex("^(\\d+)\\s*[\\t.):、]\\s*(.*)$")
        for (raw in s.trim().lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val m = re.find(line)
            if (m != null) {
                val txt = m.groupValues[2].trim()
                byNum[m.groupValues[1].toInt()] = txt
                ordered.add(txt)
            } else {
                ordered.add(line)
            }
        }
        return (1..n).map { i -> byNum[i] ?: ordered.getOrNull(i - 1) }
    }

    // ---- Task.await() 手动包装,免引 kotlinx-coroutines-play-services ----
    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { cont.resume(it) }
        addOnFailureListener { cont.resumeWithException(it) }
        addOnCanceledListener { cont.cancel() }
    }
}
