package com.jetzhu.aac.stt

import android.content.Context
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore

/**
 * 云端高质量 STT 路由器(离线重转用)。与 [com.jetzhu.aac.query.LlmRouter] 同构:
 * 按用户配置的**顺序 + 开关 + 有无 key**,依次尝试 Gemini / DashScope-Qwen3-ASR,
 * 命中成功即返回;失败(配额/网络/无 key)落到下一档。
 */
object CloudSttRouter {
    private const val TAG = "CloudSttRouter"

    /** 一段转写的字,和出字的是不是自己的电脑:[pcEngine] = 电脑语音服务里的引擎名,云端答的是 null。 */
    data class SttText(val text: String, val pcEngine: String?)

    suspend fun transcribe(
        context: Context,
        wav: ByteArray,
        languageHint: String = "auto",
    ): AacResult<String> = when (val r = transcribeTagged(context, wav, languageHint)) {
        is AacResult.Success -> AacResult.Success(r.value.text)
        is AacResult.Failure -> r
    }

    /** 同 [transcribe],另外说明是谁答的(重转写 qwenEngine 用:`pc/<引擎名>` 或 `cloud-chain`)。 */
    suspend fun transcribeTagged(
        context: Context,
        wav: ByteArray,
        languageHint: String = "auto",
    ): AacResult<SttText> {
        var lastFailure: AacResult.Failure? = null
        // 近端 PC 优先(免费/本地/不耗手机电),无速率限制;含 id 校验 + 按 id 重解析重试(3b)
        when (val r = companionFirst(context) { it.transcribeDetailed(wav, languageHint) }) {
            is AacResult.Success -> return AacResult.Success(SttText(r.value.text, r.value.engine))
            is AacResult.Failure -> { lastFailure = r; Logger.w(TAG, "companion 不可用,落云端") }
            null -> {} // 未配对/未启用 companion
        }
        val chain = ApiKeyStore.getCloudSttChain(context)
        if (chain.isEmpty()) {
            return lastFailure ?: AacResult.Failure(
                AacError.Unknown("未配置可用的云端 STT(填 key 启用至少一档,或配对近端 PC)")
            )
        }
        for ((idx, id) in chain.withIndex()) {
            val rlKey = rlKey(id)
            com.jetzhu.aac.core.RateLimiter.configure(rlKey, ApiKeyStore.getRpm(context, rlKey).toDouble())
            if (!com.jetzhu.aac.core.RateLimiter.tryAcquire(rlKey, bulk = true)) { Logger.i(TAG, "限速跳过 ${id.name}(批量)"); continue }
            val provider = build(context, id) ?: continue
            if (idx > 0) Logger.i(TAG, "兜底 → 第${idx + 1}档 ${id.name}")
            when (val r = provider.transcribe(wav, languageHint)) {
                is AacResult.Success -> {
                    com.jetzhu.aac.core.RateLimiter.onResult(rlKey, success = true, is429 = false)
                    if (idx > 0) Logger.i(TAG, "兜底命中 ${id.name}")
                    return AacResult.Success(SttText(r.value, pcEngine = null))
                }
                is AacResult.Failure -> {
                    com.jetzhu.aac.core.RateLimiter.onResult(rlKey, success = false, is429 = r.error.message?.contains("429") == true)
                    Logger.w(TAG, "${id.name} 失败,尝试下一档: ${r.error.message}")
                    lastFailure = r
                }
            }
        }
        return lastFailure ?: AacResult.Failure(AacError.Unknown("云端 STT 全链路限速/失败"))
    }

    /**
     * R2:一次调用转写+翻译,逐档兜底。命中 Gemini-audio 真一次出译文;
     * 命中 DashScope(只转写)则 translated=null,调用方再走文本翻译。
     */
    suspend fun transcribeAndTranslate(
        context: Context,
        wav: ByteArray,
        languageHint: String = "auto",
        target: String? = null,
    ): AacResult<CloudSttResult> {
        var lastFailure: AacResult.Failure? = null
        // 近端 PC 优先(若 companion 支持一次调用翻译则直接出译文;否则 translated=null 调用方再翻);含 id 校验+重解析重试(3b)
        when (val r = companionFirst(context) { it.transcribeAndTranslate(wav, languageHint, target) }) {
            is AacResult.Success -> return r
            is AacResult.Failure -> { lastFailure = r; Logger.w(TAG, "companion 不可用,落云端") }
            null -> {}
        }
        val chain = ApiKeyStore.getCloudSttChain(context)
        if (chain.isEmpty()) {
            return lastFailure ?: AacResult.Failure(AacError.Unknown("未配置可用的云端 STT"))
        }
        for ((idx, id) in chain.withIndex()) {
            val rlKey = rlKey(id)
            com.jetzhu.aac.core.RateLimiter.configure(rlKey, ApiKeyStore.getRpm(context, rlKey).toDouble())
            if (!com.jetzhu.aac.core.RateLimiter.tryAcquire(rlKey, bulk = true)) { Logger.i(TAG, "限速跳过 ${id.name}(批量)"); continue }
            val provider = build(context, id) ?: continue
            if (idx > 0) Logger.i(TAG, "兜底 → 第${idx + 1}档 ${id.name}")
            when (val r = provider.transcribeAndTranslate(wav, languageHint, target)) {
                is AacResult.Success -> { com.jetzhu.aac.core.RateLimiter.onResult(rlKey, true, false); return r }
                is AacResult.Failure -> {
                    com.jetzhu.aac.core.RateLimiter.onResult(rlKey, false, r.error.message?.contains("429") == true)
                    Logger.w(TAG, "${id.name} 失败: ${r.error.message}"); lastFailure = r
                }
            }
        }
        return lastFailure ?: AacResult.Failure(AacError.Unknown("云端 STT 全链路限速/失败"))
    }

    /**
     * 仅近端 PC 转写(`OfflineSttModel.PC_ONLY`):只走已配对 companion(含 id 校验/重解析),
     * **绝不回退付费云端**(省钱/隐私必须)。companion 未配对/不可达 → Failure(调用方跳过该段)。
     * 成功时带着出字的引擎([PcTranscript.qwenEngine] = `pc/<引擎名>`);占位引擎的应答已在 provider 里当失败。
     */
    suspend fun transcribeCompanionOnly(
        context: Context,
        wav: ByteArray,
        languageHint: String = "auto",
    ): AacResult<PcTranscript> {
        if (!ApiKeyStore.isCompanionUsable(context)) {
            return AacResult.Failure(AacError.Unknown("近端 PC 未配对/未启用"))
        }
        return companionFirst(context) { it.transcribeDetailed(wav, languageHint) }
            ?: AacResult.Failure(AacError.Unknown("近端 PC 不可用(重解析失败)"))
    }

    /** 是否至少有一档可用(近端 PC,或有 key + 启用的云端档)。 */
    fun hasAnyProvider(context: Context): Boolean =
        ApiKeyStore.isCompanionUsable(context) || ApiKeyStore.getCloudSttChain(context).isNotEmpty()

    /** 已配对+启用 → 校验 id/重解析后返回近端 PC provider(优先档,无速率限制);否则 null。 */
    private suspend fun companion(context: Context): PcCompanionSttProvider? =
        if (ApiKeyStore.isCompanionUsable(context))
            com.jetzhu.aac.companion.CompanionConnector.current(context)?.let { PcCompanionSttProvider(it) }
        else null

    /**
     * companion 优先调用:失败 → 作废验证缓存 → 按 id 重解析 → 重试一次(3b)。
     * 电脑答了但不是 2xx([CompanionHttpStatus],比如 503 没有引擎、429 忙),或者答了 200 却不是真的转写
     * ([PcNotRealTranscript],老版本电脑的占位引擎),不重解析:答的就是对的那台电脑,再问一遍也一样。
     * 返回 null = 未配对/未启用 companion(调用方落云端链);否则返回结果(成功或重试后仍失败)。
     */
    private suspend fun <T> companionFirst(
        context: Context,
        call: suspend (PcCompanionSttProvider) -> AacResult<T>,
    ): AacResult<T>? {
        val pc = companion(context) ?: return null
        when (val r = call(pc)) {
            is AacResult.Success -> { Logger.i(TAG, "companion 命中"); return r }
            is AacResult.Failure -> {
                if (pcAnswered(r)) {
                    Logger.w(TAG, "companion 答了 ${r.error.message},不重解析")
                    return r
                }
                Logger.w(TAG, "companion 失败,作废缓存按 id 重解析重试: ${r.error.message}")
                com.jetzhu.aac.companion.CompanionConnector.invalidate()
                val pc2 = companion(context) ?: return r   // 重解析失败 → 返回首次失败
                return when (val r2 = call(pc2)) {
                    is AacResult.Success -> { Logger.i(TAG, "companion 重解析后命中"); r2 }
                    is AacResult.Failure -> { Logger.w(TAG, "companion 重试仍失败: ${r2.error.message}"); r2 }
                }
            }
        }
    }

    /** 这次失败是电脑自己答的(不是 2xx,或者 200 但不是真的转写),不是连不上 */
    internal fun pcAnswered(f: AacResult.Failure): Boolean =
        f.error.cause is CompanionHttpStatus || f.error.cause is PcNotRealTranscript

    private fun rlKey(id: ApiKeyStore.CloudSttProviderId): String = when (id) {
        ApiKeyStore.CloudSttProviderId.GEMINI -> "gemini"
        ApiKeyStore.CloudSttProviderId.DASHSCOPE -> "dashscope"
    }

    private fun build(context: Context, id: ApiKeyStore.CloudSttProviderId): CloudSttProvider? = when (id) {
        // Gemini 复用第一刀已存的 Gemini key
        ApiKeyStore.CloudSttProviderId.GEMINI ->
            ApiKeyStore.getGeminiKey(context)?.let { GeminiAudioProvider(it) }
        ApiKeyStore.CloudSttProviderId.DASHSCOPE ->
            ApiKeyStore.getDashScopeKey(context)?.let { DashScopeAsrProvider(it) }
    }
}
