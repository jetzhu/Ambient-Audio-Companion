package com.jetzhu.aac.stt

import com.jetzhu.aac.core.AacResult
import java.io.ByteArrayOutputStream

/**
 * 云端高质量 STT 提供者(第二刀)。
 *
 * 与文本侧 [com.jetzhu.aac.query.LLMProvider] 平行:输入一段音频(16kHz mono WAV 字节),
 * 返回整段转写文本。只用于**离线高质量重转**(stage 3),不做实时(实时仍端侧 sherpa)。
 *
 * 由 [CloudSttRouter] 按用户配置的顺序+开关组成兜底链。
 */
interface CloudSttProvider {
    /** Provider 标识(日志用) */
    val name: String

    /**
     * 转写一段 WAV 音频。
     * @param wav 16kHz mono PCM16 WAV 字节(用 [WavEncoder] 从 PCM 编)
     * @param languageHint "auto" / "zh" / "en"(provider 自由处理)
     * @return 整段转写文本(可能为空串 = 静音)
     */
    suspend fun transcribe(wav: ByteArray, languageHint: String = "auto"): AacResult<String>

    /**
     * 一次调用同时转写 + 翻译(R2)。**只有多模态 LLM(Gemini-audio)真做到**;
     * 专用 ASR(DashScope-Qwen3-ASR)走默认实现 = 只转写,translated 返回 null,
     * 由调用方再走文本翻译。
     *
     * @param target 目标语言 "zh"/"en";null = 不翻译(等价 [transcribe])
     */
    suspend fun transcribeAndTranslate(
        wav: ByteArray,
        languageHint: String = "auto",
        target: String? = null,
    ): AacResult<CloudSttResult> = when (val r = transcribe(wav, languageHint)) {
        is AacResult.Success -> AacResult.Success(CloudSttResult(r.value, null))
        is AacResult.Failure -> r
    }
}

/**
 * 云端 STT 结果。[translated] 仅当 provider 支持一次调用翻译且 target 非空时有值。
 */
data class CloudSttResult(val original: String, val translated: String?)

/**
 * 极简 WAV(PCM16 LE)编码器。把归一化 float PCM([-1,1])打包成带 44 字节头的 WAV 字节,
 * 供云端 STT 上传。无第三方依赖。
 */
object WavEncoder {
    fun pcm16Wav(pcm: FloatArray, sampleRate: Int = 16_000): ByteArray {
        val numSamples = pcm.size
        val byteRate = sampleRate * 2          // mono, 16-bit
        val dataSize = numSamples * 2
        val out = ByteArrayOutputStream(44 + dataSize)

        fun writeStr(s: String) = out.write(s.toByteArray(Charsets.US_ASCII))
        fun writeInt(v: Int) {
            out.write(v and 0xFF); out.write((v shr 8) and 0xFF)
            out.write((v shr 16) and 0xFF); out.write((v shr 24) and 0xFF)
        }
        fun writeShort(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }

        writeStr("RIFF"); writeInt(36 + dataSize); writeStr("WAVE")
        writeStr("fmt "); writeInt(16); writeShort(1); writeShort(1) // PCM, mono
        writeInt(sampleRate); writeInt(byteRate); writeShort(2); writeShort(16)
        writeStr("data"); writeInt(dataSize)

        for (f in pcm) {
            val s = (f.coerceIn(-1f, 1f) * 32767f).toInt()
            out.write(s and 0xFF); out.write((s shr 8) and 0xFF)
        }
        return out.toByteArray()
    }
}
