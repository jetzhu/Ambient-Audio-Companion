package com.jetzhu.aac.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.query.ApiKeyStore

/**
 * 不用人点就开始录音:App 冷启动时(MainActivity)和手机开机后(BootReceiver → BootStartActivity)共用这里的检查。
 *
 * 开机后的难处在 Android 自己:从后台开不了麦克风(Android 11 起后台开的前台服务录到的是静音,Android 14 起直接拒绝)。
 * 所以开机后要先有一个看得见的界面:App 有「显示在其他应用上层」的许可时,BootReceiver 直接打开一个透明的
 * BootStartActivity,它开始录音后马上关掉;没有这个许可就发一条通知,点一下开始。
 */
object AutoStart {
    private const val TAG = "AutoStart"

    /** 现在能不能自动开始录音;不能的话说原因(给日志用,不含内容) */
    fun blockedReason(context: Context): String? {
        if (!ApiKeyStore.hasConsented(context)) return "还没同意同意屏"
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (perms.any { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }) return "权限未授"
        val state = RecordingController.state.value
        if (state !is RecordingState.Idle && state !is RecordingState.Error) return "已经在录(${state.javaClass.simpleName})"
        return null
    }

    /** 检查过了就开始录音;返回是否发出了开始 */
    fun tryStart(context: Context, why: String): Boolean {
        val blocked = blockedReason(context)
        if (blocked != null) {
            Logger.i(TAG, "自动开始录音跳过($why):$blocked")
            return false
        }
        Logger.i(TAG, "自动开始录音($why)")
        RecordingController.start(context)
        return true
    }

    /** 开机后能不能不用人点:有「显示在其他应用上层」的许可 */
    fun canStartUnattended(context: Context): Boolean = Settings.canDrawOverlays(context)
}
