package com.jetzhu.aac.core

/**
 * 统一的结果类型。
 * Kotlin 标准库已有 Result<T>,但它对 NPE 处理有些限制。
 * 我们自己定义一个领域类型,语义更清晰。
 */
sealed class AacResult<out T> {
    data class Success<T>(val value: T) : AacResult<T>()
    data class Failure(val error: AacError) : AacResult<Nothing>()
}

/** 领域错误类型 */
sealed class AacError(open val message: String, open val cause: Throwable? = null) {
    data class PermissionDenied(val permission: String) :
        AacError("权限被拒绝: $permission")

    data class StorageError(override val message: String, override val cause: Throwable? = null) :
        AacError(message, cause)

    data class AudioError(override val message: String, override val cause: Throwable? = null) :
        AacError(message, cause)

    data class SttError(override val message: String, override val cause: Throwable? = null) :
        AacError(message, cause)

    data class CryptoError(override val message: String, override val cause: Throwable? = null) :
        AacError(message, cause)

    data class Unknown(override val message: String, override val cause: Throwable? = null) :
        AacError(message, cause)
}

inline fun <T, R> AacResult<T>.fold(
    onSuccess: (T) -> R,
    onFailure: (AacError) -> R
): R = when (this) {
    is AacResult.Success -> onSuccess(value)
    is AacResult.Failure -> onFailure(error)
}
