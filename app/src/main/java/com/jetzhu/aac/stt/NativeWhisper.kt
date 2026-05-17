package com.jetzhu.aac.stt

import com.jetzhu.aac.core.Logger

/**
 * Whisper.cpp 的 Kotlin 端 native 桥。
 *
 * Step 3.2:仅 [helloFromNative] 验证 NDK 链路。
 * Step 3.3:加入真正的 whisper_init / whisper_full / whisper_free。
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

    @JvmStatic
    external fun helloFromNative(): String
}
