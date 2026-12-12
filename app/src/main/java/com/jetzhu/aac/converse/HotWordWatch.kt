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

    /** 测试用(debug 动作 hw_test):不看开关,先按词表开着,[ms] 毫秒后按开关恢复。只在内存里,不改设置。 */
    @Volatile var debugSpy = false
    fun debugForce(context: Context, ms: Long) {
        app = context.applicationContext
        hot = HotWord(HotWord.parse(ApiKeyStore.getConvHotWords(app))).takeUnless { it.isEmpty }
        ConversationFeed.hotWord = if (hot != null) this else null
        debugSpy = true
        Logger.i(TAG, "测试:唤醒词临时开着 ${ms / 1000} 秒")
        main.postDelayed({ debugSpy = false; refresh(app) }, ms)
    }

    /** 现在开着(词表不空) */
    val active: Boolean get() = hot != null

    /** 对话用:去掉这一轮开头到唤醒词为止的字 */
    fun strip(text: String): String = hot?.stripLeading(text) ?: text

    @Volatile private var lastSpied = ""
    override fun onInterim(text: String) {
        if (debugSpy && text.length <= 30 && text != lastSpied && text.isNotBlank()) { lastSpied = text; Logger.i(TAG, "测试:在途「$text」") }
        check(text, final = false)
    }

    override fun onSentence(text: String, startMs: Long, endMs: Long) {
        // 测试时才写:很短的定稿句(放的测试声音认成了什么);长的不写
        if (debugSpy && text.length <= 30) Logger.i(TAG, "测试:定稿「$text」")
        check(text, final = true)
    }

    private fun check(text: String, final: Boolean) {
        val h = hot ?: return
        if (ConversationController.isOn) { h.onText("", final, System.currentTimeMillis()); return }
        if (!h.onText(text, final, System.currentTimeMillis())) return
        Logger.i(TAG, "听到唤醒词,开始对话")
        main.post { if (!ConversationController.isOn) ConversationController.start(app, byHotWord = true) }
    }
}
