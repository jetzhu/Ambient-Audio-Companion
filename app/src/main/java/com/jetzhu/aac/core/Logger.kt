package com.jetzhu.aac.core

import android.util.Log
import com.jetzhu.aac.BuildConfig

/**
 * 统一日志接口。
 *
 * 为什么不直接 Log.d?
 * - 后期可能要把日志写入加密文件、过滤敏感词、关闭 release 输出
 * - 玩具版先做最简实现,但保留扩展点
 */
object Logger {
    private const val PREFIX = "AAC/"

    fun d(tag: String, msg: String) {
        if (BuildConfig.DEBUG) Log.d(PREFIX + tag, msg)
    }

    fun i(tag: String, msg: String) {
        Log.i(PREFIX + tag, msg)
    }

    fun w(tag: String, msg: String, t: Throwable? = null) {
        Log.w(PREFIX + tag, msg, t)
    }

    fun e(tag: String, msg: String, t: Throwable? = null) {
        Log.e(PREFIX + tag, msg, t)
    }
}
