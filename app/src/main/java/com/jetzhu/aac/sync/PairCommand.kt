package com.jetzhu.aac.sync

import android.content.Context
import android.os.Build
import android.provider.Settings

/**
 * 「我的电脑」上教人在电脑上敲的那一行:aac pair --name "<这部手机的名字>"。
 * 名字取系统里的设备名(设置 → 关于手机里那个),没有就用型号;只留字母、数字、空格和 - _ . ·,
 * 这样贴到终端里不会被 shell 当成别的东西。
 */
object PairCommand {
    const val BASE = "aac pair"

    fun forName(name: String?): String {
        val clean = name.orEmpty().map { if (it.isWhitespace()) ' ' else it }.filter { it.isLetterOrDigit() || it in " -_.·" }.joinToString("").trim().replace(Regex("\\s+"), " ").take(40)
        return if (clean.isEmpty()) BASE else "$BASE --name \"$clean\""
    }

    fun phoneName(context: Context): String? =
        runCatching { Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME) }.getOrNull()
            ?.takeIf { it.isNotBlank() } ?: Build.MODEL

    fun forThisPhone(context: Context): String = forName(phoneName(context))
}
