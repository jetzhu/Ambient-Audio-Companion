package com.jetzhu.aac.stt

import android.content.Context
import com.jetzhu.aac.core.Logger
import java.io.File

/**
 * Whisper 模型的本地落盘管理。
 *
 * 模型打包在 assets/models/ 里,首次启动复制到 [Context.getFilesDir]/models/。
 * whisper.cpp 的 `whisper_init_from_file_with_params` 需要文件路径,无法直接吃 assets,
 * 所以必须先 copy 到可读的文件系统位置。
 */
object ModelManager {
    private const val TAG = "ModelManager"

    const val BASE_Q5_1 = "ggml-base-q5_1.bin"
    const val TINY_Q5_1 = "ggml-tiny-q5_1.bin"

    /** 默认生产模型 */
    const val DEFAULT_MODEL = BASE_Q5_1

    /**
     * 确保模型已就位,返回它的绝对路径。
     * 通过尝试 assets 大小匹配判断完整,缺则从 assets 复制。
     */
    fun ensureModel(context: Context, modelFile: String = DEFAULT_MODEL): File {
        val dest = File(context.filesDir, "models/$modelFile")
        val assetSize = try {
            context.assets.openFd("models/$modelFile").use { it.length }
        } catch (_: Exception) {
            // 某些 asset 因为压缩 openFd 不能用 — 退化到流式读完算
            -1L
        }
        // 已存在且大小一致:跳过
        if (dest.exists() && (assetSize < 0 || dest.length() == assetSize)) {
            return dest
        }
        Logger.i(TAG, "部署模型 $modelFile (assetSize=$assetSize) 到 ${dest.absolutePath}")
        dest.parentFile?.mkdirs()
        val t0 = System.currentTimeMillis()
        context.assets.open("models/$modelFile").use { input ->
            dest.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        val dt = System.currentTimeMillis() - t0
        Logger.i(TAG, "模型 $modelFile 复制完成: ${dest.length()}B, ${dt}ms")
        return dest
    }
}
