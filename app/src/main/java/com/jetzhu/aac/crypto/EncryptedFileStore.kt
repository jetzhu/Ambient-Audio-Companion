package com.jetzhu.aac.crypto

import android.content.Context
import androidx.security.crypto.EncryptedFile
import androidx.security.crypto.MasterKey
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * 加密文件读写。
 *
 * 关键约束(AndroidX Security `EncryptedFile`):
 * - AES-GCM 是认证加密,一个文件只能"一次性写完"。**不支持流式追加。**
 * - 因此录音流程是:MediaRecorder 写明文临时文件 → 切片结束后通过本类加密复制到 filesDir → 删除明文。
 *
 * 文件路径锚定在 [Context.getFilesDir] 下,Room 里存相对路径(便于备份/迁移)。
 */
class EncryptedFileStore(private val appContext: Context) {

    private val masterKey: MasterKey by lazy {
        MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
    }

    /**
     * 把明文文件加密保存到 filesDir 内的相对路径。
     * 写入成功后**不会**自动删除源文件 — 调用方自己决定生命周期。
     *
     * @param plainSrc 明文源文件
     * @param relativePath filesDir 内的相对路径,例如 "recordings/abc.opus.enc"
     * @return 写入后的绝对 File
     */
    fun encryptInto(plainSrc: File, relativePath: String): AacResult<File> {
        val dest = resolveFile(relativePath)
        return try {
            dest.parentFile?.mkdirs()
            // EncryptedFile 不允许目标已存在
            if (dest.exists() && !dest.delete()) {
                return AacResult.Failure(
                    AacError.StorageError("目标加密文件已存在且无法删除: $relativePath")
                )
            }

            val encrypted = EncryptedFile.Builder(
                appContext,
                dest,
                masterKey,
                EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB
            ).build()

            encrypted.openFileOutput().use { out ->
                plainSrc.inputStream().use { it.copyTo(out) }
            }
            Logger.d(TAG, "加密落盘: $relativePath (${dest.length()} bytes)")
            AacResult.Success(dest)
        } catch (e: IOException) {
            Logger.e(TAG, "加密落盘失败: $relativePath", e)
            AacResult.Failure(AacError.CryptoError("加密写入失败: ${e.message}", e))
        }
    }

    /** 打开加密文件读取流。调用方负责 close。 */
    fun openInputStream(relativePath: String): AacResult<InputStream> {
        val file = resolveFile(relativePath)
        if (!file.exists()) {
            return AacResult.Failure(AacError.StorageError("文件不存在: $relativePath"))
        }
        return try {
            val encrypted = EncryptedFile.Builder(
                appContext,
                file,
                masterKey,
                EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB
            ).build()
            AacResult.Success(encrypted.openFileInput())
        } catch (e: IOException) {
            Logger.e(TAG, "解密读取失败: $relativePath", e)
            AacResult.Failure(AacError.CryptoError("解密读取失败: ${e.message}", e))
        }
    }

    /** 返回相对路径对应的绝对 File(不验证存在性) */
    fun resolveFile(relativePath: String): File = File(appContext.filesDir, relativePath)

    fun delete(relativePath: String): Boolean = resolveFile(relativePath).delete()

    companion object {
        private const val TAG = "EncryptedFileStore"
    }
}
