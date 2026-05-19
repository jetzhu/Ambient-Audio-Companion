package com.jetzhu.aac

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.jetzhu.aac.audio.RecordingController
import com.jetzhu.aac.core.Logger
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.jetzhu.aac.query.ApiKeyStore
import com.jetzhu.aac.stt.SttTester
import com.jetzhu.aac.ui.screen.ConsentScreen
import com.jetzhu.aac.ui.screen.MainScaffold
import com.jetzhu.aac.ui.theme.AACTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Logger.i(TAG, "MainActivity onCreate")
        // 仅 debug build:接受 adb 通过 intent extra "aac_action" 触发 start/stop。
        // 触发后立即 finish,不显示 UI,锁屏状态下也不会唤屏。
        if (handleDebugAction(intent)) return
        enableEdgeToEdge()
        setContent {
            AACTheme {
                var consented by remember {
                    mutableStateOf(ApiKeyStore.hasConsented(this@MainActivity))
                }
                if (consented) {
                    MainScaffold()
                } else {
                    ConsentScreen(
                        onAccept = {
                            ApiKeyStore.setConsented(this@MainActivity, true)
                            consented = true
                        },
                        onDecline = {
                            finishAffinity() // 不同意 → 退出 App
                        },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // 若 Activity 已存在(launchMode 配 singleTop 或 adb 传 FLAG_ACTIVITY_SINGLE_TOP)
        handleDebugAction(intent)
    }

    /**
     * 处理 adb 触发的 debug 命令。命令形式:
     *   adb shell am start -n com.jetzhu.aac.debug/com.jetzhu.aac.MainActivity \
     *     --es aac_action start
     *   adb shell am start -n com.jetzhu.aac.debug/com.jetzhu.aac.MainActivity \
     *     --es aac_action stop
     *
     * 只在 debug build 启用,release 直接返回 false 不做事。
     *
     * @return 是否消费了 intent(true 表示已处理且 Activity 应 finish)
     */
    private fun handleDebugAction(intent: Intent?): Boolean {
        if (!BuildConfig.DEBUG) return false
        val action = intent?.getStringExtra(EXTRA_DEBUG_ACTION) ?: return false
        Logger.i(TAG, "处理 debug action: $action")
        when (action) {
            "start" -> RecordingController.start(applicationContext)
            "stop" -> RecordingController.stop(applicationContext)
            "test_stt" -> SttTester.runJfkTest(applicationContext)
            "test_stt_real" -> SttTester.runRealRecordingTest(applicationContext)
            "benchmark" -> SttTester.runModelBenchmark(applicationContext)
            "vad_poc" -> SttTester.runVadPoc(applicationContext)
            "opus_encode_test" -> SttTester.runOpusEncodeTest(applicationContext)
            else -> {
                Logger.w(TAG, "未知 debug action: $action")
                return false
            }
        }
        finish()
        return true
    }

    companion object {
        private const val TAG = "MainActivity"
        private const val EXTRA_DEBUG_ACTION = "aac_action"
    }
}
