package com.jetzhu.aac.stt

import com.jetzhu.aac.core.Logger

/**
 * Qwen3-ASR (qwen3-asr.cpp) 的 Kotlin 端 native 桥。
 * 实现在 `app/src/main/cpp/qwen_native.cpp`,
 * 独立 .so 避免与 whisper 的 ggml(1.7.4)符号冲突。
 *
 * 使用流程:
 *   val ctx = NativeQwen.nativeInitContext("/data/.../qwen3-asr-0.6b-q8_0.gguf")
 *   try {
 *       val segs = NativeQwen.nativeTranscribe(ctx, floatPcm, "auto", 2, 1024)
 *   } finally {
 *       NativeQwen.nativeFreeContext(ctx)
 *   }
 *
 * 线程模型:同一个 ctx 不能并发调用 [nativeTranscribe],
 * 调用方负责串行化(QwenAsrProvider 用 Mutex)。
 *
 * 性能(Pixel 6a Tensor G1 + Q8_0 实测):
 *   threads=2: 90s 音频 → 94.5s 推理(RTF 1.05)** 最优 **
 *   threads=4: 100.4s(RTF 1.12),异构核 OS 调度损耗
 *   threads=1: 98.4s(RTF 1.10)
 */
object NativeQwen {
    private const val TAG = "NativeQwen"

    init {
        try {
            System.loadLibrary("qwen_asr_native")
            Logger.i(TAG, "qwen_asr_native.so 加载成功")
        } catch (e: UnsatisfiedLinkError) {
            Logger.e(TAG, "qwen_asr_native.so 加载失败", e)
            throw e
        }
    }

    @JvmStatic external fun helloFromNative(): String

    /** 加载 GGUF 模型;返回 ctx pointer(0 表示失败)。 */
    @JvmStatic external fun nativeInitContext(modelPath: String): Long

    /** 释放 ctx。ctxPtr 必须来自 [nativeInitContext]。 */
    @JvmStatic external fun nativeFreeContext(ctxPtr: Long)

    /**
     * 转写一段 PCM。
     * @param samples 16kHz mono float32,范围 [-1, 1]
     * @param languageHint "auto"/""(自动) 或 "zh"/"en" 等代码
     * @param nThreads 推理线程数。Tensor G1 推荐 2(大核 pin)。
     * @param maxTokens 0 = 用默认 1024;长音频(>60s)可调到 1500-2000。
     * @return SttSegment[1](Qwen 单段输出整段文本),失败返回 null
     */
    @JvmStatic external fun nativeTranscribe(
        ctxPtr: Long,
        samples: FloatArray,
        languageHint: String?,
        nThreads: Int,
        maxTokens: Int,
    ): Array<SttSegment>?
}
