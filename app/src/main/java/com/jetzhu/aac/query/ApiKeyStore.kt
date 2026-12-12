package com.jetzhu.aac.query

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.jetzhu.aac.R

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
    private const val KEY_CONSENT_VERSION = "consent_version"    // 已同意的同意屏文本版本(见 CONSENT_VERSION)
    private const val KEY_AUTO_START_RECORDING = "auto_start_recording" // 启动自动录音
    private const val KEY_START_ON_BOOT = "start_on_boot"              // 手机开机后自己启动
    private const val KEY_AUDIO_RETENTION = "audio_retention"           // 音频至少保留多久(未设 = 30 天)
    private const val KEY_AUDIO_MAX_KEEP = "audio_max_keep"             // 音频最多保留多久(未设 = 60 天)
    private const val KEY_TEXT_BUDGET = "text_budget"                   // 手机上文字记录的空间上限
    private const val KEY_RETENTION_SINCE = "retention_active_since"    // 本机第一次启用自动清理的时间(缓冲期起点)
    private const val KEY_RETENTION_LAST_RUN = "retention_last_run"     // 上次自动清理的时间
    private const val KEY_PAUSE_DURATION_MS = "pause_duration_ms"       // 每次暂停时长
    private const val KEY_VAD_SILENCE_MS = "vad_silence_ms"             // VAD 句尾静音阈值
    private const val KEY_PRIMARY_STT = "primary_stt_model"             // 主(实时)STT 模型
    private const val KEY_OFFLINE_STT = "offline_stt_model"             // 高质量离线重转模型
    private const val KEY_REPASS_TRIGGER = "repass_trigger"             // 高质量重转触发时机(尽快/Wi-Fi+充电/手动)
    private const val KEY_STT_INPUT_LOCALE = "stt_input_locale"         // Google SODA 输入识别语言(仅 Google 用)
    private const val KEY_TRANSLATION_ENABLED = "translation_enabled"   // 输出翻译总开关(默认关)
    private const val KEY_TRANSLATION_MODE = "translation_mode"         // 扁平 5 选项(含目标语言)
    private const val KEY_TRANSLATION_BACKEND = "translation_backend"   // 翻译后端 ML Kit/Claude/Qwen
    private const val KEY_GEMINI_API_KEY = "gemini_api_key"             // Google AI Studio key(AIza…)
    private const val KEY_OPENROUTER_API_KEY = "openrouter_api_key"     // OpenRouter key(sk-or-…)
    private const val KEY_OPENROUTER_MODEL = "openrouter_model"         // OpenRouter 模型 slug(vendor/model)
    private const val KEY_LLM_CLAUDE_ENABLED = "llm_claude_enabled"     // 云端 LLM 兜底链:Claude 开关
    private const val KEY_LLM_GEMINI_ENABLED = "llm_gemini_enabled"     // 云端 LLM 兜底链:Gemini 开关
    private const val KEY_LLM_OPENROUTER_ENABLED = "llm_openrouter_enabled" // 云端 LLM 兜底链:OpenRouter 开关
    private const val KEY_LLM_FALLBACK_ORDER = "llm_fallback_order"     // 兜底顺序(CSV of LlmProviderId.name)
    private const val KEY_LOCAL_LLM_URL = "local_llm_url"               // 自建 / 本地 LLM 地址(用户填的原样)
    private const val KEY_LOCAL_LLM_MODEL = "local_llm_model"           // 自建 / 本地 LLM 模型名
    private const val KEY_LOCAL_LLM_KEY = "local_llm_key"               // 自建 / 本地 LLM 的 Bearer token(可空)
    private const val KEY_LLM_LOCAL_ENABLED = "llm_local_enabled"       // LLM 兜底链:自建 / 本地 开关
    private const val KEY_LOCAL_LLM2_URL = "local_llm2_url"             // 第二个自己的模型(备用):地址
    private const val KEY_LOCAL_LLM2_MODEL = "local_llm2_model"         // 第二个自己的模型:模型名
    private const val KEY_LOCAL_LLM2_KEY = "local_llm2_key"             // 第二个自己的模型:Bearer token(可空)
    private const val KEY_LLM_LOCAL2_ENABLED = "llm_local2_enabled"     // LLM 兜底链:第二个自己的模型 开关
    private const val KEY_LOCAL_LLM_MORE_URLS = "local_llm_more_urls"   // 自己的模型的其它地址(每行一个,排在第一个地址后面)
    private const val KEY_LOCAL_LLM2_MORE_URLS = "local_llm2_more_urls" // 第二个自己的模型的其它地址
    private const val KEY_LOCAL_LLM_LINK = "local_llm_link"             // 自己的模型的直连码(是钥匙,和 key 一样对待)
    private const val KEY_LOCAL_LLM2_LINK = "local_llm2_link"           // 第二个自己的模型的直连码
    private const val KEY_TAILSCALE_WAKE = "tailscale_wake"             // 连不上 tailnet 地址时,自动请 Tailscale 连接
    private const val KEY_DASHSCOPE_API_KEY = "dashscope_api_key"       // 阿里云 DashScope key(Qwen3-ASR)
    private const val KEY_CLOUDSTT_GEMINI_ENABLED = "cloudstt_gemini_enabled"       // 云端 STT:Gemini 开关
    private const val KEY_CLOUDSTT_DASHSCOPE_ENABLED = "cloudstt_dashscope_enabled" // 云端 STT:DashScope 开关
    private const val KEY_CLOUDSTT_ORDER = "cloudstt_fallback_order"    // 云端 STT 兜底顺序(CSV)
    private const val KEY_REALTIME_STT_CLOUD = "realtime_stt_cloud"     // 实时转写用云端(关本地,最高质量)
    private const val KEY_SELECTED_PROFILE = "selected_profile"         // 用途预设(Profile);手动改工作流→CUSTOM
    private const val KEY_KEEP_AUDIO = "keep_audio"                     // 是否保留音频落盘(仅文字模式=false)
    private const val KEY_NOTES_REMOTE = "notes_remote_llm"             // 允许云端模型写笔记(NOTE-13)
    private const val KEY_ASK_REMOTE = "ask_remote_llm"                 // 允许云端模型回答(提问和对话,QA-3a、CONV-9)
    private const val KEY_ASK_PICK = "ask_model_pick"                   // 问答页上选的模型;没有 =「无」(跟设置里的顺序)
    private const val KEY_CONV_PAUSE = "conv_pause_ms"                  // 停顿多久算说完(CONV-4)
    private const val KEY_CONV_START_ON_OPEN = "conv_start_on_open"     // 进「对话」页就开始对话(默认关)
    private const val KEY_CONV_LOCKED_CHAT_ONLY = "conv_locked_chat_only" // 锁屏时只聊天,查记录要先解锁(默认关)
    private const val KEY_CONV_RATE = "conv_speech_rate"                // 念回答的语速(CONV-13)
    private const val KEY_CONV_RECORDS_TEXT_ONLY = "conv_records_text_only" // 来自记录的回答外放时只显示文字(默认关)
    private const val KEY_CONV_HOTWORD_ON = "conv_hotword_on"           // 唤醒词(CONV-18;开关在「对话」页上,默认关)
    private const val KEY_CONV_HOTWORDS = "conv_hotwords"               // 唤醒词表:一行一种识别器会写成的样子
    private const val KEY_CONV_HOTWORD_SOUND = "conv_hotword_sound"     // 唤醒词读音相近也算(默认开)
    private const val KEY_CONV_ECHO_CANCEL = "conv_echo_cancel"         // 外放时开口打断(回声消除,C7;真机量过之前默认关)
    private const val KEY_CONV_BARGE_IN = "conv_barge_in"               // AAC 说话时可以开口打断:自动(默认)/ 从不(C8)
    private const val KEY_NOTES_CALLS = "notes_calls_day"               // 今天为写笔记问了几次模型("yyyy-MM-dd:次数")
    // 近端 PC companion(ADR-018,slice 2):配对换来的连接信息 + 开关
    private const val KEY_COMPANION_NAME = "companion_name"
    private const val KEY_COMPANION_HOST = "companion_host"
    private const val KEY_COMPUTER_LINK = "computer_link_code"
    private const val KEY_SYNC_TEXT_ON_MOBILE = "sync_text_on_mobile"
    private const val KEY_COMPANION_PORT = "companion_port"
    private const val KEY_COMPANION_TOKEN = "companion_token"
    private const val KEY_COMPANION_ENABLED = "companion_enabled"
    private const val KEY_COMPANION_ID = "companion_id"           // 服务器持久实例 ID(slice 3a;只认身份不认 IP)
    private const val KEY_COMPANION_CERT_FP = "companion_cert_fp" // 自签证书 SHA-256 指纹(slice 4;pin)

    /** VAD 句尾静音三档预设 */
    enum class VadSensitivity(val silenceMs: Int, val labelRes: Int, val hintRes: Int) {
        READING(300, R.string.vad_reading_label, R.string.vad_reading_hint),
        MEETING(500, R.string.vad_meeting_label, R.string.vad_meeting_hint),
        CONVERSATION(800, R.string.vad_conv_label, R.string.vad_conv_hint);
        companion object {
            fun fromMs(ms: Int): VadSensitivity = entries.find { it.silenceMs == ms } ?: MEETING
        }
    }

    /**
     * "暂停"入口单位 + 暂停态步进的细调步长。默认 1 分钟(命中"临时听一下")。
     * 暂停态的预设/比例快调不走这个枚举,见 RecordCapsule。
     */
    enum class PauseDuration(val ms: Long, val label: String) {
        ONE_MIN(60_000L, "1 分钟"),
        FIVE_MIN(5 * 60_000L, "5 分钟"),
        TEN_MIN(10 * 60_000L, "10 分钟"),
        FIFTEEN_MIN(15 * 60_000L, "15 分钟"),
        THIRTY_MIN(30 * 60_000L, "30 分钟");
        companion object {
            fun fromMs(ms: Long): PauseDuration = entries.find { it.ms == ms } ?: ONE_MIN
        }
    }

    /**
     * 输出翻译显示模式(扁平 5 选项,目标语言**显式**;默认关闭=ORIGINAL)。
     * 顶栏 [显示▾] 一点到位,无三轴无效组合。翻译引擎 = ML Kit 端侧。
     *
     * @param translate 是否需要翻译
     * @param bilingual 双语(原文+译文两行)vs 仅译文一行
     * @param target 目标语言 "zh"/"en";ORIGINAL 为 null
     */
    enum class TransMode(
        val labelRes: Int,
        val translate: Boolean,
        val bilingual: Boolean,
        val target: String?,
    ) {
        ORIGINAL(R.string.trans_mode_original, false, false, null),
        TRANS_ZH(R.string.trans_mode_zh, true, false, "zh"),
        TRANS_EN(R.string.trans_mode_en, true, false, "en"),
        BI_ZH(R.string.trans_mode_bi_zh, true, true, "zh"),
        BI_EN(R.string.trans_mode_bi_en, true, true, "en");

        companion object {
            fun fromKey(key: String?): TransMode = entries.find { it.name == key } ?: ORIGINAL
        }
    }

    /** 翻译后端(三档,默认 ML Kit)。 */
    enum class TransBackend(val labelRes: Int) {
        MLKIT(R.string.backend_mlkit),
        CLAUDE(R.string.backend_claude),
        QWEN_LOCAL(R.string.backend_qwen);
        companion object {
            fun fromKey(key: String?): TransBackend = entries.find { it.name == key } ?: MLKIT
        }
    }

    /**
     * 文本 LLM 提供方(翻译 / 问答兜底链)。顺序与开关由用户在设置里配,实际链路见 [getLlmChain]。
     * 用哪家、用谁的 key、还是用自己的模型,都是用户在 App 里的配置(D13):
     * - LOCAL → [getLocalLlm]:用户自己的模型服务(填地址 + 模型名,key 可空),文本不出自己的设备
     * - CLAUDE → [getApiKey](anthropic,sk-ant-…)
     * - GEMINI → [getGeminiKey](AI Studio,AIza…)
     * - OPENROUTER → [getOpenRouterKey](sk-or-…)
     */
    enum class LlmProviderId(val labelRes: Int) {
        CLAUDE(R.string.llm_claude),
        GEMINI(R.string.llm_gemini),
        OPENROUTER(R.string.llm_openrouter),
        LOCAL(R.string.llm_local),

        /** 第二个自己的模型(备用):第一个连不上时轮到它,可以是 Tailscale 里的另一台机器 */
        LOCAL_2(R.string.llm_local_2);

        /** 是不是用户自己的模型(而不是云端服务商) */
        val isOwnModel: Boolean get() = this == LOCAL || this == LOCAL_2

        companion object {
            fun fromName(n: String?): LlmProviderId? = entries.find { it.name == n }
        }
    }

    /** 兜底顺序默认值:自己的模型 → 第二个自己的模型(都是配了才生效)→ Claude → Gemini → OpenRouter */
    private val DEFAULT_LLM_ORDER = listOf(
        LlmProviderId.LOCAL, LlmProviderId.LOCAL_2,
        LlmProviderId.CLAUDE, LlmProviderId.GEMINI, LlmProviderId.OPENROUTER,
    )

    /**
     * 把存下来的顺序补成全集(新版本新增的档,旧的存档里没有)。
     * 自己的模型排最前(和默认顺序一致):配了它的人要的就是先用它;没配时它不进链,排哪都无害。
     * 第二个自己的模型紧跟在第一个后面:第一个连不上时先试它,再轮到云端。
     */
    internal fun normalizeLlmOrder(saved: List<LlmProviderId>): List<LlmProviderId> {
        var order = saved.distinct()
        if (LlmProviderId.LOCAL !in order) order = listOf(LlmProviderId.LOCAL) + order
        if (LlmProviderId.LOCAL_2 !in order) {
            val at = order.indexOf(LlmProviderId.LOCAL) + 1
            order = order.take(at) + LlmProviderId.LOCAL_2 + order.drop(at)
        }
        return order + LlmProviderId.entries.filter { it !in order }
    }

    /**
     * 云端高质量 STT 提供方(离线重转用,第二刀)。
     * - GEMINI → 复用 [getGeminiKey](与文本侧同一把)
     * - DASHSCOPE → [getDashScopeKey](Qwen3-ASR-Flash,中文/混说最强;数据出境)
     */
    enum class CloudSttProviderId(val labelRes: Int) {
        GEMINI(R.string.llm_gemini),
        DASHSCOPE(R.string.stt_dashscope);
        companion object {
            fun fromName(n: String?): CloudSttProviderId? = entries.find { it.name == n }
        }
    }

    /** 云端 STT 兜底顺序默认值:Gemini → DashScope */
    private val DEFAULT_CLOUDSTT_ORDER = listOf(
        CloudSttProviderId.GEMINI, CloudSttProviderId.DASHSCOPE,
    )

    /**
     * 用途预设(ADR-016 区 A)。选一个 → [applyProfile] 自动配置工作流多个选项;
     * 手动改 B 区任一项 → CUSTOM。映射到现有旋钮(PC 近端未就的格子退化端侧;
     * 仅文字「丢音频」是阶段④,暂等同 NONE 重转 + 关翻译)。
     *
     * @param labelRes 预设名  @param descRes 一行「满足谁/用途」
     */
    enum class Profile(val labelRes: Int, val descRes: Int) {
        PRIVACY(R.string.profile_privacy, R.string.profile_privacy_desc),
        FAST(R.string.profile_fast, R.string.profile_fast_desc),
        QUALITY(R.string.profile_quality, R.string.profile_quality_desc),
        CHEAP(R.string.profile_cheap, R.string.profile_cheap_desc),
        TEXT_ONLY(R.string.profile_textonly, R.string.profile_textonly_desc),
        CUSTOM(R.string.profile_custom, R.string.profile_custom_desc);
        companion object {
            fun fromName(n: String?): Profile = entries.find { it.name == n } ?: CUSTOM
            /** 可选(给用户点)的预设 = 除 CUSTOM 外全部 */
            val selectable: List<Profile> get() = entries.filter { it != CUSTOM }
        }
    }

    /**
     * 每供应商速率上限 RPM(B-ui)。key 用 RateLimiter 的桶名:claude/gemini/openrouter/dashscope。
     * 0 = 自动(由 RateLimiter 用默认 + AIMD 据 429 学习)。
     */
    fun getRpm(context: Context, providerKey: String): Int =
        getPrefs(context).getInt("rpm_$providerKey", 0)

    fun setRpm(context: Context, providerKey: String, rpm: Int) {
        getPrefs(context).edit().putInt("rpm_$providerKey", rpm.coerceAtLeast(0)).apply()
    }

    /** 是否保留音频落盘(默认 true)。「仅文字」模式 = false:转写照常,音频不编码不落盘。 */
    fun getKeepAudio(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_KEEP_AUDIO, true)

    fun setKeepAudio(context: Context, b: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_KEEP_AUDIO, b).apply()
    }

    // --- 保留与清理(CAP-7 / STO-3 / STO-3a;规则见 records/RetentionManager)---

    /**
     * 音频在手机上**至少**保留多久(没到这个天数的一律不删,哪怕 PC 已经存好)。默认 30 天。
     * 转写不受影响:被清的只是音频。
     */
    enum class AudioRetention(val key: String, val days: Int?, val labelRes: Int) {
        DAYS_7("7d", 7, R.string.retention_audio_7d),
        DAYS_30("30d", 30, R.string.retention_audio_30d),
        DAYS_90("90d", 90, R.string.retention_audio_90d),
        DAYS_365("365d", 365, R.string.retention_audio_365d),
        FOREVER("forever", null, R.string.retention_audio_forever);

        companion object {
            fun fromKey(key: String?): AudioRetention? = entries.find { it.key == key }
        }
    }

    val DEFAULT_AUDIO_RETENTION = AudioRetention.DAYS_30

    fun getAudioRetention(context: Context): AudioRetention =
        AudioRetention.fromKey(getPrefs(context).getString(KEY_AUDIO_RETENTION, null))
            ?: DEFAULT_AUDIO_RETENTION

    fun setAudioRetention(context: Context, r: AudioRetention) {
        getPrefs(context).edit().putString(KEY_AUDIO_RETENTION, r.key).apply()
    }

    /**
     * 音频在手机上**最多**保留多久:到了就删,哪怕 PC 还没确认保存、或还在等更好的重转。默认 60 天。
     * 比"至少保留"短的选项无效(按"至少保留"算)。NONE = 不设上限,一直等。
     */
    enum class AudioMaxKeep(val key: String, val days: Int?, val labelRes: Int) {
        DAYS_30("30d", 30, R.string.retention_audio_30d),
        DAYS_60("60d", 60, R.string.retention_audio_60d),
        DAYS_90("90d", 90, R.string.retention_audio_90d),
        DAYS_180("180d", 180, R.string.retention_audio_180d),
        DAYS_365("365d", 365, R.string.retention_audio_365d),
        NONE("none", null, R.string.retention_audio_max_none);

        companion object {
            val DEFAULT = DAYS_60
            fun fromKey(key: String?): AudioMaxKeep = entries.find { it.key == key } ?: DEFAULT
        }
    }

    fun getAudioMaxKeep(context: Context): AudioMaxKeep =
        AudioMaxKeep.fromKey(getPrefs(context).getString(KEY_AUDIO_MAX_KEEP, null))

    fun setAudioMaxKeep(context: Context, m: AudioMaxKeep) {
        getPrefs(context).edit().putString(KEY_AUDIO_MAX_KEEP, m.key).apply()
    }

    /** 手机上文字记录(转写 + 笔记 + 页面 + 检索索引)的空间上限。默认 1 GB。 */
    enum class TextBudget(val key: String, val bytes: Long, val labelRes: Int) {
        MB_250("250m", 250L shl 20, R.string.retention_text_250m),
        MB_500("500m", 500L shl 20, R.string.retention_text_500m),
        GB_1("1g", 1L shl 30, R.string.retention_text_1g),
        GB_2("2g", 2L shl 30, R.string.retention_text_2g),
        GB_5("5g", 5L shl 30, R.string.retention_text_5g);

        companion object {
            fun fromKey(key: String?): TextBudget = entries.find { it.key == key } ?: GB_1
        }
    }

    fun getTextBudget(context: Context): TextBudget =
        TextBudget.fromKey(getPrefs(context).getString(KEY_TEXT_BUDGET, null))

    fun setTextBudget(context: Context, b: TextBudget) {
        getPrefs(context).edit().putString(KEY_TEXT_BUDGET, b.key).apply()
    }

    /**
     * 本机第一次启用自动清理的时间;第一次调用时记下当前时间。
     * 自动清理从这之后过一段缓冲期才开始删音频,让刚升级上来的用户有时间先看一眼设置。
     */
    fun getRetentionActiveSince(context: Context, now: Long = System.currentTimeMillis()): Long {
        val p = getPrefs(context)
        val saved = p.getLong(KEY_RETENTION_SINCE, 0L)
        if (saved > 0L) return saved
        p.edit().putLong(KEY_RETENTION_SINCE, now).apply()
        return now
    }

    fun getRetentionLastRun(context: Context): Long = getPrefs(context).getLong(KEY_RETENTION_LAST_RUN, 0L)

    fun setRetentionLastRun(context: Context, at: Long) {
        getPrefs(context).edit().putLong(KEY_RETENTION_LAST_RUN, at).apply()
    }

    /**
     * 允许云端模型写笔记(NOTE-13)。写笔记要把说过的话**全部**交给模型,所以单独一个开关,用户自己定:
     * - 开:按「AI 兜底顺序」用配好的任何一档,包括云端服务商。
     * - 关:只用自己的模型(自己的模型 / 自己的模型 2);没配就不写笔记。
     * 没设过时的默认值跟着预设走:「隐私」是关,其它是开。套用预设会把它设回那个预设的默认值。
     */
    fun isNotesRemoteAllowed(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_NOTES_REMOTE, getSelectedProfile(context) != Profile.PRIVACY)

    fun setNotesRemoteAllowed(context: Context, allowed: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_NOTES_REMOTE, allowed).apply()
    }

    /**
     * 允许云端模型回答(提问和对话,QA-3a、CONV-9)。打的问题和说的话共用这一个开关。
     * 关着时只用自己的模型;自己的模型其实是经「我的电脑」转到外面的服务时(电脑在 hello 里说了),也算云端的。
     * 没设过时的默认值跟着预设走:「隐私」是关,其它是开。每一轮都重读。
     */
    fun isAskRemoteAllowed(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_ASK_REMOTE, getSelectedProfile(context) != Profile.PRIVACY)

    fun setAskRemoteAllowed(context: Context, allowed: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_ASK_REMOTE, allowed).apply()
    }

    /** 停顿多久算这一轮说完(CONV-4):0.6 / 0.8 / 1.2 / 2.0 秒 */
    val CONV_PAUSE_CHOICES = listOf(600L, 800L, 1200L, 2000L)

    fun getConvPauseMs(context: Context): Long =
        getPrefs(context).getLong(KEY_CONV_PAUSE, 800L).takeIf { it in CONV_PAUSE_CHOICES } ?: 800L

    fun setConvPauseMs(context: Context, ms: Long) { getPrefs(context).edit().putLong(KEY_CONV_PAUSE, ms).apply() }

    fun isConvStartOnOpen(context: Context): Boolean = getPrefs(context).getBoolean(KEY_CONV_START_ON_OPEN, false)

    fun setConvStartOnOpen(context: Context, on: Boolean) { getPrefs(context).edit().putBoolean(KEY_CONV_START_ON_OPEN, on).apply() }

    /** 回声消除(C7):开着时 AAC 外放说话的时候识别照常、可以开口打断;关着时 AAC 出声就不听(半双工) */
    fun isConvEchoCancel(context: Context): Boolean = getPrefs(context).getBoolean(KEY_CONV_ECHO_CANCEL, false)

    fun setConvEchoCancel(context: Context, on: Boolean) { getPrefs(context).edit().putBoolean(KEY_CONV_ECHO_CANCEL, on).apply() }

    /** 开口打断:自动 = 戴耳机或者开着回声消除时可以(默认);关 = 从不,只能点「停」 */
    fun isConvBargeIn(context: Context): Boolean = getPrefs(context).getBoolean(KEY_CONV_BARGE_IN, true)

    fun setConvBargeIn(context: Context, on: Boolean) { getPrefs(context).edit().putBoolean(KEY_CONV_BARGE_IN, on).apply() }

    /** 唤醒词开着(默认关):录音期间任何人说出它都会开始对话,熄屏时也一样 */
    fun isConvHotWordOn(context: Context): Boolean = getPrefs(context).getBoolean(KEY_CONV_HOTWORD_ON, false)

    fun setConvHotWordOn(context: Context, on: Boolean) { getPrefs(context).edit().putBoolean(KEY_CONV_HOTWORD_ON, on).apply() }

    /** 唤醒词表(一行一种写法);没改过是 [com.jetzhu.aac.converse.HotWord.DEFAULT] */
    fun getConvHotWords(context: Context): String =
        getPrefs(context).getString(KEY_CONV_HOTWORDS, null) ?: com.jetzhu.aac.converse.HotWord.DEFAULT.joinToString("\n")

    /** 唤醒词写法不一样、读音相近也算(默认开;[com.jetzhu.aac.converse.SoundKey]) */
    fun isConvHotWordSoundAlike(context: Context): Boolean = getPrefs(context).getBoolean(KEY_CONV_HOTWORD_SOUND, true)

    fun setConvHotWordSoundAlike(context: Context, on: Boolean) { getPrefs(context).edit().putBoolean(KEY_CONV_HOTWORD_SOUND, on).apply() }

    /** 唤醒词表的第一行(界面上显示的那个名字) */
    fun getConvHotWordName(context: Context): String =
        com.jetzhu.aac.converse.HotWord.parse(getConvHotWords(context)).firstOrNull() ?: com.jetzhu.aac.converse.HotWord.DEFAULT.first()

    fun setConvHotWords(context: Context, lines: String) {
        val clean = com.jetzhu.aac.converse.HotWord.parse(lines)
        getPrefs(context).edit().apply { if (clean.isEmpty()) remove(KEY_CONV_HOTWORDS) else putString(KEY_CONV_HOTWORDS, clean.joinToString("\n")) }.apply()
    }

    /** 念回答的语速:0.8 到 1.5 倍 */
    val CONV_RATE_CHOICES = listOf(0.8f, 1.0f, 1.2f, 1.5f)

    fun getConvSpeechRate(context: Context): Float =
        getPrefs(context).getFloat(KEY_CONV_RATE, 1.0f).takeIf { it in 0.5f..2.0f } ?: 1.0f

    fun setConvSpeechRate(context: Context, rate: Float) { getPrefs(context).edit().putFloat(KEY_CONV_RATE, rate).apply() }

    /** 来自记录的回答外放时只显示文字(CONV-13,jet 定的:默认关,也就是照念) */
    fun isConvRecordsTextOnly(context: Context): Boolean = getPrefs(context).getBoolean(KEY_CONV_RECORDS_TEXT_ONLY, false)

    fun setConvRecordsTextOnly(context: Context, on: Boolean) { getPrefs(context).edit().putBoolean(KEY_CONV_RECORDS_TEXT_ONLY, on).apply() }

    /** 锁屏时只聊天、查记录要先解锁(CONV-17,jet 2026-12-11:有这个设置,默认关) */
    fun isConvLockedChatOnly(context: Context): Boolean = getPrefs(context).getBoolean(KEY_CONV_LOCKED_CHAT_ONLY, false)

    fun setConvLockedChatOnly(context: Context, on: Boolean) { getPrefs(context).edit().putBoolean(KEY_CONV_LOCKED_CHAT_ONLY, on).apply() }

    /** 问答页上选的模型(CONV-9);null =「无」,跟设置里的顺序。选的那一档后来不能用了,调用方当成「无」。 */
    fun getAskPick(context: Context): LlmProviderId? =
        getPrefs(context).getString(KEY_ASK_PICK, null)?.let { LlmProviderId.fromName(it) }

    fun setAskPick(context: Context, id: LlmProviderId?) {
        getPrefs(context).edit().apply { if (id == null) remove(KEY_ASK_PICK) else putString(KEY_ASK_PICK, id.name) }.apply()
    }

    /**
     * 这一档算不算"发到外面去":云端三家算;自己的模型平常不算,但如果它走的是「我的电脑」、而电脑说它的模型是外面的服务,也算。
     * [pcModelRemote]:同步那台电脑在 hello 里说的;[pcId]:那台电脑的实例 id。
     */
    fun countsAsRemote(context: Context, id: LlmProviderId, pcModelRemote: Boolean, pcId: String?): Boolean {
        if (!id.isOwnModel) return true
        if (!pcModelRemote || pcId == null) return false
        val code = com.jetzhu.aac.link.LinkCode.parse(getLocalLlm(context, id)?.linkCode)
        return code?.computerId == pcId
    }

    /** [day](yyyy-MM-dd)这一天为写笔记已经问了几次模型。防失控用的计数,换了一天自动归零。 */
    fun getNotesCalls(context: Context, day: String): Int {
        val saved = getPrefs(context).getString(KEY_NOTES_CALLS, null) ?: return 0
        return if (saved.substringBefore(':') == day) saved.substringAfter(':').toIntOrNull() ?: 0 else 0
    }

    fun addNotesCalls(context: Context, day: String, calls: Int) {
        if (calls <= 0) return
        getPrefs(context).edit().putString(KEY_NOTES_CALLS, "$day:${getNotesCalls(context, day) + calls}").apply()
    }

    fun getSelectedProfile(context: Context): Profile =
        Profile.fromName(getPrefs(context).getString(KEY_SELECTED_PROFILE, null))

    fun setSelectedProfile(context: Context, p: Profile) {
        getPrefs(context).edit().putString(KEY_SELECTED_PROFILE, p.name).apply()
    }

    /**
     * 套用预设:立即写入工作流相关 pref(实时引擎/高质量重转/翻译开关+后端)+ 记录所选预设。
     * 翻译通过 [setTranslationEnabled]/[setTransBackend] 落盘(UI 经 TranslationManager StateFlow 刷新)。
     * PC 近端未就 → 「省钱/纯本地隐私」的高质量重转退化为端侧 Qwen。
     */
    fun applyProfile(context: Context, p: Profile) {
        // 实时转写:**最高质量用云端实时**(sherpa 当 scout 断句 + Gemini-audio 一次出原文+译文);
        // 其余预设端侧 sherpa 实时。
        setRealtimeSttCloud(context, p == Profile.QUALITY)
        setOfflineSttModel(context, offlineForProfile(context, p))
        // 重转触发时机(默认):最省/最高质量 → 尽快;隐私 → 省电(Wi-Fi+充电);其余无重转无所谓
        setRepassTrigger(context, when (p) {
            Profile.CHEAP, Profile.QUALITY -> RepassTrigger.ASAP
            else -> RepassTrigger.WIFI_CHARGING
        })
        // 翻译:仅文字默认关;其余开。后端:隐私/省钱→ML Kit;极速/最高质量→云端 LLM。
        setTranslationEnabled(context, p != Profile.TEXT_ONLY)
        val backend = when (p) {
            Profile.FAST, Profile.QUALITY -> TransBackend.CLAUDE        // 云端 LLM 链(最高质量靠它触发 Gemini 一次调用翻译)
            else -> TransBackend.MLKIT
        }
        setTransBackend(context, backend)
        // 最高质量:高质量 STT 与翻译都**优先 Gemini**(云端 STT 链 + 文本 LLM 链都把 Gemini 排首)
        if (p == Profile.QUALITY) {
            setCloudSttOrder(context, listOf(CloudSttProviderId.GEMINI, CloudSttProviderId.DASHSCOPE))
            setLlmOrder(
                context,
                listOf(
                    LlmProviderId.GEMINI, LlmProviderId.CLAUDE, LlmProviderId.OPENROUTER,
                    LlmProviderId.LOCAL, LlmProviderId.LOCAL_2,
                ),
            )
        }
        // 仅文字:丢音频(只留文本);其余保留音频
        setKeepAudio(context, p != Profile.TEXT_ONLY)
        // 写笔记能不能用云端模型(NOTE-13):隐私预设关,其余开。之后用户可以自己改
        setNotesRemoteAllowed(context, p != Profile.PRIVACY)
        setAskRemoteAllowed(context, p != Profile.PRIVACY)
        setSelectedProfile(context, p)
    }

    /**
     * 预设对应的高质量重转档(companion-aware,见 tiered §5.1)。
     * - 最高质量 → 云端链(CLOUD,允许付费云端)。
     * - 隐私 → 配对 PC 则 **PC_ONLY**(零 token、不出局域网),否则端侧 Qwen。
     * - 最省 → 配对 PC 则 **PC_ONLY**(零 token、不耗手机电),否则跳过(NONE)。
     * - 极速/仅文字/自定义 → NONE。
     * PC_ONLY **只走近端 PC,绝不回退付费云端**(省钱/隐私必须)。
     */
    private fun offlineForProfile(context: Context, p: Profile): OfflineSttModel = when (p) {
        Profile.QUALITY -> OfflineSttModel.CLOUD
        Profile.PRIVACY -> if (isCompanionUsable(context)) OfflineSttModel.PC_ONLY else OfflineSttModel.QWEN_06B
        Profile.CHEAP -> if (isCompanionUsable(context)) OfflineSttModel.PC_ONLY else OfflineSttModel.NONE
        Profile.FAST, Profile.TEXT_ONLY, Profile.CUSTOM -> OfflineSttModel.NONE
    }

    /**
     * 配对/取消配对后调用:**动态**重算离线重转档。仅对 最省/隐私 生效(它们有 PC_ONLY 升级);
     * 其他预设 / CUSTOM 不动(尊重用户手选)。返回是否改变了设置。
     */
    fun reapplyOfflineForProfile(context: Context): Boolean {
        val p = getSelectedProfile(context)
        if (p != Profile.CHEAP && p != Profile.PRIVACY) return false
        val want = offlineForProfile(context, p)
        if (getOfflineSttModel(context) == want) return false
        setOfflineSttModel(context, want)
        return true
    }

    const val DEFAULT_PRIMARY_LANG = "en"   // 主工作语言:英文(非英文段标记给 Qwen)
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

        /** 转写语言代码:"zh"/"en"/"auto"。供云端 STT / Google SODA 用(sherpa 双语可忽略)。 */
        fun langCode(): String = whisperHint ?: "auto"

        companion object {
            // 默认 AUTO:英文主语言实时转,非英文自动标记给 Qwen 离线重转(见 LanguageRouter)。
            fun fromKey(key: String?): TranscriptionLanguage =
                entries.find { it.name == key } ?: AUTO
        }
    }

    /**
     * STT 模型选项。
     *
     * - WHISPER_BASE_Q5: 57MB,Pixel 6a 实测 RTF ~0.5(threads=2),错字率 ~30%。**默认主模型**。
     * - QWEN_06B_Q8: 1.35GB,Pixel 6a 实测 RTF 1.05(threads=2),错字率 ~0,质量碾压。
     *   适合做"离线重转"或"高配手机的主模型"。
     *
     * @param modelFileName 在 [ModelManager] 期望的相对文件名(filesDir/models/<name>)
     * @param requiresDownload 是否需要 OTA 下载(模型 > 100MB 走 adb push / 后续 OTA UI)
     */
    enum class SttModel(
        val key: String,
        val label: String,
        val hint: String,
        val modelFileName: String,
        val requiresDownload: Boolean,
    ) {
        WHISPER_BASE_Q5(
            "whisper_base_q5_1",
            "Whisper base-q5_1(默认实时)",
            "57MB,Pixel 6a RTF 0.5,中文 WER ~30%,英文 ~25%",
            "ggml-base-q5_1.bin",
            false,
        ),
        QWEN_06B_Q8(
            "qwen3_asr_0.6b_q8_0",
            "Qwen3-ASR-0.6B Q8_0(高质量)",
            "1.35GB,Pixel 6a RTF 1.05,中英 WER 接近 0",
            "qwen3-asr-0.6b-q8_0.gguf",
            true,
        ),
        GOOGLE_ONDEVICE(
            "google_ondevice",
            "Google 端侧(SODA)",
            "0 体积(模型在系统),Pixel RTF ~0.85,质量高;需 GMS + API 33+,华为不可用",
            "",
            false,
        ),
        SHERPA_ZH_EN(
            "sherpa_stream_zh_en",
            "sherpa-onnx 流式(中英双语)",
            "~141MB,RNN-T 流式无幻觉,全平台离线(含华为),原生中英",
            "sherpa-stream-zh-en",  // externalFilesDir/models 下的子目录名
            true,
        );

        companion object {
            fun fromKey(key: String?): SttModel = entries.find { it.key == key } ?: WHISPER_BASE_Q5
        }
    }

    /**
     * 离线重转可选项。NONE 不重转;QWEN_06B 端侧 Qwen;CLOUD 走云端 STT 兜底链
     * ([com.jetzhu.aac.stt.CloudSttRouter],Gemini/DashScope)—— 高质量用例首选,
     * 不耗本机电/算力,质量更高(见 backingModel=null 表示不依赖本地模型)。
     */
    enum class OfflineSttModel(val key: String, val labelRes: Int, val backingModel: SttModel?) {
        NONE("none", R.string.offline_none, null),
        QWEN_06B("qwen3_asr_0.6b_q8_0", R.string.offline_qwen, SttModel.QWEN_06B_Q8),
        CLOUD("cloud_stt_chain", R.string.offline_cloud, null),
        // 仅近端 PC:只走已配对的 companion,**绝不回退付费云端**(省钱/隐私必须;PC 不在则跳过)。
        // 最省/隐私配对 PC 后自动切此档(见 applyProfile + reapplyOfflineForProfile)。
        PC_ONLY("pc_only", R.string.offline_pc_only, null);

        companion object {
            fun fromKey(key: String?): OfflineSttModel = entries.find { it.key == key } ?: NONE
        }
    }

    /**
     * 高质量重转**触发时机**(与"用哪个引擎"正交,slice 3d-ii)。
     * - ASAP 尽快:联网/PC 可达即跑(端侧 Qwen 会耗电、云端会花 token/流量;PC_ONLY 几乎零手机成本)。
     * - WIFI_CHARGING 省电:仅 Wi-Fi + 充电时自动跑(默认更省;"白天采集回家补质量")。
     * - MANUAL 手动:只在用户点「立即重转」时跑。
     */
    enum class RepassTrigger(val key: String, val labelRes: Int, val hintRes: Int) {
        ASAP("asap", R.string.repass_asap, R.string.repass_asap_hint),
        WIFI_CHARGING("wifi_charging", R.string.repass_wifi_charging, R.string.repass_wifi_charging_hint),
        MANUAL("manual", R.string.repass_manual, R.string.repass_manual_hint);

        companion object {
            fun fromKey(key: String?): RepassTrigger = entries.find { it.key == key } ?: WIFI_CHARGING
        }
    }

    fun getRepassTrigger(context: Context): RepassTrigger =
        RepassTrigger.fromKey(getPrefs(context).getString(KEY_REPASS_TRIGGER, null))

    fun setRepassTrigger(context: Context, t: RepassTrigger) {
        getPrefs(context).edit().putString(KEY_REPASS_TRIGGER, t.key).apply()
    }

    /** 录音切片时长选项 */
    enum class SliceDuration(val ms: Long, val labelRes: Int, val hintRes: Int) {
        SHORT(60_000L, R.string.slice_short_label, R.string.slice_short_hint),
        MEDIUM(3 * 60_000L, R.string.slice_medium_label, R.string.slice_medium_hint),
        LONG(15 * 60_000L, R.string.slice_long_label, R.string.slice_long_hint);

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

    // --- 云端 LLM 兜底链:Gemini / OpenRouter key + 开关 + 顺序 ---

    fun getGeminiKey(context: Context): String? =
        getPrefs(context).getString(KEY_GEMINI_API_KEY, null)?.takeIf { it.isNotBlank() }

    fun setGeminiKey(context: Context, key: String) {
        getPrefs(context).edit().putString(KEY_GEMINI_API_KEY, key.trim()).apply()
    }

    fun getOpenRouterKey(context: Context): String? =
        getPrefs(context).getString(KEY_OPENROUTER_API_KEY, null)?.takeIf { it.isNotBlank() }

    fun setOpenRouterKey(context: Context, key: String) {
        getPrefs(context).edit().putString(KEY_OPENROUTER_API_KEY, key.trim()).apply()
    }

    /** OpenRouter 模型 slug(如 `google/gemini-2.5-flash`、`qwen/qwen-2.5-72b-instruct`)。 */
    fun getOpenRouterModel(context: Context): String =
        getPrefs(context).getString(KEY_OPENROUTER_MODEL, null)?.takeIf { it.isNotBlank() }
            ?: OpenRouterProvider.DEFAULT_MODEL

    fun setOpenRouterModel(context: Context, model: String) {
        getPrefs(context).edit().putString(KEY_OPENROUTER_MODEL, model.trim()).apply()
    }

    /**
     * 自建 / 本地 LLM 的配置;没填模型名、或者地址和直连码都没填,返回 null。
     * 地址是否合规(公网必须 https)由 [LocalLlmEndpoint.parse] 判断,直连码认不认得出来由 LinkCode.parse 判断,这里只管存取。
     */
    fun getLocalLlm(context: Context, slot: LlmProviderId = LlmProviderId.LOCAL): LocalLlmConfig? {
        val p = getPrefs(context)
        val k = localKeys(slot)
        val model = p.getString(k.model, null)?.takeIf { it.isNotBlank() } ?: return null
        // 第一个地址没填、只填了后面的:后面的顶上来
        val addresses = (listOf(p.getString(k.url, null).orEmpty()) + moreUrls(p.getString(k.more, null)))
            .filter { it.isNotBlank() }
        val link = p.getString(k.link, null)?.takeIf { it.isNotBlank() }
        if (addresses.isEmpty() && link == null) return null
        return LocalLlmConfig(
            url = addresses.firstOrNull().orEmpty(),
            model = model,
            apiKey = p.getString(k.key, null)?.takeIf { it.isNotBlank() },
            moreUrls = addresses.drop(1),
            linkCode = link,
        )
    }

    /** 设置页回显用:没填全也原样返回已填的部分。 */
    fun getLocalLlmDraft(context: Context, slot: LlmProviderId = LlmProviderId.LOCAL): LocalLlmConfig {
        val p = getPrefs(context)
        val k = localKeys(slot)
        return LocalLlmConfig(
            url = p.getString(k.url, null).orEmpty(),
            model = p.getString(k.model, null).orEmpty(),
            apiKey = p.getString(k.key, null)?.takeIf { it.isNotBlank() },
            moreUrls = moreUrls(p.getString(k.more, null)),
            linkCode = p.getString(k.link, null)?.takeIf { it.isNotBlank() },
        )
    }

    /**
     * @param moreUrls 同一个模型的其它地址,按顺序排在 [url] 后面(见 [LocalLlmConfig.moreUrls]);
     *   位置原样保存(中间留空的也留着),设置页才能照原样回显。
     * @param linkCode 直连码(见 [LocalLlmConfig.linkCode]);不填就是不用直连
     */
    fun setLocalLlm(
        context: Context, url: String, model: String, apiKey: String?,
        slot: LlmProviderId = LlmProviderId.LOCAL,
        moreUrls: List<String> = emptyList(),
        linkCode: String? = null,
    ) {
        val k = localKeys(slot)
        getPrefs(context).edit()
            .putString(k.url, url.trim())
            .putString(k.model, model.trim())
            .putString(k.key, apiKey?.trim().orEmpty())
            .putString(k.more, moreUrls.joinToString("\n") { it.trim().replace("\n", "") }.trimEnd('\n'))
            .putString(k.link, linkCode?.trim().orEmpty())
            .apply()
    }

    /** 存的时候每行一个地址 */
    private fun moreUrls(stored: String?): List<String> =
        stored?.takeIf { it.isNotBlank() }?.split("\n")?.map { it.trim() }.orEmpty()

    private class LocalKeys(val url: String, val model: String, val key: String, val more: String, val link: String)

    /** 两个"自己的模型"各存在哪几个键下 */
    private fun localKeys(slot: LlmProviderId): LocalKeys = when (slot) {
        LlmProviderId.LOCAL_2 -> LocalKeys(
            KEY_LOCAL_LLM2_URL, KEY_LOCAL_LLM2_MODEL, KEY_LOCAL_LLM2_KEY, KEY_LOCAL_LLM2_MORE_URLS, KEY_LOCAL_LLM2_LINK,
        )
        else -> LocalKeys(KEY_LOCAL_LLM_URL, KEY_LOCAL_LLM_MODEL, KEY_LOCAL_LLM_KEY, KEY_LOCAL_LLM_MORE_URLS, KEY_LOCAL_LLM_LINK)
    }

    /**
     * 自己的模型在 Tailscale 里、而手机上的 Tailscale 没连着时,是否自动请它连接(见 tailscale/TailscaleWake)。
     * 默认开:只在地址是 tailnet 地址、确实连不上、且装了 Tailscale 时才会动。
     */
    fun getTailscaleWake(context: Context): Boolean = getPrefs(context).getBoolean(KEY_TAILSCALE_WAKE, true)

    fun setTailscaleWake(context: Context, on: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_TAILSCALE_WAKE, on).apply()
    }

    private fun llmEnabledKey(id: LlmProviderId): String = when (id) {
        LlmProviderId.CLAUDE -> KEY_LLM_CLAUDE_ENABLED
        LlmProviderId.GEMINI -> KEY_LLM_GEMINI_ENABLED
        LlmProviderId.OPENROUTER -> KEY_LLM_OPENROUTER_ENABLED
        LlmProviderId.LOCAL -> KEY_LLM_LOCAL_ENABLED
        LlmProviderId.LOCAL_2 -> KEY_LLM_LOCAL2_ENABLED
    }

    /** 某档是否启用(默认全开;实际是否进链还要 [getLlmChain] 校验有无 key)。 */
    fun isLlmEnabled(context: Context, id: LlmProviderId): Boolean =
        getPrefs(context).getBoolean(llmEnabledKey(id), true)

    fun setLlmEnabled(context: Context, id: LlmProviderId, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(llmEnabledKey(id), enabled).apply()
    }

    /** 兜底顺序(含全部档,即便禁用也保留位置便于 UI 调序)。 */
    fun getLlmOrder(context: Context): List<LlmProviderId> {
        val csv = getPrefs(context).getString(KEY_LLM_FALLBACK_ORDER, null)
            ?: return DEFAULT_LLM_ORDER
        return normalizeLlmOrder(csv.split(",").mapNotNull { LlmProviderId.fromName(it.trim()) })
    }

    fun setLlmOrder(context: Context, order: List<LlmProviderId>) {
        getPrefs(context).edit()
            .putString(KEY_LLM_FALLBACK_ORDER, order.joinToString(",") { it.name }).apply()
    }

    /**
     * 实际生效的兜底链:按用户顺序,过滤掉「未启用」或「无 key」的档。
     * 空 = 一档都没配 → 调用方应提示用户去设置。
     */
    fun getLlmChain(context: Context): List<LlmProviderId> =
        getLlmOrder(context).filter { id ->
            isLlmEnabled(context, id) && when (id) {
                LlmProviderId.CLAUDE -> hasApiKey(context)
                LlmProviderId.GEMINI -> getGeminiKey(context) != null
                LlmProviderId.OPENROUTER -> getOpenRouterKey(context) != null
                LlmProviderId.LOCAL, LlmProviderId.LOCAL_2 ->
                    getLocalLlm(context, id)?.let { LocalLlmProvider.isUsable(it) } == true
            }
        }

    // --- 云端 STT 兜底链(第二刀):DashScope key + 开关 + 顺序 ---
    // 注:Gemini 档复用上面的 getGeminiKey,不另存 key。

    fun getDashScopeKey(context: Context): String? =
        getPrefs(context).getString(KEY_DASHSCOPE_API_KEY, null)?.takeIf { it.isNotBlank() }

    fun setDashScopeKey(context: Context, key: String) {
        getPrefs(context).edit().putString(KEY_DASHSCOPE_API_KEY, key.trim()).apply()
    }

    fun isCloudSttEnabled(context: Context, id: CloudSttProviderId): Boolean {
        val k = when (id) {
            CloudSttProviderId.GEMINI -> KEY_CLOUDSTT_GEMINI_ENABLED
            CloudSttProviderId.DASHSCOPE -> KEY_CLOUDSTT_DASHSCOPE_ENABLED
        }
        return getPrefs(context).getBoolean(k, true)
    }

    fun setCloudSttEnabled(context: Context, id: CloudSttProviderId, enabled: Boolean) {
        val k = when (id) {
            CloudSttProviderId.GEMINI -> KEY_CLOUDSTT_GEMINI_ENABLED
            CloudSttProviderId.DASHSCOPE -> KEY_CLOUDSTT_DASHSCOPE_ENABLED
        }
        getPrefs(context).edit().putBoolean(k, enabled).apply()
    }

    fun getCloudSttOrder(context: Context): List<CloudSttProviderId> {
        val csv = getPrefs(context).getString(KEY_CLOUDSTT_ORDER, null)
            ?: return DEFAULT_CLOUDSTT_ORDER
        val parsed = csv.split(",").mapNotNull { CloudSttProviderId.fromName(it.trim()) }
        val missing = CloudSttProviderId.entries.filter { it !in parsed }
        return (parsed + missing).distinct()
    }

    fun setCloudSttOrder(context: Context, order: List<CloudSttProviderId>) {
        getPrefs(context).edit()
            .putString(KEY_CLOUDSTT_ORDER, order.joinToString(",") { it.name }).apply()
    }

    /**
     * 实时转写是否改用**云端**(关本地实时,最高质量;R1)。默认 false=端侧 sherpa。
     * 屏幕感知分级由 [com.jetzhu.aac.stt.ScreenStateMonitor] 在运行时把关。
     */
    fun isRealtimeSttCloud(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_REALTIME_STT_CLOUD, false)

    fun setRealtimeSttCloud(context: Context, b: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_REALTIME_STT_CLOUD, b).apply()
    }

    /** 实际生效的云端 STT 链:按顺序过滤掉未启用/无 key 的档。 */
    fun getCloudSttChain(context: Context): List<CloudSttProviderId> =
        getCloudSttOrder(context).filter { id ->
            isCloudSttEnabled(context, id) && when (id) {
                CloudSttProviderId.GEMINI -> getGeminiKey(context) != null
                CloudSttProviderId.DASHSCOPE -> getDashScopeKey(context) != null
            }
        }

    // --- 我的电脑(2026-12-10):用设备码(aaclink2.)认下的那台电脑,同步和问答都经直连走,不用在同一个局域网里 ---

    /** "我的电脑"的设备码。它就是钥匙:只在加密的设置里,不显示、不进日志。 */
    fun getComputerLink(context: Context): String? =
        getPrefs(context).getString(KEY_COMPUTER_LINK, null)?.takeIf { it.isNotBlank() }

    fun setComputerLink(context: Context, code: String?) {
        getPrefs(context).edit().apply {
            if (code.isNullOrBlank()) remove(KEY_COMPUTER_LINK) else putString(KEY_COMPUTER_LINK, code.trim())
        }.apply()
    }

    /** 按流量计费的网络(移动数据、热点)上也同步文字;默认不(音频无论如何都等 Wi-Fi)。 */
    fun getSyncTextOnMobile(context: Context): Boolean = getPrefs(context).getBoolean(KEY_SYNC_TEXT_ON_MOBILE, false)

    fun setSyncTextOnMobile(context: Context, on: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_SYNC_TEXT_ON_MOBILE, on).apply()
    }

    // --- 近端 PC companion(ADR-018,slice 2)---
    // companion 不进 CloudSttProviderId 枚举;它是「免费 + 本地」的优先档,由 CloudSttRouter 在云端链之前先试。

    /** 已配对的 companion;未配对(无 host/token)返回 null。 */
    fun getCompanion(context: Context): com.jetzhu.aac.companion.CompanionConfig? {
        val p = getPrefs(context)
        val host = p.getString(KEY_COMPANION_HOST, null)?.takeIf { it.isNotBlank() } ?: return null
        val token = p.getString(KEY_COMPANION_TOKEN, null)?.takeIf { it.isNotBlank() } ?: return null
        return com.jetzhu.aac.companion.CompanionConfig(
            name = p.getString(KEY_COMPANION_NAME, host) ?: host,
            host = host,
            port = p.getInt(KEY_COMPANION_PORT, 8765),
            token = token,
            id = p.getString(KEY_COMPANION_ID, "") ?: "",          // 旧配对无 id → 空串
            certFp = p.getString(KEY_COMPANION_CERT_FP, "") ?: "",  // 旧配对无指纹 → 空串=需重配(slice 4)
        )
    }

    fun setCompanion(context: Context, cfg: com.jetzhu.aac.companion.CompanionConfig) {
        getPrefs(context).edit()
            .putString(KEY_COMPANION_NAME, cfg.name)
            .putString(KEY_COMPANION_HOST, cfg.host)
            .putInt(KEY_COMPANION_PORT, cfg.port)
            .putString(KEY_COMPANION_TOKEN, cfg.token)
            .putString(KEY_COMPANION_ID, cfg.id)
            .putString(KEY_COMPANION_CERT_FP, cfg.certFp)
            .putBoolean(KEY_COMPANION_ENABLED, true)
            .apply()
    }

    /** 仅更新已配对 companion 的当前 host:port(按 id 重解析后写回,token/id 不变)。 */
    fun updateCompanionAddress(context: Context, host: String, port: Int) {
        getPrefs(context).edit()
            .putString(KEY_COMPANION_HOST, host)
            .putInt(KEY_COMPANION_PORT, port)
            .apply()
    }

    fun clearCompanion(context: Context) {
        getPrefs(context).edit()
            .remove(KEY_COMPANION_NAME).remove(KEY_COMPANION_HOST).remove(KEY_COMPANION_PORT)
            .remove(KEY_COMPANION_TOKEN).remove(KEY_COMPANION_ID).remove(KEY_COMPANION_CERT_FP)
            .remove(KEY_COMPANION_ENABLED)
            .apply()
    }

    fun isCompanionEnabled(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_COMPANION_ENABLED, true)

    fun setCompanionEnabled(context: Context, enabled: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_COMPANION_ENABLED, enabled).apply()
    }

    /** companion 是否当下可用(已配对 + 启用)。CloudSttRouter 用它决定是否优先试 PC。 */
    fun isCompanionUsable(context: Context): Boolean =
        isCompanionEnabled(context) && getCompanion(context) != null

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

    /**
     * 同意屏文本的版本号。**数据去向 / 风险描述有实质变化时 +1**,已同意旧版本的用户会被再次询问
     * (知情同意必须针对当前行为)。同步更新 docs/friend-test-kit/consent-form.md。
     * - 1:v0.1–v0.4.5 的原始文本(只说"问答经 Anthropic",未提云端转写/翻译/近端 PC)。
     * - 2:2026-12 重写 —— 按设置逐项说明音频/文本可能发往的云端服务商与近端 PC。
     * - 3:2026-12-08 —— 自己的模型可以经直连到达;打洞不通时加密流量经碰头点中继(多了一台经手的机器,虽然它看不到内容)。
     * - 4:2026-12-09 —— 自动写笔记:全部转写文本会自动发给配置的 AI(以前只有提问时才发所选时段的)。
     * - 5:2026-12-10 —— 同步:音频、转写、笔记、每日摘要都交给自己的电脑,存进本人在那台电脑上的归档(以前只有音频发过去转写);
     *   那台电脑的主人能打开归档。
     * - 6:2026-12-12 —— 对话(CONV-14):每次停顿自动发给模型、不用点;旁人的话也算;回答念出来;
     *   可能换到设置里的下一个模型;唤醒词(打开时)谁说都算;AAC 说的话进记录、笔记、同步;开始对话会开始录音。
     */
    const val CONSENT_VERSION = 6

    /**
     * 同意屏 — true 表示用户已确认**当前版本**的告知内容并可进入主界面。
     * 旧版只存了布尔值(无版本号)→ 视为同意了版本 1 → 文本升级后需重新同意。
     */
    fun hasConsented(context: Context): Boolean = consentedVersion(context) >= CONSENT_VERSION

    private fun consentedVersion(context: Context): Int {
        val prefs = getPrefs(context)
        val legacy = if (prefs.getBoolean(KEY_CONSENT_ACCEPTED, false)) 1 else 0
        return prefs.getInt(KEY_CONSENT_VERSION, legacy)
    }

    fun setConsented(context: Context, ok: Boolean) {
        getPrefs(context).edit()
            .putBoolean(KEY_CONSENT_ACCEPTED, ok)
            .putInt(KEY_CONSENT_VERSION, if (ok) CONSENT_VERSION else 0)
            .apply()
    }

    /** App 启动后是否自动开始录音(默认 false)*/
    fun getAutoStartRecording(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_AUTO_START_RECORDING, false)

    fun setAutoStartRecording(context: Context, b: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_AUTO_START_RECORDING, b).apply()
    }

    /** 手机开机(解锁一次)后 App 自己启动(默认 false);和 [getAutoStartRecording] 都开着就接着开始录音,见 BootReceiver */
    fun getStartOnBoot(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_START_ON_BOOT, false)

    fun setStartOnBoot(context: Context, b: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_START_ON_BOOT, b).apply()
    }

    /** "暂停"入口单位 + 暂停态细调步长(默认 1 分钟) */
    fun getPauseDurationMs(context: Context): Long =
        getPrefs(context).getLong(KEY_PAUSE_DURATION_MS, PauseDuration.ONE_MIN.ms)

    fun setPauseDurationMs(context: Context, ms: Long) {
        getPrefs(context).edit().putLong(KEY_PAUSE_DURATION_MS, ms).apply()
    }

    /**
     * Google SODA 输入识别语言(BCP-47,如 en-US / zh-CN)。仅 Google 引擎用;
     * sherpa 双语自动忽略。默认英文。
     */
    fun getSttInputLocale(context: Context): String =
        getPrefs(context).getString(KEY_STT_INPUT_LOCALE, "en-US") ?: "en-US"

    fun setSttInputLocale(context: Context, locale: String) {
        getPrefs(context).edit().putString(KEY_STT_INPUT_LOCALE, locale).apply()
    }

    /** 输出翻译总开关(默认开;首启 Wi-Fi 自动下 ML Kit 模型) */
    fun isTranslationEnabled(context: Context): Boolean =
        getPrefs(context).getBoolean(KEY_TRANSLATION_ENABLED, true)

    fun setTranslationEnabled(context: Context, b: Boolean) {
        getPrefs(context).edit().putBoolean(KEY_TRANSLATION_ENABLED, b).apply()
    }

    /** 翻译显示模式(扁平 5 选项,默认 ORIGINAL) */
    fun getTransMode(context: Context): TransMode =
        TransMode.fromKey(getPrefs(context).getString(KEY_TRANSLATION_MODE, null))

    fun setTransMode(context: Context, mode: TransMode) {
        getPrefs(context).edit().putString(KEY_TRANSLATION_MODE, mode.name).apply()
    }

    /** 翻译后端(默认 ML Kit) */
    fun getTransBackend(context: Context): TransBackend =
        TransBackend.fromKey(getPrefs(context).getString(KEY_TRANSLATION_BACKEND, null))

    fun setTransBackend(context: Context, b: TransBackend) {
        getPrefs(context).edit().putString(KEY_TRANSLATION_BACKEND, b.name).apply()
    }

    /** VAD 句尾静音阈值(ms),Scheduler 解码后切句用 */
    fun getVadSilenceMs(context: Context): Int =
        getPrefs(context).getInt(KEY_VAD_SILENCE_MS, VadSensitivity.MEETING.silenceMs)

    fun setVadSilenceMs(context: Context, ms: Int) {
        getPrefs(context).edit().putInt(KEY_VAD_SILENCE_MS, ms).apply()
    }

    /** 主 STT 模型(实时转写用) */
    fun getPrimarySttModel(context: Context): SttModel =
        SttModel.fromKey(getPrefs(context).getString(KEY_PRIMARY_STT, null))

    /** 是否用户/系统已显式设过主模型 — 首启动据 SOC 自动推荐前查这个,免覆盖用户选择 */
    fun isPrimarySttModelSet(context: Context): Boolean =
        getPrefs(context).contains(KEY_PRIMARY_STT)

    fun setPrimarySttModel(context: Context, model: SttModel) {
        getPrefs(context).edit().putString(KEY_PRIMARY_STT, model.key).apply()
    }

    /** 离线重转模型(默认 NONE)*/
    fun getOfflineSttModel(context: Context): OfflineSttModel =
        OfflineSttModel.fromKey(getPrefs(context).getString(KEY_OFFLINE_STT, null))

    fun setOfflineSttModel(context: Context, model: OfflineSttModel) {
        getPrefs(context).edit().putString(KEY_OFFLINE_STT, model.key).apply()
    }

    /**
     * 只清 API 凭据:云端模型和云端转写的 key、两个"自己的模型"的 key 和直连码(地址和模型名留着)。
     * 别的设置、认下的电脑、知情同意都不动(2026-12-10 改:原来的"清除 API 凭据"把整个设置文件都清了)。
     */
    fun clearCredentials(context: Context) {
        setApiKey(context, "")
        setGeminiKey(context, "")
        setOpenRouterKey(context, "")
        setDashScopeKey(context, "")
        for (id in listOf(LlmProviderId.LOCAL, LlmProviderId.LOCAL_2)) {
            val d = getLocalLlmDraft(context, id)
            setLocalLlm(context, d.url, d.model, "", id, d.moreUrls, "")
        }
    }
}
