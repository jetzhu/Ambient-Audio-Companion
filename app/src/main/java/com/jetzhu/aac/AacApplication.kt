package com.jetzhu.aac

import android.app.Application
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.stt.NativeWhisper
import com.jetzhu.aac.stt.TranscriptionScheduler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * AAC Application。
 * 仅做最小初始化。Step 3 会加入 STT 模型预热。
 */
class AacApplication : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var scheduler: TranscriptionScheduler

    override fun onCreate() {
        super.onCreate()
        Logger.i(TAG, "AAC Application 启动 - v0.2.0-dev")
        // Step 3.2 验证 native 链路:仅 debug build 调一次
        if (BuildConfig.DEBUG) {
            try {
                Logger.i(TAG, "Native check: ${NativeWhisper.helloFromNative()}")
            } catch (e: Throwable) {
                Logger.e(TAG, "Native check 失败", e)
            }
        }
        // 首启动据 SOC 推荐主 STT 模型(用户从未在 Settings 改过的话)。
        // benchmark 是精准版,留给 Settings 里手动触发。
        if (!com.jetzhu.aac.query.ApiKeyStore.isPrimarySttModelSet(this)) {
            val rec = com.jetzhu.aac.stt.DeviceCapability.recommendBySoc()
            com.jetzhu.aac.query.ApiKeyStore.setPrimarySttModel(this, rec.model)
            Logger.i(TAG, "首启动 SOC 推荐:${rec.model.label.substringBefore('(')} (${rec.reason})")
        }
        // 预热数据库,避免 Service 首次写入时阻塞
        appScope.launch {
            val db = AacDatabase.get(this@AacApplication)
            val recCount = db.recordingDao().count()
            val segCount = db.transcriptDao().count()
            Logger.i(TAG, "数据库预热完成 — recordings=$recCount, transcript_segments=$segCount")
        }
        // 启动转写调度器 — 自动消费未转写的 Recording
        scheduler = TranscriptionScheduler(this, appScope, defaultLanguage = "zh")
        schedulerSingleton = scheduler
        scheduler.start()
    }

    companion object {
        private const val TAG = "AacApplication"

        /** 给 debug 工具(SttTester / benchmark)暂时关闭 Scheduler 用 */
        @Volatile
        var schedulerSingleton: TranscriptionScheduler? = null
            internal set
    }
}
