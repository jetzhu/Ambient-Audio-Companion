package com.jetzhu.aac.ask

import android.content.Context
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.query.CallTag
import com.jetzhu.aac.query.LlmRouter
import com.jetzhu.aac.query.ReplyLimits
import com.jetzhu.aac.records.RecordStore
import com.jetzhu.aac.sync.SyncRunner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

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

    /** 正在回答的问题和进度;null = 没在回答。[partial] = 回答已经出来的部分 */
    data class Running(val question: String, val progress: AskEngine.Progress, val partial: String = "", val spoken: Boolean = false)

    private val _running = MutableStateFlow<Running?>(null)
    val running: StateFlow<Running?> = _running.asStateFlow()

    /** 正在回答(或者刚答完)的那个问题的协程 */
    @Volatile private var job: Job? = null

    /** 一次提问的凭据([ask] 时带上):之后凭它停,停掉的只会是这一次,不会是它答完以后别人提的另一个问题 */
    class Ticket { @Volatile internal var job: Job? = null }

    /**
     * 停掉 [ticket] 的那个**说的**问题(对话那边:回答还在出的时候用户让 AAC 停下,或者对话结束了)。
     * 模型那边的调用一起停;已经出来的那部分作为一轮留在对话里,标着"已停下"([AskResult.stopped],见 [ThreadEngine.answer])。
     * 别的问题(打字的、「查记录再答」的)不动。返回停了没有。
     */
    fun stopSpoken(ticket: Ticket): Boolean {
        val j = ticket.job ?: return false
        // 已经答完了;或者已经叫停过、还在收尾(先按了「停」,对话又跟着结束了):不用再停
        if (j.isCompleted || j.isCancelled) return false
        Logger.i(TAG, "说的这一轮被停下,模型那边的调用一起停")
        j.cancel()
        return true
    }

    /**
     * 被 [stopSpoken] 停掉的那个问题还在收尾的话,等它收完(最多 [maxMs]):接着提新问题才不会被当成"正在回答别的问题"。
     * 平常几毫秒就收完;上限放到 5 秒是因为等不到的话用户接着说的那一轮就丢了(很卡的模拟器上收尾用过 1.8 秒)
     */
    suspend fun awaitStopped(maxMs: Long = 5_000) {
        val j = job ?: return
        if (j.isCancelled && !j.isCompleted) withTimeoutOrNull(maxMs) { j.join() }
    }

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
        return AskEngine(tools, model ?: TurnModel(app))
    }

    /** 对话页那条线用的引擎(CONV-10):模型每一轮自己定查不查记录 */
    suspend fun threadEngine(context: Context, model: ThreadModel? = null): ThreadEngine {
        val app = context.applicationContext
        val db = AacDatabase.get(app)
        val store = RecordStore.get(app)
        val tools = if (!SyncRunner.hasArchive(app)) AskTools(db, store)
            else HybridAskTools(db, store, PcRecords.get(app), db.syncDao().oldestUnconfirmedStart() ?: Long.MAX_VALUE)
        return ThreadEngine(tools, model ?: TurnModel(app))
    }

    /**
     * 一个问题里用的模型(CONV-9):第一次问模型时先试页面上选的、出字之前不行就按设置的顺序换;
     * 定下来之后,这个问题后面几次(调工具、再回答)都用它,不再换。
     */
    class TurnModel(private val app: Context) : AskModel, ThreadModel {
        var chosen: ApiKeyStore.LlmProviderId? = null
            private set
        var fallbackFrom: List<ApiKeyStore.LlmProviderId> = emptyList()
            private set

        override suspend fun ask(system: String, user: String, tag: CallTag): AacResult<String> = call(system, user, tag, null) {}

        override suspend fun ask(system: String, user: String, tag: CallTag, onDelta: (String) -> Unit): AacResult<String> =
            call(system, user, tag, null, onDelta)

        override suspend fun ask(system: String, user: String, tag: CallTag, reply: ReplyLimits.Call): AacResult<String> =
            call(system, user, tag, reply) {}

        override suspend fun ask(system: String, user: String, tag: CallTag, reply: ReplyLimits.Call, onDelta: (String) -> Unit): AacResult<String> =
            call(system, user, tag, reply, onDelta)

        /** @param reply 哪一路哪一档(自己的模型照它定 max_tokens、思考上限、等多久);null = 照旧 */
        private suspend fun call(system: String, user: String, tag: CallTag, reply: ReplyLimits.Call?, onDelta: (String) -> Unit): AacResult<String> {
            val c = chosen
            val r = if (c == null) LlmRouter.askPicked(app, system, user, AskModels.pick(app), AskModels.allowed(app), tag, reply = reply, onDelta = onDelta)
                else LlmRouter.askPicked(app, system, user, c, only = { it == c }, tag = tag, firstOutputMs = 0, reply = reply, onDelta = onDelta)
            return when (r) {
                is AacResult.Success -> {
                    if (c == null) { chosen = r.value.provider; fallbackFrom = r.value.fallbackFrom }
                    AacResult.Success(r.value.text)
                }
                is AacResult.Failure -> r
            }
        }
    }

    private var warmedAt = 0L

    /** 进问答页时叫醒选的(或者顺序里第一个)自己的模型;一分钟内只叫一次。 */
    fun warm(context: Context) {
        val app = context.applicationContext
        val id = AskModels.pick(app) ?: AskModels.choices(app).firstOrNull() ?: return
        val now = System.currentTimeMillis()
        if (!id.isOwnModel || now - warmedAt < 60_000) return
        warmedAt = now
        scope.launch { LlmRouter.warm(app, id) }
    }

    /**
     * 提一个问题(接在当前那条线后面)。已经在回答别的问题时不接。
     * @param spoken 说的(回答要念出来、要短)还是打的
     * @param forceLookup 一定先查记录(「查记录再答」)
     * @param onReset 说的一轮:之前经 [onProgress] 交出去的那部分回答作废了,后面的从头算([ThreadEngine.Reset])。
     *   takeBack = true:那不是给用户的回答,正在念的要停下、记下的也不算;false:只是后面的文字从头算。
     *   和 [onProgress] 在同一个协程里依次调
     * @param ticket 以后要能停掉这一次的话带上([stopSpoken])
     * @param onDone 回答完了(或者失败了)时调,给对话那边接着念、接着听
     */
    fun ask(
        context: Context, question: String, spoken: Boolean = false, forceLookup: Boolean = false,
        recordsAllowed: Boolean = true,
        ticket: Ticket? = null,
        onProgress: (tool: String?, partial: String) -> Unit = { _, _ -> },
        onReset: (takeBack: Boolean) -> Unit = {},
        onDone: (AskResult?) -> Unit = {},
    ): Boolean {
        val q = question.trim()
        if (q.isEmpty() || _running.value != null) return false
        val s = session
        _running.value = Running(q, AskEngine.Progress(0, null), spoken = spoken)
        // 这一次提问收尾了没有。进度是模型那边的线程交过来的:被停掉的那次调用可能在收尾以后还交来一两个字,
        // 那时再把"正在回答"写回去,后面的问题就都提不了了。所以写进度和收尾用同一把锁,收尾以后的不算
        val run = object { var over = false }
        val t0 = System.currentTimeMillis()
        // 收尾只做一次:协程正常跑完、被停下、还没跑起来就被停下,都走这里
        fun wrapUp(result: AskResult?) {
            val first = synchronized(run) {
                if (run.over) false else {
                    run.over = true
                    if (s === session) _turns.value = s.turns.toList()
                    _running.value = null
                    true
                }
            }
            if (first) try { onDone(result) } catch (e: Exception) { Logger.w(TAG, "回答完了的回调出错: ${e.javaClass.simpleName}") }
        }
        // 还没开始问模型就被停下了(协程还没跑起来,或者还在备引擎):问题照样作为"已停下"的一轮留在对话里,
        // 屏幕上看得到问了什么,追问时模型也知道
        fun stoppedEarly(): AskResult {
            val r = AskResult.stoppedBeforeAsking(q, spoken, System.currentTimeMillis() - t0)
            s.turns += r
            Logger.i(TAG, "回答被停下: 还没开始问模型")
            return r
        }
        val j = scope.launch {
            var result: AskResult? = null
            try {
                val app = context.applicationContext
                val model = TurnModel(app)
                val r = threadEngine(app, model).answer(s, q, spoken, forceLookup, recordsAllowed) { p ->
                    val live = synchronized(run) {
                        if (!run.over) _running.value = Running(q, AskEngine.Progress(p.step, p.tool), p.partial, spoken)
                        !run.over
                    }
                    if (live) try {
                        if (p.reset != null) onReset(p.reset == ThreadEngine.Reset.TAKE_BACK) else onProgress(p.tool, p.partial)
                    } catch (e: Exception) { Logger.w(TAG, "边出边给的回调出错: ${e.javaClass.simpleName}") }
                }
                val tagged = r.copy(
                    answeredBy = model.chosen?.let { AskModels.label(app, it) },
                    fallbackFrom = model.fallbackFrom.map { AskModels.label(app, it) },
                    generator = model.chosen?.let { com.jetzhu.aac.query.LlmRouter.describe(app, it) },
                    fallbackGenerator = model.fallbackFrom.firstOrNull()?.let { com.jetzhu.aac.query.LlmRouter.describe(app, it) },
                )
                // 答上了的,引擎已经放进对话里:换成带着"谁答的"的那一份;没答上的也放进来,好让人看见为什么
                val i = s.turns.indexOfLast { it === r }
                if (i >= 0) s.turns[i] = tagged else s.turns += tagged
                result = tagged
            } catch (e: CancellationException) {
                // 这个协程被停掉了,而引擎还没开始答(开始答以后被停,引擎自己返回"已停下"的那一轮,不走这里);
                // 协程还活着的话是里面某一步自己超时,和别的错一样
                if (isActive) Logger.e(TAG, "回答出错: ${e.javaClass.simpleName}") else result = stoppedEarly()
            } catch (e: Exception) {
                Logger.e(TAG, "回答出错: ${e.javaClass.simpleName}")
            } finally {
                wrapUp(result)
            }
        }
        job = j
        ticket?.job = j
        // 协程还没轮到跑就被停掉的话,上面那一段连 finally 都不会跑:不在这里收尾,"正在回答"就一直挂着,
        // 以后说的、打的问题都提不了(要重开 App 才好)
        j.invokeOnCompletion { if (!synchronized(run) { run.over }) wrapUp(stoppedEarly()) }
        return true
    }

    /** 当前这条线的 id(AAC 说的话记进记录时用,CONV-7);新对话、忘掉或抹掉、App 重启时换 */
    @Volatile var threadId: String = java.util.UUID.randomUUID().toString()
        private set

    /** 同一个问题,一定先查记录,重答一遍(没查记录的回答旁边的「查记录再答」) */
    fun askAgainWithLookup(context: Context, turn: AskResult): Boolean = ask(context, turn.question, turn.spoken, forceLookup = true)

    /** 开一个新对话(旧的问答和材料都扔掉)。正在回答时也可以:那个回答回来后不会出现在新对话里。 */
    fun reset() {
        session = AskSession()
        threadId = java.util.UUID.randomUUID().toString()
        _turns.value = emptyList()
    }

    /** 记录被忘掉 / 抹掉之后调用:对话里给过的材料可能已经不在了,整个对话一起扔掉。 */
    fun forgetAll() {
        reset()
        com.jetzhu.aac.audio.ClipPlayer.stop()
    }
}
