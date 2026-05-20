package com.jetzhu.aac.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import com.jetzhu.aac.core.Logger
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * 来电监听 — 通话开始时自动 ACTION_PAUSE 录音,通话结束 ACTION_RESUME。
 *
 * 隐私考量:
 * - 通话期间继续录会拿到对方声音,违反对方知情权,直接暂停最干净
 * - 通话结束后用户回到原场景,自动恢复继续录
 *
 * 设计:
 * - **CALL_STATE_OFFHOOK** (通话中,主叫或接通) → PAUSE
 * - **CALL_STATE_RINGING** (来电响铃) → 不动(可能不接);用户接听后 OFFHOOK 才 pause
 * - **CALL_STATE_IDLE** (空闲/挂断) → 如果之前是我们暂停的,RESUME
 *
 * 状态机:用 [pausedByCall] flag 区分"用户手动按暂停" vs "来电暂停",
 * 避免来电结束时把用户手动暂停的状态也 resume 了。
 */
class CallStateListener(private val context: Context) {

    private val telephony = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
    private var registered = false
    private var pausedByCall = false

    // API 31+ 用 TelephonyCallback,29-30 用 legacy PhoneStateListener
    private var callback31: Any? = null  // TelephonyCallback,延迟实例化避免低 API 加载
    private var legacy: PhoneStateListener? = null
    private val executor: Executor = Executors.newSingleThreadExecutor()

    fun start() {
        if (registered) return
        val tm = telephony ?: run {
            Logger.w(TAG, "TelephonyManager 不可用,跳过来电监听")
            return
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) {
            Logger.w(TAG, "READ_PHONE_STATE 未授,跳过来电监听")
            return
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            registerApi31(tm)
        } else {
            registerLegacy(tm)
        }
        registered = true
        Logger.i(TAG, "来电监听已启动 (API ${Build.VERSION.SDK_INT})")
    }

    fun stop() {
        if (!registered) return
        val tm = telephony ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (callback31 as? TelephonyCallback)?.let { tm.unregisterTelephonyCallback(it) }
            } else {
                @Suppress("DEPRECATION")
                legacy?.let { tm.listen(it, PhoneStateListener.LISTEN_NONE) }
            }
        } catch (e: Throwable) {
            Logger.e(TAG, "停 listener 异常", e)
        }
        registered = false
        callback31 = null
        legacy = null
        Logger.i(TAG, "来电监听已停")
    }

    private fun onCallState(state: Int) {
        when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK -> {
                val current = RecordingController.state.value
                // 只在 Recording 状态下暂停;已经 Paused / Idle 不动
                if (current is RecordingState.Recording) {
                    Logger.i(TAG, "通话开始 → 自动 PAUSE 录音")
                    pausedByCall = true
                    // 24h "indefinite" 暂停,实际通话结束 RESUME 提前解除
                    RecordingController.pause(context, durationMs = 24L * 3600_000L)
                }
            }
            TelephonyManager.CALL_STATE_IDLE -> {
                if (pausedByCall) {
                    Logger.i(TAG, "通话结束 → 自动 RESUME 录音")
                    pausedByCall = false
                    RecordingController.resume(context)
                }
            }
            TelephonyManager.CALL_STATE_RINGING -> {
                // 响铃不动,等用户接(OFFHOOK)或拒(IDLE)再决定
                Logger.d(TAG, "通话响铃 — 不动")
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerApi31(tm: TelephonyManager) {
        val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
            override fun onCallStateChanged(state: Int) {
                onCallState(state)
            }
        }
        callback31 = cb
        tm.registerTelephonyCallback(executor, cb)
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    private fun registerLegacy(tm: TelephonyManager) {
        val l = object : PhoneStateListener() {
            override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                onCallState(state)
            }
        }
        legacy = l
        tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
    }

    companion object {
        private const val TAG = "CallStateListener"
    }
}
