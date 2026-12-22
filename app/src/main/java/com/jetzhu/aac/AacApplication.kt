package com.jetzhu.aac

import android.app.Application
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.stt.NativeWhisper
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

    override fun onCreate() {
        super.onCreate()
        Logger.i(TAG, "AAC Application 启动 - v0.1.0")
        // ②翻译显示偏好(默认关)载入,供顶栏/转写区 StateFlow 即时反映
        com.jetzhu.aac.stt.TranslationManager.init(this)
        // 阅读文字大小和双指缩放开关(时间线、笔记、问答共用):第一次画界面前读回来,不闪一下默认大小
        com.jetzhu.aac.ui.text.ReadingText.init(this)
        // Step 3.2 验证 native 链路:仅 debug build 调一次
        if (BuildConfig.DEBUG) {
            try {
                Logger.i(TAG, "Native check: ${NativeWhisper.helloFromNative()}")
            } catch (e: Throwable) {
                Logger.e(TAG, "Native check 失败", e)
            }
        }
        // 不录音时也在 Wi-Fi 上同步到自己的电脑(SyncJob 自己判断有没有电脑、同没同意)
        com.jetzhu.aac.sync.SyncJob.schedule(this)
        // 连上 Wi-Fi 就把等着的交给电脑;换网络时重新打洞
        com.jetzhu.aac.sync.NetworkWatch.start(this)
        // 插上电就同步一次(交什么照样看网络)
        com.jetzhu.aac.sync.PowerWatch.start(this)
        // 唤醒词(开着时;录音时看实时转写)
        com.jetzhu.aac.converse.HotWordWatch.refresh(this)
        // 预热数据库,避免 Service 首次写入时阻塞
        appScope.launch {
            val db = AacDatabase.get(this@AacApplication)
            val recCount = db.recordingDao().count()
            val segCount = db.transcriptDao().count()
            Logger.i(TAG, "数据库预热完成 — recordings=$recCount, transcript_segments=$segCount")
        }
        // 上次「忘掉一段」没清干净的(音频文件当时没删掉 / 删到一半进程没了)补上。没有要补的时只是一次小查询
        appScope.launch {
            try {
                com.jetzhu.aac.records.ForgetRunner.finishPending(this@AacApplication)
            } catch (e: Throwable) {
                Logger.w(TAG, "补清忘掉的时间段失败", e)
            }
        }
        // 首启自动下模型(仅不计费的网络;计费网络等手动或等 Wi-Fi)。装完即用,无需 adb push。
        // 按顺序进队:先 sherpa(实时转写),再标点(句子级断句,~281MB);以前两个同时下,抢带宽、测速也测不准
        appScope.launch {
            val app = this@AacApplication
            if (com.jetzhu.aac.stt.ModelDownloader.ensureSherpa(app, userInitiated = false)) {
                com.jetzhu.aac.stt.ModelDownloader.ensurePunct(app, userInitiated = false)
            }
        }
        // 翻译默认开:首启在 Wi-Fi 下自动下 ML Kit zh↔en 模型(requireWifi 由 ML Kit 把关,计费网不下)
        appScope.launch {
            if (com.jetzhu.aac.query.ApiKeyStore.isTranslationEnabled(this@AacApplication)) {
                com.jetzhu.aac.stt.TranslationManager.ensureModel(requireWifi = true)
            }
        }
        // Stage D 起:实时转写改由 RecordingService 直连 sherpa-onnx 流式完成。
        // TranscriptionScheduler(Whisper 批量 + RMS gate)已退役,不再启动 —
        // 否则会对实时已转写的切片重复跑 Whisper。Qwen 离线重转(QwenReprocessor)独立保留。
    }

    companion object {
        private const val TAG = "AacApplication"
    }
}
