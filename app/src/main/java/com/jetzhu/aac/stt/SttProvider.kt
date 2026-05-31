package com.jetzhu.aac.stt

import com.jetzhu.aac.core.AacResult

/**
 * STT 提供者接口。
 *
 * 当前实现:[WhisperCppProvider](端侧 Whisper.cpp)、[QwenAsrProvider](端侧 Qwen3-ASR)。
 * 后续可扩展实现:
 * - SherpaOnnxProvider(端侧 ONNX,更轻量)
 * - SenseVoiceProvider(端侧中文优化)
 * - GoogleCloudSttProvider(云端,Huawei Nova 9 上不可用)
 *
 * 设计要点:
 * - 所有方法返回 AacResult,错误用 AacError.SttError 包装
 * - 业务入口只有 [transcribePcm](Opus 解码由 Kotlin 层做);离线返回 List<SttSegment>
 * - 由 Provider 自行管理模型加载与生命周期
 * - 语言路由由 [LanguageRouter] 统一处理,按 [handlesAutoLanguage] / [detectLanguage] 能力分派
 */
interface SttProvider {

    /** 提供者标识,用于日志和切换 */
    val name: String

    /** 是否仅支持离线(true = 不需要网络) */
    val isOffline: Boolean

    /** 支持的语言列表(ISO 639-1)*/
    val supportedLanguages: List<String>

    /**
     * 传 "auto" 时 provider 能否自己搞定语言判定。
     * - true(如 Qwen):[LanguageRouter] 直接传 "auto" 给它。
     * - false(如 Whisper):[LanguageRouter] 用 [detectLanguage] 做外部路由 + 双跑。
     */
    val handlesAutoLanguage: Boolean

    /**
     * 初始化模型。
     * 端侧实现:加载模型到内存
     * 云端实现:验证 API key
     */
    suspend fun initialize(): AacResult<Unit>

    /**
     * 转写 16kHz mono float32 PCM(已归一化到 [-1, 1])。
     * Step 6 之后这是真正的业务入口 — Opus 解码由 Kotlin 层做。
     * @param samples 音频 PCM
     * @param languageHint "auto" / "zh" / "en" / ... (具体实现可自由处理 null/空串)
     */
    suspend fun transcribePcm(
        samples: FloatArray,
        languageHint: String = "auto",
    ): AacResult<List<SttSegment>>

    /**
     * 主导语言检测,返回 (lang_code, prob) 或 null(失败 / 不支持)。
     * 仅 [handlesAutoLanguage]=false 的 provider 需要实现(给 [LanguageRouter] 做外部路由);
     * 自带检测的 provider 用默认实现返回 null 即可。
     */
    suspend fun detectLanguage(samples: FloatArray): Pair<String, Float>? = null

    /** 释放资源 */
    suspend fun release()
}

/**
 * 转写片段
 * @param text 文本内容
 * @param startMs 起始时间戳(毫秒)
 * @param endMs 结束时间戳(毫秒)
 * @param confidence 置信度 0.0-1.0(部分实现可能不提供)
 * @param language 检测到的语言
 * @param speakerId 说话人 ID(v0.1 暂不支持,留接口)
 *
 * ⚠️ 主构造器签名被 native(NativeWhisper/NativeQwen JNI)硬编码 GetMethodID 调用:
 * `(String,long,long,float,String,String)`。**不要往主构造器加参数**,否则 JNI 找不到
 * 构造器,所有转写都会抛 NoSuchMethodError。新增字段一律放类体里(如 [needsReprocess])。
 */
data class SttSegment(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val confidence: Float = 0f,
    val language: String? = null,
    val speakerId: String? = null,
) {
    /**
     * 非英文占位标记。true = [LanguageRouter] 探到的非英文段,未做实时转写(text 为空),
     * 应标 needsQwen 入库等 Qwen 原生语言重转。放类体而非主构造器以保 JNI 构造器签名不变。
     */
    var needsReprocess: Boolean = false
}
