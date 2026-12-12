package com.jetzhu.aac.sync

import android.content.Context
import com.jetzhu.aac.audio.RecordingController
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.EncryptedFileStore
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.link.LinkCode
import com.jetzhu.aac.query.ApiKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext

/** 设置页显示的同步现状(只有数量)。 */
data class SyncStatus(
    /** 记录交给的那台电脑(第一次同步时定下来);null = 还没同步过 */
    val computer: String?,
    val person: String?,
    val lastAttemptAt: Long,
    val lastSuccessAt: Long,
    /** 上一次的结果:ok / no_target / no_archive / unauthorized / unreachable / other_computer / busy / … */
    val lastResult: String?,
    val pendingCaptures: Int,
    val pendingAudio: Int,
    val pendingNotes: Int,
    /** 上一次走的路:lan(局域网配对)/ link(直连)/ relay(经碰头点中继);没同步过为 null */
    val lastRoute: String?,
    /** 上一次有文字 / 音频因为网络按流量计费没交 */
    val textHeld: Boolean,
    val audioHeld: Boolean,
    /** 现在的网络 */
    val net: NetKind,
    val textOnMobile: Boolean,
    /** 还没交的文字、音频大概多少字节(估算) */
    val pendingTextBytes: Long,
    val pendingAudioBytes: Long,
    /** 给电脑多少(HH-12):[ArchiveLevel] */
    val level: String = ArchiveLevel.FULL,
    /** 上次 hello:电脑上有没有这个人的归档、有多少;没连上过为 null */
    val pcKept: Boolean? = null,
    val pcStats: PcArchiveStats? = null,
    /** 这台电脑有几个成员;多于 1 个、又没看过"家里共用电脑"的说明时,[householdNeeded] 为 true,同步先停着 */
    val members: Int = 1,
    val householdNeeded: Boolean = false,
)

/** 认一台电脑(扫码 / 粘贴设备码之后)的结果。 */
sealed interface ComputerCheck {
    /** 认出来了:哪台电脑、算在谁名下 */
    data class Ok(val computer: String, val person: String, val computerId: String) : ComputerCheck
    /** 这部手机的记录已经交给了另一台电脑;换电脑还不支持 */
    data class OtherComputer(val current: String) : ComputerCheck
    /** 不是设备码(旧的共用直连码、扫错了) */
    data object NotDeviceCode : ComputerCheck
    /** 连不上 / 钥匙不认 / 电脑上没有归档功能:[code] 同 [SyncStatus.lastResult] */
    data class Failed(val code: String) : ComputerCheck
}

/**
 * 同步的接线(STO-4):什么时候跑、走哪条路、交给哪台电脑。步骤本身在 [Syncer]。
 *
 * - **网络**(2026-12-10,[SyncPolicy]):不按流量计费的网络(Wi-Fi)上什么都交;按流量计费的(移动数据、热点)上
 *   音频从不交,文字默认不交(设置里可以打开);忘掉的时间段总是交。不再跟着重转的「触发时机」走。
 * - **什么时候**:录音服务定时、接上电源时调 [maybeRun];不录音时由 [SyncJob] 在连上 Wi-Fi 后跑;最多 15 分钟一次。
 *   设置页的「立即同步」调 [runNow]。
 * - **走哪条路**:局域网配对(旧)→「我的电脑」的设备码 → 自己的模型设置里的直连码([SyncTransports])。
 *   直连不用在同一个局域网里:家外的 Wi-Fi 上照样交。
 * - **哪台电脑**:第一次同步成功的那一台(hello 回的实例 id)记下来,之后只交给它。别的路通到的是另一台电脑时不交 ——
 *   记录不散到两台电脑上。
 * - **要先同意过告知内容**(和写笔记一样)。
 */
object SyncRunner {
    private const val TAG = "Sync"
    private const val PREFS = "aac_sync"
    private const val AUTO_INTERVAL_MS = 15 * 60_000L

    /**
     * "家里共用电脑"的说明(HH-10 第 13 节;同意书的一节)的版本:电脑有不止一个成员时,要先在「我的电脑」里看过、同意过,
     * 记录才交过去。内容有实质变化时 +1。只有自己一个人用的电脑不需要它(同意书第 5 版已经说了主人能打开归档)。
     */
    const val HOUSEHOLD_VERSION = 1

    private val busy = Mutex()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    @Volatile private var nextAutoAt = 0L

    /** 自动同步:按现在的网络决定交什么;什么都不能交(也没有待交的忘掉记号)就不连电脑。 */
    suspend fun maybeRun(context: Context, reason: String, soon: Boolean = false): SyncReport? {
        val app = context.applicationContext
        if (!ApiKeyStore.hasConsented(app)) return null
        if (SyncTransports.candidates(app).isEmpty()) return null
        val net = SyncPolicy.current(app)
        if (net == NetKind.NONE) return null
        val allow = SyncPolicy.allowance(net, ApiKeyStore.getSyncTextOnMobile(app))
        if ((!allow.text && !allow.audio) || archiveLevel(app) != ArchiveLevel.FULL) {
            val forgotten = withContext(Dispatchers.IO) { AacDatabase.get(app).syncDao().unsyncedForgotten(1) }
            if (forgotten.isEmpty()) return null
        }
        val now = System.currentTimeMillis()
        if (soon) {
            // 网络刚变成能交的、或者刚停了录音:有没交的就马上交,不等 15 分钟
            if (!hasPending(app)) return null
        } else {
            if (now < nextAutoAt) return null
        }
        nextAutoAt = now + AUTO_INTERVAL_MS
        return run(app, reason, textOnMobile = false)
    }

    /** 手机上还有没交给电脑的东西(文字、笔记、音频、忘掉的记号) */
    suspend fun hasPending(app: Context): Boolean = withContext(Dispatchers.IO) {
        val dao = AacDatabase.get(app).syncDao()
        // 只处理不留时只有忘掉的记号要交
        (archiveLevel(app) == ArchiveLevel.FULL &&
            (dao.countTextPending() > 0 || dao.countNotesPending() > 0 || dao.countAudioPending() > 0)) ||
            dao.unsyncedForgotten(1).isNotEmpty()
    }

    /**
     * 立即同步(设置页的按钮):不等 15 分钟。[textOnMobile] = 用户在提示里同意了这一次用移动数据交文字;
     * 音频照样等 Wi-Fi。没同意过当前版本的告知内容照样不交。
     */
    suspend fun runNow(context: Context, textOnMobile: Boolean = false): SyncReport? {
        val app = context.applicationContext
        if (!ApiKeyStore.hasConsented(app)) {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("last_result", "no_consent").apply()
            return null
        }
        return run(app, "manual", textOnMobile)
    }

    private suspend fun run(app: Context, reason: String, textOnMobile: Boolean): SyncReport? {
        if (!busy.tryLock()) return null
        _running.value = true
        try {
            return withContext(Dispatchers.IO) { runLocked(app, reason, textOnMobile) }
        } finally {
            _running.value = false
            busy.unlock()
        }
    }

    private suspend fun runLocked(app: Context, reason: String, textOnMobile: Boolean): SyncReport? {
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        prefs.edit().putLong("last_attempt", System.currentTimeMillis()).apply()
        val pinned = prefs.getString("computer_id", null)
        val db = AacDatabase.get(app)
        val files = EncryptedFileStore(app)
        var lastError = "no_target"
        for (t in SyncTransports.candidates(app)) {
            val syncer = Syncer(
                db, t,
                readAudio = { c ->
                    when (val r = files.openInputStream(c.filePath)) {
                        is AacResult.Success -> r.value.use { it.readBytes() }
                        is AacResult.Failure -> null
                    }
                },
                currentCaptureId = { RecordingController.currentCaptureId() },
                audioBudgetBytes = SyncJob.debugAudioBudget(app) ?: Syncer.AUDIO_BUDGET_BYTES,
                // 每一步(每一块音频)之前都按这一刻的网络再看一次
                allowance = { SyncPolicy.allowance(SyncPolicy.current(app), textOnMobile || ApiKeyStore.getSyncTextOnMobile(app)) },
                // HH-6:这个人的选择跟着人走,电脑照它决定替不替这个人写笔记;HH-12:给电脑多少
                settings = {
                    org.json.JSONObject().put("notesRemoteAllowed", ApiKeyStore.isNotesRemoteAllowed(app)).put("askRemoteAllowed", ApiKeyStore.isAskRemoteAllowed(app))
                        .put("archive", archiveLevel(app))
                },
                level = { archiveLevel(app) },
                householdOk = { members -> members <= 1 || householdAccepted(app) },
            )
            val hello = syncer.hello().getOrElse { e ->
                lastError = (e as? SyncError)?.code ?: "error"
                Logger.i(TAG, "同步($reason):${t.label} 这条路不行:$lastError")
                null
            } ?: continue
            if (pinned != null && pinned != hello.computerId) {
                lastError = "other_computer"
                Logger.w(TAG, "同步($reason):${t.label} 通到的是另一台电脑,不交")
                continue
            }
            rememberHello(prefs, hello)
            val report = syncer.run(hello)
            val result = report.stoppedBy ?: "ok"
            prefs.edit().putString("last_result", result)
                .putString("last_route", if (report.relayed) "relay" else t.label)
                .putBoolean("text_held", report.textHeld).putBoolean("audio_held", report.audioHeld)
                .apply {
                    if (report.stoppedBy == null) putLong("last_success", System.currentTimeMillis())
                }.apply()
            // 有东西因为网络留下了:排一个"连上不计费网络就跑"的一次性任务,App 不在前台、进程被杀了也能补交
            if (report.textHeld || report.audioHeld) SyncJob.scheduleWhenUnmetered(app)
            // 一轮最多传 200 MB 音频;还有就马上接着排一轮(同样只在不计费的网络上),攒了很多的几分钟内就交完
            if (report.audioMore && report.stoppedBy == null) SyncJob.scheduleContinue(app)
            Logger.i(TAG, "同步($reason,${t.label}):$result${if (report.notArchiving) "(只处理不留:只交忘掉的记号)" else ""};" +
                "忘掉 ${report.forgotten} 段、采集 ${report.captures} 条" +
                "(转写段 ${report.segments} 句)、笔记 ${report.notes}、页面 ${report.pages}、取回电脑写的笔记 ${report.pulledNotes}、" +
                "页面 ${report.pulledPages}、音频 ${report.audio} 段 " +
                "${report.audioBytes / 1024} KB${if (report.audioSkippedRelay) ",走中继没传音频" else ""}" +
                "${if (report.textHeld) ",文字等 Wi-Fi" else ""}${if (report.audioHeld) ",音频等 Wi-Fi" else ""}" +
                "${if (report.audioMore) ",音频还有,接着排一轮" else ""}")
            return report
        }
        prefs.edit().putString("last_result", lastError).apply()
        return null
    }

    private fun rememberHello(prefs: android.content.SharedPreferences, hello: SyncHello) {
        prefs.edit().putString("computer_id", hello.computerId).putString("computer", hello.computer)
            .putString("person", hello.person).putBoolean("pc_writes_notes", hello.pcWritesNotes)
            .putBoolean("pc_kept", hello.kept).putInt("pc_members", hello.members).putBoolean("pc_model_remote", hello.modelRemote)
            .putString("pc_stats", hello.stats?.toJson()?.toString()).apply()
    }

    // ---- 给电脑多少(HH-12) ----

    fun archiveLevel(context: Context): String =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("archive_level", ArchiveLevel.FULL)
            ?: ArchiveLevel.FULL

    /** 换档只管以后:电脑上已有的归档原样留着。改回整份归档,手机上还有、还没交过的会交过去。 */
    fun setArchiveLevel(context: Context, level: String) {
        require(level == ArchiveLevel.FULL || level == ArchiveLevel.PROCESSING)
        val app = context.applicationContext
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("archive_level", level)
            .apply { if (level != ArchiveLevel.FULL) putBoolean("pc_writes_notes", false) }.apply()
        nextAutoAt = 0L
        Logger.i(TAG, "给电脑的档改成:$level")
    }

    fun householdAccepted(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("household_version", 0) >= HOUSEHOLD_VERSION

    fun setHouseholdAccepted(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt("household_version", HOUSEHOLD_VERSION).apply()
        nextAutoAt = 0L
    }

    /** 连上认下的那台电脑问一次 hello(不交东西):抹掉之前给人看电脑上有多少。连不上 / 是另一台电脑时失败。 */
    suspend fun pcArchiveInfo(context: Context): Result<SyncHello> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pinned = prefs.getString("computer_id", null) ?: return@withContext Result.failure(SyncError("no_target"))
        var last: Throwable = SyncError("no_target")
        for (t in SyncTransports.candidates(app)) {
            val syncer = syncerFor(app, t)
            val hello = syncer.hello().getOrElse { last = it; null } ?: continue
            if (hello.computerId != pinned) { last = SyncError("other_computer"); continue }
            rememberHello(prefs, hello)
            return@withContext Result.success(hello)
        }
        Result.failure(last)
    }

    /**
     * HH-12「抹掉我在家里电脑上的归档」。连着电脑做、电脑答了才算;成功后这部手机的档改成"只处理不留"
     * (不然下次同步又全交过去),交过了的记号作废。不和同步同时跑。
     */
    suspend fun erasePcArchive(context: Context): Result<PcEraseResult> {
        val app = context.applicationContext
        if (!busy.tryLock()) return Result.failure(SyncError("busy_here"))
        _running.value = true
        try {
            return withContext(Dispatchers.IO) {
                val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val pinned = prefs.getString("computer_id", null) ?: return@withContext Result.failure(SyncError("no_target"))
                var last: Throwable = SyncError("no_target")
                for (t in SyncTransports.candidates(app)) {
                    val syncer = syncerFor(app, t)
                    val hello = syncer.hello().getOrElse { last = it; null } ?: continue
                    if (hello.computerId != pinned) { last = SyncError("other_computer"); continue }
                    val r = syncer.erasePcArchive()
                    r.onSuccess { res ->
                        setArchiveLevel(app, ArchiveLevel.PROCESSING)
                        syncer.resetAfterPcErase(pinned)
                        prefs.edit().putBoolean("pc_kept", false).putBoolean("pc_writes_notes", false).remove("pc_stats").apply()
                        Logger.i(TAG, "电脑上的归档抹掉了(${if (res.existed) "原来有" else "本来就没有"});档改成只处理不留")
                    }.onFailure { last = it; Logger.w(TAG, "抹掉电脑上的归档没成:${(it as? SyncError)?.code}") }
                    return@withContext r
                }
                Result.failure(last)
            }
        } finally {
            _running.value = false
            busy.unlock()
        }
    }

    /** 这部手机上最早还有内容的录音从哪天起(抹掉电脑上的归档前给人看) */
    suspend fun oldestLocalRecordStart(context: Context): Long? =
        withContext(Dispatchers.IO) { AacDatabase.get(context.applicationContext).syncDao().oldestLocalRecordStart() }

    /**
     * 在认下的那台电脑上做一件事:按顺序试每条路,先 hello 核对是同一台,再把这条路交给 [block]。
     * 网页访问的设置(HH-16,[com.jetzhu.aac.web.WebAccess])用它;它不占同步的锁,不改同步的状态。
     */
    suspend fun <T> onPinnedComputer(context: Context, block: suspend (SyncTransport) -> T): Result<T> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val pinned = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("computer_id", null)
            ?: return@withContext Result.failure(SyncError("no_target"))
        var last: Throwable = SyncError("no_target")
        for (t in SyncTransports.candidates(app)) {
            val hello = syncerFor(app, t).hello().getOrElse { last = it; null } ?: continue
            if (hello.computerId != pinned) { last = SyncError("other_computer"); continue }
            return@withContext try {
                Result.success(block(t))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
        }
        Result.failure(last)
    }

    private fun syncerFor(app: Context, t: SyncTransport) = Syncer(
        AacDatabase.get(app), t, readAudio = { null },
        settings = {
            org.json.JSONObject().put("notesRemoteAllowed", ApiKeyStore.isNotesRemoteAllowed(app)).put("askRemoteAllowed", ApiKeyStore.isAskRemoteAllowed(app)).put("archive", archiveLevel(app))
        },
    )

    /**
     * 「我的电脑」替这个人写笔记(上次 hello 说的)时:电脑已经有了的转写到哪一刻为止,在这之前的段留给电脑写(NOTE-12);
     * 电脑不写笔记、或者还没认电脑时为 null。
     */
    suspend fun pcNotesUntil(context: Context): Long? {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("pc_writes_notes", false) || prefs.getString("computer_id", null) == null) return null
        if (archiveLevel(app) != ArchiveLevel.FULL) return null
        if (SyncTransports.candidates(app).isEmpty()) return null
        return withContext(Dispatchers.IO) { AacDatabase.get(app).syncDao().oldestUnconfirmedStart() } ?: Long.MAX_VALUE
    }

    suspend fun status(context: Context): SyncStatus {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val dao = AacDatabase.get(app).syncDao()
        return withContext(Dispatchers.IO) {
            val text = dao.pendingTextSize()
            val notes = dao.countNotesPending()
            SyncStatus(
                computer = prefs.getString("computer", null),
                person = prefs.getString("person", null),
                lastAttemptAt = prefs.getLong("last_attempt", 0),
                lastSuccessAt = prefs.getLong("last_success", 0),
                lastResult = prefs.getString("last_result", null),
                pendingCaptures = dao.countTextPending(),
                pendingAudio = dao.countAudioPending(),
                pendingNotes = notes,
                lastRoute = prefs.getString("last_route", null),
                textHeld = prefs.getBoolean("text_held", false),
                audioHeld = prefs.getBoolean("audio_held", false),
                net = SyncPolicy.current(app),
                textOnMobile = ApiKeyStore.getSyncTextOnMobile(app),
                // 中文一个字 UTF-8 三个字节;每句、每条笔记再加上 JSON 的字段名和时间
                pendingTextBytes = text.chars * 3 + text.segments * 150L + notes * 2_000L,
                pendingAudioBytes = dao.pendingAudioBytes(),
                level = archiveLevel(app),
                pcKept = if (prefs.contains("pc_kept")) prefs.getBoolean("pc_kept", true) else null,
                pcStats = prefs.getString("pc_stats", null)?.let { runCatching { PcArchiveStats.from(org.json.JSONObject(it)) }.getOrNull() },
                members = prefs.getInt("pc_members", 1),
                householdNeeded = prefs.getInt("pc_members", 1) > 1 && !householdAccepted(app),
            )
        }
    }

    /**
     * 认一台电脑:用设备码连过去问 hello(不存任何东西)。这部手机已经交给过另一台电脑的,说是哪一台。
     * 走中继也行(hello 很小)。
     */
    suspend fun checkComputer(context: Context, code: String): ComputerCheck {
        val app = context.applicationContext
        val parsed = LinkCode.parse(code.trim()) ?: return ComputerCheck.NotDeviceCode
        if (parsed.version != 2) return ComputerCheck.NotDeviceCode
        val hello = withContext(Dispatchers.IO) {
            Syncer(AacDatabase.get(app), LinkTransport(app, parsed), readAudio = { null }).hello()
        }.getOrElse { e -> return ComputerCheck.Failed((e as? SyncError)?.code ?: "error") }
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pinned = prefs.getString("computer_id", null)
        if (pinned != null && pinned != hello.computerId) {
            return ComputerCheck.OtherComputer(prefs.getString("computer", null).orEmpty())
        }
        return ComputerCheck.Ok(hello.computer, hello.person, hello.computerId)
    }

    /** 认下这台电脑:存设备码,记下电脑和成员的名字(设置页显示),第一次同步时再记实例 id。 */
    fun saveComputer(context: Context, code: String, ok: ComputerCheck.Ok) {
        val app = context.applicationContext
        ApiKeyStore.setComputerLink(app, code)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("code_computer", ok.computer).putString("code_person", ok.person).apply()
        nextAutoAt = 0L
        Logger.i(TAG, "认下了一台电脑(设备码)")
    }

    /** 不再用「我的电脑」的设备码(已经交过去的记录留在那台电脑上;这部手机仍然只交给那台电脑)。 */
    fun removeComputer(context: Context) {
        val app = context.applicationContext
        ApiKeyStore.setComputerLink(app, null)
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("code_computer").remove("code_person").apply()
    }

    /** 「我的电脑」:设备码认出的电脑和成员名字;没设为 null。 */
    fun codeIdentity(context: Context): Pair<String, String>? {
        if (ApiKeyStore.getComputerLink(context) == null) return null
        val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return (p.getString("code_computer", null) ?: return null) to p.getString("code_person", "").orEmpty()
    }

    /** 已经有一台电脑在替这部手机存记录(第一次同步成功过)。保留与清理据此等电脑确认(STO-2)。 */
    fun hasArchive(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("computer_id", null) != null

    /** 同步那台电脑上次说的:它的模型是不是外面的服务(QA-3a:经它走的"自己的模型"按云端的算) */
    fun pcModelRemote(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("pc_model_remote", false)

    /** 同步时认下的那台电脑的实例 id;没同步成功过为 null。问答只向这台电脑问(QA-9)。 */
    fun computerId(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("computer_id", null)
}
