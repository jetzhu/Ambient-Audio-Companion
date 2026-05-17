package com.jetzhu.aac

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.ui.screen.HomeScreen
import com.jetzhu.aac.ui.theme.AACTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Logger.i(TAG, "MainActivity onCreate")
        setContent {
            AACTheme {
                HomeScreen()
            }
        }
    }

    companion object {
        private const val TAG = "MainActivity"
    }
}
