package com.jetzhu.aac.converse

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.jetzhu.aac.audio.ConversationFeed
import com.jetzhu.aac.audio.ConversationSink
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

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
        ensureHanToLatin()
        val on = ApiKeyStore.isConvHotWordOn(app)
        hot = if (on) build(app) else null
        ConversationFeed.hotWord = if (hot != null || probe != null) this else null
        Logger.i(TAG, if (hot != null) "唤醒词开着" else "唤醒词关着")
    }

    /** 按设置里的表和"读音相近也算"建一个;表是空的返回 null */
    fun build(context: Context): HotWord? =
        HotWord(HotWord.parse(ApiKeyStore.getConvHotWords(context)), soundAlike = ApiKeyStore.isConvHotWordSoundAlike(context)).takeUnless { it.isEmpty }

    /** 汉字读音用系统自带的 ICU 转成拼音(Android 10 起都有) */
    fun ensureHanToLatin() {
        if (SoundKey.hanToLatin != null) return
        try {
            val t = android.icu.text.Transliterator.getInstance("Han-Latin; Latin-ASCII")
            SoundKey.hanToLatin = { s -> synchronized(t) { t.transliterate(s) } }
        } catch (e: Exception) {
            Logger.w(TAG, "汉字转拼音用不了,汉字按原字比: ${e.javaClass.simpleName}")
        }
    }

    /**
     * 「试一试」(第 7.1 节):对话框开着时,实时转写出来的每段字都交给 [listener](不管唤醒词开没开),
     * 期间听到唤醒词也不开始对话。对话框关了调 [stopProbe]。
     */
    @Volatile private var probe: ((text: String, final: Boolean) -> Unit)? = null
    fun startProbe(context: Context, listener: (text: String, final: Boolean) -> Unit) {
        app = context.applicationContext
        ensureHanToLatin()
        probe = listener
        ConversationFeed.hotWord = this
        Logger.i(TAG, "试一试:开始")
    }
    fun stopProbe() {
        if (probe == null) return
        probe = null
        refresh(app)
        Logger.i(TAG, "试一试:结束")
    }

    /** 测试用(debug 动作 hw_test):不看开关,先按词表开着,[ms] 毫秒后按开关恢复。只在内存里,不改设置。 */
    @Volatile var debugSpy = false
    fun debugForce(context: Context, ms: Long) {
        app = context.applicationContext
        ensureHanToLatin()
        hot = build(app)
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
        probe?.let { try { it(text, false) } catch (_: Throwable) {}; return }
        check(text, final = false)
    }

    override fun onSentence(text: String, startMs: Long, endMs: Long) {
        // 测试时才写:很短的定稿句(放的测试声音认成了什么);长的不写
        if (debugSpy && text.length <= 30) Logger.i(TAG, "测试:定稿「$text」")
        probe?.let { try { it(text, true) } catch (_: Throwable) {}; return }
        check(text, final = true)
    }

    /**
     * 这次对话是按读音相近的唤醒词开始的:对上的那几个字(「对话」页上显示「听到:……(读音相近)」,让人知道为什么开始了)。
     * 只在内存里、只给界面看:不写日志、不存;写法一模一样或者不是唤醒词开始的对话是 null。
     */
    private val _heard = MutableStateFlow<String?>(null)
    val heard: StateFlow<String?> = _heard.asStateFlow()
    fun clearHeard() { _heard.value = null }

    private fun check(text: String, final: Boolean) {
        val h = hot ?: return
        if (ConversationController.isOn) { h.onText("", final, System.currentTimeMillis()); return }
        if (!h.onText(text, final, System.currentTimeMillis())) return
        val m = h.lastMatch
        val bySound = m?.bySound == true
        Logger.i(TAG, "听到唤醒词,开始对话" + if (bySound) "(读音相近)" else "")
        val heardText = if (bySound) m!!.heard(text).trim() else null
        main.post {
            if (ConversationController.isOn) return@post
            _heard.value = heardText
            ConversationController.start(app, byHotWord = true)
        }
    }
}
