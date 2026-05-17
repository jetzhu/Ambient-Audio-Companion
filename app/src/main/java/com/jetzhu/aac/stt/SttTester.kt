package com.jetzhu.aac.stt

import android.content.Context
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Step 3.3 验证用 — 跑一次 jfk.wav 端到端 STT,检查整个链路通。
 *
 * 触发(debug only):
 *   adb shell am start -n com.jetzhu.aac.debug/com.jetzhu.aac.MainActivity \
 *     --es aac_action test_stt
 *
 * 后续 Step 3.5 真正的 TranscriptionScheduler 会取代它。
 */
object SttTester {
    private const val TAG = "SttTester"
    private const val WAV_ASSET = "test/jfk.wav"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun runJfkTest(context: Context) {
        scope.launch {
            try {
                Logger.i(TAG, "=== STT 端到端测试开始 ===")

                // 1. 确保模型在 filesDir
                val modelFile = ModelManager.ensureModel(context)

                // 2. 读 jfk.wav → float32 PCM(11 秒 16kHz mono)
                val t0 = System.currentTimeMillis()
                val pcm = context.assets.open(WAV_ASSET).use {
                    WavReader.readPcm16Mono(it)
                }
                val readMs = System.currentTimeMillis() - t0
                Logger.i(
                    TAG,
                    "WAV 解码完成: ${pcm.size} samples (${pcm.size / 16}ms 音频), 耗时 ${readMs}ms"
                )

                // 3. 初始化 Whisper
                val provider = WhisperCppProvider(
                    modelPath = modelFile.absolutePath,
                    nThreads = 4
                )
                when (val r = provider.initialize()) {
                    is AacResult.Failure -> {
                        Logger.e(TAG, "Whisper 初始化失败: ${r.error.message}")
                        return@launch
                    }
                    is AacResult.Success -> Logger.i(TAG, "Whisper 初始化 OK")
                }

                // 4. 转写
                when (val r = provider.transcribePcm(pcm, languageHint = "en")) {
                    is AacResult.Success -> {
                        Logger.i(TAG, "=== 转写结果(${r.value.size} 段)===")
                        r.value.forEachIndexed { i, seg ->
                            Logger.i(
                                TAG,
                                "[$i] [${seg.startMs}→${seg.endMs}ms] " +
                                    "(${seg.language}) ${seg.text.trim()}"
                            )
                        }
                    }
                    is AacResult.Failure -> {
                        Logger.e(TAG, "转写失败: ${r.error.message}")
                    }
                }

                // 5. 释放
                provider.release()
                Logger.i(TAG, "=== STT 端到端测试结束 ===")
            } catch (e: Throwable) {
                Logger.e(TAG, "测试异常", e)
            }
        }
    }
}
