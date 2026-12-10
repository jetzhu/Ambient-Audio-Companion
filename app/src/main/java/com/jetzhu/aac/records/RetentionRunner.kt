package com.jetzhu.aac.records

import android.content.Context
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.EncryptedFileStore
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.AudioTotals
import com.jetzhu.aac.query.ApiKeyStore
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 设置页显示用的现状。 */
data class RetentionStatus(
    val policy: RetentionPolicy,
    /** 手机上还有音频文件的录音:段数和总字节 */
    val audio: AudioTotals,
    /** 现在清理音频会怎样(预演,没有真删) */
    val audioPreview: AudioPruneResult,
    /** 文字记录的占用和预算状态 */
    val text: TextPruneResult,
    /** 手机上的文字清到了哪个时间点;没清过为 null */
    val textPrunedThroughMs: Long?,
)

data class RetentionReport(val audio: AudioPruneResult, val text: TextPruneResult?)

/**
 * 把设置、文件存储和 [RetentionManager] 接起来:算策略、限频、跑清理。
 * 规则本身都在 RetentionManager(那边有单元测试);这里只有接线。
 */
object RetentionRunner {
    private const val TAG = "Retention"

    /** 自动清理最多多久跑一次。 */
    private const val MIN_INTERVAL_MS = 12L * 60 * 60 * 1000

    /** 本机第一次启用自动清理后,过这么久才开始自动删音频。 */
    const val GRACE_MS = 72L * 60 * 60 * 1000

    private val running = AtomicBoolean(false)

    fun policy(context: Context): RetentionPolicy = RetentionPolicy(
        audioMinDays = ApiKeyStore.getAudioRetention(context).days,
        audioMaxDays = ApiKeyStore.getAudioMaxKeep(context).days,
        textBudgetBytes = ApiKeyStore.getTextBudget(context).bytes,
        // 有电脑替这部手机存记录:局域网配对过,或者同步成功过(电脑确认之前不删,STO-2)
        hasPc = ApiKeyStore.getCompanion(context) != null || com.jetzhu.aac.sync.SyncRunner.hasArchive(context),
        waitForBestTranscript = ApiKeyStore.getOfflineSttModel(context) != ApiKeyStore.OfflineSttModel.NONE,
        audioGraceUntilMs = ApiKeyStore.getRetentionActiveSince(context) + GRACE_MS,
    )

    private fun manager(context: Context): RetentionManager {
        val app = context.applicationContext
        val files = EncryptedFileStore(app)
        return RetentionManager(
            db = AacDatabase.get(app),
            deleteFile = { path ->
                val f = files.resolveFile(path)
                !f.exists() || f.delete()
            },
        )
    }

    suspend fun status(context: Context): RetentionStatus = withContext(Dispatchers.IO) {
        val p = policy(context)
        val m = manager(context)
        RetentionStatus(
            policy = p,
            audio = AacDatabase.get(context.applicationContext).retentionDao().audioTotals(),
            audioPreview = m.pruneAudio(p, dryRun = true),
            text = m.textStatus(p),
            textPrunedThroughMs = m.textPrunedThroughMs(),
        )
    }

    /**
     * 自动清理:录音服务在定时 tick / 接上电源时调用。自己限频,重复调用无害。
     * @param charging 是否在充电。文字清理要重写索引,只在充电时做;删音频文件很轻,随时可做。
     * @return 这次真的跑了才有报告
     */
    suspend fun maybeRun(context: Context, charging: Boolean, reason: String): RetentionReport? {
        val now = System.currentTimeMillis()
        if (now - ApiKeyStore.getRetentionLastRun(context) < MIN_INTERVAL_MS) return null
        if (!running.compareAndSet(false, true)) return null
        return try {
            val report = run(context, manual = false, heavyAllowed = charging)
            ApiKeyStore.setRetentionLastRun(context, now)
            Logger.i(TAG, "自动清理($reason): $report")
            report
        } catch (e: Throwable) {
            Logger.w(TAG, "自动清理失败($reason)", e)
            null
        } finally {
            running.set(false)
        }
    }

    /** 用户在设置里点"立即清理":不受限频和缓冲期约束。 */
    suspend fun runNow(context: Context): RetentionReport = run(context, manual = true, heavyAllowed = true)

    private suspend fun run(context: Context, manual: Boolean, heavyAllowed: Boolean): RetentionReport =
        withContext(Dispatchers.IO) {
            val p = policy(context)
            val m = manager(context)
            val audio = m.pruneAudio(p, manual = manual)
            val text = if (heavyAllowed) m.pruneText(p) else null
            RetentionReport(audio, text)
        }
}
