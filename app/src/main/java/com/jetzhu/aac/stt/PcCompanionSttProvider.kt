package com.jetzhu.aac.stt

import com.jetzhu.aac.companion.CompanionConfig
import com.jetzhu.aac.core.AacError
import com.jetzhu.aac.core.AacResult
import com.jetzhu.aac.core.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * 近端 PC companion 的云端 STT provider(ADR-018,slice 2)。
 *
 * 把 16k mono WAV POST 到局域网 daemon 的 `/v1/transcribe`(镜像 [CloudSttProvider.transcribe])
 * 与 `/v1/transcribe-translate`(镜像 [CloudSttProvider.transcribeAndTranslate])。
 * 带配对换来的 bearer token。协议 v1 见 protocol/sync-protocol.md。
 *
 * companion = 用户自有 PC:零 token、不耗手机电、数据不出局域网 → 隐私/省钱档的 💻 升级。
 */
class PcCompanionSttProvider(private val cfg: CompanionConfig) : CloudSttProvider {

    override val name: String = "pc.companion(${cfg.name})"

    // 局域网直连但 PC 跑大模型可能慢;给足超时。slice 4:HTTPS + 按证书指纹 pin(§5.2)
    private val http: OkHttpClient = com.jetzhu.aac.companion.CompanionTls.pinned(
        OkHttpClient.Builder()
            .callTimeout(180, TimeUnit.SECONDS)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(180, TimeUnit.SECONDS),
        cfg.certFp,
    )

    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    /**
     * 只要文字的调用方(云端链先试电脑、实时云端)走这里。和 [transcribeDetailed] 同一道闸:
     * 电脑回的是占位引擎(`stub`)或没说引擎时当作失败,调用方落到云端,绝不把占位的字当转写。
     */
    override suspend fun transcribe(wav: ByteArray, languageHint: String): AacResult<String> =
        when (val r = transcribeDetailed(wav, languageHint)) {
            is AacResult.Success -> AacResult.Success(r.value.text)
            is AacResult.Failure -> r
        }

    /**
     * 转写一段,连同出字的引擎(S4,`docs/speech-service-design.md` 9.7)。
     * 引擎没有、是 `stub`、名字不像样的应答 → Failure(老版本电脑没装引擎时回 `[stub transcription …]`),手机不写。
     */
    suspend fun transcribeDetailed(wav: ByteArray, languageHint: String): AacResult<PcTranscript> =
        withContext(Dispatchers.IO) {
            when (val r = post("/v1/transcribe", wav, languageHint, target = null) { body ->
                json.decodeFromString<TranscribeResp>(body)
            }) {
                is AacResult.Failure -> r
                is AacResult.Success -> {
                    val resp = r.value
                    val engine = PcTranscript.usableEngine(resp.engine)
                    if (engine == null) notReal(resp.engine)
                    else AacResult.Success(PcTranscript(resp.text.orEmpty(), resp.lang, engine, resp.engineKey))
                }
            }
        }

    override suspend fun transcribeAndTranslate(
        wav: ByteArray,
        languageHint: String,
        target: String?,
    ): AacResult<CloudSttResult> = withContext(Dispatchers.IO) {
        when (val r = post("/v1/transcribe-translate", wav, languageHint, target) { body ->
            json.decodeFromString<TranslateResp>(body)
        }) {
            is AacResult.Failure -> r
            is AacResult.Success -> {
                val resp = r.value
                // 同一道闸:占位引擎 / 没说引擎的应答不当转写
                if (PcTranscript.usableEngine(resp.engine) == null) notReal(resp.engine)
                // translated 可能为 null(companion 暂无本地翻译引擎)→ 调用方再走文本翻译
                else AacResult.Success(CloudSttResult(resp.original.orEmpty(), resp.translated))
            }
        }
    }

    private fun notReal(engine: String?): AacResult.Failure {
        // 引擎名只记"有没有、是不是 stub",不记应答里的字
        val what = when {
            engine.isNullOrBlank() -> "没说"
            engine.trim().equals("stub", ignoreCase = true) -> "stub"
            else -> "名字不认得"
        }
        Logger.w(TAG, "电脑回的不是真的转写(引擎$what),不写")
        // 经 pin 过的 TLS 来的:答的就是对的那台电脑(老版本、没装引擎),调用方不必重新找电脑,只用电脑时这一轮也停下
        return AacResult.Failure(AacError.SttError("电脑回的不是真的转写(引擎$what),不写", PcNotRealTranscript(what)))
    }

    private fun <T> post(
        path: String,
        wav: ByteArray,
        languageHint: String,
        target: String?,
        parse: (String) -> T,
    ): AacResult<T> {
        return try {
            val url = StringBuilder(cfg.baseUrl).append(path).append("?lang=").append(languageHint)
            if (!target.isNullOrBlank()) url.append("&target=").append(target)
            val req = Request.Builder()
                .url(url.toString())
                .post(wav.toRequestBody(OCTET))
                .header("Authorization", "Bearer ${cfg.token}")
                .build()
            val t0 = System.currentTimeMillis()
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                val dt = System.currentTimeMillis() - t0
                if (!resp.isSuccessful) {
                    // 电脑答了(经 pin 过的 TLS,是对的那台):带上状态码和原因。日志只记这两样,不记 body
                    val reason = reasonOf(text)
                    Logger.e(TAG, "companion ${resp.code}${reason?.let { " $it" } ?: ""} (${dt}ms)")
                    return AacResult.Failure(
                        AacError.SttError(
                            "companion ${resp.code}${reason?.let { " $it" } ?: ""}",
                            CompanionHttpStatus(resp.code, reason),
                        )
                    )
                }
                Logger.i(TAG, "companion OK $path (${dt}ms)")
                AacResult.Success(parse(text))
            }
        } catch (e: kotlinx.serialization.SerializationException) {
            // 解析异常的说明里会带一截应答原文(可能是转写的字),不进日志
            Logger.e(TAG, "companion 应答读不懂(${e.javaClass.simpleName})")
            AacResult.Failure(AacError.SttError("电脑的应答读不懂"))
        } catch (e: Throwable) {
            Logger.e(TAG, "companion 异常", e)
            AacResult.Failure(AacError.Unknown("companion 异常: ${e.message}", e))
        }
    }

    /** 错误应答 JSON 里的 `reason`(没有就 `error`);只收 `[a-z_]+`、最多 32 个字符,别的一律当没有。 */
    private fun reasonOf(body: String): String? = try {
        val o = json.decodeFromString<ErrorResp>(body)
        listOf(o.reason, o.error).firstOrNull { it != null && REASON.matches(it) }
    } catch (_: Exception) {
        null
    }

    companion object {
        private const val TAG = "PcCompanionStt"
        private val OCTET = "application/octet-stream".toMediaType()
        private val REASON = Regex("^[a-z_]{1,32}$")
    }
}

/**
 * 电脑回的一段转写。[engine] = 语音服务里的引擎名;写进 qwenEngine 的是 "pc/<engine>"(protocol/records.md)。
 * [engineKey] 是引擎键(引擎名@模型版本+精度+解码设置的散列),老版本电脑不给。
 */
data class PcTranscript(val text: String, val lang: String?, val engine: String, val engineKey: String?) {
    val qwenEngine: String get() = "pc/$engine"

    companion object {
        private val NAME = Regex("^[A-Za-z0-9_.-]{1,64}$")

        /** 能当真的转写用的引擎名;没有、是占位引擎(stub)、名字不像样的,一律 null —— 这样的应答手机不写。 */
        fun usableEngine(engine: String?): String? =
            engine?.trim()?.takeIf { NAME.matches(it) && !it.equals("stub", ignoreCase = true) }
    }
}

/** 电脑答了,但不是 2xx:带着状态码,调用方据此判断要不要重新找电脑、要不要停这一轮。 */
class CompanionHttpStatus(val code: Int, val reason: String?) : Exception("companion $code ${reason.orEmpty()}".trim())

/**
 * 电脑答了 200,但不是真的转写(引擎是 `stub`、没说引擎、名字不像样:老版本电脑没装引擎时就这样)。
 * 也是"电脑答了":不重新找电脑;只用电脑时这一轮停下(电脑升级以前每段都一样)。[what] 只是"stub / 没说 / 名字不认得",没有应答里的字。
 */
class PcNotRealTranscript(val what: String) : Exception("companion answered without a real engine ($what)")

@Serializable
private data class TranscribeResp(
    val text: String? = null,
    val lang: String? = null,
    val engine: String? = null,
    val engineKey: String? = null,
)

@Serializable
private data class TranslateResp(
    val original: String? = null,
    val translated: String? = null,
    val lang: String? = null,
    val engine: String? = null,
    val engineKey: String? = null,
)

@Serializable
private data class ErrorResp(val error: String? = null, val reason: String? = null)
