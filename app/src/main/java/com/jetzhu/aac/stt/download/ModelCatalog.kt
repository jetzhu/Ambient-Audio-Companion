package com.jetzhu.aac.stt.download

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 端侧模型的下载清单(docs/model-download-design.md 第 3–5 节)。
 *
 * 文件的身份 = sha256 + 字节数,不是文件名:同一个 sha256 的文件谁给的都一样,所以换来源可以接着续传。
 * 每个下载地址都在 2026-12-16 用 HEAD / 不超过 64 KB 的分段请求核过(设计第 3 节写了怎么核的)。
 * 本包除了 [PrefsWinnerMemory] 都不碰 Android,能在 JVM 上测。
 */

/** 一个最终文件:存到模型目录里叫什么 + 身份。 */
data class ModelFile(val name: String, val sha256: String, val size: Long)

/** 只用来排"没测速时"的默认顺序。 */
enum class Region { CN, GLOBAL }

enum class ArchiveFormat { ZIP, TAR_BZ2 }

sealed class Source {
    /** "ms" "hfm" "hf" "aac-gh" "k2-gh" "custom",日志和记忆都用它 */
    abstract val id: String
    /** 界面上显示的名字 */
    abstract val label: String
    /** 同组只测第一个,其余沿用它测出的速度 / 连不连得上(Qwen 的三个 HF 仓是 HF 存储里同一个对象);404 这类"这个网址没有"不沿用 */
    abstract val probeGroup: String
    abstract val goodIn: Set<Region>
    /** 永远排在所有能通的来源后面,只在前面都不行时才用(k2-fsa 的大整包) */
    abstract val lastResort: Boolean

    /** 这个来源有没有这个文件 */
    abstract fun has(name: String): Boolean

    /** 一个文件一个网址;[urls] 里缺的文件 = 这个来源没有。 */
    data class PerFile(
        override val id: String,
        override val label: String,
        override val probeGroup: String,
        override val goodIn: Set<Region>,
        val urls: Map<String, String>,
        override val lastResort: Boolean = false,
    ) : Source() {
        override fun has(name: String) = name in urls
    }

    /** 一个整包,解开后按"包里的文件名(只看最后一段)"取出要的文件。 */
    data class Archive(
        override val id: String,
        override val label: String,
        override val probeGroup: String,
        override val goodIn: Set<Region>,
        val url: String,
        val format: ArchiveFormat,
        /** 整包的 sha256;已知就校验、能续传,null 就只能从 0 下 */
        val sha256: String?,
        val size: Long?,
        /** 包里的 basename → [ModelFile.name] */
        val members: Map<String, String>,
        override val lastResort: Boolean = false,
    ) : Source() {
        override fun has(name: String) = name in members.values
    }
}

/**
 * 一个模型 = 一个目录(Qwen 为 null,直接放 models/ 下)+ 几个文件 + 几个来源。
 * [sources] 的顺序 = 国外的默认顺序;[cnOrder] = 国内默认排在最前的几个(按这个先后),其余照 [sources]。
 */
data class ModelSpec(
    val id: String,
    val dirName: String?,
    val files: List<ModelFile>,
    val sources: List<Source>,
    val cnOrder: List<String> = emptyList(),
) {
    val totalBytes: Long get() = files.sumOf { it.size }
    fun file(name: String): ModelFile = files.first { it.name == name }
}

object ModelCatalog {
    private const val SHERPA_REPO = "csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20"
    private const val SHERPA_COMMIT = "98590b7ed6443e77b714204da2757d75e1a642f4"
    private const val PUNCT_REPO = "csukuangfj/sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12"
    private const val PUNCT_COMMIT = "432aeba669265e7aeb06b9359753419683b38597"
    private const val AAC_GH = "https://github.com/jetzhu/aac-models/releases/download/models-v1"

    private val CN = setOf(Region.CN)
    private val GLOBAL = setOf(Region.GLOBAL)

    private fun hfUrls(host: String, repo: String, commit: String, names: List<String>) =
        names.associateWith { "https://$host/$repo/resolve/$commit/$it" }

    // ---------------- sherpa 流式中英(实时转写)----------------

    private val SHERPA_FILES = listOf(
        ModelFile("decoder-epoch-99-avg-1.onnx", "2e3b5ec371f8899ee6acd829fd753ba45772df57a91bdf37cde3136354e7db7d", 13_876_452),
        ModelFile("encoder-epoch-99-avg-1.int8.onnx", "8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b", 181_895_032),
        ModelFile("joiner-epoch-99-avg-1.int8.onnx", "1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0", 3_228_404),
        ModelFile("tokens.txt", "a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3", 56_317),
    )
    private val SHERPA_NAMES = SHERPA_FILES.map { it.name }

    val SHERPA = ModelSpec(
        id = "sherpa",
        dirName = "sherpa-stream-zh-en",
        files = SHERPA_FILES,
        sources = listOf(
            // AAC 自己的裁剪 zip:恰好这 4 个文件(读过 zip 尾部的中央目录)
            Source.Archive(
                "aac-gh", "GitHub", "aac-gh", GLOBAL,
                "$AAC_GH/sherpa-stream-zh-en-int8.zip", ArchiveFormat.ZIP,
                sha256 = "28960e7470216aba5e1e0d9c6a7da593b321f2c8e88b9c481f3bb646bd4d164a", size = 176_339_558,
                members = SHERPA_NAMES.associateWith { it },
            ),
            Source.PerFile("hf", "Hugging Face", "hf", GLOBAL, hfUrls("huggingface.co", SHERPA_REPO, SHERPA_COMMIT, SHERPA_NAMES)),
            Source.PerFile("hfm", "hf-mirror", "hfm", CN, hfUrls("hf-mirror.com", SHERPA_REPO, SHERPA_COMMIT, SHERPA_NAMES)),
            // ModelScope 上 sherpa 在 pkufool 名下(csukuangfj、k2-fsa 名下没有这个仓)
            Source.PerFile(
                "ms", "ModelScope", "ms", CN,
                SHERPA_NAMES.associateWith {
                    "https://www.modelscope.cn/models/pkufool/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/master/$it"
                },
            ),
            // 511 MB,还带 fp32 模型和测试音频;唯一不靠 HF / ModelScope / AAC 自己仓的来源,留作最后一招
            Source.Archive(
                "k2-gh", "k2-fsa GitHub", "k2-gh", GLOBAL,
                "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20.tar.bz2",
                ArchiveFormat.TAR_BZ2, sha256 = null, size = 511_274_346,
                members = SHERPA_NAMES.associateWith { it }, lastResort = true,
            ),
        ),
        cnOrder = listOf("ms", "hfm"),
    )

    // ---------------- 标点(句子级断句)----------------

    private val PUNCT_FILE = ModelFile("model.onnx", "e93593a6dbd69a07f8734ef269dbe861a379755f8d1c8354719432116f2c44bd", 294_372_519)

    val PUNCT = ModelSpec(
        id = "punct",
        dirName = "sherpa-punct-ct-zh-en",
        files = listOf(PUNCT_FILE),
        sources = listOf(
            Source.PerFile("aac-gh", "GitHub", "aac-gh", GLOBAL, mapOf("model.onnx" to "$AAC_GH/sherpa-punct-ct-zh-en-model.onnx")),
            Source.PerFile("hf", "Hugging Face", "hf", GLOBAL, hfUrls("huggingface.co", PUNCT_REPO, PUNCT_COMMIT, listOf("model.onnx"))),
            Source.PerFile("hfm", "hf-mirror", "hfm", CN, hfUrls("hf-mirror.com", PUNCT_REPO, PUNCT_COMMIT, listOf("model.onnx"))),
            Source.PerFile(
                "ms", "ModelScope", "ms", CN,
                mapOf("model.onnx" to "https://www.modelscope.cn/models/$PUNCT_REPO/resolve/master/model.onnx"),
            ),
            // 整包比单文件还小一点,但要在手机上解 bz2(慢、耗电),也放最后
            Source.Archive(
                "k2-gh", "k2-fsa GitHub", "k2-gh", GLOBAL,
                "https://github.com/k2-fsa/sherpa-onnx/releases/download/punctuation-models/sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12.tar.bz2",
                ArchiveFormat.TAR_BZ2, sha256 = "50f73f8cccffc2303999fda28b785ffcffbd7ea442c47385c30b9d045ee6afc3", size = 279_028_058,
                members = mapOf("model.onnx" to "model.onnx"), lastResort = true,
            ),
        ),
        cnOrder = listOf("ms", "hfm"),
    )

    // ---------------- Qwen 离线重转(1.35 GB,只在用户点了才下)----------------

    private const val QWEN_NAME = "qwen3-asr-0.6b-q8_0.gguf"
    private val QWEN_FILE = ModelFile(QWEN_NAME, "e777dacf2c23e4a3eafbec64e4e9d522b662c693c5189d4fd38ff39b92c9a334", 1_354_082_624)

    /** 三个 HF 仓的这个文件 sha256 相同(在 HF 存储里是同一个对象);ModelScope 上没有同一个文件(同名的那个是别的转换,不能用) */
    private val QWEN_REPOS = listOf(
        "screenpipe/qwen3-asr-0.6b-gguf" to "f99d314583d7cc75caf2fefcbfac35c867e1fd62",
        "OpenVoiceOS-Model-Exports/qwen3-asr-0.6b-q8-0" to "47fe022389f25564002e574e5d82aa32a268893b",
        "FlippyDora/qwen3-asr-0.6b-GGUF" to "7fc25fde2b2242802e5a24c257619314f9d0e1bc",
    )

    private fun qwenHf(host: String, idBase: String, label: String, region: Set<Region>) =
        QWEN_REPOS.mapIndexed { i, (repo, commit) ->
            Source.PerFile(
                if (i == 0) idBase else "$idBase-${i + 1}", label, idBase, region,
                mapOf(QWEN_NAME to "https://$host/$repo/resolve/$commit/$QWEN_NAME"),
            )
        }

    val QWEN = ModelSpec(
        id = "qwen",
        dirName = null,
        files = listOf(QWEN_FILE),
        sources = listOf(Source.PerFile("aac-gh", "GitHub", "aac-gh", GLOBAL, mapOf(QWEN_NAME to "$AAC_GH/$QWEN_NAME"))) +
            qwenHf("huggingface.co", "hf", "Hugging Face", GLOBAL) +
            qwenHf("hf-mirror.com", "hfm", "hf-mirror", CN),
        cnOrder = listOf("hfm", "hfm-2", "hfm-3"),
    )

    val ALL: List<ModelSpec> = listOf(SHERPA, PUNCT, QWEN)

    fun byId(id: String): ModelSpec? = ALL.firstOrNull { it.id == id }

    // ---------------- 用户自己填的地址(设计第 11 节)----------------

    sealed class Custom {
        data class Ok(val source: Source) : Custom()
        /** 只支持 https(没有 networkSecurityConfig,明文 http 会被系统拦) */
        object NotHttps : Custom()
        /** 单个文件的网址只对单文件的模型有效 */
        object Unsupported : Custom()
        /** 网址本身不成立(主机名带空格、端口超范围等):OkHttp 发请求时会直接抛异常,存之前就拦下 */
        object Invalid : Custom()
    }

    /**
     * 按形状判断:以 .zip / .tar.bz2 / .tbz2 结尾 → 整包(sha256 未知,只校验解出来的文件);
     * 以 / 结尾 → 按文件(前缀 + 文件名);其余 → 单文件模型那个文件的完整网址。空 → null。
     */
    fun customSource(spec: ModelSpec, raw: String?): Custom? {
        val url = raw?.trim().orEmpty()
        if (url.isEmpty()) return null
        if (!url.startsWith("https://", ignoreCase = true)) return Custom.NotHttps
        if (url.toHttpUrlOrNull() == null) return Custom.Invalid
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        val id = SourceRanker.CUSTOM_ID
        val label = "custom"
        val all = setOf(Region.CN, Region.GLOBAL)
        return when {
            path.endsWith(".zip") || path.endsWith(".tar.bz2") || path.endsWith(".tbz2") -> Custom.Ok(
                Source.Archive(
                    id, label, id, all, url,
                    if (path.endsWith(".zip")) ArchiveFormat.ZIP else ArchiveFormat.TAR_BZ2,
                    sha256 = null, size = null, members = spec.files.associate { it.name to it.name },
                ),
            )
            url.endsWith("/") -> Custom.Ok(Source.PerFile(id, label, id, all, spec.files.associate { it.name to url + it.name }))
            spec.files.size == 1 -> Custom.Ok(Source.PerFile(id, label, id, all, mapOf(spec.files[0].name to url)))
            else -> Custom.Unsupported
        }
    }
}
