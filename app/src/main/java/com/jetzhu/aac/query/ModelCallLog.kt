package com.jetzhu.aac.query

import android.content.Context
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.ModelCallDao
import com.jetzhu.aac.data.ModelCallEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 这次调用是做什么的、发出去的是哪段时间的记录(COST-1)。
 * [fromMs] / [toMs] 为 null:发出去的不是用户的记录(连通测试),或者说不清是哪段(翻译单句只记"现在")。
 */
data class CallTag(val task: String, val fromMs: Long? = null, val toMs: Long? = null) {
    companion object {
        const val ASK = "ask"
        /** 对话那条线(打的和说的,CONV-10) */
        const val CONVERSE = "converse"
        const val NOTE = "note"
        const val DIGEST = "digest"
        const val TRANSLATE = "translate"
        const val TEST = "test"
        const val WARM = "warm"
        const val OTHER = "other"
        val UNTAGGED = CallTag(OTHER)

        /** 一组时间段合起来的范围;空的返回只有用途的标签 */
        fun covering(task: String, spans: Iterable<Pair<Long, Long>>): CallTag {
            var from = Long.MAX_VALUE
            var to = Long.MIN_VALUE
            for ((a, b) in spans) { from = minOf(from, a); to = maxOf(to, b) }
            return if (from > to) CallTag(task) else CallTag(task, from, to)
        }
    }
}

/**
 * 模型调用的记账(COST-1):每发一次(成功或失败)记一行,**只记长度和时间,不记内容**。
 * 写库在后台做,失败只记日志,不影响调用本身。
 */
object ModelCallLog {
    private const val TAG = "ModelCallLog"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var prunedThisRun = false

    fun record(
        context: Context, tag: CallTag, provider: ApiKeyStore.LlmProviderId, model: String?,
        sentChars: Int, replyChars: Int, ok: Boolean, startedAt: Long, elapsedMs: Long,
    ) {
        val app = context.applicationContext
        scope.launch {
            try {
                val dao = AacDatabase.get(app).modelCallDao()
                dao.insert(
                    ModelCallEntity(
                        atMs = startedAt, task = tag.task, provider = provider.name, model = model,
                        sentChars = sentChars, replyChars = replyChars,
                        dataFromMs = tag.fromMs, dataToMs = tag.toMs, ok = ok, elapsedMs = elapsedMs,
                    )
                )
                if (!prunedThisRun) {
                    prunedThisRun = true
                    dao.deleteBefore(startedAt - ModelCallDao.KEEP_DAYS * 86_400_000L)
                }
            } catch (e: Exception) {
                Logger.w(TAG, "记账失败: ${e.javaClass.simpleName}")
            }
        }
    }
}
