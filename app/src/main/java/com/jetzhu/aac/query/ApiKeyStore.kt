package com.jetzhu.aac.query

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/**
 * Anthropic API key + 模型选择的加密存储。
 *
 * 用 AndroidX EncryptedSharedPreferences 包装 — 与 Step 2 的 EncryptedFile 走同一套
 * MasterKey(AES256_GCM,Keystore-backed)。卸载 App 时数据一并清除。
 *
 * v0.1 玩具版:不与系统密码挂钩,Keystore 自动管。
 * v0.2 计划:Argon2id 派生 + 用户口令,见 FRD。
 */
object ApiKeyStore {

    private const val PREFS_NAME = "aac_secure_settings"
    private const val KEY_API_KEY = "anthropic_api_key"
    private const val KEY_MODEL = "selected_model"
    private const val KEY_SLICE_DURATION_MS = "slice_duration_ms"
    private const val KEY_TRANSCRIPTION_LANG = "transcription_language"
    private const val KEY_PRIMARY_LANG = "auto_primary_lang"     // AUTO 模式:首要语言
    private const val KEY_SECONDARY_LANG = "auto_secondary_lang" // AUTO 模式:辅助语言
    private const val KEY_DETECT_LOW = "auto_detect_low"         // 双跑下阈值
    private const val KEY_DETECT_HIGH = "auto_detect_high"       // 双跑上阈值
    private const val KEY_CONSENT_ACCEPTED = "consent_accepted"  // 首次同意屏
    private const val KEY_AUTO_START_RECORDING = "auto_start_recording" // 启动自动录音
    private const val KEY_PAUSE_DURATION_MS = "pause_duration_ms"       // 每次暂停时长
    private const val KEY_VAD_SILENCE_MS = "vad_silence_ms"             // VAD 句尾静音阈值

    /** VAD 句尾静音三档预设 */
    enum class VadSensitivity(val silenceMs: Int, val label: String, val hint: String) {
        READING(300, "朗读 / 念稿", "连贯朗读,句间停顿短(300ms)"),
        MEETING(500, "会议 / 汇报", "默认 — 大多数场景(500ms)"),
        CONVERSATION(800, "日常对话", "自然交流,句间停顿长(800ms)");
        companion object {
            fun fromMs(ms: Int): VadSensitivity = entries.find { it.silenceMs == ms } ?: MEETING
        }
    }

    /** 每次"暂停"动作的时长选项 */
    enum class PauseDuration(val ms: Long, val label: String) {
        FIVE_MIN(5 * 60_000L, "5 分钟"),
        TEN_MIN(10 * 60_000L, "10 分钟"),
        FIFTEEN_MIN(15 * 60_000L, "15 分钟"),
        THIRTY_MIN(30 * 60_000L, "30 分钟");
        companion object {
            fun fromMs(ms: Long): PauseDuration = entries.find { it.ms == ms } ?: TEN_MIN
        }
    }

    const val DEFAULT_PRIMARY_LANG = "zh"
    const val DEFAULT_SECONDARY_LANG = "en"
    // 真英文段 detect prob 常在 0.55-0.65,low=0.5 让灰色区扩大到 0.5-0.8 都走双跑
    const val DEFAULT_DETECT_LOW = 0.50f
    const val DEFAULT_DETECT_HIGH = 0.80f

    /** AUTO 模式可选的语言列表(下拉) */
    val AUTO_LANG_CHOICES = listOf("zh", "en")

    /**
     * Whisper 转写时传给 native 的 language hint。
     * @param whisperHint 给 Whisper 的字符串(null = 自动检测,JNI 端会 detect_language)
     */
    enum class TranscriptionLanguage(
        val whisperHint: String?,
        val label: String,
        val hint: String,
    ) {
        CHINESE("zh", "中文优先(默认)", "中文段最准;英文会强行音译"),
        ENGLISH("en", "英文优先", "英文段最准;中文会被强译"),
        AUTO(null, "自动检测", "推荐双语用户;每段独立判断 zh/en");

        companion object {
            fun fromKey(key: String?): TranscriptionLanguage =
                entries.find { it.name == key } ?: CHINESE
        }
    }

    /** 录音切片时长选项 */
    enum class SliceDuration(val ms: Long, val label: String, val hint: String) {
        SHORT(60_000L, "短(1 分钟)", "更早看到转写,但磁盘 IO 频率高"),
        MEDIUM(3 * 60_000L, "中(3 分钟)", "推荐 — 平衡延时和性能"),
        LONG(15 * 60_000L, "长(15 分钟)", "省电,适合稳态长跑");

        companion object {
            fun fromMs(ms: Long): SliceDuration = entries.find { it.ms == ms } ?: MEDIUM
        }
    }

    @Volatile
    private var prefs: SharedPreferences? = null

    private fun getPrefs(context: Context): SharedPreferences {
        return prefs ?: synchronized(this) {
            prefs ?: createPrefs(context).also { prefs = it }
        }
    }

    private fun createPrefs(context: Context): SharedPreferences {
        val app = context.applicationContext
        val masterKey = MasterKey.Builder(app)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        return EncryptedSharedPreferences.create(
            app,
            PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    fun getApiKey(context: Context): String? =
        getPrefs(context).getString(KEY_API_KEY, null)?.takeIf { it.isNotBlank() }

    fun setApiKey(context: Context, key: String) {
        getPrefs(context).edit().putString(KEY_API_KEY, key.trim()).apply()
    }

    fun hasApiKey(context: Context): Boolean = getApiKey(context) != null

    fun getModel(context: Context): String =
        getPrefs(context).getString(KEY_MODEL, ClaudeProvider.DEFAULT_MODEL)
            ?.takeIf { it.isNotBlank() }
            ?: ClaudeProvider.DEFAULT_MODEL

    fun setModel(context: Context, model: String) {
        getPrefs(context).edit().putString(KEY_MODEL, model).apply()
    }

    fun getSliceDurationMs(context: Context): Long {
        return getPrefs(context).getLong(KEY_SLICE_DURATION_MS, SliceDuration.MEDIUM.ms)
    }

    fun setSliceDurationMs(context: Context, ms: Long) {
        getPrefs(context).edit().putLong(KEY_SLICE_DURATION_MS, ms).apply()
    }

    fun getTranscriptionLanguage(context: Context): TranscriptionLanguage =
        TranscriptionLanguage.fromKey(getPrefs(context).getString(KEY_TRANSCRIPTION_LANG, null))

    fun setTranscriptionLanguage(context: Context, lang: TranscriptionLanguage) {
        getPrefs(context).edit().putString(KEY_TRANSCRIPTION_LANG, lang.name).apply()
    }

    /** AUTO 模式:首要语言(detect 出此语言时直接用,不管 prob)*/
    fun getPrimaryLanguage(context: Context): String =
        getPrefs(context).getString(KEY_PRIMARY_LANG, DEFAULT_PRIMARY_LANG) ?: DEFAULT_PRIMARY_LANG

    fun setPrimaryLanguage(context: Context, code: String) {
        getPrefs(context).edit().putString(KEY_PRIMARY_LANG, code).apply()
    }

    /** AUTO 模式:辅助语言(detect 出此语言时按 prob 决策)*/
    fun getSecondaryLanguage(context: Context): String =
        getPrefs(context).getString(KEY_SECONDARY_LANG, DEFAULT_SECONDARY_LANG) ?: DEFAULT_SECONDARY_LANG

    fun setSecondaryLanguage(context: Context, code: String) {
        getPrefs(context).edit().putString(KEY_SECONDARY_LANG, code).apply()
    }

    /** detect 辅助语言时,prob ≤ low 直接 fallback 首要(灰色区下界)*/
    fun getDetectLowThreshold(context: Context): Float =
        getPrefs(context).getFloat(KEY_DETECT_LOW, DEFAULT_DETECT_LOW)

    fun setDetectLowThreshold(context: Context, t: Float) {
        getPrefs(context).edit().putFloat(KEY_DETECT_LOW, t).apply()
    }

    /** detect 辅助语言时,prob > high 直接用辅助(灰色区上界)。low<prob≤high 双跑。 */
    fun getDetectHighThreshold(context: Context): Float =
        getPrefs(context).getFloat(KEY_DETECT_HIGH, DEFAULT_DETECT_HIGH)

    fun setDetectHighThreshold(context: Context, t: Float) {
        getPrefs(context).edit().putFloat(KEY_DETECT_HIGH, t).apply()
    }

    /** 首次启动同意屏 — true 表示用户已确认风险并进入主界面 */
    fun hasConsented(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_CONSENT_ACCEPTED, false)

    fun setConsented(context: Context, ok: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_CONSENT_ACCEPTED, ok).apply()
    }

    /** App 启动后是否自动开始录音(默认 false)*/
    fun getAutoStartRecording(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_AUTO_START_RECORDING, false)

    fun setAutoStartRecording(context: Context, b: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_AUTO_START_RECORDING, b).apply()
    }

    /** 每次"暂停"按钮触发的暂停时长 */
    fun getPauseDurationMs(context: Context): Long =
        getPrefs(context).getLong(KEY_PAUSE_DURATION_MS, PauseDuration.TEN_MIN.ms)

    fun setPauseDurationMs(context: Context, ms: Long) {
        getPrefs(context).edit().putLong(KEY_PAUSE_DURATION_MS, ms).apply()
    }

    /** VAD 句尾静音阈值(ms),Scheduler 解码后切句用 */
    fun getVadSilenceMs(context: Context): Int =
        getPrefs(context).getInt(KEY_VAD_SILENCE_MS, VadSensitivity.MEETING.silenceMs)

    fun setVadSilenceMs(context: Context, ms: Int) {
        getPrefs(context).edit().putInt(KEY_VAD_SILENCE_MS, ms).apply()
    }

    fun clearAll(context: Context) {
        getPrefs(context).edit().clear().apply()
    }
}
