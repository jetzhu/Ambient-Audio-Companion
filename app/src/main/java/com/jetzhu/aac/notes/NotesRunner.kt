package com.jetzhu.aac.notes

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.query.LlmRouter
import com.jetzhu.aac.records.DayClock
import com.jetzhu.aac.records.MetaKeys
import com.jetzhu.aac.records.RecordStore
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/**
 * 把设置、模型兜底链和 [NoteGenerator] 接起来:用哪几档模型、什么时候跑、一次跑多少。
 * 规则本身在 NoteGenerator(那边有单元测试);这里只有接线。
 *
 * 什么时候跑(NOTE-10,和高质量重转用同一个"触发时机"设置):
 * - 尽快:录音服务每 30 秒问一次 [maybeRun],有该写的段就写(这里自己限频)。
 * - 省电:只在充电 + 不计费的 Wi-Fi 下自动写。
 * - 手动:不自动写,只在笔记页点「现在写」时写([runDay])。
 * 写笔记是一次网络调用,手机上几乎不费电;不在录音时做重活这一条(ADR-013)不受影响。
 */
object NotesRunner {
    private const val TAG = "Notes"

    /** 自动跑最少隔多久看一次 */
    const val AUTO_INTERVAL_MS = 5 * 60_000L

    /** 上一轮因为模型连不上之类的原因停下之后,隔多久再自动试 */
    const val AUTO_RETRY_AFTER_FAILURE_MS = 20 * 60_000L

    /** 自动跑一轮最多写几段(一段 = 问一次模型) */
    const val AUTO_SECTIONS_PER_PASS = 12

    /** 自动跑照看最近几天(今天、昨天、前天):更早的要在笔记页里手动写 */
    const val AUTO_DAYS = 3

    /** 忘掉一段之后要重新看一遍的那些天(可能很早),自动跑一轮最多带上几天 */
    const val AUTO_REDO_DAYS = 7

    /** 一天最多自动问多少次模型。正常一天几十次;这是防失控的上限,到了就等明天(手动不受限) */
    const val MAX_AUTO_CALLS_PER_DAY = 300

    /** 为什么现在写不了笔记。 */
    enum class Blocker {
        NONE,

        /** 一档能用的模型都没配 */
        NO_MODEL,

        /** 配的都是云端模型,而「允许云端模型写笔记」关着 */
        REMOTE_OFF,
    }

    private val busy = Mutex()
    private val _running = MutableStateFlow(false)

    /** 是不是正在写(自动或手动)。笔记页据此显示进度。 */
    val running: StateFlow<Boolean> = _running

    /** 「现在写」的进度:写到第几段、一共几段。没在手动写时为 null。 */
    data class Progress(val dayKey: String, val done: Int, val total: Int)

    private val _progress = MutableStateFlow<Progress?>(null)
    val progress: StateFlow<Progress?> = _progress

    /** 「现在写」在这里跑,不跟着界面走:切到别的页、锁屏,这一轮照样写完 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 自动跑最早什么时候可以再跑 */
    @Volatile
    private var nextAutoAt = 0L

    /** 可以用来写笔记的那几档,按兜底顺序。「允许云端模型写笔记」关着时只有自己的模型(NOTE-13)。 */
    fun chain(context: Context): List<ApiKeyStore.LlmProviderId> =
        allowed(ApiKeyStore.getLlmChain(context), ApiKeyStore.isNotesRemoteAllowed(context))

    fun blocker(context: Context): Blocker =
        blockerOf(ApiKeyStore.getLlmChain(context), ApiKeyStore.isNotesRemoteAllowed(context))

    /** [configured] 里哪几档可以拿来写笔记。和读设置分开,便于测试。 */
    internal fun allowed(configured: List<ApiKeyStore.LlmProviderId>, remoteAllowed: Boolean): List<ApiKeyStore.LlmProviderId> =
        configured.filter { it.isOwnModel || remoteAllowed }

    internal fun blockerOf(configured: List<ApiKeyStore.LlmProviderId>, remoteAllowed: Boolean): Blocker = when {
        configured.isEmpty() -> Blocker.NO_MODEL
        allowed(configured, remoteAllowed).isEmpty() -> Blocker.REMOTE_OFF
        else -> Blocker.NONE
    }

    /**
     * @param interactive 用户正看着(手动点的):模型调用按交互对待(不给交互预留额度让路;必要时可以请 Tailscale 连接)
     */
    fun generator(context: Context, interactive: Boolean): NoteGenerator {
        val app = context.applicationContext
        return NoteGenerator(
            db = AacDatabase.get(app),
            store = RecordStore.get(app),
            ask = { system, user, tag ->
                // 每次调用都重读设置:写到一半用户关了开关,下一段就不再发出去
                val allowed = chain(app)
                when (val r = LlmRouter.askDetailed(app, system, user, bulk = !interactive, only = { it in allowed }, tag = tag, forNotes = true)) {
                    is AacResult.Success -> AacResult.Success(LlmAnswer(r.value.text, LlmRouter.describe(app, r.value.provider)))
                    is AacResult.Failure -> r
                }
            },
            repassConfigured = { ApiKeyStore.getOfflineSttModel(app) != ApiKeyStore.OfflineSttModel.NONE },
            // 「我的电脑」替这个人写笔记时,电脑已经有转写的那段时间留给电脑(NOTE-12)
            leaveToPc = { com.jetzhu.aac.sync.SyncRunner.pcNotesUntil(app) },
        )
    }

    /**
     * 自动写:录音服务定时 / 接上电源 / 亮屏时调用,笔记页打开时也调一次。自己看触发时机、自己限频,重复调用无害。
     * @return 这次真的跑了才有报告
     */
    suspend fun maybeRun(context: Context, charging: Boolean, unmeteredWifi: Boolean, reason: String): List<DayReport>? {
        val app = context.applicationContext
        // 没同意过当前版本的告知内容(升级后还没重新确认)就不把转写发出去
        if (!ApiKeyStore.hasConsented(app)) return null
        when (ApiKeyStore.getRepassTrigger(app)) {
            ApiKeyStore.RepassTrigger.MANUAL -> return null
            ApiKeyStore.RepassTrigger.WIFI_CHARGING -> if (!(charging && unmeteredWifi)) return null
            ApiKeyStore.RepassTrigger.ASAP -> Unit
        }
        val now = System.currentTimeMillis()
        if (now < nextAutoAt) return null
        if (blocker(app) != Blocker.NONE) return null
        val today = DayClock.dayKey(now, ZoneId.systemDefault())
        var budget = minOf(AUTO_SECTIONS_PER_PASS, MAX_AUTO_CALLS_PER_DAY - ApiKeyStore.getNotesCalls(app, today))
        if (budget <= 0) return null
        if (!busy.tryLock()) return null
        _running.value = true
        return try {
            nextAutoAt = now + AUTO_INTERVAL_MS
            withContext(Dispatchers.IO) {
                val gen = generator(app, interactive = false)
                val reports = ArrayList<DayReport>()
                // 最近几天,加上忘掉一段之后记下要重新看一遍的那些天(FGT-1:那几天剩下的转写要重新切段、重写)
                val recent = (0 until AUTO_DAYS).map { DayClock.shift(today, -it.toLong()) }
                val redo = AacDatabase.get(app).searchDao().listMetaNames(MetaKeys.DAY_REDO_PREFIX, AUTO_REDO_DAYS + AUTO_DAYS)
                    .map { it.removePrefix(MetaKeys.DAY_REDO_PREFIX) }
                    .filter { DayClock.isValid(it) && it !in recent }
                    .take(AUTO_REDO_DAYS)
                for (day in recent + redo) {
                    val report = gen.run(day, limit = budget, digest = DigestMode.IF_DUE)
                    reports += report
                    ApiKeyStore.addNotesCalls(app, today, report.calls)
                    budget -= report.calls
                    // 模型连不上:别的天也不用试了
                    if (report.stoppedBy != null || budget <= 0) break
                }
                if (reports.any { it.calls > 0 }) Logger.i(TAG, "自动写笔记($reason): 问了 ${reports.sumOf { it.calls }} 次模型")
                if (reports.any { it.stoppedBy != null }) nextAutoAt = System.currentTimeMillis() + AUTO_RETRY_AFTER_FAILURE_MS
                reports
            }
        } catch (e: Throwable) {
            Logger.w(TAG, "自动写笔记失败($reason)", e)
            null
        } finally {
            _running.value = false
            busy.unlock()
        }
    }

    /** 同上,充电和 Wi-Fi 的状态自己看(界面上调用时用)。 */
    suspend fun maybeRun(context: Context, reason: String): List<DayReport>? {
        val app = context.applicationContext
        val charging = (app.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager)?.isCharging == true
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        val wifi = caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        return maybeRun(app, charging, wifi, reason)
    }

    /**
     * 笔记页点「现在写」:马上返回,在后台写([runDay]),进度看 [progress]。
     * @return 写完后的报告;正在跑别的一轮时是 null
     */
    fun startDay(context: Context, dayKey: String): Deferred<DayReport?> {
        val app = context.applicationContext
        return scope.async {
            try {
                runDay(app, dayKey) { done, total -> _progress.value = Progress(dayKey, done, total) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Logger.w(TAG, "写笔记失败", e)
                null
            } finally {
                _progress.value = null
            }
        }
    }

    /**
     * 用户在笔记页点「现在写」:写这一天的笔记和日摘要。不看触发时机、不限频、上次失败的段马上重试。
     * @return 正在跑别的一轮时返回 null(等它跑完)
     */
    suspend fun runDay(context: Context, dayKey: String, onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }): DayReport? {
        val app = context.applicationContext
        if (!busy.tryLock()) return null
        _running.value = true
        return try {
            withContext(Dispatchers.IO) {
                val report = generator(app, interactive = true)
                    .run(dayKey, digest = DigestMode.FORCE, manual = true, onProgress = onProgress)
                ApiKeyStore.addNotesCalls(app, DayClock.dayKey(System.currentTimeMillis(), ZoneId.systemDefault()), report.calls)
                report
            }
        } finally {
            _running.value = false
            busy.unlock()
        }
    }

    /** 看一眼这一天(不问模型)。 */
    suspend fun plan(context: Context, dayKey: String): DayPlan = withContext(Dispatchers.IO) {
        generator(context, interactive = true).plan(dayKey)
    }
}
