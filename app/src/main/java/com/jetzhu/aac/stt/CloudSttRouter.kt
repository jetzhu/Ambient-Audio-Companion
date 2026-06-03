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

    suspend fun transcribe(
        context: Context,
        wav: ByteArray,
        languageHint: String = "auto",
    ): AacResult<String> {
        val chain = ApiKeyStore.getCloudSttChain(context)
        if (chain.isEmpty()) {
            return AacResult.Failure(
                AacError.Unknown("未配置可用的云端 STT(请在设置里填 key 并启用至少一档)")
            )
        }
        var lastFailure: AacResult.Failure? = null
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
                    return r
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
        val chain = ApiKeyStore.getCloudSttChain(context)
        if (chain.isEmpty()) {
            return AacResult.Failure(AacError.Unknown("未配置可用的云端 STT"))
        }
        var lastFailure: AacResult.Failure? = null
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

    /** 是否至少有一档可用(有 key + 启用)。 */
    fun hasAnyProvider(context: Context): Boolean = ApiKeyStore.getCloudSttChain(context).isNotEmpty()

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
