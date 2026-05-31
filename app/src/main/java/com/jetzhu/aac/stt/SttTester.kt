package com.jetzhu.aac.stt

import android.content.Context
import com.jetzhu.aac.audio.OpusDecoder
import com.jetzhu.aac.audio.OpusEncoder
import com.jetzhu.aac.audio.SegmentBatcher
import com.jetzhu.aac.audio.SpeechSegment
import com.jetzhu.aac.audio.VadSegmenter
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.EncryptedFileStore
import com.jetzhu.aac.data.AacDatabase
import android.os.ParcelFileDescriptor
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
                // nThreads=2:Tensor G1 等异构 SoC 上 2 比 4 快 ~11x(见 [[whisper-thread-pin]]),
                // 跟 WhisperCppProvider 默认一致,避免测出来的 RTF 误导。
                val provider = WhisperCppProvider(
                    modelPath = modelFile.absolutePath,
                    nThreads = 2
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

    /**
     * Stage 0 探针(Google 端侧 STT 可行性,见 ADR-011 / SODA 调研)。
     *
     * 回答三个 make-or-break 问题:
     * 1. 这台设备有没有 Google 端侧识别引擎?(isOnDeviceRecognitionAvailable)
     * 2. 它认不认 EXTRA_AUDIO_SOURCE — 能不能喂我们存好的 PCM(而不是只能开麦克风)?
     * 3. 喂 jfk.wav(已知英文)能不能转出正确文本?
     *
     * SpeechRecognizer 必须在带 Looper 的线程(主线程)创建 + 调用,回调也在主线程。
     * 喂音频走 ParcelFileDescriptor pipe:读端给识别器,写端后台线程写 16-bit PCM。
     */
    fun runGoogleOnDeviceProbe(context: Context) {
        if (android.os.Build.VERSION.SDK_INT < 33) {
            Logger.e(TAG, "Google 端侧探针:需要 API 33+,当前 ${android.os.Build.VERSION.SDK_INT}")
            return
        }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        handler.post {
            val available = android.speech.SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
            Logger.i(TAG, "=== Google 端侧探针 ===")
            Logger.i(TAG, "isOnDeviceRecognitionAvailable = $available")
            if (!available) {
                Logger.e(TAG, "本机无 Google 端侧识别引擎(无 GMS / 未装语言包 / 不支持)→ 端侧 fast-path 不可用")
                return@post
            }
            val recognizer = try {
                android.speech.SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
            } catch (e: Throwable) {
                Logger.e(TAG, "createOnDeviceSpeechRecognizer 失败", e)
                return@post
            }

            // 读 jfk.wav → 16-bit PCM 字节
            val pcmBytes = try {
                val floats = context.assets.open(WAV_ASSET).use { WavReader.readPcm16Mono(it) }
                val bb = ByteBuffer.allocate(floats.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (v in floats) bb.putShort((v.coerceIn(-1f, 1f) * 32767).toInt().toShort())
                bb.array()
            } catch (e: Throwable) {
                Logger.e(TAG, "读 jfk.wav 失败", e); recognizer.destroy(); return@post
            }

            val pipe = ParcelFileDescriptor.createPipe()
            val readFd = pipe[0]
            val writeFd = pipe[1]

            val intent = android.content.Intent(android.speech.RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                    android.speech.RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(android.speech.RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                putExtra(android.speech.RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                // 关键:喂存好的 PCM,而不是麦克风
                putExtra(android.speech.RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
                putExtra(android.speech.RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING,
                    android.media.AudioFormat.ENCODING_PCM_16BIT)
                putExtra(android.speech.RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
                putExtra(android.speech.RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
            }

            recognizer.setRecognitionListener(object : android.speech.RecognitionListener {
                override fun onReadyForSpeech(params: android.os.Bundle?) = Logger.i(TAG, "probe onReadyForSpeech")
                override fun onBeginningOfSpeech() = Logger.i(TAG, "probe onBeginningOfSpeech")
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() = Logger.i(TAG, "probe onEndOfSpeech")
                override fun onError(error: Int) {
                    Logger.e(TAG, "probe onError code=$error (${errName(error)}) — 若 EXTRA_AUDIO_SOURCE 不被支持通常报这里")
                    recognizer.destroy()
                }
                override fun onResults(results: android.os.Bundle?) {
                    val txt = results?.getStringArrayList(
                        android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    Logger.i(TAG, "✅ probe onResults: \"$txt\"")
                    Logger.i(TAG, "=== 端侧探针结束:文件喂入可用 ===")
                    recognizer.destroy()
                }
                override fun onPartialResults(partialResults: android.os.Bundle?) {
                    val txt = partialResults?.getStringArrayList(
                        android.speech.SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!txt.isNullOrBlank()) Logger.i(TAG, "probe partial: \"$txt\"")
                }
                override fun onEvent(eventType: Int, params: android.os.Bundle?) {}
            })

            // 后台线程把 PCM 写进 pipe 写端,写完关闭(关闭 = 音频结束,识别器出 onResults)
            scope.launch {
                try {
                    ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { os ->
                        os.write(pcmBytes); os.flush()
                    }
                    Logger.i(TAG, "probe: 已写入 ${pcmBytes.size}B PCM 到 pipe 并关闭写端")
                } catch (e: Throwable) {
                    Logger.e(TAG, "probe: 写 PCM 失败", e)
                }
            }

            recognizer.startListening(intent)
            Logger.i(TAG, "probe: startListening 已调用,等回调…")
        }
    }

    private fun errName(code: Int): String = when (code) {
        android.speech.SpeechRecognizer.ERROR_NO_MATCH -> "NO_MATCH"
        android.speech.SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "SPEECH_TIMEOUT"
        android.speech.SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "RECOGNIZER_BUSY"
        android.speech.SpeechRecognizer.ERROR_CLIENT -> "CLIENT"
        android.speech.SpeechRecognizer.ERROR_AUDIO -> "AUDIO"
        android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "INSUFFICIENT_PERMISSIONS"
        android.speech.SpeechRecognizer.ERROR_CANNOT_CHECK_SUPPORT -> "CANNOT_CHECK_SUPPORT"
        android.speech.SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "LANGUAGE_NOT_SUPPORTED"
        android.speech.SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE -> "LANGUAGE_UNAVAILABLE"
        else -> "code $code"
    }

    /** 端到端测试 SherpaOnnxProvider(流式 transducer)跑 jfk.wav。 */
    fun runSherpaProviderTest(context: Context) {
        scope.launch {
            Logger.i(TAG, "=== SherpaOnnxProvider 测试 ===")
            val dir = File(context.getExternalFilesDir("models"), "sherpa-stream-zh-en")
            val provider = SherpaOnnxProvider(dir.absolutePath)
            when (val r = provider.initialize()) {
                is AacResult.Failure -> { Logger.e(TAG, "init 失败: ${r.error.message}"); return@launch }
                is AacResult.Success -> Logger.i(TAG, "init OK")
            }
            val pcm = context.assets.open(WAV_ASSET).use { WavReader.readPcm16Mono(it) }
            when (val r = provider.transcribePcm(pcm, "auto")) {
                is AacResult.Success -> {
                    Logger.i(TAG, "✅ 结果(${r.value.size} 段):")
                    r.value.forEach { Logger.i(TAG, "   [${it.startMs}→${it.endMs}ms] ${it.text}") }
                }
                is AacResult.Failure -> Logger.e(TAG, "转写失败: ${r.error.message}")
            }
            provider.release()
            Logger.i(TAG, "=== SherpaOnnxProvider 测试结束 ===")
        }
    }

    /** 端到端测试 GoogleOnDeviceProvider(分段会话 + 结果累积)跑 jfk.wav。 */
    fun runGoogleProviderTest(context: Context) {
        scope.launch {
            Logger.i(TAG, "=== GoogleOnDeviceProvider 测试 ===")
            val provider = GoogleOnDeviceProvider(context)
            when (val r = provider.initialize()) {
                is AacResult.Failure -> { Logger.e(TAG, "init 失败: ${r.error.message}"); return@launch }
                is AacResult.Success -> Logger.i(TAG, "init OK")
            }
            val pcm = context.assets.open(WAV_ASSET).use { WavReader.readPcm16Mono(it) }
            when (val r = provider.transcribePcm(pcm, "en")) {
                is AacResult.Success -> {
                    Logger.i(TAG, "✅ 结果(${r.value.size} 段):")
                    r.value.forEach { Logger.i(TAG, "   [${it.startMs}→${it.endMs}ms] ${it.text}") }
                }
                is AacResult.Failure -> Logger.e(TAG, "转写失败: ${r.error.message}")
            }
            provider.release()
            Logger.i(TAG, "=== GoogleOnDeviceProvider 测试结束 ===")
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
                // TranscriptionScheduler 已退役(实时转写改 RecordingService 直连 sherpa),无需暂停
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

    /**
     * Step 6 PoC — VAD 切句 + 单段 Whisper 串行转写,模拟"准实时"管线。
     * 拿一条 30-120s 的现有录音 → 解密 + 解码出整段 PCM →
     * 按 100ms chunk 喂 VadSegmenter(模拟实时帧流)→ 每出一个 SpeechSegment
     * 立刻喂 Whisper → logcat 打印"切出第 N 段 + 转写文字 + 端到端时延"。
     */
    fun runVadPoc(context: Context) {
        scope.launch {
            try {
                Logger.i(TAG, "===== VAD + Whisper POC 开始 =====")
                // TranscriptionScheduler 已退役(实时转写改 RecordingService 直连 sherpa),无需暂停
                Logger.i(TAG, "已暂停 TranscriptionScheduler")

                val db = AacDatabase.get(context)
                val rec = db.recordingDao().listAll()
                    .filter { it.durationMs in 30_000..120_000 }
                    .firstOrNull()
                if (rec == null) {
                    Logger.w(TAG, "没有 30-120s 录音可用,先录一段")
                    return@launch
                }
                Logger.i(TAG, "样本: ${rec.id} (${rec.durationMs}ms)")

                // 1. 解密 + 解码
                val tmpOgg = File(context.cacheDir, "vadpoc_${rec.id}.opus")
                tmpOgg.delete()
                val store = EncryptedFileStore(context.applicationContext)
                val plain = when (val r = store.openInputStream(rec.filePath)) {
                    is AacResult.Success -> r.value
                    is AacResult.Failure -> {
                        Logger.e(TAG, "解密失败: ${r.error.message}"); return@launch
                    }
                }
                plain.use { it -> tmpOgg.outputStream().use { o -> it.copyTo(o) } }
                val pcm = when (val r = OpusDecoder.decode(tmpOgg)) {
                    is AacResult.Success -> r.value
                    is AacResult.Failure -> {
                        Logger.e(TAG, "Opus 解码失败: ${r.error.message}")
                        tmpOgg.delete(); return@launch
                    }
                }
                tmpOgg.delete()
                Logger.i(TAG, "PCM 就绪: ${pcm.size} samples (${pcm.size * 1000L / 16000}ms)")

                // 2. 启 Whisper(单实例,threads=2,**batched 大段用默认 audio_ctx=0**)
                val modelFile = ModelManager.ensureModel(context)
                val whisper = WhisperCppProvider(modelFile.absolutePath) // audio_ctx=0 默认
                when (val r = whisper.initialize()) {
                    is AacResult.Failure -> {
                        Logger.e(TAG, "Whisper 初始化失败: ${r.error.message}"); return@launch
                    }
                    is AacResult.Success -> {}
                }

                // 3. 喂 VAD 模拟实时帧流 + SegmentBatcher 累积 → batch transcribe
                val chunkSize = 1600
                val segmenter = VadSegmenter()
                val batcher = SegmentBatcher()
                val tStart = System.currentTimeMillis()
                var batchIdx = 0
                var offset = 0
                try {
                    while (offset + chunkSize <= pcm.size) {
                        val chunk = pcm.copyOfRange(offset, offset + chunkSize)
                        offset += chunkSize
                        for (seg in segmenter.feed(chunk)) {
                            batcher.addAndMaybeEmit(seg)?.let { batch ->
                                batchIdx++
                                transcribeBatch(whisper, batch, batchIdx, tStart)
                            }
                        }
                    }
                    segmenter.flush()?.let { seg ->
                        batcher.addAndMaybeEmit(seg)?.let { batch ->
                            batchIdx++
                            transcribeBatch(whisper, batch, batchIdx, tStart)
                        }
                    }
                    batcher.flush()?.let { batch ->
                        batchIdx++
                        Logger.i(TAG, "(flush 残 batch)")
                        transcribeBatch(whisper, batch, batchIdx, tStart)
                    }
                } finally {
                    segmenter.close()
                    whisper.release()
                }
                Logger.i(TAG, "===== VAD + Whisper POC 结束(共 $batchIdx batches) =====")
            } catch (e: Throwable) {
                Logger.e(TAG, "VAD POC 异常", e)
            }
        }
    }

    /**
     * Qwen3-ASR 端到端测试 — 拿最近一条 30-120s 录音,过 QwenAsrProvider 完整转写。
     * 触发: adb shell am start -n com.jetzhu.aac.debug/com.jetzhu.aac.MainActivity --es aac_action test_qwen
     */
    fun runQwenTest(context: Context) {
        scope.launch {
            try {
                Logger.i(TAG, "===== Qwen 端到端测试开始 =====")
                // TranscriptionScheduler 已退役(实时转写改 RecordingService 直连 sherpa),无需暂停
                // 也停掉 RecordingService 释放大核(否则 Qwen 推理被调到 A55 小核,RTF 慢 8x)
                com.jetzhu.aac.audio.RecordingController.stop(context)
                Logger.i(TAG, "已暂停 TranscriptionScheduler + RecordingService")
                // 提到 URGENT_AUDIO 让 Android 调度器把当前线程 pin 到大核
                android.os.Process.setThreadPriority(
                    android.os.Process.THREAD_PRIORITY_URGENT_AUDIO
                )

                val modelFile = ModelManager.findLargeModel(
                    context, com.jetzhu.aac.query.ApiKeyStore.SttModel.QWEN_06B_Q8.modelFileName
                )
                if (modelFile == null) {
                    Logger.e(TAG, "Qwen 模型未就位 — 请 adb push 到 externalFilesDir/models/")
                    return@launch
                }
                Logger.i(TAG, "Qwen 模型: ${modelFile.absolutePath} (${modelFile.length() / 1024 / 1024}MB)")

                val db = AacDatabase.get(context)
                // 优先挑 9dbada42 / 5fb08062 / 20c1fc8e(已知有真实人声朗读),其次随便挑
                val targetPrefixes = listOf("9dbada42", "5fb08062", "20c1fc8e", "92524279")
                val all = db.recordingDao().listAll()
                val rec = targetPrefixes.firstNotNullOfOrNull { pre ->
                    all.firstOrNull { it.id.startsWith(pre) }
                } ?: all.filter { it.durationMs in 30_000..120_000 }.firstOrNull()
                if (rec == null) {
                    Logger.w(TAG, "没有 30-120s 录音,先录一段")
                    return@launch
                }
                Logger.i(TAG, "测试样本: ${rec.id} (${rec.durationMs}ms)")

                // 解密 + 解码
                val tmpOgg = File(context.cacheDir, "qwen_test_${rec.id}.opus").also { it.delete() }
                val store = EncryptedFileStore(context.applicationContext)
                val plain = when (val r = store.openInputStream(rec.filePath)) {
                    is AacResult.Success -> r.value
                    is AacResult.Failure -> {
                        Logger.e(TAG, "解密失败: ${r.error.message}"); return@launch
                    }
                }
                plain.use { it -> tmpOgg.outputStream().use { o -> it.copyTo(o) } }
                val pcm = when (val r = OpusDecoder.decode(tmpOgg)) {
                    is AacResult.Success -> r.value
                    is AacResult.Failure -> {
                        Logger.e(TAG, "Opus 解码失败: ${r.error.message}")
                        tmpOgg.delete(); return@launch
                    }
                }
                tmpOgg.delete()
                val audioMs = pcm.size * 1000L / 16000
                Logger.i(TAG, "PCM 就绪: ${pcm.size} samples (${audioMs}ms)")

                val provider = QwenAsrProvider(modelFile.absolutePath, nThreads = 2)
                when (val r = provider.initialize()) {
                    is AacResult.Failure -> {
                        Logger.e(TAG, "Qwen 初始化失败: ${r.error.message}"); return@launch
                    }
                    is AacResult.Success -> Logger.i(TAG, "Qwen 初始化 OK")
                }
                try {
                    val t0 = System.currentTimeMillis()
                    when (val r = provider.transcribePcm(pcm, "auto")) {
                        is AacResult.Success -> {
                            val dt = System.currentTimeMillis() - t0
                            val rtf = dt.toFloat() / audioMs
                            Logger.i(TAG, "Qwen 转写完成: ${dt}ms, RTF=${"%.2f".format(rtf)}, segs=${r.value.size}")
                            r.value.forEachIndexed { i, s ->
                                Logger.i(TAG, "[$i] (${s.language}) ${s.text.trim()}")
                            }
                        }
                        is AacResult.Failure -> Logger.e(TAG, "转写失败: ${r.error.message}")
                    }
                } finally {
                    provider.release()
                }
                Logger.i(TAG, "===== Qwen 端到端测试结束 =====")
            } catch (e: Throwable) {
                Logger.e(TAG, "Qwen 测试异常", e)
            }
        }
    }

    /**
     * Qwen3-ASR spike — 把最近若干条 30-120s 录音解密 + OPUS 解码 + 写 16k mono PCM16 WAV 到
     * `externalFilesDir/Downloads`,让 PC 端跑 Qwen 模型做质量对比。
     *
     * 装机后触发:
     *   adb shell am start -n com.jetzhu.aac.debug/com.jetzhu.aac.MainActivity \
     *     --es aac_action export_wav
     *
     * 拉取:
     *   adb pull /sdcard/Android/data/com.jetzhu.aac.debug/files/Downloads/ ./wav_out
     */
    fun runExportWav(context: Context, maxClips: Int = 30, idPrefixes: List<String>? = null) {
        scope.launch {
            try {
                Logger.i(TAG, "===== 导出 WAV 开始 =====")
                val db = AacDatabase.get(context)
                val all = db.recordingDao().listAll()
                Logger.i(TAG, "Room 共 ${all.size} 条录音 — 全部 dump:")
                all.sortedByDescending { it.startTime }.forEach {
                    Logger.i(TAG, "  ${it.id.take(8)}  start=${it.startTime}  dur=${it.durationMs}ms")
                }
                val recs = if (idPrefixes != null && idPrefixes.isNotEmpty()) {
                    Logger.i(TAG, "按 ID 前缀过滤: ${idPrefixes.joinToString(",")}")
                    all.filter { rec -> idPrefixes.any { rec.id.startsWith(it) } }
                } else {
                    all.filter { it.durationMs in 30_000..180_000 }
                        .sortedByDescending { it.startTime }
                        .take(maxClips)
                }
                if (recs.isEmpty()) {
                    Logger.w(TAG, "没有可导出的录音 (5-180s)")
                    return@launch
                }
                val outDir = File(
                    context.getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS),
                    "qwen_spike"
                ).apply { mkdirs() }
                // 清旧 WAV 防混淆
                outDir.listFiles()?.forEach { if (it.name.endsWith(".wav")) it.delete() }
                Logger.i(TAG, "输出目录: ${outDir.absolutePath}")

                val store = EncryptedFileStore(context.applicationContext)
                for (rec in recs) {
                    val shortId = rec.id.take(8)
                    Logger.i(TAG, "处理 $shortId (${rec.durationMs}ms)...")
                    val tmpOgg = File(context.cacheDir, "exp_${shortId}.opus").also { it.delete() }
                    val plain = when (val r = store.openInputStream(rec.filePath)) {
                        is AacResult.Success -> r.value
                        is AacResult.Failure -> {
                            Logger.e(TAG, "$shortId 解密失败: ${r.error.message}")
                            continue
                        }
                    }
                    plain.use { input -> tmpOgg.outputStream().use { input.copyTo(it) } }
                    val pcm = when (val r = OpusDecoder.decode(tmpOgg)) {
                        is AacResult.Success -> r.value
                        is AacResult.Failure -> {
                            Logger.e(TAG, "$shortId 解码失败: ${r.error.message}")
                            tmpOgg.delete()
                            continue
                        }
                    }
                    tmpOgg.delete()
                    val durMs = pcm.size * 1000L / 16000
                    val wav = File(outDir, "${shortId}_${durMs}ms.wav")
                    writePcm16Wav(wav, pcm, 16000)
                    Logger.i(TAG, "  → ${wav.name} (${wav.length()}B, ${durMs}ms)")
                }
                Logger.i(TAG, "===== 导出 WAV 结束 (${recs.size} 个) =====")
                Logger.i(TAG, "拉取: adb pull ${outDir.absolutePath} ./wav_out")
            } catch (e: Throwable) {
                Logger.e(TAG, "导出 WAV 异常", e)
            }
        }
    }

    /**
     * Step 6 Task 28 验证 — OpusEncoder 闭环测试。
     * jfk.wav → PCM → OpusEncoder → .opus → OpusDecoder → PCM,比较前后是否一致。
     */
    fun runOpusEncodeTest(context: Context) {
        scope.launch {
            try {
                Logger.i(TAG, "===== OpusEncoder 闭环测试开始 =====")
                // 1. 读 jfk.wav
                val pcmIn = context.assets.open("test/jfk.wav").use {
                    WavReader.readPcm16Mono(it)
                }
                Logger.i(TAG, "输入: ${pcmIn.size} samples (${pcmIn.size * 1000L / 16000}ms)")

                // 2. encode
                val outFile = File(context.cacheDir, "encode_test_jfk.opus")
                outFile.delete()
                val t0 = System.currentTimeMillis()
                OpusEncoder(outFile).use { enc ->
                    enc.start()
                    // 模拟分帧喂(每 100ms 一次,模拟 AudioRecorder 行为)
                    val chunkSize = 1600
                    var off = 0
                    while (off < pcmIn.size) {
                        val end = (off + chunkSize).coerceAtMost(pcmIn.size)
                        enc.encode(pcmIn.copyOfRange(off, end))
                        off = end
                    }
                    enc.finish()
                }
                val encMs = System.currentTimeMillis() - t0
                Logger.i(TAG, "Encode 完成: ${outFile.length()}B,${encMs}ms")

                // 3. decode 回 PCM
                val t1 = System.currentTimeMillis()
                val pcmOut = when (val r = OpusDecoder.decode(outFile)) {
                    is AacResult.Success -> r.value
                    is AacResult.Failure -> {
                        Logger.e(TAG, "Decode 失败: ${r.error.message}")
                        return@launch
                    }
                }
                val decMs = System.currentTimeMillis() - t1
                Logger.i(TAG, "Decode 完成: ${pcmOut.size} samples,${decMs}ms")

                // 4. 比较
                val lenDelta = pcmOut.size - pcmIn.size
                val maxAbsIn = pcmIn.maxOfOrNull { kotlin.math.abs(it) } ?: 0f
                val maxAbsOut = pcmOut.maxOfOrNull { kotlin.math.abs(it) } ?: 0f
                Logger.i(
                    TAG,
                    "对比: in=${pcmIn.size}, out=${pcmOut.size}, delta=$lenDelta " +
                        "(${"%.1f".format(lenDelta * 100f / pcmIn.size)}%) " +
                        "maxAbs in=${"%.3f".format(maxAbsIn)} out=${"%.3f".format(maxAbsOut)}"
                )
                if (kotlin.math.abs(lenDelta) > pcmIn.size / 10) {
                    Logger.e(TAG, "⚠ 长度偏差过大(>10%),可能 encoder 有问题")
                }
                if (maxAbsOut < 0.05f) {
                    Logger.e(TAG, "⚠ 输出几乎是 silence,encoder 输出有问题")
                }
                Logger.i(TAG, "===== OpusEncoder 闭环测试结束 =====")
            } catch (e: Throwable) {
                Logger.e(TAG, "OpusEncoder 测试异常", e)
            }
        }
    }

    private suspend fun transcribeBatch(
        whisper: WhisperCppProvider,
        batch: com.jetzhu.aac.audio.SegmentBatch,
        idx: Int,
        tStartMs: Long,
    ) {
        val durMs = batch.endMs - batch.startMs
        val t0 = System.currentTimeMillis()
        when (val r = whisper.transcribePcm(batch.pcm, languageHint = "zh")) {
            is AacResult.Success -> {
                val infMs = System.currentTimeMillis() - t0
                val totalMs = System.currentTimeMillis() - tStartMs
                Logger.i(
                    TAG,
                    "[B$idx] [${batch.startMs}→${batch.endMs}ms batch ${durMs}ms, ${batch.speechSpans.size} segs] " +
                        "推理${infMs}ms RTF=${"%.2f".format(infMs.toFloat() / durMs)} " +
                        "实时戳${totalMs}ms"
                )
                r.value.forEachIndexed { i, sub ->
                    val absStart = batch.startMs + sub.startMs
                    val absEnd = batch.startMs + sub.endMs
                    Logger.i(TAG, "  [B$idx.$i] [${absStart}→${absEnd}ms] ${sub.text.trim()}")
                }
            }
            is AacResult.Failure -> Logger.e(TAG, "[B$idx] 转写失败: ${r.error.message}")
        }
    }
}

