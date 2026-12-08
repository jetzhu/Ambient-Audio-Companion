package com.jetzhu.aac.stt

import android.content.Context
import android.net.ConnectivityManager
import com.jetzhu.aac.core.Logger
import com.jetzhu.aac.crypto.HybridTls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * 端侧模型首启下载 — 让朋友 sideload 装完即用,不用 adb push。
 *
 * 多源 fallback(ADR-012):主源 = AAC GitHub Release 裁剪 zip(~168MB,小);
 * fallback = k2-fsa 公开 tarball(511MB,.tar.bz2)。源列表可配(Settings 可塞自定义 URL)。
 * 默认仅在非计费网络(Wi-Fi)自动下;Settings 手动触发不限网络。
 *
 * 下到 externalFilesDir/models/<dir>/(跟 adb push 同一位置,Provider 无需改)。
 */
object ModelDownloader {
    private const val TAG = "ModelDownloader"

    private val http = HybridTls.on(OkHttpClient.Builder())
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    sealed class Status {
        object Ready : Status()                  // 文件齐了
        object Pending : Status()                // 还没开始
        object WaitingWifi : Status()            // 计费网络,等 Wi-Fi(或手动触发)
        data class Downloading(val pct: Int, val source: String) : Status()
        object Extracting : Status()
        data class Failed(val msg: String) : Status()
    }

    enum class Format { ZIP, TAR_BZ2, RAW }  // RAW = 单文件直存,不解压
    data class Source(val url: String, val format: Format)

    private val _sherpa = MutableStateFlow<Status>(Status.Pending)
    val sherpa: StateFlow<Status> = _sherpa
    private val sherpaMutex = Mutex()

    private const val SHERPA_DIR = "sherpa-stream-zh-en"
    private val SHERPA_FILES = listOf(
        "encoder-epoch-99-avg-1.int8.onnx",
        "decoder-epoch-99-avg-1.onnx",
        "joiner-epoch-99-avg-1.int8.onnx",
        "tokens.txt",
    )
    private val SHERPA_SOURCES = listOf(
        Source(
            // 公开 models 仓(代码仓私有,asset 不可匿名下);裁剪 int8 zip,~168MB
            "https://github.com/jetzhu/aac-models/releases/download/models-v1/sherpa-stream-zh-en-int8.zip",
            Format.ZIP,
        ),
        Source(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20.tar.bz2",
            Format.TAR_BZ2,
        ),
    )

    // ---- Qwen 离线重转模型(1.35GB,opt-in,默认不下)----
    private val _qwen = MutableStateFlow<Status>(Status.Pending)
    val qwen: StateFlow<Status> = _qwen
    private val qwenMutex = Mutex()
    private const val QWEN_FILE = "qwen3-asr-0.6b-q8_0.gguf"
    private val QWEN_SOURCES = listOf(
        Source("https://github.com/jetzhu/aac-models/releases/download/models-v1/$QWEN_FILE", Format.RAW),
    )

    // ---- 标点模型(CT-Transformer 中英,句子级断句用;opt-in)----
    private val _punct = MutableStateFlow<Status>(Status.Pending)
    val punct: StateFlow<Status> = _punct
    private val punctMutex = Mutex()
    private const val PUNCT_DIR = "sherpa-punct-ct-zh-en"
    private val PUNCT_FILES = listOf("model.onnx")
    private val PUNCT_SOURCES = listOf(
        // 主源:aac-models 直存 model.onnx(RAW,免设备端 bz2 解压,~281MB)
        Source(
            "https://github.com/jetzhu/aac-models/releases/download/models-v1/sherpa-punct-ct-zh-en-model.onnx",
            Format.RAW,
        ),
        // fallback:k2-fsa 官方 tarball(抽 model.onnx)
        Source(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/punctuation-models/sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12.tar.bz2",
            Format.TAR_BZ2,
        ),
    )

    fun punctDir(context: Context): File =
        File(context.getExternalFilesDir("models"), PUNCT_DIR)

    fun isPunctReady(context: Context): Boolean =
        File(punctDir(context), "model.onnx").let { it.exists() && it.length() > 0 }

    /** 标点模型 model.onnx 绝对路径;未就位返回 null。 */
    fun punctModelFile(context: Context): String? =
        File(punctDir(context), "model.onnx").takeIf { it.exists() && it.length() > 0 }?.absolutePath

    /** 标点模型 opt-in 下载(k2-fsa tarball,只抽 model.onnx)。 */
    suspend fun ensurePunct(context: Context, userInitiated: Boolean = true): Boolean = punctMutex.withLock {
        if (isPunctReady(context)) { _punct.value = Status.Ready; return@withLock true }
        if (!userInitiated && isMetered(context)) { _punct.value = Status.WaitingWifi; return@withLock false }
        val dir = punctDir(context).apply { mkdirs() }
        val dest = File(dir, "model.onnx")
        for (src in PUNCT_SOURCES) {
            try {
                Logger.i(TAG, "下载标点模型: ${src.url}")
                if (src.format == Format.RAW) {
                    val part = File(dir, "model.onnx.part").also { it.delete() }
                    downloadTo(src, part) { pct -> _punct.value = Status.Downloading(pct, shortHost(src.url)) }
                    if (part.renameTo(dest) && isPunctReady(context)) {
                        Logger.i(TAG, "标点模型就位 ← ${shortHost(src.url)}")
                        _punct.value = Status.Ready
                        return@withLock true
                    }
                } else {
                    val tmp = File(context.cacheDir, "punct_dl.tar.bz2")
                    downloadTo(src, tmp) { pct -> _punct.value = Status.Downloading(pct, shortHost(src.url)) }
                    _punct.value = Status.Extracting
                    extract(src.format, tmp, dir, PUNCT_FILES)
                    tmp.delete()
                    if (isPunctReady(context)) {
                        Logger.i(TAG, "标点模型就位 ← ${shortHost(src.url)}")
                        _punct.value = Status.Ready
                        return@withLock true
                    }
                }
                Logger.w(TAG, "标点源未就位,试下一源")
            } catch (e: Throwable) {
                Logger.w(TAG, "标点源失败 ${src.url}: ${e.message}")
            }
        }
        _punct.value = Status.Failed("标点模型下载失败")
        false
    }

    fun isQwenReady(context: Context): Boolean =
        File(context.getExternalFilesDir("models"), QWEN_FILE).let { it.exists() && it.length() > 0 }

    /** Qwen 是 opt-in:只在用户手动点时下(1.35GB,不限网络由用户决定)。 */
    suspend fun ensureQwen(context: Context): Boolean = qwenMutex.withLock {
        if (isQwenReady(context)) { _qwen.value = Status.Ready; return@withLock true }
        val dest = File(context.getExternalFilesDir("models"), QWEN_FILE)
        for (src in QWEN_SOURCES) {
            try {
                Logger.i(TAG, "下载 Qwen 模型: ${src.url}")
                val part = File(dest.parentFile, "$QWEN_FILE.part").also { it.delete() }
                downloadTo(src, part) { pct -> _qwen.value = Status.Downloading(pct, shortHost(src.url)) }
                if (part.renameTo(dest) && isQwenReady(context)) {
                    Logger.i(TAG, "Qwen 模型就位 ← ${shortHost(src.url)}")
                    _qwen.value = Status.Ready
                    return@withLock true
                }
            } catch (e: Throwable) {
                Logger.w(TAG, "Qwen 源失败 ${src.url}: ${e.message}")
            }
        }
        _qwen.value = Status.Failed("Qwen 下载失败")
        false
    }

    /** UI 打开时刷新状态:文件已在但状态还停在 Pending 的情况(如 Qwen 之前手动 push 过)。 */
    fun refreshStatus(context: Context) {
        val s = _sherpa.value
        if (isSherpaReady(context) && s !is Status.Downloading && s !is Status.Extracting) _sherpa.value = Status.Ready
        if (isQwenReady(context) && _qwen.value !is Status.Downloading) _qwen.value = Status.Ready
        if (isPunctReady(context) && _punct.value !is Status.Downloading && _punct.value !is Status.Extracting) _punct.value = Status.Ready
    }

    fun sherpaDir(context: Context): File =
        File(context.getExternalFilesDir("models"), SHERPA_DIR)

    fun isSherpaReady(context: Context): Boolean {
        val dir = sherpaDir(context)
        return SHERPA_FILES.all { File(dir, it).let { f -> f.exists() && f.length() > 0 } }
    }

    /**
     * 确保 sherpa 模型就位。已就位→true。否则按源顺序下载+解压+校验。
     * @param userInitiated true=Settings 手动点(不限网络);false=首启自动(仅 Wi-Fi)
     * @param overrideUrl 可选自定义源(zip),排在最前
     */
    suspend fun ensureSherpa(
        context: Context,
        userInitiated: Boolean = false,
        overrideUrl: String? = null,
    ): Boolean = sherpaMutex.withLock {
        if (isSherpaReady(context)) { _sherpa.value = Status.Ready; return@withLock true }
        if (!userInitiated && isMetered(context)) {
            Logger.i(TAG, "计费网络,首启不自动下 sherpa,等 Wi-Fi 或手动触发")
            _sherpa.value = Status.WaitingWifi
            return@withLock false
        }
        val sources = buildList {
            overrideUrl?.takeIf { it.isNotBlank() }?.let { add(Source(it, guessFormat(it))) }
            addAll(SHERPA_SOURCES)
        }
        val dir = sherpaDir(context).apply { mkdirs() }
        for (src in sources) {
            try {
                Logger.i(TAG, "下载 sherpa 模型: ${src.url}")
                val tmp = File(context.cacheDir, "sherpa_dl.${if (src.format == Format.ZIP) "zip" else "tar.bz2"}")
                downloadTo(src, tmp) { pct -> _sherpa.value = Status.Downloading(pct, shortHost(src.url)) }
                _sherpa.value = Status.Extracting
                extract(src.format, tmp, dir, SHERPA_FILES)
                tmp.delete()
                if (isSherpaReady(context)) {
                    Logger.i(TAG, "sherpa 模型就位 ← ${shortHost(src.url)}")
                    _sherpa.value = Status.Ready
                    return@withLock true
                }
                Logger.w(TAG, "解压后文件不齐,试下一源")
            } catch (e: Throwable) {
                Logger.w(TAG, "源失败 ${src.url}: ${e.message}")
            }
        }
        _sherpa.value = Status.Failed("所有源下载失败")
        false
    }

    // ---------------- 下载 + 解压 ----------------

    private suspend fun downloadTo(src: Source, dest: File, onPct: (Int) -> Unit) =
        withContext(Dispatchers.IO) {
            dest.delete()
            val req = Request.Builder().url(src.url).build()
            http.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val body = resp.body ?: error("空 body")
                val total = body.contentLength()
                var read = 0L
                var lastPct = -1
                body.byteStream().use { input ->
                    dest.outputStream().use { out ->
                        val buf = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            read += n
                            if (total > 0) {
                                val pct = (read * 100 / total).toInt()
                                if (pct != lastPct) { lastPct = pct; onPct(pct) }
                            }
                        }
                    }
                }
            }
        }

    /** 把归档里 basename ∈ wanted 的文件抽到 destDir(扁平)。 */
    private fun extract(format: Format, archive: File, destDir: File, wanted: List<String>) {
        when (format) {
            Format.ZIP -> ZipInputStream(archive.inputStream().buffered()).use { zin ->
                var e = zin.nextEntry
                while (e != null) {
                    val base = e.name.substringAfterLast('/')
                    if (!e.isDirectory && base in wanted) {
                        File(destDir, base).outputStream().use { zin.copyTo(it) }
                    }
                    zin.closeEntry()
                    e = zin.nextEntry
                }
            }
            Format.TAR_BZ2 -> TarArchiveInputStream(
                BZip2CompressorInputStream(archive.inputStream().buffered())
            ).use { tin ->
                var e = tin.nextEntry
                while (e != null) {
                    val base = e.name.substringAfterLast('/')
                    if (!e.isDirectory && base in wanted) {
                        File(destDir, base).outputStream().use { tin.copyTo(it) }
                    }
                    e = tin.nextEntry
                }
            }
            Format.RAW -> error("RAW 单文件不走 extract(直接 rename)")
        }
    }

    private fun guessFormat(url: String): Format =
        if (url.endsWith(".tar.bz2") || url.endsWith(".tbz2")) Format.TAR_BZ2 else Format.ZIP

    private fun shortHost(url: String): String =
        Regex("https?://([^/]+)").find(url)?.groupValues?.get(1) ?: url.take(20)

    private fun isMetered(context: Context): Boolean = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        cm?.isActiveNetworkMetered ?: false
    } catch (e: Throwable) {
        Logger.w(TAG, "isMetered 读取失败,当作非计费: ${e.message}")
        false  // 拿不到就别挡下载
    }
}
