package com.jetzhu.aac.stt

import android.content.Context
import com.jetzhu.aac.audio.OpusDecoder
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.EncryptedFileStore
import com.jetzhu.aac.data.AacDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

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

    private fun writePcm16Wav(dest: File, pcmFloat: FloatArray, sampleRate: Int) {
        val nBytes = pcmFloat.size * 2
        val out = RandomAccessFile(dest, "rw")
        out.setLength(0)
        // RIFF header
        out.writeBytes("RIFF")
        out.write(le32(36 + nBytes))
        out.writeBytes("WAVE")
        out.writeBytes("fmt ")
        out.write(le32(16))            // chunk size
        out.write(le16(1))             // PCM
        out.write(le16(1))             // mono
        out.write(le32(sampleRate))
        out.write(le32(sampleRate * 2)) // byte rate
        out.write(le16(2))             // block align
        out.write(le16(16))            // bits per sample
        out.writeBytes("data")
        out.write(le32(nBytes))
        // PCM samples
        val buf = ByteBuffer.allocate(nBytes).order(ByteOrder.LITTLE_ENDIAN)
        for (v in pcmFloat) {
            val s = (v.coerceIn(-1f, 1f) * 32767).toInt().toShort()
            buf.putShort(s)
        }
        out.write(buf.array())
        out.close()
    }

    private fun le16(v: Int) = byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte())
    private fun le32(v: Int) = byteArrayOf(
        (v and 0xFF).toByte(),
        ((v ushr 8) and 0xFF).toByte(),
        ((v ushr 16) and 0xFF).toByte(),
        ((v ushr 24) and 0xFF).toByte(),
    )

    /**
     * 用 Room 中**最近一条**未转写的 Recording 跑完整链路:
     * 加密文件 → 解密 → Opus 解码 → Whisper 转写。
     */
    fun runRealRecordingTest(context: Context) {
        scope.launch {
            try {
                Logger.i(TAG, "=== 真实录音 STT 测试开始 ===")
                val db = AacDatabase.get(context)
                // 优先选短录音(< 2 分钟),省得调试时等 30 分钟
                val rec = db.recordingDao().listAll()
                    .filter { it.durationMs in 30_000..120_000 }
                    .firstOrNull()
                    ?: db.recordingDao().listAll().firstOrNull()
                if (rec == null) {
                    Logger.w(TAG, "Room 没有 Recording,先录一段再测")
                    return@launch
                }
                Logger.i(
                    TAG,
                    "选中 Recording: ${rec.id} (${rec.durationMs}ms, ${rec.fileSizeBytes}B)"
                )

                // 1. 解密到 cacheDir 临时明文 .opus
                val tmpOgg = File(context.cacheDir, "decode_${rec.id}.opus")
                tmpOgg.delete()
                val store = EncryptedFileStore(context.applicationContext)
                val decryptResult = store.openInputStream(rec.filePath)
                val plainStream = when (decryptResult) {
                    is AacResult.Success -> decryptResult.value
                    is AacResult.Failure -> {
                        Logger.e(TAG, "解密失败: ${decryptResult.error.message}")
                        return@launch
                    }
                }
                plainStream.use { input ->
                    tmpOgg.outputStream().use { input.copyTo(it) }
                }
                Logger.i(TAG, "解密临时文件: ${tmpOgg.length()}B → ${tmpOgg.absolutePath}")

                // 2. Opus → PCM 16kHz
                val pcm = when (val r = OpusDecoder.decode(tmpOgg)) {
                    is AacResult.Success -> r.value
                    is AacResult.Failure -> {
                        Logger.e(TAG, "Opus 解码失败: ${r.error.message}")
                        return@launch
                    }
                }
                tmpOgg.delete()

                // 振幅诊断:确认 PCM 不是 silence
                var maxAbs = 0f
                var sumSq = 0.0
                for (v in pcm) {
                    val a = kotlin.math.abs(v)
                    if (a > maxAbs) maxAbs = a
                    sumSq += v * v
                }
                val rms = kotlin.math.sqrt(sumSq / pcm.size).toFloat()
                Logger.i(TAG, "PCM 诊断: maxAbs=${"%.4f".format(maxAbs)}, rms=${"%.4f".format(rms)}" +
                    " (silence < 0.01,正常说话 > 0.05)")


                // 3. Whisper 转写
                val modelFile = ModelManager.ensureModel(context)
                val provider = WhisperCppProvider(modelFile.absolutePath, nThreads = 4)
                when (val r = provider.initialize()) {
                    is AacResult.Failure -> {
                        Logger.e(TAG, "Whisper 初始化失败: ${r.error.message}")
                        return@launch
                    }
                    is AacResult.Success -> {}
                }
                try {
                    when (val r = provider.transcribePcm(pcm, languageHint = "zh")) {
                        is AacResult.Success -> {
                            Logger.i(TAG, "=== 转写结果(${r.value.size} 段)===")
                            r.value.forEachIndexed { i, seg ->
                                Logger.i(
                                    TAG,
                                    "[$i] [${seg.startMs}→${seg.endMs}ms] (${seg.language}) ${seg.text.trim()}"
                                )
                            }
                        }
                        is AacResult.Failure -> Logger.e(TAG, "转写失败: ${r.error.message}")
                    }
                } finally {
                    provider.release()
                }
                Logger.i(TAG, "=== 真实录音 STT 测试结束 ===")
            } catch (e: Throwable) {
                Logger.e(TAG, "真实录音测试异常", e)
            }
        }
    }

    /**
     * Step 4 后 — 模型选型对比。
     * 拿最近一条 30-120s 的中文录音,**串行**跑 4 个 Whisper 配置,
     * logcat 打印每个配置的 RTF + 完整转写文本,jet 肉眼对比。
     */
    fun runModelBenchmark(context: Context) {
        scope.launch {
            try {
                Logger.i(TAG, "===== 模型选型 BENCHMARK 开始 =====")
                // 暂停 Scheduler 避免抢 CPU
                com.jetzhu.aac.AacApplication.schedulerSingleton?.stop()
                Logger.i(TAG, "已暂停 TranscriptionScheduler")

                val db = AacDatabase.get(context)
                val rec = db.recordingDao().listAll()
                    .filter { it.durationMs in 30_000..120_000 }
                    .firstOrNull()
                if (rec == null) {
                    Logger.w(TAG, "没有 30-120s 录音可测,先录一段")
                    return@launch
                }
                Logger.i(TAG, "测试样本: ${rec.id} (${rec.durationMs}ms)")

                // 1. 解密 + 解码 PCM(只做一次,所有配置共用)
                val tmpOgg = File(context.cacheDir, "bench_${rec.id}.opus")
                tmpOgg.delete()
                val store = EncryptedFileStore(context.applicationContext)
                val plain = when (val r = store.openInputStream(rec.filePath)) {
                    is AacResult.Success -> r.value
                    is AacResult.Failure -> {
                        Logger.e(TAG, "解密失败: ${r.error.message}")
                        return@launch
                    }
                }
                plain.use { input -> tmpOgg.outputStream().use { input.copyTo(it) } }
                val pcm = when (val r = OpusDecoder.decode(tmpOgg)) {
                    is AacResult.Success -> r.value
                    is AacResult.Failure -> {
                        Logger.e(TAG, "解码失败: ${r.error.message}")
                        return@launch
                    }
                }
                tmpOgg.delete()
                val audioMs = pcm.size * 1000L / 16000
                Logger.i(TAG, "PCM 就绪: ${pcm.size} samples (${audioMs}ms)")

                // 2. 模型确保
                val basePath = ModelManager.ensureModel(context, ModelManager.BASE_Q5_1).absolutePath
                val tinyPath = ModelManager.ensureModel(context, ModelManager.TINY_Q5_1).absolutePath

                // 3. 跑 4 个配置
                data class Cfg(val name: String, val modelPath: String, val threads: Int, val audioCtx: Int)
                val cfgs = listOf(
                    Cfg("[A] base / threads=4 / audio_ctx=0 (当前生产 baseline)", basePath, 4, 0),
                    Cfg("[B] base / threads=2 / audio_ctx=0 (省 CPU)", basePath, 2, 0),
                    Cfg("[C] base / threads=2 / audio_ctx=750 (短 ctx 加速)", basePath, 2, 750),
                    Cfg("[D] tiny / threads=2 / audio_ctx=0 (最快候选)", tinyPath, 2, 0),
                )

                for (cfg in cfgs) {
                    Logger.i(TAG, "----- 配置 ${cfg.name} -----")
                    val provider = WhisperCppProvider(
                        modelPath = cfg.modelPath,
                        nThreads = cfg.threads,
                        audioCtxTokens = cfg.audioCtx,
                    )
                    when (val r = provider.initialize()) {
                        is AacResult.Failure -> {
                            Logger.e(TAG, "${cfg.name} 初始化失败: ${r.error.message}")
                            continue
                        }
                        is AacResult.Success -> {}
                    }
                    val t0 = System.currentTimeMillis()
                    when (val r = provider.transcribePcm(pcm, languageHint = "zh")) {
                        is AacResult.Success -> {
                            val dt = System.currentTimeMillis() - t0
                            val rtf = dt.toFloat() / audioMs
                            val joined = r.value.joinToString(" / ") { it.text.trim() }
                            Logger.i(TAG, "${cfg.name} 完成: ${dt}ms, RTF=${"%.2f".format(rtf)}, segs=${r.value.size}")
                            Logger.i(TAG, "${cfg.name} 文本: $joined")
                        }
                        is AacResult.Failure -> Logger.e(TAG, "${cfg.name} 失败: ${r.error.message}")
                    }
                    provider.release()
                }
                Logger.i(TAG, "===== 模型选型 BENCHMARK 结束 =====")
            } catch (e: Throwable) {
                Logger.e(TAG, "benchmark 异常", e)
            }
        }
    }
}

