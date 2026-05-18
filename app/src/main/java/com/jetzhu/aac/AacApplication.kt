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
        Logger.i(TAG, "AAC Application 启动 - v0.1.0-dev")
        // Step 3.2 验证 native 链路:仅 debug build 调一次
        if (BuildConfig.DEBUG) {
            try {
                Logger.i(TAG, "Native check: ${NativeWhisper.helloFromNative()}")
            } catch (e: Throwable) {
                Logger.e(TAG, "Native check 失败", e)
            }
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
