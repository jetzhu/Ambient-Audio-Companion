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

    fun clearAll(context: Context) {
        getPrefs(context).edit().clear().apply()
    }
}
