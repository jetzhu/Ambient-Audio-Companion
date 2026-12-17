package com.jetzhu.aac.stt

import android.content.Context
import android.os.StatFs
import android.telephony.TelephonyManager
import com.jetzhu.aac.R
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.HybridTls
import com.jetzhu.aac.stt.download.DownloadQueue
import com.jetzhu.aac.stt.download.FailWhy
import com.jetzhu.aac.stt.download.FailoverDownloader
import com.jetzhu.aac.stt.download.ModelCatalog
import com.jetzhu.aac.stt.download.ModelDownloadJob
import com.jetzhu.aac.stt.download.ModelFetcher
import com.jetzhu.aac.stt.download.ModelSpec
import com.jetzhu.aac.stt.download.OkRangeHttp
import com.jetzhu.aac.stt.download.PrefsWinnerMemory
import com.jetzhu.aac.stt.download.ReadyCheck
import com.jetzhu.aac.stt.download.Region
import com.jetzhu.aac.stt.download.Source
import com.jetzhu.aac.stt.download.SourceRow
import com.jetzhu.aac.stt.download.SwitchWhy
import com.jetzhu.aac.stt.download.Tried
import com.jetzhu.aac.stt.download.VerifiedLog
import com.jetzhu.aac.stt.download.FileVerifier
import com.jetzhu.aac.stt.download.hostOf
import com.jetzhu.aac.sync.NetKind
import com.jetzhu.aac.sync.SyncPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import java.io.File
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 端侧模型下载 — 让朋友 sideload 装完即用,不用 adb push(docs/model-download-design.md)。
 *
 * 每个模型有几个下载地址(ModelScope、hf-mirror、Hugging Face、AAC 的 GitHub、k2-fsa 的 GitHub,见 [ModelCatalog]):
 * 开始前花不到 5 秒同时测一次速,按"估计下完要多久"排队;下的过程中出错、卡住、太慢就自动换下一个,用 Range 接着下;
 * 每个文件下完都按 sha256 + 字节数校验。几个模型排一个队(sherpa 先,标点其次,Qwen 最后)。
 * 自动下载(userInitiated = false)只在不按流量计费的网络上;失败了排一个系统任务([ModelDownloadJob])过一会儿再试。
 *
 * 下到 externalFilesDir/models/<dir>/(跟 adb push 同一位置,Provider 无需改)。
 * 公开的函数名和三个 StateFlow 和以前一样;[sherpa] 变成 [Status.Ready] 只在 4 个文件都校验通过、改好名以后。
 */
object ModelDownloader {
    private const val TAG = "ModelDownloader"
    private const val PREFS = "model_dl"

    sealed class Status {
        object Ready : Status()                  // 文件齐了(字节数都对)
        object Pending : Status()                // 还没开始
        object WaitingWifi : Status()            // 计费网络,等 Wi-Fi(或手动触发)
        object Queued : Status()                 // 排队中:等更要紧的模型下完
        object Probing : Status()                // 正在比较几个下载地址的速度
        data class Downloading(
            val pct: Int,
            /** 来源的名字(ModelScope、hf-mirror…) */
            val source: String,
            /** 最近 10 秒的速度 */
            val bps: Long = 0,
            val doneBytes: Long = 0,
            val totalBytes: Long = 0,
            val switches: Int = 0,
            val lastSwitch: SwitchWhy? = null,
            val lastSwitchFrom: String? = null,
        ) : Status()
        object Extracting : Status()
        object Verifying : Status()              // 校验文件中
        /** [needBytes]:空间不够时还差多少(其余情况 0) */
        data class Failed(val why: FailWhy, val tried: List<Tried> = emptyList(), val needBytes: Long = 0) : Status()
    }

    private class Model(val spec: ModelSpec, val priority: Int) {
        val state = MutableStateFlow<Status>(Status.Pending)
        val mutex = Mutex()
        /** 设置页"下载地址 ▸"展开后每个来源一行 */
        val rows = MutableStateFlow<List<SourceRow>>(emptyList())
        /** 正在用的来源 id */
        val inUse = MutableStateFlow<String?>(null)
        /** 刚下完的这次来自哪个来源(只在这个进程里显示) */
        val readyFrom = MutableStateFlow<String?>(null)
        val migrated = AtomicBoolean(false)
    }

    private val sherpaModel = Model(ModelCatalog.SHERPA, 0)
    private val punctModel = Model(ModelCatalog.PUNCT, 1)
    private val qwenModel = Model(ModelCatalog.QWEN, 2)
    private val models = listOf(sherpaModel, punctModel, qwenModel)

    val sherpa: StateFlow<Status> = sherpaModel.state
    val punct: StateFlow<Status> = punctModel.state
    val qwen: StateFlow<Status> = qwenModel.state

    private val queue = DownloadQueue()
    private val bg = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val http by lazy {
        // 连接 / 读超时每次请求自己设(OkRangeHttp)
        OkRangeHttp(HybridTls.on(OkHttpClient.Builder()).build())
    }

    private fun model(id: String): Model = models.first { it.spec.id == id }

    fun rowsOf(modelId: String): StateFlow<List<SourceRow>> = model(modelId).rows
    fun inUseOf(modelId: String): StateFlow<String?> = model(modelId).inUse
    fun readyFromOf(modelId: String): StateFlow<String?> = model(modelId).readyFrom

    // ---------------- 目录和"就位" ----------------

    private fun modelsDir(context: Context): File =
        context.getExternalFilesDir("models") ?: File(context.filesDir, "models")

    private fun dirOf(context: Context, spec: ModelSpec): File =
        spec.dirName?.let { File(modelsDir(context), it) } ?: modelsDir(context)

    private fun workDir(context: Context) = File(modelsDir(context), ".dl")

    private fun isReady(context: Context, m: Model) = ReadyCheck.isReady(dirOf(context, m.spec), m.spec.files)

    fun sherpaDir(context: Context): File = dirOf(context, ModelCatalog.SHERPA)
    fun punctDir(context: Context): File = dirOf(context, ModelCatalog.PUNCT)

    /** 每个文件在、而且字节数正好对(半截文件不算)。只 stat,随时能调。 */
    fun isSherpaReady(context: Context): Boolean = isReady(context, sherpaModel)
    fun isPunctReady(context: Context): Boolean = isReady(context, punctModel)
    fun isQwenReady(context: Context): Boolean = isReady(context, qwenModel)

    /** 标点模型 model.onnx 绝对路径;未就位返回 null。 */
    fun punctModelFile(context: Context): String? =
        if (isPunctReady(context)) File(punctDir(context), "model.onnx").absolutePath else null

    /** UI 打开时刷新状态:文件已在但状态还停在 Pending 的情况(如 Qwen 之前手动 push 过)。 */
    fun refreshStatus(context: Context) {
        for (m in models) {
            val s = m.state.value
            val busy = s is Status.Downloading || s is Status.Extracting || s is Status.Verifying || s is Status.Probing || s is Status.Queued
            if (busy) continue
            val ready = isReady(context, m)
            if (ready && s !is Status.Ready) m.state.value = Status.Ready
            if (!ready && s is Status.Ready) m.state.value = Status.Pending
        }
    }

    // ---------------- 下载 ----------------

    /**
     * 确保 sherpa 模型就位。已就位→true。
     * @param userInitiated true=Settings 手动点(不限网络);false=自动(只在不计费的网络上)
     */
    suspend fun ensureSherpa(context: Context, userInitiated: Boolean = false): Boolean =
        ensure(context, sherpaModel, userInitiated)

    /** 标点模型(句子级断句) */
    suspend fun ensurePunct(context: Context, userInitiated: Boolean = true): Boolean =
        ensure(context, punctModel, userInitiated)

    /** Qwen 是 opt-in:只在用户手动点时下(1.35GB,不限网络由用户决定)。 */
    suspend fun ensureQwen(context: Context): Boolean = ensure(context, qwenModel, userInitiated = true)

    /**
     * 下载被取消(离开设置页、系统停了下载任务)以后该显示什么:不能停在"下载中 / 排队中"——
     * 那几个状态下设置页不给按钮,刷新也跳过它们,会一直挂到 App 重启。
     */
    internal fun statusAfterStop(ready: Boolean, unmetered: Boolean, userInitiated: Boolean): Status = when {
        ready -> Status.Ready
        !userInitiated && !unmetered -> Status.WaitingWifi
        else -> Status.Pending
    }

    private suspend fun ensure(context: Context, m: Model, userInitiated: Boolean): Boolean {
        val app = context.applicationContext
        // 拿到了这个模型的锁才算"这次在管它的状态":在锁外面等着时被取消,状态归正在下的那一个管,不去改
        var owned = false
        try {
            return ensureLocked(app, m, userInitiated) { owned = true }
        } catch (e: CancellationException) {
            if (owned) {
                m.inUse.value = null
                m.state.value = statusAfterStop(isReady(app, m), SyncPolicy.current(app) == NetKind.UNMETERED, userInitiated)
                Logger.i(TAG, "${m.spec.id}: 下载被停下了(.part 留着,下次接着)")
            }
            throw e
        } catch (e: Exception) {
            // 不该到这里(下载器自己把网络错都折成了结果);到了也要落在"失败"上,给重试按钮,并且不能把进程弄崩
            Logger.w(TAG, "${m.spec.id}: 下载出错 ${e.javaClass.simpleName}")
            if (owned) {
                m.inUse.value = null
                m.state.value = Status.Failed(FailWhy.ALL_SOURCES)
                if (!userInitiated && m.spec.id != "qwen") ModelDownloadJob.scheduleRetry(app)
            }
            return false
        }
    }

    private suspend fun ensureLocked(app: Context, m: Model, userInitiated: Boolean, onLocked: () -> Unit): Boolean =
        m.mutex.withLock {
            onLocked()
            if (isReady(app, m)) {
                m.state.value = Status.Ready
                verifyOldInstall(app, m)
                return@withLock true
            }
            while (true) {
                if (!userInitiated && SyncPolicy.current(app) != NetKind.UNMETERED) {
                    Logger.i(TAG, "${m.spec.id}: 不是不计费的网络,不自动下,等 Wi-Fi 或手动触发")
                    m.state.value = Status.WaitingWifi
                    if (m.spec.id != "qwen") ModelDownloadJob.scheduleWhenUnmetered(app)
                    return@withLock false
                }
                var yielded = false
                val r = queue.withTurn(m.priority, { m.state.value = Status.Queued }) { ticket ->
                    if (isReady(app, m)) return@withTurn ModelFetcher.Result.Done(emptyMap())
                    val res = fetchOnce(app, m, userInitiated) { ticket.yieldRequested }
                    yielded = ticket.yieldRequested
                    res
                }
                m.inUse.value = null
                when (r) {
                    is ModelFetcher.Result.Done -> {
                        m.state.value = Status.Ready
                        m.readyFrom.value = r.bySource.maxByOrNull { it.value }?.key
                        if (m.spec.id != "qwen") ModelDownloadJob.resetBackoff(app)
                        return@withLock true
                    }
                    is ModelFetcher.Result.Failed -> {
                        m.state.value = Status.Failed(r.why, r.tried, r.needBytes)
                        if (!userInitiated && r.why != FailWhy.NO_SPACE) ModelDownloadJob.scheduleRetry(app)
                        return@withLock false
                    }
                    is ModelFetcher.Result.Paused -> {
                        if (yielded) {
                            Logger.i(TAG, "${m.spec.id}: 让更要紧的模型先下,.part 留着,排队等")
                            continue
                        }
                        m.state.value = Status.WaitingWifi
                        ModelDownloadJob.scheduleWhenUnmetered(app)
                        return@withLock false
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            false
        }

    private suspend fun fetchOnce(app: Context, m: Model, userInitiated: Boolean, yieldAsked: () -> Boolean): ModelFetcher.Result {
        val kind = SyncPolicy.current(app)
        val env = ModelFetcher.Env(
            net = if (kind == NetKind.UNMETERED) "UNMETERED" else "METERED",
            metered = kind != NetKind.UNMETERED,
            region = region(app),
            custom = customSourceFor(app, m.spec),
        )
        val dir = dirOf(app, m.spec)
        val events = object : ModelFetcher.Events {
            override fun onProbing() { m.state.value = Status.Probing }
            override fun onRanked(rows: List<SourceRow>) { m.rows.value = rows }
            override fun hasSpace(needBytes: Long): Boolean {
                val free = try {
                    modelsDir(app).mkdirs()
                    StatFs(modelsDir(app).path).availableBytes
                } catch (_: Exception) {
                    Long.MAX_VALUE
                }
                if (free < needBytes) Logger.w(TAG, "${m.spec.id}: 空间不够,要 ${needBytes / 1_000_000}MB,剩 ${free / 1_000_000}MB")
                return free >= needBytes
            }
            override fun onProgress(p: FailoverDownloader.Progress) {
                m.inUse.value = p.source.id
                m.state.value = Status.Downloading(
                    pct = if (p.totalBytes > 0) (p.doneBytes * 100 / p.totalBytes).toInt().coerceIn(0, 100) else 0,
                    source = p.source.label, bps = p.bps, doneBytes = p.doneBytes, totalBytes = p.totalBytes,
                    switches = p.switches, lastSwitch = p.lastSwitch, lastSwitchFrom = p.lastSwitchFrom,
                )
            }
            override fun onPhase(phase: FailoverDownloader.Phase) {
                when (phase) {
                    FailoverDownloader.Phase.VERIFYING -> m.state.value = Status.Verifying
                    FailoverDownloader.Phase.EXTRACTING -> m.state.value = Status.Extracting
                    FailoverDownloader.Phase.DOWNLOADING -> Unit
                }
            }
            override fun shouldPause(): Boolean {
                if (yieldAsked()) return true
                // 自动下的:网络从不计费变成计费(或断了)就停,等 Wi-Fi
                return !userInitiated && SyncPolicy.current(app) != NetKind.UNMETERED
            }
        }
        val fetcher = ModelFetcher(http, PrefsWinnerMemory(app), log = { Logger.i(TAG, it) })
        return fetcher.fetch(m.spec, dir, workDir(app), env, events)
    }

    /** 这次还没测过速时设置页显示的行:按清单,带上记忆里这种网络上的速度和"上次用的" */
    fun memoryRows(context: Context, modelId: String): List<SourceRow> {
        val app = context.applicationContext
        val m = model(modelId)
        val net = if (SyncPolicy.current(app) == NetKind.UNMETERED) "UNMETERED" else "METERED"
        val mem = PrefsWinnerMemory(app).load(net)
        val winner = com.jetzhu.aac.stt.download.SourceRanker.lastWinner(mem)
        val sources = listOfNotNull(customSourceFor(app, m.spec)) +
            com.jetzhu.aac.stt.download.SourceRanker.defaultOrder(m.spec, m.spec.sources, region(app))
        return sources.map {
            SourceRow(
                it.id, it.label, com.jetzhu.aac.stt.download.RowState.UNTESTED, null,
                mem[it.probeGroup]?.bps?.takeIf { b -> b > 0 }, winner != null && it.probeGroup == winner,
            )
        }
    }

    /** 只测速、只写日志、不下载(调试动作 model_dl_probe) */
    fun probeOnly(context: Context, modelId: String): List<SourceRow> {
        val app = context.applicationContext
        val m = model(modelId)
        val kind = SyncPolicy.current(app)
        val env = ModelFetcher.Env(
            if (kind == NetKind.UNMETERED) "UNMETERED" else "METERED", kind != NetKind.UNMETERED, region(app), customSourceFor(app, m.spec),
        )
        Logger.i(TAG, "只测速 ${m.spec.id}:网络 $kind,地区 ${env.region}")
        val rows = ModelFetcher(http, PrefsWinnerMemory(app), log = { Logger.i(TAG, it) })
            .probeOnly(m.spec, dirOf(app, m.spec), workDir(app), env)
        m.rows.value = rows
        return rows
    }

    /**
     * 老安装(没有 .verified.json 的)第一次:字节数对的在后台算一次 sha256 补写记录;对不上的挪成 .part
     * (不直接删,也不在这里重下:正在录音时不能把用着的模型抽掉;rename 不影响已经打开的文件),之后按"没下"处理。
     */
    private fun verifyOldInstall(app: Context, m: Model) {
        if (!m.migrated.compareAndSet(false, true)) return
        val dir = dirOf(app, m.spec)
        val log = VerifiedLog(dir)
        val todo = m.spec.files.filter { !log.isVerified(File(dir, it.name), it) }
        if (todo.isEmpty()) return
        bg.launch {
            m.mutex.withLock {
                var bad = 0
                for (mf in todo) {
                    val f = File(dir, mf.name)
                    val t0 = System.nanoTime()
                    // 读文件出错不能漏出去(bg 没有异常处理,漏出去进程就崩了):这次先不判,下次再算
                    val ok = try { FileVerifier.matches(f, mf) } catch (e: Exception) {
                        Logger.w(TAG, "补校验 ${m.spec.id}/${mf.name} 读不了: ${e.javaClass.simpleName}")
                        m.migrated.set(false)
                        continue
                    }
                    if (ok) {
                        log.put(mf, f)
                        Logger.i(TAG, "补校验通过 ${m.spec.id}/${mf.name} ${mf.size}B 用时 ${(System.nanoTime() - t0) / 1_000_000}ms")
                    } else {
                        bad++
                        Logger.w(TAG, "补校验不对 ${m.spec.id}/${mf.name},挪成 .part,下次重下这一个")
                        ReadyCheck.partMeta(dir, mf.name).delete()
                        f.renameTo(ReadyCheck.partFile(dir, mf.name))
                    }
                }
                if (bad > 0) {
                    m.state.value = Status.Pending
                    if (m.spec.id != "qwen") ModelDownloadJob.scheduleWhenUnmetered(app)
                }
            }
        }
    }

    // ---------------- 自定义地址(设计第 11 节)----------------

    fun customUrl(context: Context, modelId: String): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("custom_$modelId", "") ?: ""

    /** 存下来(空 = 清掉);返回解析结果给界面提示(只支持 https 等) */
    fun setCustomUrl(context: Context, modelId: String, url: String): ModelCatalog.Custom? {
        val parsed = ModelCatalog.customSource(model(modelId).spec, url)
        val ok = parsed == null || parsed is ModelCatalog.Custom.Ok
        if (ok) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("custom_$modelId", url.trim()).apply()
            Logger.i(TAG, "自定义下载地址 $modelId: ${if (url.isBlank()) "清掉" else "设为 ${hostOf(url.trim())} 上的地址"}")
        }
        return parsed
    }

    private fun customSourceFor(context: Context, spec: ModelSpec): Source? {
        val c = ModelCatalog.customSource(spec, customUrl(context, spec.id)) as? ModelCatalog.Custom.Ok ?: return null
        val label = context.getString(R.string.dl_src_custom)
        return when (val s = c.source) {
            is Source.PerFile -> s.copy(label = label)
            is Source.Archive -> s.copy(label = label)
        }
    }

    // ---------------- 地区(只影响没测速时的默认顺序)----------------

    private val CN_ZONES = setOf("Asia/Shanghai", "Asia/Urumqi", "Asia/Chongqing", "Asia/Harbin")

    private fun region(context: Context): Region {
        val tm = context.getSystemService(TelephonyManager::class.java)
        val iso = listOf(
            runCatching { tm?.networkCountryIso }.getOrNull(),
            runCatching { tm?.simCountryIso }.getOrNull(),
        )
        if (iso.any { it.equals("cn", ignoreCase = true) }) return Region.CN
        return if (TimeZone.getDefault().id in CN_ZONES) Region.CN else Region.GLOBAL
    }
}
