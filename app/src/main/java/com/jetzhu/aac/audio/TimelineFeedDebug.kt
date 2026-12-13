package com.jetzhu.aac.audio

import android.content.Context
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AacDatabase
import com.jetzhu.aac.data.TranscriptSegmentEntity
import com.jetzhu.aac.notes.NotesDebug
import com.jetzhu.aac.stt.LangText
import com.jetzhu.aac.stt.ModelDownloader
import com.jetzhu.aac.stt.normalizePunct
import com.jetzhu.aac.stt.splitSentences
import com.jetzhu.aac.stt.stripPunct
import com.k2fsa.sherpa.onnx.OfflinePunctuation
import com.k2fsa.sherpa.onnx.OfflinePunctuationConfig
import com.k2fsa.sherpa.onnx.OfflinePunctuationModelConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 调试动作 ui_feed(只在模拟器上):照录音时的样子造一段在途的话,一个字(一个词)一个字地长出来,
 * 停顿处当作识别器的断点,按标点模式(真的标点模型)切句定稿、写成真的段 —— 在模拟器上看
 * 「灰色实时行 → 定稿段」的过渡(模拟器的识别器跟不上实时,没法用真声音看)。
 *
 * 和 [com.jetzhu.aac.stt.SherpaOnnxProvider.StreamSession] 的标点模式一样:实时行 = 攒着的未完句 + 空格 + 当前假设;
 * 断点时把它们加标点切句,除最后一句外都定稿,最后一句去掉标点留在实时行;先发写库,再换实时行(和录音服务的先后一样)。
 * 日志只有字数和段数,没有文字。
 */
internal object TimelineFeedDebug {
    private const val TAG = "TimelineFeed"
    /** 停顿处的标点:输入里写了它们的地方当作说话人停了一下(识别器出断点) */
    private const val PAUSES = "，。,.!?！？；;、"
    /** 识别器每个字 / 每个词出来的间隔(毫秒,pace=1 时):中文约 4.5 字/秒,英文约 3 词/秒 */
    private const val CJK_CHAR_MS = 220L
    private const val LATIN_WORD_MS = 330L
    /** 停顿多久识别器出断点 */
    private const val ENDPOINT_MS = 400L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()
    private var punct: OfflinePunctuation? = null

    /** 跑一遍;返回给日志的一句话(只有数字)。要先在录音(跟随循环只在录音时跑,段要挂在正在录的这一片上)。 */
    suspend fun run(context: Context, raw: String, pace: Float = 1f): String = mutex.withLock {
        if (!NotesDebug.isEmulator()) return "只在模拟器上做"
        val recId = RecordingController.currentCaptureId() ?: return "先开始录音(aac_action start)"
        val db = AacDatabase.get(context.applicationContext)
        val recStart = db.recordingDao().getById(recId)?.startTime ?: return "找不到正在录的这一片"
        val p = loadPunct(context)
        val k = 1f / pace.coerceIn(0.1f, 10f)

        val chunks = splitAtPauses(raw)
        if (chunks.isEmpty()) return "没有字"
        var segs = 0
        var chars = 0
        val pending = StringBuilder()
        fun punctuate(s: String): String = p?.let { try { it.addPunctuation(s) } catch (_: Throwable) { null } } ?: s
        var lastEnd = -1L
        fun write(text: String, durMs: Long) {
            val now = System.currentTimeMillis()
            val end = (now - recStart).coerceAtLeast(0L)
            // 开始时间不早于上一段的结束:时间线按开始时间排,估的时长太长会把新段排到旧段前面去
            val start = maxOf(end - durMs, lastEnd + 1, 0L).coerceAtMost(end)
            lastEnd = end
            val lang = if (LangText.chineseCharRatio(text) >= LangText.HAN_RATIO_PRIMARY_KEEP) "zh" else "en"
            segs++; chars += text.length
            scope.launch {
                val t0 = System.currentTimeMillis()
                try {
                    db.transcriptDao().insert(
                        TranscriptSegmentEntity(
                            recordingId = recId, text = text, startMs = start, endMs = end,
                            language = lang, engine = "ui-feed",
                        )
                    )
                    Logger.i(TAG, "写段用时 ${System.currentTimeMillis() - t0} ms(${text.length} 字)")
                } catch (e: Throwable) {
                    Logger.w(TAG, "写段失败: ${e.message}")
                }
            }
        }

        RecordingController.debugInterimOwned = true
        try {
            for ((ci, chunk) in chunks.withIndex()) {
                val head = pending.toString().trim()
                // 当前假设一个字(词)一个字地长
                for (prefix in growth(chunk)) {
                    RecordingController.debugInterim(listOf(head, prefix).filter { it.isNotEmpty() }.joinToString(" "))
                    delay(((if (isCjkChar(prefix.last())) CJK_CHAR_MS else LATIN_WORD_MS) * k).toLong())
                }
                delay((ENDPOINT_MS * k).toLong())
                // 断点:接上未完句,加标点切句;不足两句整段留在实时行
                if (pending.isNotEmpty()) pending.append(' ')
                pending.append(chunk)
                val t0 = System.currentTimeMillis()
                val parts = splitSentences(punctuate(pending.toString()))
                val before = segs
                if (parts.size > 1) {
                    for (s in parts.dropLast(1)) {
                        val txt = normalizePunct(s.trim())
                        if (txt.isNotEmpty()) write(txt, (txt.length * CJK_CHAR_MS * k).toLong())
                    }
                    pending.setLength(0)
                    pending.append(stripPunct(parts.last()).trim())
                }
                RecordingController.debugInterim(pending.toString().trim())
                Logger.i(TAG, "断点 ${ci + 1}/${chunks.size}: 加标点 ${System.currentTimeMillis() - t0} ms, 定稿 ${segs - before} 段")
            }
            // 说完了:停一会儿,剩下的未完句也定稿(和停止录音时的收尾一样)
            delay((1_200 * k).toLong())
            if (pending.isNotBlank()) {
                val txt = normalizePunct(punctuate(pending.toString()).trim())
                if (txt.isNotEmpty()) write(txt, (txt.length * CJK_CHAR_MS * k).toLong())
            }
            RecordingController.debugInterim("")
            delay(300)
        } finally {
            RecordingController.debugInterimOwned = false
        }
        "${chunks.size} 个断点,定稿 $segs 段共 $chars 字,标点模型${if (p != null) "在" else "不在(没加标点)"}"
    }

    /** 按停顿标点切成几块,每块去掉标点(识别器出的字不带标点) */
    internal fun splitAtPauses(raw: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (c in raw) {
            if (c in PAUSES) { out += stripPunct(sb.toString()).trim(); sb.setLength(0) } else sb.append(c)
        }
        out += stripPunct(sb.toString()).trim()
        return out.map { it.replace(Regex("\\s+"), " ") }.filter { it.isNotEmpty() }
    }

    /** 一块话逐步长出来的样子:中文一个字一步,英文一个词一步 */
    internal fun growth(chunk: String): List<String> {
        val out = ArrayList<String>()
        for (i in chunk.indices) {
            val c = chunk[i]
            val next = chunk.getOrNull(i + 1)
            val boundary = isCjkChar(c) || next == null ||
                (!c.isWhitespace() && (next.isWhitespace() || isCjkChar(next)))
            if (boundary) chunk.substring(0, i + 1).trim().takeIf { it.isNotEmpty() && it != out.lastOrNull() }?.let { out += it }
        }
        return out
    }

    private fun loadPunct(context: Context): OfflinePunctuation? {
        punct?.let { return it }
        val path = ModelDownloader.punctModelFile(context) ?: return null
        return try {
            OfflinePunctuation(
                assetManager = null,
                config = OfflinePunctuationConfig(
                    model = OfflinePunctuationModelConfig(ctTransformer = path, numThreads = 2, provider = "cpu"),
                ),
            ).also { punct = it; Logger.i(TAG, "标点模型已加载") }
        } catch (e: Throwable) {
            Logger.w(TAG, "标点模型加载失败,不加标点", e)
            null
        }
    }

    private fun isCjkChar(c: Char) = c.code in 0x4E00..0x9FFF
}
