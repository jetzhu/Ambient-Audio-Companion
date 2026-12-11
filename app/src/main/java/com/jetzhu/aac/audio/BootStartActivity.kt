package com.jetzhu.aac.audio

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationManagerCompat
import com.jetzhu.aac.core.Logger

/**
 * 开机后开始录音用的透明界面:什么都不显示(锁屏上也只是一瞬间,不露任何记录),开始录音、等它真的开始录了就关掉。
 * 它在前台的这一下让录音服务拿到麦克风;之后 App 回到后台,录音照常(和从 App 里点开始一样)。
 */
class BootStartActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var started = false
    private var waitedMs = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        NotificationManagerCompat.from(this).cancel(BootReceiver.NOTIFICATION_ID)
    }

    override fun onResume() {
        super.onResume()
        if (started) return
        started = true
        if (!AutoStart.tryStart(applicationContext, "开机后")) {
            finish()
            return
        }
        // 等录音服务真的进了前台(最多 5 秒)再关:界面还在时它开麦克风,系统才放行
        handler.post(object : Runnable {
            override fun run() {
                val s = RecordingController.state.value
                if (s !is RecordingState.Idle || waitedMs >= 5_000) {
                    Logger.i(TAG, "开机后录音状态:${s.javaClass.simpleName},关掉透明界面")
                    finish()
                } else {
                    waitedMs += 200
                    handler.postDelayed(this, 200)
                }
            }
        })
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "BootStartActivity"
        fun intent(context: Context): Intent = Intent(context, BootStartActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
    }
}
