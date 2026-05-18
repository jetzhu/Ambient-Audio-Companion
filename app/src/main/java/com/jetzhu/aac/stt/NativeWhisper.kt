package com.jetzhu.aac.stt

import com.jetzhu.aac.core.Logger

/**
 * Whisper.cpp 的 Kotlin 端 native 桥。
 * 实现在 `app/src/main/cpp/aac_native.cpp`。
 *
 * 使用流程:
 *   val ctx = NativeWhisper.nativeInitContext("/data/.../ggml-base.bin")
 *   try {
 *       val segs = NativeWhisper.nativeTranscribe(ctx, floatPcm, "auto", 4)
 *   } finally {
 *       NativeWhisper.nativeFreeContext(ctx)
 *   }
 *
 * 线程模型:同一个 ctx 不能并发调用 [nativeTranscribe](whisper 内部状态),
 * 调用方负责串行化(WhisperCppProvider 用 Mutex)。
 */
object NativeWhisper {
    private const val TAG = "NativeWhisper"

    init {
        try {
            System.loadLibrary("aac_native")
            Logger.i(TAG, "aac_native.so 加载成功")
        } catch (e: UnsatisfiedLinkError) {
            Logger.e(TAG, "aac_native.so 加载失败", e)
            throw e
        }
    }

    /** Step 3.2 验证用,不业务依赖。 */
    @JvmStatic external fun helloFromNative(): String

    /** 加载模型;返回 ctx pointer(0 表示失败)。 */
    @JvmStatic external fun nativeInitContext(modelPath: String): Long

    /** 释放 ctx;ctxPtr 必须来自 [nativeInitContext]。 */
    @JvmStatic external fun nativeFreeContext(ctxPtr: Long)

    /**
     * @param samples 16kHz mono float32 PCM,范围 [-1, 1]
     * @param languageHint "auto" / "zh" / "en" / ...,null 等价 "auto"
     * @param nThreads 推理线程数,Pixel 6a 推荐 4
     * @return 转写片段数组,失败返回 null
     */
    /**
     * @param audioCtxTokens 0 = 用模型最大 audio_ctx(1500 = 30s);
     *                        小值如 750(15s)加速 ~2x 但长输入会被截断。短句(<10s)可用。
     */
    @JvmStatic external fun nativeTranscribe(
        ctxPtr: Long,
        samples: FloatArray,
        languageHint: String?,
        nThreads: Int,
        audioCtxTokens: Int,
    ): Array<SttSegment>?
}
