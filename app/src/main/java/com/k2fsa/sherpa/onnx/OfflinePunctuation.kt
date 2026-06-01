package com.k2fsa.sherpa.onnx

import android.content.res.AssetManager

/**
 * sherpa-onnx 离线标点(CT-Transformer,中英双语)Kotlin 绑定。
 * 对应预编译 libsherpa-onnx-jni.so 里的 OfflinePunctuation JNI 符号
 * (newFromFile / newFromAsset / addPunctuation / delete)。字段名必须与 native 反射读取的一致。
 */
data class OfflinePunctuationModelConfig(
    var ctTransformer: String = "",
    var numThreads: Int = 1,
    var debug: Boolean = false,
    var provider: String = "cpu",
)

data class OfflinePunctuationConfig(
    var model: OfflinePunctuationModelConfig,
)

class OfflinePunctuation(
    assetManager: AssetManager? = null,
    config: OfflinePunctuationConfig,
) {
    private var ptr: Long

    init {
        ptr = if (assetManager != null) {
            newFromAsset(assetManager, config)
        } else {
            newFromFile(config)
        }
    }

    protected fun finalize() {
        if (ptr != 0L) {
            delete(ptr)
            ptr = 0
        }
    }

    fun release() = finalize()

    /** 给一段无标点文本加标点,返回带标点文本。 */
    fun addPunctuation(text: String): String = addPunctuation(ptr, text)

    private external fun newFromAsset(assetManager: AssetManager, config: OfflinePunctuationConfig): Long
    private external fun newFromFile(config: OfflinePunctuationConfig): Long
    private external fun delete(ptr: Long)
    private external fun addPunctuation(ptr: Long, text: String): String

    companion object {
        init {
            System.loadLibrary("sherpa-onnx-jni")
        }
    }
}
