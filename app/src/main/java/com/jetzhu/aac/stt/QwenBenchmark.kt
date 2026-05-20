package com.jetzhu.aac.stt

import android.content.Context
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Qwen JIT benchmark — 用 11s JFK 测一遍 RTF,判断设备能不能扛 Qwen 主模型。
 *
 * 输出 [Result]:
 * - rtf < 0.8: Qwen 实时稳,推荐主模型
 * - rtf 0.8-1.2: 边缘,长会议可能不稳,推荐 Whisper 主 + Qwen 重转
 * - rtf > 1.2: Qwen 跟不上录音,Whisper 主必须
 *
 * 阈值用 0.8 而不是 1.0 留 thermal 余量 — 单次冷态 benchmark RTF 0.8 在长跑(30min+)
 * 通常 thermal 后会升到 1.0-1.2,边界值留够安全垫。
 */
object QwenBenchmark {
    private const val TAG = "QwenBenchmark"
    private const val WAV_ASSET = "test/jfk.wav"

    enum class Verdict(val recommendedModel: ApiKeyStore.SttModel, val tag: String) {
        QWEN_REALTIME(ApiKeyStore.SttModel.QWEN_06B_Q8, "Qwen 实时稳"),
        QWEN_BORDERLINE(ApiKeyStore.SttModel.WHISPER_BASE_Q5, "Qwen 边缘"),
        QWEN_TOO_SLOW(ApiKeyStore.SttModel.WHISPER_BASE_Q5, "Qwen 太慢"),
        MODEL_MISSING(ApiKeyStore.SttModel.WHISPER_BASE_Q5, "Qwen 模型未就位"),
        FAILED(ApiKeyStore.SttModel.WHISPER_BASE_Q5, "Benchmark 失败"),
    }

    data class Result(
        val verdict: Verdict,
        val rtf: Float,
        val audioMs: Long,
        val inferMs: Long,
        val errorMsg: String? = null,
    ) {
        fun describe(): String = when (verdict) {
            Verdict.QWEN_REALTIME -> "✓ RTF=${"%.2f".format(rtf)} — Qwen 实时稳,推荐主模型"
            Verdict.QWEN_BORDERLINE -> "△ RTF=${"%.2f".format(rtf)} — 边缘,长会议可能积压,推荐 Whisper 主 + Qwen 离线重转"
            Verdict.QWEN_TOO_SLOW -> "✗ RTF=${"%.2f".format(rtf)} — Qwen 跟不上录音,用 Whisper 主"
            Verdict.MODEL_MISSING -> "⚠ Qwen 模型未就位 — 先 adb push GGUF 再 benchmark"
            Verdict.FAILED -> "✗ benchmark 失败: ${errorMsg ?: "未知"}"
        }
    }

    /**
     * 跑一次 benchmark。耗时 10-60s(取决于设备),阻塞调用,UI 应在 Dispatchers.IO 里跑。
     */
    suspend fun run(context: Context): Result = withContext(Dispatchers.IO) {
        // ML 推理 pin 大核
        android.os.Process.setThreadPriority(
            android.os.Process.THREAD_PRIORITY_URGENT_AUDIO
        )

        val modelFile = ModelManager.findLargeModel(
            context, ApiKeyStore.SttModel.QWEN_06B_Q8.modelFileName
        ) ?: return@withContext Result(
            Verdict.MODEL_MISSING, rtf = 0f, audioMs = 0, inferMs = 0
        )

        val pcm = try {
            context.assets.open(WAV_ASSET).use { WavReader.readPcm16Mono(it) }
        } catch (e: Throwable) {
            Logger.e(TAG, "读 JFK WAV 失败", e)
            return@withContext Result(
                Verdict.FAILED, rtf = 0f, audioMs = 0, inferMs = 0,
                errorMsg = "读测试音频失败: ${e.message}"
            )
        }
        val audioMs = pcm.size * 1000L / 16_000

        val provider = QwenAsrProvider(modelFile.absolutePath, nThreads = 2)
        when (val r = provider.initialize()) {
            is AacResult.Failure -> return@withContext Result(
                Verdict.FAILED, rtf = 0f, audioMs = audioMs, inferMs = 0,
                errorMsg = r.error.message
            )
            is AacResult.Success -> {}
        }

        try {
            val t0 = System.currentTimeMillis()
            when (val r = provider.transcribePcm(pcm, "en")) {
                is AacResult.Success -> {
                    val inferMs = System.currentTimeMillis() - t0
                    val rtf = inferMs.toFloat() / audioMs
                    val verdict = when {
                        rtf < 0.8f -> Verdict.QWEN_REALTIME
                        rtf < 1.2f -> Verdict.QWEN_BORDERLINE
                        else -> Verdict.QWEN_TOO_SLOW
                    }
                    val output = r.value.joinToString(" ") { it.text.trim() }
                    Logger.i(
                        TAG,
                        "JFK benchmark: 音频 ${audioMs}ms,推理 ${inferMs}ms,RTF=${"%.2f".format(rtf)} → ${verdict.tag} | 输出 \"${output.take(80)}\""
                    )
                    Result(verdict, rtf, audioMs, inferMs)
                }
                is AacResult.Failure -> Result(
                    Verdict.FAILED, rtf = 0f, audioMs = audioMs, inferMs = 0,
                    errorMsg = r.error.message
                )
            }
        } finally {
            provider.release()
        }
    }
}
