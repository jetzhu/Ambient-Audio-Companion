package com.jetzhu.aac.sync

import android.content.Context
import com.jetzhu.aac.audio.RecordingController
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.EncryptedFileStore
import com.jetzhu.aac.data.AacDatabase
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
)

/**
 * 同步的接线(STO-4):什么时候跑、走哪条路、交给哪台电脑。步骤本身在 [Syncer]。
 *
 * - **什么时候**:和重转、写笔记同一个「触发时机」设置(尽快 / Wi-Fi 加充电 / 手动)。录音服务定时、接上电源时调
 *   [maybeRun];设置页的「立即同步」调 [runNow](不看触发时机)。
 * - **哪台电脑**:第一次同步成功的那一台(hello 回的实例 id)记下来,之后只交给它。别的路通到的是另一台电脑时不交 ——
 *   记录不散到两台电脑上。要换电脑,先在设置里"不再同步到这台电脑"。
 * - **要先同意过告知内容**(和写笔记一样)。
 */
object SyncRunner {
    private const val TAG = "Sync"
    private const val PREFS = "aac_sync"
    private const val AUTO_INTERVAL_MS = 15 * 60_000L

    private val busy = Mutex()
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running

    @Volatile private var nextAutoAt = 0L

    suspend fun maybeRun(context: Context, charging: Boolean, unmeteredWifi: Boolean, reason: String): SyncReport? {
        val app = context.applicationContext
        if (!ApiKeyStore.hasConsented(app)) return null
        when (ApiKeyStore.getRepassTrigger(app)) {
            ApiKeyStore.RepassTrigger.MANUAL -> return null
            ApiKeyStore.RepassTrigger.WIFI_CHARGING -> if (!(charging && unmeteredWifi)) return null
            ApiKeyStore.RepassTrigger.ASAP -> Unit
        }
        val now = System.currentTimeMillis()
        if (now < nextAutoAt) return null
        nextAutoAt = now + AUTO_INTERVAL_MS
        return run(app, reason)
    }

    /** 立即同步(设置页的按钮):不看触发时机,但没同意过当前版本的告知内容照样不交。 */
    suspend fun runNow(context: Context): SyncReport? {
        val app = context.applicationContext
        if (!ApiKeyStore.hasConsented(app)) {
            app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("last_result", "no_consent").apply()
            return null
        }
        return run(app, "manual")
    }

    private suspend fun run(app: Context, reason: String): SyncReport? {
        if (!busy.tryLock()) return null
        _running.value = true
        try {
            return withContext(Dispatchers.IO) { runLocked(app, reason) }
        } finally {
            _running.value = false
            busy.unlock()
        }
    }

    private suspend fun runLocked(app: Context, reason: String): SyncReport? {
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
            prefs.edit().putString("computer_id", hello.computerId).putString("computer", hello.computer)
                .putString("person", hello.person).apply()
            val report = syncer.run(hello)
            val result = report.stoppedBy ?: "ok"
            prefs.edit().putString("last_result", result).apply {
                if (report.stoppedBy == null) putLong("last_success", System.currentTimeMillis())
            }.apply()
            Logger.i(TAG, "同步($reason,${t.label}):$result;忘掉 ${report.forgotten} 段、采集 ${report.captures} 条" +
                "(转写段 ${report.segments} 句)、笔记 ${report.notes}、页面 ${report.pages}、音频 ${report.audio} 段 " +
                "${report.audioBytes / 1024} KB${if (report.audioSkippedRelay) ",走中继没传音频" else ""}")
            return report
        }
        prefs.edit().putString("last_result", lastError).apply()
        return null
    }

    suspend fun status(context: Context): SyncStatus {
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val dao = AacDatabase.get(app).syncDao()
        return withContext(Dispatchers.IO) {
            SyncStatus(
                computer = prefs.getString("computer", null),
                person = prefs.getString("person", null),
                lastAttemptAt = prefs.getLong("last_attempt", 0),
                lastSuccessAt = prefs.getLong("last_success", 0),
                lastResult = prefs.getString("last_result", null),
                pendingCaptures = dao.countTextPending(),
                pendingAudio = dao.countAudioPending(),
                pendingNotes = dao.countNotesPending(),
            )
        }
    }

    /** 已经有一台电脑在替这部手机存记录(第一次同步成功过)。保留与清理据此等电脑确认(STO-2)。 */
    fun hasArchive(context: Context): Boolean =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("computer_id", null) != null

    /** 同步时认下的那台电脑的实例 id;没同步成功过为 null。问答只向这台电脑问(QA-9)。 */
    fun computerId(context: Context): String? =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("computer_id", null)
}
