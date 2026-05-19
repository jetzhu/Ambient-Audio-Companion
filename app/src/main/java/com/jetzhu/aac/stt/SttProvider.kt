package com.jetzhu.aac.stt

import com.jetzhu.aac.core.AacResult
import kotlinx.coroutines.flow.Flow
import java.io.File

/**
 * STT 提供者接口。
 *
 * 主实现(v0.1):WhisperCppProvider — 端侧 Whisper.cpp
 * 后续可扩展实现:
 * - SherpaOnnxProvider(端侧 ONNX,更轻量)
 * - SenseVoiceProvider(端侧中文优化)
 * - GoogleCloudSttProvider(云端,Huawei Nova 9 上不可用)
 * - AzureSttProvider(云端)
 *
 * 设计要点:
 * - 所有方法返回 AacResult,错误用 AacError.SttError 包装
 * - 流式转写返回 Flow<SttSegment>,离线转写返回 List<SttSegment>
 * - 由 Provider 自行管理模型加载与生命周期
 */
interface SttProvider {

    /** 提供者标识,用于日志和切换 */
    val name: String

    /** 是否仅支持离线(true = 不需要网络) */
    val isOffline: Boolean

    /** 支持的语言列表(ISO 639-1)*/
    val supportedLanguages: List<String>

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
     * 对完整音频文件做转写(离线/批处理模式)。
     * @param audioFile 音频文件(Opus / WAV / FLAC)
     * @param languageHint 语言提示("zh", "en", "auto")
     */
    suspend fun transcribeFile(
        audioFile: File,
        languageHint: String = "auto"
    ): AacResult<List<SttSegment>>

    /**
     * 流式转写(实时)。
     * @param audioStream 流式音频块(PCM 16kHz 16bit mono)
     * @param languageHint 语言提示
     * @return 流式输出转写片段
     */
    fun transcribeStream(
        audioStream: Flow<ByteArray>,
        languageHint: String = "auto"
    ): Flow<SttSegment>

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
 */
data class SttSegment(
    val text: String,
    val startMs: Long,
    val endMs: Long,
    val confidence: Float = 0f,
    val language: String? = null,
    val speakerId: String? = null,
)
