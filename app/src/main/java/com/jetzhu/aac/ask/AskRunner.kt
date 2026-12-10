package com.jetzhu.aac.ask

import android.content.Context
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.query.LlmRouter
import com.jetzhu.aac.records.RecordStore
import com.jetzhu.aac.sync.SyncRunner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * 问答的 Android 接线:当前对话、正在回答的状态。放在界面外面,切到别的页面再回来,对话和进行中的回答都还在。
 * 对话只在内存里,App 进程结束就没了(问答不存档,QA-4b)。
 */
object AskRunner {
    private const val TAG = "AskRunner"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var session = AskSession()

    private val _turns = MutableStateFlow<List<AskResult>>(emptyList())
    val turns: StateFlow<List<AskResult>> = _turns.asStateFlow()

    /** 正在回答的问题和进度;null = 没在回答 */
    data class Running(val question: String, val progress: AskEngine.Progress)

    private val _running = MutableStateFlow<Running?>(null)
    val running: StateFlow<Running?> = _running.asStateFlow()

    /**
     * 回答一个问题用的引擎。同步过一台电脑的,先问电脑、再问自己([HybridAskTools],QA-9);没有电脑就只查手机。
     * 分界线每个问题重新算(这期间可能刚同步过)。
     */
    suspend fun engine(context: Context, model: AskModel? = null): AskEngine {
        val app = context.applicationContext
        val db = AacDatabase.get(app)
        val store = RecordStore.get(app)
        val tools = if (!SyncRunner.hasArchive(app)) AskTools(db, store)
            else HybridAskTools(db, store, PcRecords.get(app), db.syncDao().oldestUnconfirmedStart() ?: Long.MAX_VALUE)
        return AskEngine(tools, model ?: AskModel { s, u, tag -> LlmRouter.ask(app, s, u, bulk = false, tag = tag) })
    }

    /** 提一个问题(接在当前对话后面)。已经在回答别的问题时不接。 */
    fun ask(context: Context, question: String): Boolean {
        val q = question.trim()
        if (q.isEmpty() || _running.value != null) return false
        val s = session
        _running.value = Running(q, AskEngine.Progress(0, "search"))
        scope.launch {
            try {
                engine(context).ask(s, q) { p -> _running.value = Running(q, p) }
            } catch (e: Exception) {
                Logger.e(TAG, "回答出错: ${e.javaClass.simpleName}")
            } finally {
                if (s === session) _turns.value = s.turns.toList()
                _running.value = null
            }
        }
        return true
    }

    /** 开一个新对话(旧的问答和材料都扔掉)。正在回答时也可以:那个回答回来后不会出现在新对话里。 */
    fun reset() {
        session = AskSession()
        _turns.value = emptyList()
    }

    /** 记录被忘掉 / 抹掉之后调用:对话里给过的材料可能已经不在了,整个对话一起扔掉。 */
    fun forgetAll() {
        reset()
        com.jetzhu.aac.audio.ClipPlayer.stop()
    }
}
