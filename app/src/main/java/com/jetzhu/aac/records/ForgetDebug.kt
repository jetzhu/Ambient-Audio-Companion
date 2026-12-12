package com.jetzhu.aac.records

import android.content.Context
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.notes.NotesDebug
import java.io.File

/**
 * 调试动作用的小工具(只在 debug 包里、由 MainActivity 的 aac_action 调用):看"忘掉一段"的现状、在模拟器上真的删一次。
 * 返回的文字是给日志的:**只有数量和时间长度,没有转写和笔记的内容**。
 *
 * 真的删([forget] / [erase])只许在模拟器上:真手机里是真的记录,删除只走界面上那两步确认,不留一条 adb 命令就能删的路。
 */
object ForgetDebug {
    /** 现状:库里各有多少、忘掉过几段、还有几段没清干净、几天等着重写、磁盘上的文件数。 */
    suspend fun status(context: Context): String {
        val app = context.applicationContext
        val db = AacDatabase.get(app)
        val c = ForgetRunner.eraseCounts(app)
        val spans = db.forgetDao().listAll()
        val redo = db.searchDao().listMetaNames(MetaKeys.DAY_REDO_PREFIX, 100)
        val encFiles = File(app.filesDir, "recordings").listFiles()?.count { it.isFile } ?: 0
        val tmpFiles = app.cacheDir.listFiles()?.count { it.name.startsWith("recording_tmp_") || it.name.startsWith("reprocess_") } ?: 0
        val exports = File(app.cacheDir, "exports").listFiles()?.size ?: 0
        return "采集 ${c.captures} 条, 音频 ${c.audioFiles} 片(${c.audioBytes}B), 转写 ${c.segments} 句, 笔记 ${c.notes} 条, 页面 ${c.pages} 个; " +
            "忘掉过 ${spans.size} 段(没清干净 ${spans.count { it.appliedAt == null }}), 等着重写的天 ${redo.size}; " +
            "磁盘: 加密音频 $encFiles 个, 明文临时文件 $tmpFiles 个, 导出文件 $exports 个; 索引 ${RecordStore.get(app).stats()}"
    }

    /** 看一眼忘掉这一段会删多少(不删)。 */
    suspend fun preview(context: Context, startMs: Long, endMs: Long): String {
        val p = ForgetRunner.preview(context, startMs, endMs)
        return "${(p.endMs - p.startMs) / 1000} 秒: 转写 ${p.segments} 句, 笔记 ${p.notes} 条, 页面 ${p.pages} 个, 音频 ${p.audioFiles} 片(${p.audioBytes}B), " +
            "连带删掉这一段之外的音频 ${p.extraAudioMs / 1000} 秒, 其中还没转出文字的 ${p.untranscribedOutside} 句, AAC 的话 ${p.aacTurns} 条"
    }

    /**
     * 真的忘掉这一段。只在模拟器上做。
     * @param settle false = 不给正在录的那一片收尾(模拟"收尾没做成"):那一片之后落盘时应该不留音频
     */
    suspend fun forget(context: Context, startMs: Long, endMs: Long, settle: Boolean = true): String {
        if (!NotesDebug.isEmulator()) return "只在模拟器上做,这台不是模拟器,什么都没删"
        val r = ForgetRunner.forget(context, startMs, endMs, settle)
        return "${(r.endMs - r.startMs) / 1000} 秒: 转写 ${r.segments} 句, 笔记 ${r.notes} 条, 页面 ${r.pages} 个, 音频 ${r.audioFiles} 片(${r.audioBytes}B), " +
            "没删掉的音频 ${r.audioFailed} 片, 涉及 ${r.days.size} 天, AAC 的话 ${r.aacTurns} 条"
    }

    /** 真的抹掉手机上的全部记录。只在模拟器上做。 */
    suspend fun erase(context: Context): String {
        if (!NotesDebug.isEmulator()) return "只在模拟器上做,这台不是模拟器,什么都没删"
        val r = ForgetRunner.eraseAll(context)
        return "采集 ${r.counts.captures} 条, 转写 ${r.counts.segments} 句, 笔记 ${r.counts.notes} 条, 页面 ${r.counts.pages} 个, " +
            "音频 ${r.counts.audioFiles} 片, 没删掉的音频 ${r.audioFailed} 片"
    }
}
