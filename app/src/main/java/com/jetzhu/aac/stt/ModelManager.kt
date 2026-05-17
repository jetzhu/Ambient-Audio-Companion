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

    /** 与 assets/models/ 下文件名对应,也作为 filesDir 内的目标文件名 */
    private const val MODEL_FILE = "ggml-base-q5_1.bin"
    private const val ASSET_PATH = "models/$MODEL_FILE"

    /**
     * 确保模型已就位,返回它的绝对路径。
     * 用大小阈值判断"已就绪",避免上次复制中断只完成一半的情况。
     */
    fun ensureModel(context: Context): File {
        val dest = File(context.filesDir, "models/$MODEL_FILE")
        // 阈值用 50MB 兜底:ggml-base-q5_1 实际 ~57MB,小于 50MB 说明上次复制不完整
        if (dest.exists() && dest.length() >= 50L * 1024 * 1024) {
            return dest
        }
        Logger.i(TAG, "首次部署模型,从 assets 复制到 ${dest.absolutePath}")
        dest.parentFile?.mkdirs()
        val t0 = System.currentTimeMillis()
        context.assets.open(ASSET_PATH).use { input ->
            dest.outputStream().use { output ->
                input.copyTo(output)
            }
        }
        val dt = System.currentTimeMillis() - t0
        Logger.i(TAG, "模型复制完成: ${dest.length()} bytes, 耗时 ${dt}ms")
        return dest
    }
}
