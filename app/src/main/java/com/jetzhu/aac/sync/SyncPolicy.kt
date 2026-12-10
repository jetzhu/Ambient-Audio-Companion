package com.jetzhu.aac.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** 现在这条网络算哪种(只看 Android 自己的判断:Wi-Fi 被用户标成"按流量计费"、手机热点都算按流量计费)。 */
enum class NetKind {
    /** 不按流量计费:家里 / 公司的 Wi-Fi、有线 */
    UNMETERED,
    /** 按流量计费:移动数据、手机热点、被标成按流量计费的 Wi-Fi */
    METERED,
    /** 没网 */
    NONE,
}

/** 这一刻允许交什么。忘掉的时间段不在这里:它很小、又是在电脑上删东西,任何网络都交。 */
data class SyncAllowance(val text: Boolean, val audio: Boolean) {
    companion object {
        val ALL = SyncAllowance(text = true, audio = true)
    }
}

/**
 * 同步用不用移动数据(STO-4a,2026-12-10 定):
 *
 * | | 不按流量计费 | 按流量计费 |
 * |---|---|---|
 * | 文字(转写、笔记、页面) | 自动交 | 默认不交;设置里可以打开"用移动数据同步文字" |
 * | 音频 | 自动交(走中继时不交) | 从不交 |
 * | 忘掉的时间段 | 交 | 交 |
 *
 * 问答时向电脑要材料不受这张表管:一次几 KB,而且有人在等。
 */
object SyncPolicy {
    fun allowance(kind: NetKind, textOnMobile: Boolean): SyncAllowance = when (kind) {
        NetKind.UNMETERED -> SyncAllowance.ALL
        NetKind.METERED -> SyncAllowance(text = textOnMobile, audio = false)
        NetKind.NONE -> SyncAllowance(text = false, audio = false)
    }

    /** 现在的网络。没有联网能力的(比如只连着没网的 Wi-Fi)算没网。 */
    fun current(context: Context): NetKind {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return NetKind.NONE
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return NetKind.NONE) ?: return NetKind.NONE
        return kindOf(caps)
    }

    fun kindOf(caps: NetworkCapabilities): NetKind {
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return NetKind.NONE
        return if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) NetKind.UNMETERED else NetKind.METERED
    }
}
