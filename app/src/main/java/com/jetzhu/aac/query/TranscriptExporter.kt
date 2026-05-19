package com.jetzhu.aac.query

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import kotlinx.coroutines.flow.first
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Step 5 — 把 transcript_segments 导成 .txt 给 jet 反馈用。
 *
 * 不导出加密音频文件(隐私 + 文件大),只导文本。用户在分享菜单选邮件/微信发出。
 */
object TranscriptExporter {

    private const val TAG = "TranscriptExporter"
    private const val MIME = "text/plain"

    /**
     * 生成 .txt 到 cacheDir/exports/,返回 Intent 让 UI 启动 share sheet。
     * @param context 应用上下文
     * @return ACTION_SEND chooser Intent;调用方 startActivity 即可
     */
    suspend fun exportToShareIntent(context: Context): Intent {
        val app = context.applicationContext
        val df = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
        val fileTs = df.format(Date())
        val dir = File(app.cacheDir, "exports").apply { mkdirs() }
        // 清掉旧导出文件防积累
        dir.listFiles()?.forEach { if (it.name.endsWith(".txt")) it.delete() }
        val file = File(dir, "aac_transcripts_$fileTs.txt")

        val timeFmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
        val db = AacDatabase.get(app)
        val rows = db.transcriptDao().observeRecentWithTime(limit = 100_000).first()

        file.writer(Charsets.UTF_8).use { w ->
            w.appendLine("# AAC 转写导出")
            w.appendLine("# 生成时间: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}")
            w.appendLine("# 段数: ${rows.size}")
            w.appendLine("# 仅文本,不含音频。隐私设置:仅你和你转发的对象能看到。")
            w.appendLine()
            for (r in rows) {
                val t = timeFmt.format(Date(r.absoluteStartMs))
                val lang = r.language?.let { "($it)" } ?: ""
                w.appendLine("[$t] $lang ${r.text}")
            }
        }
        Logger.i(TAG, "导出 ${rows.size} 段 → ${file.absolutePath} (${file.length()}B)")

        val uri = FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = MIME
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "AAC 转写导出 $fileTs")
            putExtra(
                Intent.EXTRA_TEXT,
                "附件:aac_transcripts_$fileTs.txt\n${rows.size} 段转写。" +
                    "见 docs/friend-test-kit/feedback-template.md 填反馈一起发回。",
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(send, "导出转写到…").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }
}

