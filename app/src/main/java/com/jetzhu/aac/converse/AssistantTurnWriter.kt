package com.jetzhu.aac.converse

import android.content.Context
import com.jetzhu.aac.ask.AskResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.data.AssistantTurnEntity
import com.jetzhu.aac.records.RecordStore
import com.jetzhu.aac.stt.LangText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/**
 * 对话里 AAC 的一轮话,边念边记进 assistant_turns(CONV-7)。
 *
 * - 每念完(或被停掉)一句就存一次同一行:App 中途死掉,说过的那几句也在。
 * - 记的是真的出声的(或者只显示的)文字;被停掉的只到停的那一句。
 * - 存走 [RecordStore.saveAssistantTurn]:碰到忘掉的时间段就不存(并删掉已经存的那一行)。
 * - 不记内容到日志。
 */
class AssistantTurnWriter(
    private val app: Context,
    private val threadId: String,
    private val seq: Int,
    private val replyFromMs: Long?,
    private val replyToMs: Long?,
    /** 过场话、出错提示:没有模型 */
    private val fromModel: Boolean = true,
) {
    val id: String = UUID.randomUUID().toString()
    private val createdAt = System.currentTimeMillis()
    private var startMs = 0L
    private var endMs = 0L
    private val played = ArrayList<String>()
    private var interrupted = false
    private var spoken = false
    private var shownText: String? = null
    private var result: AskResult? = null
    private var dirty = false

    /** 一句真的出声了 */
    fun onPlayed(sentence: String, start: Long, end: Long, completed: Boolean) {
        synchronized(this) {
            if (startMs == 0L) startMs = start
            endMs = maxOf(endMs, end)
            spoken = true
            played += sentence
            if (!completed) interrupted = true
            dirty = true
        }
        save()
    }

    /** 回答完了:记下模型、查没查记录、看过哪些记录;[shown] 是屏幕上显示的整段(没念或者念完时用它) */
    fun onAnswer(r: AskResult?, shown: String?) {
        synchronized(this) {
            result = r
            shownText = shown?.let { SentenceChunker.clean(it) }?.takeIf { it.isNotBlank() }
            dirty = true
        }
        save()
    }

    /**
     * 之前念的那几句不是给用户的回答(CONV-19:像是模型想的过程,被收回了):不记,已经存的那一行删掉。
     * 之后这一轮真的回答照常记进同一行。调的人要保证收回之前排上的句子不再报 [onPlayed]。
     */
    fun retract() {
        synchronized(this) {
            played.clear(); startMs = 0; endMs = 0; spoken = false; interrupted = false; shownText = null; result = null; dirty = true
        }
        scope.launch {
            lock.withLock {
                // 这时候又有了要记的(真的回答已经开始念了):那一行已经是新的,不删
                if (entity() != null) return@withLock
                try { RecordStore.get(app).dropAssistantTurn(id) } catch (ex: Exception) { Logger.w(TAG, "删 AAC 的话出错: ${ex.javaClass.simpleName}") }
            }
        }
    }

    /**
     * 要停下了(在 [SpeechOut.stop] 之前调):还有没念完的,就只记念到的。
     * @param stillArriving 回答还在出(模型没写完)就被停下:不管这一刻有没有声音,这一轮都只记念到的。
     *   之后可以用 [onAnswer] 补上是谁答的、查没查记录(文字不会变成整段)
     */
    fun onStopped(stillArriving: Boolean = false) {
        if (!stillArriving && !SpeechOut.speaking.value) return
        val nothingSaid = synchronized(this) { interrupted = true; dirty = true; played.isEmpty() }
        if (nothingSaid) {
            // 一句都没念出来就停了:之前按"整段"存过的那一行删掉(正在念的那半句播停时还会再存)
            scope.launch { lock.withLock { try { RecordStore.get(app).dropAssistantTurn(id) } catch (ex: Exception) { Logger.w(TAG, "删 AAC 的话出错: ${ex.javaClass.simpleName}") } } }
            return
        }
        save()
    }

    private fun entity(): AssistantTurnEntity? = synchronized(this) {
        // 念出来的、被停了的:只记念到的;没被停的:记整段(屏幕上就是整段)
        val text = when {
            interrupted || shownText == null -> joinSentences(played)
            else -> shownText!!
        }
        if (text.isBlank()) return null
        val now = System.currentTimeMillis()
        val s = if (startMs > 0) startMs else now
        val r = result
        AssistantTurnEntity(
            id = id, threadId = threadId, seq = seq,
            startMs = s, endMs = maxOf(s, if (endMs > 0) endMs else s),
            replyToStartMs = replyFromMs, replyToEndMs = replyToMs,
            text = text,
            language = language(text),
            spoken = spoken, interrupted = interrupted,
            lookedUp = r?.lookedUp == true,
            sources = RecordStore.assistantSpansJson(r?.shownSpans.orEmpty()),
            generator = if (fromModel) r?.generator else null,
            fallbackFrom = if (fromModel) r?.fallbackGenerator else null,
            promptVersion = if (fromModel && r != null) PROMPT_VERSION else null,
            createdAt = createdAt, updatedAt = now,
        )
    }

    private fun save() {
        if (entity() == null) return
        scope.launch {
            lock.withLock {
                // 轮到存的时候再取一次:存的总是最新的样子(中间被收回了就不存)
                val e = entity() ?: return@withLock
                try {
                    if (!RecordStore.get(app).saveAssistantTurn(e)) Logger.i(TAG, "AAC 的这一轮碰到忘掉的时间段,没记")
                } catch (ex: Exception) {
                    Logger.w(TAG, "记 AAC 的话出错: ${ex.javaClass.simpleName}")
                }
            }
        }
    }

    companion object {
        private const val TAG = "AssistantTurn"
        const val PROMPT_VERSION = "conv-1"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val lock = Mutex()

        fun language(text: String): String {
            val r = LangText.chineseCharRatio(text)
            return when {
                r >= 0.7f -> "zh"
                r <= 0.05f -> "en"
                else -> "mixed"
            }
        }

        /** 中文句子直接接上,英文句子之间空一格 */
        fun joinSentences(s: List<String>): String = buildString {
            for (x in s) {
                if (isNotEmpty() && !(last().code > 0x2e80 || x.firstOrNull()?.code ?: 0 > 0x2e80)) append(' ')
                append(x)
            }
        }
    }
}
