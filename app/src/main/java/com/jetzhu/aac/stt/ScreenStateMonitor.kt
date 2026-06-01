package com.jetzhu.aac.stt

/**
 * 屏幕态监视(R3 屏幕感知分级)。RecordingService 用 ACTION_SCREEN_ON/OFF 广播更新;
 * 云端实时转写据此决定:屏亮 → 近实时调云端;熄屏超过宽限期 → 延后(停云端调用)。
 *
 * 纯内存单例,无 Android 依赖,便于各处查询。
 */
object ScreenStateMonitor {
    @Volatile private var screenOn: Boolean = true
    @Volatile private var screenOffSinceMs: Long = 0L

    fun init(interactive: Boolean) {
        screenOn = interactive
        screenOffSinceMs = if (interactive) 0L else System.currentTimeMillis()
    }

    fun onScreenOn() {
        screenOn = true
        screenOffSinceMs = 0L
    }

    fun onScreenOff() {
        screenOn = false
        screenOffSinceMs = System.currentTimeMillis()
    }

    fun isScreenOn(): Boolean = screenOn

    /**
     * 实时云端是否允许:屏幕亮 → 是;熄屏但在宽限期(默认 1min)内 → 仍是;超过 → 否(转延后)。
     */
    fun realtimeAllowed(graceMs: Long): Boolean =
        screenOn || (screenOffSinceMs > 0L && System.currentTimeMillis() - screenOffSinceMs < graceMs)
}
