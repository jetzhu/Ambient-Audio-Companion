package com.jetzhu.aac.ask

import android.content.Context
import com.jetzhu.aac.R
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.query.ApiKeyStore.LlmProviderId
import com.jetzhu.aac.query.GeminiProvider
import com.jetzhu.aac.sync.SyncRunner

/**
 * 问答页顶上的模型选择(CONV-9):列什么、叫什么、哪些能用。打字和说话共用。
 * 远程开关(QA-3a)每次都重读:关着时云端的不列、也不会换到云端的。
 */
object AskModels {
    /** 这一档现在能不能用来回答(远程开关) */
    fun allowed(context: Context): (LlmProviderId) -> Boolean {
        val remoteOk = ApiKeyStore.isAskRemoteAllowed(context)
        val pcRemote = SyncRunner.pcModelRemote(context)
        val pcId = SyncRunner.computerId(context)
        return { id -> remoteOk || !ApiKeyStore.countsAsRemote(context, id, pcRemote, pcId) }
    }

    /** 选择里列的:配好了、启用了、远程开关允许的,按设置里的顺序 */
    fun choices(context: Context): List<LlmProviderId> = ApiKeyStore.getLlmChain(context).filter(allowed(context))

    /** 选的那一个;没选、或者它现在不能用了,为 null(=「无」,跟设置里的顺序) */
    fun pick(context: Context): LlmProviderId? = ApiKeyStore.getAskPick(context)?.takeIf { it in choices(context) }

    /** 选了、但现在不能用(被停用、删了、远程开关关了):页面上要写明 */
    fun pickUnavailable(context: Context): LlmProviderId? =
        ApiKeyStore.getAskPick(context)?.takeIf { it !in choices(context) }

    /** 给人看的名字:"我的电脑 · 模型名"、"Claude · 模型名" */
    fun label(context: Context, id: LlmProviderId): String = when (id) {
        LlmProviderId.LOCAL, LlmProviderId.LOCAL_2 -> {
            val cfg = ApiKeyStore.getLocalLlm(context, id)
            val viaPc = com.jetzhu.aac.link.LinkCode.parse(cfg?.linkCode)?.let { it.computerId != null && it.computerId == SyncRunner.computerId(context) } == true
            val who = when {
                viaPc -> context.getString(R.string.ask_model_pc)
                id == LlmProviderId.LOCAL -> context.getString(R.string.llm_local)
                else -> context.getString(R.string.llm_local_2)
            }
            listOfNotNull(who, cfg?.model?.takeIf { it.isNotBlank() }).joinToString(" · ")
        }
        LlmProviderId.CLAUDE -> "Claude · " + ApiKeyStore.getModel(context)
        LlmProviderId.GEMINI -> "Gemini · " + GeminiProvider.DEFAULT_MODEL
        LlmProviderId.OPENROUTER -> "OpenRouter · " + ApiKeyStore.getOpenRouterModel(context)
    }
}
