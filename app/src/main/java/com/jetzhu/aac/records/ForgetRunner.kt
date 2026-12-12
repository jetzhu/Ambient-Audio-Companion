package com.jetzhu.aac.records

import android.content.Context
import com.jetzhu.aac.audio.RecordingController
import com.jetzhu.aac.audio.RecordingState
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.EncryptedFileStore
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.notes.NotesRunner
import com.jetzhu.aac.stt.TranslationManager
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * 把文件存储、录音服务和 [Forgetter] / [PhoneEraser] 接起来。规则本身在那两个类里(有单元测试);
 * 这里只有接线,和数据库之外的几样零碎:明文临时文件、导出文件、内存里的译文缓存。
 *
 * 日志里只有数量,**没有时间段以外的任何内容**。
 */
object ForgetRunner {
    private const val TAG = "Forget"

    /** 一次只做一件:忘掉、补清、抹掉互斥 */
    private val busy = Mutex()

    /**
     * 删除在这里跑,不在调用方的协程里:对话框关了、Activity 没了,删到一半的也要删完。
     * (真被杀了进程:文字和记号是一个事务,要么都做了要么都没做;没删完的音频下次启动由 [finishPending] 补上。)
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 要忘掉的一段离现在不到这么久:实时转写里还没出来的话算在里面,一起丢掉。 */
    private const val LIVE_REACH_MS = 60_000L

    private fun deleter(app: Context): (String) -> Boolean {
        val files = EncryptedFileStore(app)
        return { path ->
            val f = files.resolveFile(path)
            !f.exists() || f.delete()
        }
    }

    private fun forgetter(app: Context) =
        Forgetter(db = AacDatabase.get(app), store = RecordStore.get(app), deleteFile = deleter(app))

    /** 看一眼忘掉这一段会删掉多少(不删任何东西)。 */
    suspend fun preview(context: Context, startMs: Long, endMs: Long): ForgetPreview = withContext(Dispatchers.IO) {
        forgetter(context.applicationContext).preview(startMs, endMs)
    }

    /**
     * 忘掉 [[startMs], [endMs]) 这段时间(FGT-1)。不能撤销。
     * @throws IllegalArgumentException 时间段不成立
     */
    suspend fun forget(context: Context, startMs: Long, endMs: Long): ForgetResult = forget(context, startMs, endMs, settle = true)

    /**
     * @param settle false = 不给正在录的那一片收尾,直接删(只给自测用:验证"收尾没做成时,那一片落盘时也不留音频")
     */
    internal suspend fun forget(context: Context, startMs: Long, endMs: Long, settle: Boolean): ForgetResult {
        val app = context.applicationContext
        return scope.async { busy.withLock { forgetLocked(app, startMs, endMs, settle) } }.await()
    }

    private suspend fun forgetLocked(app: Context, startMs: Long, endMs: Long, settle: Boolean): ForgetResult {
        // 结束时间在给正在录的那一片收尾**之前**定下来("到现在为止" = 到这一刻)。新的一片在这之后才开始,
        // 所以它不碰这一段;反过来先收尾再定时间的话,新的一片开头那几毫秒会落在这一段里,它整片的音频都留不下来。
        val now = System.currentTimeMillis()
        val end = minOf(endMs, now)
        require(startMs < end) { "要忘掉的时间段不成立: $startMs..$endMs" }
        // 这一段碰到了正在录的那一片:先把它收尾落盘、另起一片,不然它的音频要等到下次换片才处理得到,
        // 明文的临时文件也会多留几分钟。收尾不成也接着做 —— 落盘时会再查一次忘掉的时间段,碰到的音频不留。
        val state = RecordingController.state.value
        val reachesLive = state is RecordingState.Recording && end > state.currentSliceStartMs
        val settled = settle && RecordingController.settleCapture(cut = reachesLive, discardLive = now - end < LIVE_REACH_MS)
        if (!settled) Logger.w(TAG, "正在录的 / 正在落盘的切片没能马上收尾;它落盘时不会保留碰到这一段的音频")
        val result = forgetter(app).forget(startMs, end, liveCaptureId = RecordingController.currentCaptureId())
        // 问答的对话在内存里,里面有给过模型的原话:可能就是刚忘掉的,一起扔掉
        com.jetzhu.aac.ask.AskRunner.forgetAll()
        com.jetzhu.aac.converse.ConversationController.stop(com.jetzhu.aac.converse.ConversationController.EndReason.FORGOTTEN)
        sweepLeftovers(app, result.endMs, tmpToo = settled)
        Logger.i(
            TAG,
            "忘掉了一段(${(result.endMs - result.startMs) / 1000} 秒): 转写 ${result.segments} 句, 笔记 ${result.notes} 条, " +
                "页面 ${result.pages} 个, 音频 ${result.audioFiles} 片, 没删掉的音频 ${result.audioFailed} 片, 涉及 ${result.days.size} 天, " +
                "AAC 的话 ${result.aacTurns} 条"
        )
        // 那几天剩下的转写要重新写笔记和摘要:能写就现在写(受触发时机设置约束,自己限频)
        if (result.days.isNotEmpty()) scope.launch { NotesRunner.maybeRun(app, "forget") }
        // 删掉的那几行还躺在库的日志文件和检索索引的旧段里:在后台整理掉(见 DbScrub)。不让用户等它 ——
        // 表里已经没有了,界面上、搜索里都看不到了;索引大的时候合并要花些时间
        val textRemoved = result.segments > 0 || result.notes > 0 || result.pages > 0
        scope.launch {
            val t = System.currentTimeMillis()
            val clean = DbScrub.run(AacDatabase.get(app), optimizeIndex = textRemoved)
            Logger.i(TAG, "库文件整理(${System.currentTimeMillis() - t} ms): 日志合并干净=$clean, 合并了索引=$textRemoved")
        }
        return result
    }

    /** 把上次没清干净的补上(音频文件当时没删掉的)。App 启动时调一次;没有要补的时只是一次小查询。 */
    suspend fun finishPending(context: Context): Int = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        busy.withLock {
            val done = forgetter(app).finishPending(liveCaptureId = RecordingController.currentCaptureId())
            if (done > 0) Logger.i(TAG, "补清了 $done 段上次没清干净的")
            done
        }
    }

    /** 抹掉之前先看一眼手机上有多少。 */
    suspend fun eraseCounts(context: Context): EraseCounts = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        PhoneEraser(AacDatabase.get(app), RecordStore.get(app), deleter(app)).counts()
    }

    /**
     * 抹掉这部手机上的全部记录(HH-12)。不能撤销。只动手机这一份。
     * @throws IllegalStateException 还在录音 / 暂停中(要先停止:正在录的那一片还在往库里写)
     */
    suspend fun eraseAll(context: Context): EraseResult {
        val app = context.applicationContext
        return scope.async { busy.withLock { eraseLocked(app) } }.await()
    }

    private suspend fun eraseLocked(app: Context): EraseResult {
        check(canErase()) { "要先停止录音才能抹掉记录" }
        // 刚停下的录音,最后一片可能还在加密落盘:等它写完再删,不然它会在删完之后才把文件写出来
        val settled = RecordingController.settleCapture(cut = false, discardLive = false)
        val result = PhoneEraser(AacDatabase.get(app), RecordStore.get(app), deleter(app)).eraseAll()
        com.jetzhu.aac.ask.AskRunner.forgetAll()
        com.jetzhu.aac.converse.ConversationController.stop(com.jetzhu.aac.converse.ConversationController.EndReason.FORGOTTEN)
        // 库里已经没有指着它们的行了:整个目录扫一遍(也清掉以前崩溃留下的、没有主的文件)
        var stray = 0
        File(app.filesDir, "recordings").listFiles()?.forEach { if (it.isFile && it.delete()) stray++ }
        sweepLeftovers(app, Long.MAX_VALUE, tmpToo = settled)
        Logger.i(
            TAG,
            "抹掉了手机上的记录: 采集 ${result.counts.captures} 条, 转写 ${result.counts.segments} 句, 笔记 ${result.counts.notes} 条, " +
                "页面 ${result.counts.pages} 个, 音频 ${result.counts.audioFiles} 片(没删掉 ${result.audioFailed}, 另扫掉 $stray 个文件)"
        )
        return result
    }

    /** 现在能不能抹掉:只有没在录音(也没在暂停中)时可以。 */
    fun canErase(): Boolean = when (RecordingController.state.value) {
        is RecordingState.Idle, is RecordingState.Error -> true
        else -> false
    }

    /**
     * 数据库之外还可能留着被删掉的内容的几个地方:
     * - 录音的明文临时文件(cacheDir/recording_tmp_<开始时间>.opus):开始时间早于 [beforeMs] 的都删,正在录的那一片除外。
     *   只在落盘的切片都写完了([tmpToo])时做:这时候还剩下的只能是以前崩溃留下的;没写完时不碰,那边自己会删。
     * - 重转时解出来的明文临时文件(reprocess_<采集 id>.opus):它的采集在手机上已经没有音频了就删。
     * - 导出转写时生成的文件(cacheDir/exports):里面可能有刚删掉的话,全删。已经分享出去的够不着。
     * - 内存里的译文缓存(键里带着原文)、界面上那行还没定稿的字。
     */
    private suspend fun sweepLeftovers(app: Context, beforeMs: Long, tmpToo: Boolean) {
        val liveTmp = RecordingController.currentTmpName()
        val dao = AacDatabase.get(app).recordingDao()
        app.cacheDir.listFiles()?.forEach { f ->
            val name = f.name
            when {
                name.startsWith("recording_tmp_") && name.endsWith(".opus") -> {
                    val startedAt = name.removePrefix("recording_tmp_").removeSuffix(".opus").toLongOrNull()
                    if (tmpToo && name != liveTmp && startedAt != null && startedAt < beforeMs) f.delete()
                }
                name.startsWith("reprocess_") && name.endsWith(".opus") -> {
                    val captureId = name.removePrefix("reprocess_").removeSuffix(".opus")
                    if (dao.getById(captureId)?.filePath.isNullOrEmpty()) f.delete()
                }
            }
        }
        File(app.cacheDir, "exports").listFiles()?.forEach { it.delete() }
        TranslationManager.clearCache()
    }
}
