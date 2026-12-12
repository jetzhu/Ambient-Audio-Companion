package com.jetzhu.aac.converse

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.jetzhu.aac.audio.ConversationFeed
import com.jetzhu.aac.audio.ConversationSink
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore

/**
 * 唤醒词(CONV-18,第 7.1 节):开着时,看时间线实时转写出来的字(在途的和定稿的),听到就开始对话。
 * 只在录音时有字;对话已经在进行时不看。日志里不写听到的字。
 */
object HotWordWatch : ConversationSink {
    private const val TAG = "HotWord"
    @Volatile private var hot: HotWord? = null
    private lateinit var app: Context
    private val main = Handler(Looper.getMainLooper())

    /** App 启动时、开关或词表改了以后调一次 */
    fun refresh(context: Context) {
        app = context.applicationContext
        val on = ApiKeyStore.isConvHotWordOn(app)
        hot = if (on) HotWord(HotWord.parse(ApiKeyStore.getConvHotWords(app))).takeUnless { it.isEmpty } else null
        ConversationFeed.hotWord = if (hot != null) this else null
        Logger.i(TAG, if (hot != null) "唤醒词开着" else "唤醒词关着")
    }

    /** 现在开着(词表不空) */
    val active: Boolean get() = hot != null

    /** 对话用:去掉这一轮开头到唤醒词为止的字 */
    fun strip(text: String): String = hot?.stripLeading(text) ?: text

    override fun onInterim(text: String) = check(text, final = false)

    override fun onSentence(text: String, startMs: Long, endMs: Long) = check(text, final = true)

    private fun check(text: String, final: Boolean) {
        val h = hot ?: return
        if (ConversationController.isOn) { h.onText("", final, System.currentTimeMillis()); return }
        if (!h.onText(text, final, System.currentTimeMillis())) return
        Logger.i(TAG, "听到唤醒词,开始对话")
        main.post { if (!ConversationController.isOn) ConversationController.start(app, byHotWord = true) }
    }
}
