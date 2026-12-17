# 端侧模型下载:多个下载地址、挑最快的、失败自动换:设计

> **状态(2026-12-16,第一稿)**:jet 的要求(2026-12-17 给外婆的 Pixel 6a 装 App 时提的,那台手机在中国大陆、Android 16):
> 下载模型时要有**备用下载地址**,先用**最好(最好是最快)**的那个,某个地址不通或者下坏了**自动换下一个**。
> 这份是 Claude 照要求做的设计,**代码一行都没写**。说"现在是什么样"的地方都对着代码核过(第 1 节,文件名照写);
> 说"要怎么做"的地方都是草案,数字(超时、门槛)是起点,做完要在国内、国外两种网络上各量一次再调。
> 第 3 节的下载地址都在 2026-12-16 从这台电脑(在美国)用 HEAD 请求或不超过 64 KB 的分段请求核过,**一个模型文件都没有整个下载**;
> 国内的速度用的是 2026-12-17 在外婆手机上量到的数(GitHub 约 26 KB/s,hf-mirror 约 9 MB/s,huggingface.co 不通,www.modelscope.cn 通)。
> 第 17 节是没验证过的事,第 18 节是要 jet 定的,每条有我的建议。
>
> **实现(2026-12-16,没提交、没装机)**:照这份做在 `app/src/main/java/com/jetzhu/aac/stt/download/`,测试在 `app/src/sharedTest/java/com/jetzhu/aac/stt/download/`(96 个,JVM 上全过)。
> 和文字有出入的几处:① 国内默认顺序用 `ModelSpec.cnOrder` 明写(sherpa、标点是 ModelScope 在 hf-mirror 前,和第 0 节一致);
> ② 记忆几个模型共用一张表(键 `mem_<网络种类>`),sherpa 下完记下的速度标点也能用;③ `Tried.why` 是枚举(`TriedWhy`),界面按中英文字符串显示;
> `Status.Failed` 改成 `(why, tried, needBytes)`,不再带一句 `msg`;④ `lastResort` 的来源不测速(反正排最后);
> ⑤ 测速收到的那段只在接得上 `.part` 末尾时才写进去,不会拿一小段盖掉更长的 `.part`。第 18 节的事都按我的建议做了(第 1、5、7 条是"不做 / 要 jet 动手")。

## 0. 先说结论

1. **每个模型的每个文件都带 sha256 和字节数**(第 3.1 节的表),下完一律校验;对不上就算这个地址失败,换下一个。今天的下载器不校验,只看"文件在、长度大于 0"。
2. **下载地址按文件给,不再只给整包**:sherpa 的 4 个文件、标点模型的 1 个文件、Qwen 的 1 个文件,在 ModelScope、hf-mirror、huggingface.co 上都能**一个一个文件**地下(都核过 sha256)。
   按文件下的好处:180 MB 的 encoder 不会因为 tokens.txt 那个地址坏了从头再来;换地址时可以**接着上一个地址下到的位置续传**(同一个 sha256 的文件,谁给的都一样)。
   GitHub 上的整包(AAC 自己的 zip、k2-fsa 的 tar.bz2)留着当一种来源。
3. **开始下之前花不到 5 秒测一次速**:所有地址同时各要前 256 KB(每个地址最多等 4 秒),按"估计下完要多久"排队,不通的排最后(不删,网络抖一下不该让它永远出局)。
   第一名测速时收到的那 256 KB 直接当文件开头用,不浪费。按流量计费的网络上只在用户手动点了才下(和今天一样),测速每个地址只要 64 KB,记得上次在这种网络上谁最快时干脆不测。
4. **下的过程中盯着**:HTTP 出错、连不上、20 秒没收到一个字节、或者比下一名测出来的速度慢 4 倍以上而且换过去能省一分钟以上,就换下一个地址,用 Range 从已经下到的地方接着下。
   同一个地址在一次下载里最多因为"太慢"被换走一次,换来换去最多 3 次,不会来回跳。
5. **内置地址**:sherpa 和标点模型各 5 个来源(ModelScope、hf-mirror、huggingface.co、AAC 的 GitHub、k2-fsa 的 GitHub);Qwen 有 AAC 的 GitHub 和 Hugging Face 上三个仓(各有 hf-mirror 一份),ModelScope 上**没找到**同一个文件(第 3.3 节)。
6. **几个模型排一个队**:先下实时转写用的 sherpa,再下标点,Qwen 最后;今天 App 一启动 sherpa 和标点同时下,抢带宽,测速也测不准。
7. **用户自己填的地址**(设置里的"自定义下载地址",今天代码里有参数但**界面上没有入口**,第 1 节)也参加测速;通的话排第一,照样校验、照样能换走。
8. **从配对的电脑取模型**是以后的事,这份只留接口位置(第 16 节)。
9. 设置页显示:正在用哪个地址、多快、还要多久、换过几次地址、为什么换;展开能看到每个地址测出来的速度。日志只写主机名、字节数、速度、用时,不写完整网址(CDN 跳转网址里带签名)。

## 1. 现在是什么样(对着代码核过)

`app/src/main/java/com/jetzhu/aac/stt/ModelDownloader.kt`(306 行)是一个 `object`:

- **三个模型**,各有一个 `MutableStateFlow<Status>` 和一把 `Mutex`:
  - sherpa 流式中英模型 → `externalFilesDir/models/sherpa-stream-zh-en/`,4 个文件。来源按顺序:① `github.com/jetzhu/aac-models` 的 `models-v1/sherpa-stream-zh-en-int8.zip`(ZIP);② k2-fsa 的 `asr-models/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20.tar.bz2`(511 MB)。
  - 标点模型 → `models/sherpa-punct-ct-zh-en/model.onnx`。来源:① aac-models 的 `sherpa-punct-ct-zh-en-model.onnx`(RAW 直存);② k2-fsa 的 `punctuation-models/...-2024-04-12.tar.bz2`。
  - Qwen → `models/qwen3-asr-0.6b-q8_0.gguf`,只有 aac-models 一个来源,只在用户点了才下。
- `downloadTo()`:OkHttp(`HybridTls.on(...)`,连接 30 秒、读 60 秒超时)整个文件从 0 开始下到一个临时文件;**每次都先 `dest.delete()`,不续传**。
- 失败就 `catch (Throwable)`,记一行带**完整网址**的日志,试下一个来源;全部失败 `Status.Failed("所有源下载失败")`。
- **不校验**:`isSherpaReady()` / `isPunctReady()` / `isQwenReady()` 只看文件在、长度大于 0。
- `extract()` 把归档里要的文件**直接写到最终文件名**。解压到一半进程没了(Android 后台冻结、被杀),留下的半截文件长度大于 0,`isSherpaReady()` 就当它好了,
  `SherpaOnnxProvider` 会去加载一个坏文件。这是现有的隐患,新设计顺手修掉(第 9 节)。
- `ensureSherpa(context, userInitiated, overrideUrl)`:`overrideUrl` 排在最前。**全仓库没有一个调用点传这个参数**(`grep overrideUrl` 只有定义处),设置页也没有填地址的地方。
  文件头注释里"Settings 可塞自定义 URL"现在不成立。
- 谁会触发下载:
  - `AacApplication.onCreate`:**同时** launch `ensureSherpa(userInitiated=false)` 和 `ensurePunct(userInitiated=false)`(两个模型并行,抢带宽)。
  - `RecordingService.selectTranscriber()`(约 1015–1045 行):sherpa 不在且有 Google 时用 `GoogleLiveTranscriber` 顶上,同时后台 `ensureSherpa(ctx)`;没有 Google 时**等** `ensureSherpa` 下完。
    下完以后录音服务不会换到 sherpa(这是另一处要修的,见第 10.4 节说的接口)。
  - 设置页 `SettingsPages.kt` 的 `LiveEngineCard`、标点和 Qwen 的 `DownloadLine` 按钮;调试动作 `download_qwen`(`MainActivity.kt`)。
- 失败以后**没有自动重试**:要等下次 App 进程重启或下次开始录音。
- 界面文字(`res/values/strings.xml`):`mdl_downloading` = "下载中 %1$d%% · %2$s",`%2$s` 是主机名;`mdl_pending` 写的"~168MB"是 zip 的大小。
- 测试:`app/src/sharedTest` 下没有下载器的测试。`app/build.gradle.kts` 里已有 `okhttp.mockwebserver`(test 和 androidTest 都有),测试能直接用。
- 网络种类已有现成的 `com.jetzhu.aac.sync.NetKind`(UNMETERED / METERED / NONE)和 `SyncPolicy.kindOf(caps)`;`NetworkWatch` 看着默认网络的变化;`SyncJob` 是 JobScheduler 的写法范例。
- `targetSdk = 34`,没有 `networkSecurityConfig`:明文 `http://` 默认被系统拦。

## 2. 目标和不做的

**要做到**:

- 国内(GitHub 慢、huggingface.co 不通)、国外(GitHub 和 HF 都快)、家里网络时好时坏,都能自动下完,不用人去换地址。
- 下坏的、下错的文件不会被当成好的(sha256)。
- 断了接着下,换地址也接着下;一个文件出事不连累别的文件。
- 设置页上看得出卡在哪、用的哪个地址;出事时日志里看得出每个地址的情况(以后远程帮外婆看问题时有用)。

**不做**:

- 不同时从几个地址分段并行下同一个文件(多一倍复杂,国内最快的那个已经 9 MB/s,够了)。
- 不做远程下发的地址清单(地址写在代码里;要改地址就发新版)。以后要做,见第 18 节第 5 条。
- 不碰 ML Kit 翻译模型(它由 Google Play 服务自己下)。
- 不在这一步实现从电脑取模型(第 16 节)。

## 3. 已核实的下载地址

### 3.1 文件本身(身份 = sha256 + 字节数)

| 模型 | 文件 | sha256 | 字节数 |
|---|---|---|---|
| sherpa | `decoder-epoch-99-avg-1.onnx` | `2e3b5ec371f8899ee6acd829fd753ba45772df57a91bdf37cde3136354e7db7d` | 13,876,452 |
| sherpa | `encoder-epoch-99-avg-1.int8.onnx` | `8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b` | 181,895,032 |
| sherpa | `joiner-epoch-99-avg-1.int8.onnx` | `1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0` | 3,228,404 |
| sherpa | `tokens.txt` | `a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3` | 56,317 |
| 标点 | `model.onnx` | `e93593a6dbd69a07f8734ef269dbe861a379755f8d1c8354719432116f2c44bd` | 294,372,519 |
| Qwen | `qwen3-asr-0.6b-q8_0.gguf` | `e777dacf2c23e4a3eafbec64e4e9d522b662c693c5189d4fd38ff39b92c9a334` | 1,354,082,624 |

sherpa 4 个文件合计 199,056,205 字节(约 190 MiB)。前 5 行和 2026-12-17 在 Pixel 4(从 GitHub 下的)、从 hf-mirror 下的文件比对过一致;Qwen 那行取自 GitHub 发布页 API 的 `digest` 字段(见下表)。

整包(只在"整包"类来源里用到):

| 整包 | sha256 | 字节数 | 里面有什么 |
|---|---|---|---|
| aac-models `sherpa-stream-zh-en-int8.zip` | `28960e7470216aba5e1e0d9c6a7da593b321f2c8e88b9c481f3bb646bd4d164a`(GitHub API digest) | 176,339,558 | 恰好 sherpa 那 4 个文件,deflate 压缩;读了 zip 尾部 64 KB 的中央目录核过 4 个文件名和解压后字节数,和上表一致 |
| k2-fsa `sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20.tar.bz2` | GitHub API 没给 digest | 511,274,346 | 4 个文件之外还有 fp32 模型、测试音频 |
| k2-fsa `sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12.tar.bz2` | `50f73f8cccffc2303999fda28b785ffcffbd7ea442c47385c30b9d045ee6afc3`(GitHub API digest) | 279,028,058 | `model.onnx` 等 |

注意:**文件名不能当身份**。ModelScope 上 `cloudlnk/qwen3-asr-0.6b-GGUF` 和 `mysteriov/qwen3-asr-0.6b-GGUF` 都有一个也叫 `qwen3-asr-0.6b-q8_0.gguf` 的文件,但是 1,006,809,760 字节、sha256 `f547589d…`,是另一个转换出来的,不能用。

### 3.2 sherpa 和标点模型的来源

| 来源 id | 地址(`<f>` = 文件名) | 怎么核的 | 结论 |
|---|---|---|---|
| `ms` | sherpa:`https://www.modelscope.cn/models/pkufool/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/master/<f>`<br>标点:`https://www.modelscope.cn/models/csukuangfj/sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12/resolve/master/model.onnx` | ModelScope 文件列表 API(`/api/v1/models/<仓>/repo/files?Recursive=true`)给出每个文件的 `Sha256` 和 `Size`,5 个文件**全部**和 3.1 表一致;再对 encoder 和标点 `model.onnx` 各发一次 `Range: bytes=0-65535`:302 跳到 `cdn-lfs-cn-1.modelscope.cn/prod/lfs-objects/…`(路径本身就是 sha256),回 206,`Content-Range` 的总长和表一致;encoder 前 64 KB 和 huggingface.co 上的逐字节相同 | **确认**。注意 sherpa 在 `pkufool` 名下、标点在 `csukuangfj` 名下(`csukuangfj`、`k2-fsa` 名下没有 sherpa 这个仓) |
| `hfm` | sherpa:`https://hf-mirror.com/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/98590b7ed6443e77b714204da2757d75e1a642f4/<f>`<br>标点:`https://hf-mirror.com/csukuangfj/sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12/resolve/432aeba669265e7aeb06b9359753419683b38597/model.onnx` | 从美国访问时 hf-mirror 一律 308 跳回 huggingface.co 的同一路径(按地区分流),所以在这里只能核到"路径对";国内的速度和文件一致性是 2026-12-17 在外婆手机上核的(用的 `main` 路径) | **确认**(国内);国外等于 huggingface.co |
| `hf` | 同上,主机换成 `huggingface.co` | HEAD:`x-linked-etag` 就是 sha256(LFS 文件),4 个 LFS 文件全部一致;`x-linked-size` 5 个全一致;`tokens.txt` 不是 LFS,`x-linked-etag` 是 git 的 sha1(`980dd6cd…`),只能核字节数,sha256 靠下完自己算(ModelScope 给的 sha256 和表一致)。encoder 分段请求回 206。按 commit 固定的路径(`/resolve/<commit>/`)也试过,回 302/307,`x-linked-*` 一致 | **确认**(国外);国内不通 |
| `aac-gh` | sherpa:`https://github.com/jetzhu/aac-models/releases/download/models-v1/sherpa-stream-zh-en-int8.zip`(整包)<br>标点:`.../models-v1/sherpa-punct-ct-zh-en-model.onnx`(单文件,存到本地叫 `model.onnx`) | GitHub 发布页 API 的 `digest` 和表一致;HEAD 200、跳到 `release-assets.githubusercontent.com`;分段请求回 206 且 `Accept-Ranges: bytes` | **确认**;国内约 26 KB/s |
| `k2-gh` | 两个 k2-fsa 整包(3.1 表) | HEAD 字节数一致;标点整包有 GitHub digest,sherpa 整包没有 | **确认**;sherpa 整包 511 MB,只作最后一招 |

hf-mirror 和 huggingface.co 用按 commit 固定的路径,而不是 `main`:仓里以后有人改了文件,我们拿到的还是同一个(反正下完校验 sha256,改了也只是这个来源失败)。
**按 commit 的路径在 hf-mirror 上没从国内试过**(第 17 节第 1 条);`huggingface_hub` 设 `HF_ENDPOINT=https://hf-mirror.com` 时本来就是按 commit 取文件的,所以应该可以。
ModelScope 用 `master`(它的 resolve 支不支持写 commit 没核;sherpa 仓 `master` 当前是 `d8cac598…`)。

### 3.3 Qwen 的来源

| 来源 id | 地址 | 怎么核的 | 结论 |
|---|---|---|---|
| `aac-gh` | `https://github.com/jetzhu/aac-models/releases/download/models-v1/qwen3-asr-0.6b-q8_0.gguf` | GitHub API digest = 表里的 sha256;HEAD 字节数一致 | **确认** |
| `hf` / `hfm`(仓 1) | `https://huggingface.co/screenpipe/qwen3-asr-0.6b-gguf/resolve/f99d314583d7cc75caf2fefcbfac35c867e1fd62/qwen3-asr-0.6b-q8_0.gguf` | HEAD:`x-linked-etag` = `e777dacf…a334`,`x-linked-size` = 1,354,082,624;仓下载量最高(2193),公开、不需要登录 | **确认** |
| `hf` / `hfm`(仓 2) | `https://huggingface.co/OpenVoiceOS-Model-Exports/qwen3-asr-0.6b-q8-0/resolve/47fe022389f25564002e574e5d82aa32a268893b/qwen3-asr-0.6b-q8_0.gguf` | 同上,一致 | **确认** |
| `hf` / `hfm`(仓 3) | `https://huggingface.co/FlippyDora/qwen3-asr-0.6b-GGUF/resolve/7fc25fde2b2242802e5a24c257619314f9d0e1bc/qwen3-asr-0.6b-q8_0.gguf` | 同上,一致;最早的一份(2026-02-10) | **确认** |
| ModelScope | — | 用 ModelScope 搜索接口搜 `qwen3-asr`,把名字里有 gguf / q8 / 0.6 的 95 个仓的文件列表都查了,**没有** sha256 是 `e777dacf…` 的文件 | **没有**。国内下 Qwen 只能靠 hf-mirror(和慢的 GitHub) |

三个 HF 仓的文件在 HF 的存储里是同一个对象(跳转地址里的 xet 哈希都是 `b104b8c3…`),所以它们只防"某个仓被删",不防"HF 不通";测速只测第一个(第 6.1 节"测速组")。

## 4. 数据模型

新代码放在 `com.jetzhu.aac.stt.download` 包里,除了最外面那层(第 14 节)都不碰 Android,能在 JVM 上测。

```kotlin
/** 一个最终文件:名字(存到模型目录里叫什么)+ 身份。 */
data class ModelFile(val name: String, val sha256: String, val size: Long)

/** 一个模型 = 一个目录(Qwen 为 null,直接放 models/ 下)+ 几个文件 + 几个来源。 */
data class ModelSpec(
    val id: String,                 // "sherpa" / "punct" / "qwen"
    val dirName: String?,           // "sherpa-stream-zh-en" / "sherpa-punct-ct-zh-en" / null
    val files: List<ModelFile>,
    val sources: List<Source>,      // 内置的,顺序 = 没测速时的默认顺序(见 6.4)
)

enum class Region { CN, GLOBAL }    // 只用来排"没测速时"的默认顺序

sealed class Source {
    abstract val id: String          // "ms" "hfm" "hf" "aac-gh" "k2-gh" "custom",日志和记忆都用它
    abstract val label: String       // 界面上显示的名字:"ModelScope" "hf-mirror" "Hugging Face" "GitHub" "k2-fsa GitHub" "自定义地址"
    abstract val probeGroup: String  // 同组只测第一个,其余沿用它的结果(Qwen 的三个 HF 仓)
    abstract val goodIn: Set<Region> // 默认顺序用

    /** 一个文件一个网址。urlOf 返回 null = 这个来源没有这个文件。 */
    data class PerFile(
        override val id: String, override val label: String,
        override val probeGroup: String, override val goodIn: Set<Region>,
        val urls: Map<String, String>,          // ModelFile.name → 完整网址
    ) : Source()

    /** 一个整包,解开后按"包里的文件名(只看最后一段)"取出要的文件。 */
    data class Archive(
        override val id: String, override val label: String,
        override val probeGroup: String, override val goodIn: Set<Region>,
        val url: String,
        val format: ArchiveFormat,              // ZIP / TAR_BZ2
        val sha256: String?,                    // 整包的;已知就校验、可以续传,null 就只能从 0 下
        val size: Long?,
        val members: Map<String, String>,       // 包里的 basename → ModelFile.name(一般相同)
    ) : Source()
}
```

- 所有最终文件都按 `ModelFile.sha256/size` 校验,不管从哪种来源来。整包有 `sha256` 时整包也校验(早发现、早换,不用解压 500 MB 才知道坏了)。
- 来源能**只有部分文件**:`urls` 里缺的文件,这个来源对那个文件就当"没有",跳过。
- 内置清单放在 `ModelCatalog.kt`(一个 `object`,三个 `val`:`SHERPA`、`PUNCT`、`QWEN`),内容就是第 5 节的表。
- `ModelDownloader` 里现有的 `SHERPA_FILES`、`SHERPA_DIR` 等常量改成从 `ModelCatalog` 取,避免两处写。

## 5. 内置来源清单

下面的顺序是"国外默认顺序";国内默认顺序见 6.4。`goodIn` 写在括号里。

### 5.1 sherpa(`dirName = "sherpa-stream-zh-en"`)

| # | id | 类型 | 网址 | goodIn |
|---|---|---|---|---|
| 1 | `aac-gh` | Archive ZIP,sha256 `28960e74…164a`,176,339,558 | `https://github.com/jetzhu/aac-models/releases/download/models-v1/sherpa-stream-zh-en-int8.zip` | GLOBAL |
| 2 | `hf` | PerFile | `https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/98590b7ed6443e77b714204da2757d75e1a642f4/<f>` | GLOBAL |
| 3 | `hfm` | PerFile | 同上,主机 `hf-mirror.com` | CN |
| 4 | `ms` | PerFile | `https://www.modelscope.cn/models/pkufool/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/master/<f>` | CN |
| 5 | `k2-gh` | Archive TAR_BZ2,sha256 未知,511,274,346 | `https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20.tar.bz2` | GLOBAL |

`k2-gh` 不参加测速的排名竞争:它永远排在所有能通的来源后面(要多下 2.5 倍),只在前面都失败时才用。实现上给 `Archive` 加不加字段都行,建议在 `ModelCatalog` 里给它 `lastResort = true`(`Source` 上加一个默认 `false` 的字段)。

### 5.2 标点(`dirName = "sherpa-punct-ct-zh-en"`)

| # | id | 类型 | 网址 | goodIn |
|---|---|---|---|---|
| 1 | `aac-gh` | PerFile(`model.onnx` → 网址里的文件名是 `sherpa-punct-ct-zh-en-model.onnx`) | `https://github.com/jetzhu/aac-models/releases/download/models-v1/sherpa-punct-ct-zh-en-model.onnx` | GLOBAL |
| 2 | `hf` | PerFile | `https://huggingface.co/csukuangfj/sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12/resolve/432aeba669265e7aeb06b9359753419683b38597/model.onnx` | GLOBAL |
| 3 | `hfm` | PerFile | 同上,主机 `hf-mirror.com` | CN |
| 4 | `ms` | PerFile | `https://www.modelscope.cn/models/csukuangfj/sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12/resolve/master/model.onnx` | CN |
| 5 | `k2-gh` | Archive TAR_BZ2,sha256 `50f73f8c…afc3`,279,028,058,`lastResort` | `https://github.com/k2-fsa/sherpa-onnx/releases/download/punctuation-models/sherpa-onnx-punct-ct-transformer-zh-en-vocab272727-2024-04-12.tar.bz2` | GLOBAL |

标点整包(266 MiB)比单文件(281 MiB)还小一点,但要在手机上解 bz2(慢、耗电),所以也放最后。

### 5.3 Qwen(`dirName = null`,文件放 `models/` 下,和今天一样)

| # | id | probeGroup | 网址 | goodIn |
|---|---|---|---|---|
| 1 | `aac-gh` | `aac-gh` | `https://github.com/jetzhu/aac-models/releases/download/models-v1/qwen3-asr-0.6b-q8_0.gguf` | GLOBAL |
| 2 | `hf` | `hf` | screenpipe 仓(3.3 表) | GLOBAL |
| 3 | `hf-2` | `hf` | OpenVoiceOS 仓 | GLOBAL |
| 4 | `hf-3` | `hf` | FlippyDora 仓 | GLOBAL |
| 5 | `hfm` | `hfm` | screenpipe 仓,主机 `hf-mirror.com` | CN |
| 6 | `hfm-2` | `hfm` | OpenVoiceOS 仓,主机 `hf-mirror.com` | CN |
| 7 | `hfm-3` | `hfm` | FlippyDora 仓,主机 `hf-mirror.com` | CN |

同组的后两个只在前一个回 404/410/403(仓没了、文件没了)时才轮到;测速只测组里第一个,组里其余的沿用它的速度,排在它紧后面。

## 6. 挑最快的:测速

### 6.1 测什么

- 每个**测速组**测一次(组里第一个来源)。用户自己填的地址算单独一组。
  组里其余的来源只沿用组长的"主机怎么样"(测通了的速度,或者超时、连不上、TLS 错);组长的网址回 404/410/403 或 `WRONG_FILE` 时**不沿用**——那只说明组长那个仓没有这个文件,组员当"没测出来",排在测通的后面,下载时自己试(Qwen 的三个 HF 仓就是防一个仓被删)。
- 测哪个文件:PerFile 来源测"还没下好的文件里最大的那个"(sherpa 是 encoder);Archive 来源测整包本身。
- 请求:`GET`,`Range: bytes=<from>-<from+N-1>`。`from` 是这个文件本地已有的 `.part` 长度(第 8 节;没有就是 0),`N` = 256 KiB(按流量计费时 64 KiB)。跟随跳转(OkHttp 默认就跟,HF、ModelScope 都要跳一次)。
- 每个来源:连接超时 3 秒,整个测速最多 4 秒,到点就关连接,有多少算多少。所有来源**同时**测,整个阶段硬上限 5 秒(到点没回的算"没测出来")。
- 量:
  - `ttfbMs`:发请求到收到第一个正文字节(含跳转);
  - `bytes`:收到的正文字节;
  - `bodyMs`:第一个字节到最后一个字节(或到点),最小按 50 毫秒算(防止 256 KB 一下子到、除出无穷大);
  - `bps = bytes * 1000 / bodyMs`。
- 顺带核身份(不花额外流量):回 206 时 `Content-Range` 的总长必须等于这个文件(或整包)的已知字节数;回 200 时 `Content-Length` 必须等于它。对不上 = **这个来源给的不是这个文件**,标成本次下载不可用(`WRONG_FILE`),不进排名。这样一个被改过的仓或填错的自定义地址在下载前就被筛掉。
- 结果:`ProbeResult(sourceId, ok: Boolean, ttfbMs, bytes, bps, failReason: String?)`,`failReason` 只放类别:`CONNECT`、`TIMEOUT`、`HTTP_<code>`、`WRONG_FILE`、`TLS`。

### 6.2 怎么排

对每个测通了的来源算"估计下完要多久":

```
估计秒数 = ttfbMs/1000 + 这个来源还要下的字节数 / bps
```

- "还要下的字节数":PerFile = 所有还没校验通过的文件,减去已有 `.part` 长度(可续传的那部分);Archive = 整包字节数(有 sha256 且本地有同一个整包的 `.part` 时减去它)。
  这样 zip(168 MiB)和按文件下(190 MiB)在同样的速度下 zip 会稍微靠前,国外的默认首选仍是 AAC 的 GitHub。
- 升序排。差距在 15% 以内的算一样快,按这个顺序再分先后:① 记忆里上次在这种网络上成功的那个(6.3);② 默认顺序(6.4)。
- 没测出来的(超时、连不上、HTTP 5xx)排在所有测通的后面,内部按默认顺序;`WRONG_FILE` 和 HTTP 404/410 不进列表;`lastResort` 的永远最后。
- 两个都在 300 毫秒内收完 256 KB 的,算"都很快",按 ①② 定先后(256 KB 太小,TCP 慢启动阶段量不出真实带宽,只能看出"快 / 慢 / 很慢")。

国内预期结果:ModelScope ≈ hf-mirror(都几 MB/s)> GitHub(26 KB/s 级,测 4 秒收到约 100 KB)> huggingface.co(连不上)。
国外预期:GitHub ≈ huggingface.co ≈ hf-mirror(跳回 HF)> ModelScope(CDN 在国内,美国这台电脑上首字节约 1.5–2 秒)。

### 6.3 记住上次谁快

- 存在 `SharedPreferences("model_dl")`,按网络种类(`NetKind.UNMETERED` / `METERED`)分开存,每种存一张"测速组 → 记录"的小表:`{bps, okAt, failAt, failReason}`,JSON 一个字符串。
- 不按 Wi-Fi 名字分:读 Wi-Fi 名字要定位权限,不值得。家里和外面的差别大多体现在网络种类上;同一种网络换了地方,反正每次(不计费网络)都会重新测速。
- 用途:① 排名时的第一个比较规则(6.2);② 按流量计费、又记得 7 天内在这种网络上有个来源成功过而且当时不低于 1 MB/s 时,**跳过测速**,按"记忆 → 默认顺序"直接开始(下的过程中照样能换);③ 设置页展开时显示"上次:ModelScope 8.6 MB/s"。
- 写入时机:一个文件从某个来源下完并校验通过时,写这个来源的 `okAt` 和下载过程实测的平均速度;来源失败时写 `failAt`、`failReason`。

### 6.4 没测速时的默认顺序

- 国内判断:`TelephonyManager.networkCountryIso` 或 `simCountryIso` 是 `cn`(都不要权限),或者时区是 `Asia/Shanghai` / `Asia/Urumqi` / `Asia/Chongqing` / `Asia/Harbin`,算 CN;否则 GLOBAL。只影响默认顺序,测速结果永远优先。
- CN 默认顺序:`goodIn` 含 CN 的在前(ModelScope、hf-mirror),其余按清单顺序;GLOBAL 反过来。`lastResort` 永远最后。

### 6.5 测速花多少流量、多少时间

- 不计费网络:最多 5 组 × 256 KiB ≈ 1.3 MB,5 秒以内。第一名测到的那段字节直接写进它那个文件的 `.part`(测速请求的 `from` 就是 `.part` 的末尾,所以接得上),第一名的流量不浪费;其余的丢掉。
- 按流量计费(只有用户手动点才会走到这里):有可用的记忆就不测;否则每组 64 KiB,最多约 0.3 MB。
- 测速时的缓冲放在内存里(每组最多 256 KiB),选出第一名后再写盘。

## 7. 下载中的换源

### 7.1 下载顺序

- 一个模型的文件按**从小到大**下(sherpa:tokens.txt → joiner → decoder → encoder):坏来源在小文件上就暴露,不用等 180 MB。
  例外:测速收到的那段属于最大的文件,它先写进 `.part`,轮到那个文件时从那里接着下。
- 每个文件从"当前排名里第一个有这个文件、本次没被判死的来源"开始。
- 当前来源是 Archive 时,一次把整包下完、解出包里所有要的、还没好的文件(第 8.3 节),这些文件一起算完成。
- 已经校验通过的文件不再下(上次下了一半的模型,这次只补缺的)。

### 7.2 每次尝试的结果和处理

一次"尝试" = 对一个来源、一个文件(或整包)发一个请求,读到结束或出事。结果分类:

| 结果 | 什么情况 | 怎么办 |
|---|---|---|
| `DONE` | 读到了预期字节数 | 校验(第 8 节)。通过 → 文件就位,下一个文件;对不上 → 删 `.part`,这个来源本次判死(`BAD_HASH`),换下一个 |
| `HTTP_GONE` | 404、410、403 | 这个来源对**这个文件**判死(别的文件它可能还有);换下一个 |
| `HTTP_RETRY` | 429、500–599 | 等 2 秒同一个来源再试一次(续传);再出事 → 降级,换下一个 |
| `WRONG_FILE` | `Content-Range` 或 `Content-Length` 说的总长不是这个文件的字节数 | 这个来源本次判死,换下一个(`.part` 不动,它是别的来源下的,没坏) |
| `NET` | 连不上、TLS 错、连接中途断、20 秒没收到一个字节(OkHttp `readTimeout = 20 s`) | 同一个来源立刻再试一次(续传);再出事 → 降级,换下一个 |
| `TOO_SLOW` | 见 7.3 | 换下一个,续传 |
| `CANCELLED` | 协程被取消(用户离开、进程要退) | 停,`.part` 留着,状态回 `Pending` |
| `NO_SPACE` | 写盘时空间不够 | 整个下载停,`Failed("手机存储空间不够,还差约 xx MB")`,不再换源 |

- "降级" = 在本次的排名里挪到所有没降级的来源后面;"判死" = 本次不再用(下一次下载重新测速时又有机会)。
- **一轮**用完所有来源还没下好这个文件,就再来一轮(只用没判死的,先等 5 秒,第三轮前等 15 秒),最多 3 轮;还不行就整个模型 `Failed`,已经下好的文件、已有的 `.part` 都留着。
- 换源时日志写一行、`Status` 里的 `switches + 1`、记下 `lastSwitchReason`(第 12 节)。

### 7.3 "太慢就换"

每 5 秒看一次最近 10 秒的平均速度 `cur`(刚开始不足 10 秒时不判断)。设 `next` = 排名里下一个能用的来源、`p` = 它测出来(或记忆里)的速度。同时满足才换:

1. 在当前来源上已经下了至少 20 秒;
2. `cur < p / 4`;
3. `还剩字节 / cur − (还剩字节 / p + 5) > 60` 秒(换过去连同重新建连接也能省一分钟以上);
4. 还剩超过 5 MB;
5. 当前来源本次还没因为"太慢"被换走过;本次下载"太慢换源"总共不超过 3 次。

换走时,当前来源在排名里的速度改成实测的 `cur`(不再用它测速时的数),这样它会排到合适的位置,不会被马上换回来。
`next` 没测出速度(测速时没通)就不触发这条:不能拿一个不知道多快的去换一个慢但在动的。

国内举例:GitHub 测速 26 KB/s、ModelScope 8 MB/s,测速后 ModelScope 本来就排第一,一般根本用不到这条;这条防的是"测速那 4 秒很快、后来被限速"(比如运营商对大流量限速)。

### 7.4 状态机(给实现用)

```
Idle → Probing → (Downloading(file, source) ⇄ Retrying) → Verifying(file) → … → Done
                         │
                         ├─ TOO_SLOW / 失败用完重试 → Switching → Downloading(file, nextSource)
                         └─ 所有来源、所有轮都失败 → Failed(tried)
```

纯逻辑部分写成一个类 `FailoverPlan`:输入是"排名后的来源列表 + 文件列表 + 本地已有状态",对外只有两个方法:
`next(): Step?`(下一步做什么:`Fetch(file 或整包, source, from)`、`Wait(ms)`、`Fail(reason)`)和 `report(outcome)`(把 7.2 表里的结果喂回去)。
真正发请求、读字节、算速度的在 `FailoverDownloader`,它只照 `FailoverPlan` 说的做。这样换源规则全在一个能直接单测的类里。

## 8. 续传和校验

### 8.1 文件布局

```
models/<dirName>/<name>              最终文件,只在校验通过后由 .part rename 过来
models/<dirName>/<name>.part         下载中的
models/<dirName>/<name>.part.json    {"sha256":"…","size":…}  这个 .part 是哪个文件的
models/<dirName>/.verified.json      {"<name>":{"sha256":"…","size":…,"mtime":…}, …}  校验过的记录
models/.dl/<来源id>-<整包文件名>.part / .part.json   整包下载中的(不放 cacheDir:系统清缓存会把下了一半的整包删掉)
```

### 8.2 续传规则

- 开始一个文件前:有 `.part` 且 `.part.json` 里的 sha256/size 等于目标 → 从 `.part` 长度续传;否则删掉重来。
  `.part` 长度 ≥ 目标字节数 → 直接去校验(可能上次下完还没来得及 rename)。
- 因为身份是 sha256 + 字节数,**换来源也可以续传**:新来源发 `Range: bytes=<len>-`。
- 回 206:`Content-Range` 必须是 `bytes <len>-<size-1>/<size>`,否则当 `WRONG_FILE`。
- 回 200 但带着成立的 `Content-Range`:当 206 看(同样的起点、总长检查)。ModelScope 上 `tokens.txt` 这种小的非 LFS 文件就是这样(2026-12-16 再核:`Range: bytes=56000-` 回 `200`、`Content-Length: 317`、`Content-Range: bytes 56000-56316/56317`,正文就是那一段)。
  早先这里写成"ModelScope 不理 Range",不对:按那个写法它会被当成"给的不是这个文件",本次判死。
- 回 200、没有 `Content-Range`(服务器真不理 Range):`Content-Length` 必须等于文件字节数,把 `.part` 截成 0,从头写。
- 回 416:`.part` 长度等于 `size` → 去校验;否则删 `.part` 再试一次。
- 整包:只有已知 sha256 的整包能续传,而且只能在**同一个整包**上续(`.part.json` 记整包的 sha256/size)。不知道 sha256 的(k2 sherpa 包)每次从 0 下。

### 8.3 整包的解压

- 整包下完 → 有 sha256 就先校验整包,不对就 `BAD_HASH` 换源。
- 解压时只取 `members` 里列了的 basename,写到 `models/<dirName>/<name>.part`,写完逐个按 `ModelFile` 校验,再 rename。**不再直接写最终文件名**(修第 1 节说的半截文件问题)。
- 包里缺某个要的文件 → 这个来源对那个文件判死,其余解出来的照样用。
- 解压完删整包。
- 不知道 sha256 的整包(不能续传)没下完就删掉 `.part`;一个模型下齐以后,它所有整包来源在 `models/.dl` 里剩下的 `.part` 都删掉(中途换走的那些再也用不上)。

### 8.4 校验

- 读完一个文件:先比字节数,再整个读一遍算 sha256(`MessageDigest`,64 KiB 缓冲,在 IO 线程)。Pixel 上 180 MB 估计 1–2 秒(**估计**,没量),
  比边下边算(续传时还要先补算已有部分)简单,先这样;慢了再改成边下边算。
- 通过 → rename、写 `.verified.json`、写记忆;不通过 → 删 `.part`、`BAD_HASH`。
- 日志只写文件名、字节数、用时、对不对,不写哈希值以外的内容(哈希可以写前 8 位,方便对照)。

## 9. "就位"的判断和老安装的迁移

- `isSherpaReady()` / `isPunctReady()` / `isQwenReady()` 改成:每个文件**在、而且字节数正好等于**目录表里的数。只 `stat`,很便宜,照样可以在主线程和录音服务里随时调。
  这一条就足以防住"半截文件被当成好的"。
- sha256 只在下载完时算一次,结果记在 `.verified.json`(文件的 mtime 变了就作废)。
- **老安装**(两台测试机、外婆的手机上已经有从 GitHub zip 解出来的文件,今天没有 `.verified.json`):新版本第一次 `ensureX()` 时,字节数对的就在后台算一次 sha256 补写记录;
  对不上的才把那个文件挪成 `.part`(不直接删:**不能**在录音时把一个正在用的模型抽掉),下一次下载时重下那一个文件。
  模型已经被 `SherpaOnnxProvider` 加载进内存的,换掉磁盘上的文件不影响这次录音(rename 不动已经打开的文件)。
- 字节数不对的老文件:`isSherpaReady()` 会回 false,和"没下"一样处理(录音服务走 Google 顶替或等待);这种情况今天应该不存在,因为今天的文件都是整包解出来的。
  这时同一个模型里字节数对、只是没有记录的那几个文件,在下载那一轮开始时(排到队以后、测速以前)当场算 sha256,对的记上、不重下,只下缺的。

## 10. 什么时候下、排队、被打断

### 10.1 一个队

- 新加 `DownloadQueue`:一个全局的 `Mutex` 加一个优先级(sherpa = 0、punct = 1、qwen = 2)。同一时刻只下一个模型,测速也只在拿到锁以后测。
- 排着的模型状态是 `Queued`,设置页显示"排队中,等实时转写模型下完"。
- 用户点了"下载 Qwen"而 sherpa 正在下:Qwen 排在后面;用户点了 sherpa 而 Qwen 正在下:Qwen 在当前文件的下一个 5 秒检查点让出(`.part` 留着),sherpa 先下。
- `AacApplication` 里两个并行的 launch 改成按顺序进队。

### 10.2 网络规则(和今天一样,只是写清楚)

- 自动触发(`userInitiated = false`):只在不计费网络上下;计费网络上状态 `WaitingWifi`。
- 用户点的:任何网络都下;计费网络上按 6.5 少测速。
- 下的过程中网络从不计费变成计费、而这次是自动触发的:在下一个 5 秒检查点停下(`.part` 留着),状态 `WaitingWifi`。

### 10.3 什么时候再试

今天失败了要等进程重启。新规则:

- 触发点:App 启动、开始录音(sherpa 没好时)、`NetworkWatch` 发现变成不计费网络(和 `SyncJob` 同一处)、设置页按钮。
- 自动触发失败后,排一个 JobScheduler 一次性任务 `ModelDownloadJob`(写法照 `SyncJob`):要求不计费网络,最早 30 分钟后,失败一次间隔翻倍到最多 6 小时。
  任务里调 `ensureSherpa(userInitiated = false)`(然后标点)。系统给一个任务的时间有限(Android 14 上普通任务约 10 分钟),到点 `onStopJob` 时停下、`.part` 留着、重新排;因为能续传,每次都有进展。
- 录音中前台服务让进程一直活着,不用任务。

### 10.4 和录音服务的接口

`ModelDownloader.sherpa` 这个 `StateFlow` 变成 `Ready` 是录音服务"从 Google 换到 sherpa"的信号。换不换、怎么换属于识别器那个修复,不在这份文档里;
这里只保证:`Ready` 只在 4 个文件都校验通过、rename 完以后才发出。

## 11. 用户自己填的地址

- 设置 → 实时转写 → 模型卡片 → "下载地址" 展开 → "自定义下载地址"(每个模型一栏,默认空,存在 `ApiKeyStore` 旁边的普通 SharedPreferences 里,不算秘密)。
- 能填三种,按形状判断:
  - 以 `.zip` / `.tar.bz2` / `.tbz2` 结尾 → Archive,整包 sha256 未知(只校验解出来的文件);
  - 以 `/` 结尾 → PerFile,网址 = 这个前缀 + 文件名(比如自己在局域网里的 `https://…/models/sherpa/`);
  - 其余 → 只对单文件模型(标点、Qwen)有效,当这个文件的完整网址。
- 只接受 `https://`。`http://` 会被系统拦(没有 `networkSecurityConfig`),界面上直接提示"只支持 https 地址";要不要为局域网放开见第 18 节第 3 条。
- 排在哪:**参加测速**;测通了(身份核对通过)就排第一,不管快慢,因为是用户特意填的;测不通或 `WRONG_FILE` 就不用,设置页在那一栏下面写原因("连不上" / "不是这个模型的文件")。下的过程中照样按第 7 节换走。
- 现有 `ensureSherpa(overrideUrl)` 参数去掉,改成从设置读;这个参数今天没人传,去掉没有影响。
- 日志只写自定义地址的主机名(路径和参数里可能有用户自己的令牌)。

## 12. 界面和文字

### 12.1 `Status` 改成

```kotlin
sealed class Status {
    object Ready : Status()
    object Pending : Status()
    object WaitingWifi : Status()
    object Queued : Status()                                  // 新:排队中
    object Probing : Status()                                 // 新:比较地址速度
    data class Downloading(
        val pct: Int, val source: String,                     // source = 来源 label(今天是主机名)
        val bps: Long, val doneBytes: Long, val totalBytes: Long,
        val switches: Int, val lastSwitch: SwitchWhy?,        // 换过几次、上次为什么换
    ) : Status()
    object Extracting : Status()
    object Verifying : Status()                               // 新:校验中
    data class Failed(val msg: String, val tried: List<Tried>) : Status()
}
enum class SwitchWhy { SLOW, ERROR, BAD_FILE }
data class Tried(val label: String, val why: String)          // why 是短的中文原因
```

`Downloading` 最多每秒发一次(今天每涨 1% 发一次,快的时候太密、慢的时候太稀)。

### 12.2 设置页显示(中文;英文在 `values-en` 里对应写)

| 状态 | 主行 | 小字第二行 |
|---|---|---|
| Pending | 模型未下载(约 170–190 MB) | — |
| Queued | 排队中,等实时转写模型下完 | — |
| Probing | 正在比较几个下载地址的速度… | — |
| Downloading | 下载中 37% · ModelScope · 8.6 MB/s · 还要约 20 秒 | 换过 1 次地址(GitHub 太慢) |
| Verifying | 校验文件中… | — |
| Extracting | 解压中… | — |
| Ready | ✓ 模型已就位 | 来自 ModelScope(只在刚下完的这次显示) |
| WaitingWifi | 等 Wi-Fi 自动下载,或手动下载 | — |
| Failed | 下载失败:4 个地址都没下成 | GitHub 太慢后断开 · Hugging Face 连不上 · hf-mirror 文件不对 · ModelScope 404 |

- 速度格式:`< 1 MB/s` 用 KB/s,整数;`≥ 1 MB/s` 保留一位小数。"还要约"按最近 10 秒的速度算,超过 1 小时写"还要 1 小时以上"。
- 换源原因的字:`SLOW` → "太慢",`ERROR` → "出错",`BAD_FILE` → "文件不对"。
- Failed 时按钮写"重试";Downloading 时不放按钮(不加"手动换地址",自动换就够,少一个让外婆迷惑的东西)。
- 卡片下面一行可点的"下载地址 ▸",展开后每个来源一行:`ModelScope  8.6 MB/s  ✓ 在用`、`hf-mirror  7.9 MB/s`、`GitHub  26 KB/s`、`Hugging Face  连不上`,
  没测过的写"没测过",上次成功的加"(上次用的)";最下面是"自定义下载地址"输入框。这一块远程看外婆手机截图时最有用。
- 标点、Qwen 两行用同样的文字(把"模型"换成"标点模型"、"Qwen")。`mdl_pending`、`set_dl_model` 里的"~168MB"改成"约 170–190 MB"(zip 168 MiB、按文件 190 MiB,取决于用哪个来源)。

## 13. 日志

只写:模型 id、来源 id、主机名、文件名、字节数、速度、用时、HTTP 码、失败类别、哈希前 8 位。**不写完整网址**(HF / ModelScope / GitHub 跳转后的 CDN 网址带签名参数;自定义地址可能带令牌),不写任何转写内容(本来也碰不到)。例:

```
ModelDownloader: 测速 sherpa: ms 首字节 410ms 收到 262144B 8.6MB/s | hfm 首字节 380ms 262144B 7.9MB/s | aac-gh 首字节 1900ms 98304B 26KB/s | hf 连不上 | 共 4.1s
ModelDownloader: 排名 sherpa: ms > hfm > aac-gh > hf > k2-gh(lastResort);记忆 UNMETERED 上次 ms
ModelDownloader: 下 sherpa/encoder-epoch-99-avg-1.int8.onnx ← ms (www.modelscope.cn→cdn-lfs-cn-1.modelscope.cn) 从 262144B
ModelDownloader: 换源 sherpa/encoder… ms→hfm 原因=太慢 10s均速 180KB/s(hfm 测速 7.9MB/s) 已下 52428800/181895032B
ModelDownloader: 校验通过 sherpa/encoder… 181895032B sha256 8fa76418… 用时 1.4s
ModelDownloader: sherpa 就位:4 个文件,199056205B,用时 31s,换源 1 次,来源 ms×3 hfm×1
```

最终主机名(跳转后)从 OkHttp `response.request.url.host` 取。

## 14. 代码结构

| 文件(`app/src/main/java/com/jetzhu/aac/stt/download/`) | 内容 | 依赖 Android? |
|---|---|---|
| `ModelCatalog.kt` | `ModelFile`、`ModelSpec`、`Source`、`Region`;三个内置 spec(第 5 节) | 否 |
| `RangeHttp.kt` | 接口 `RangeHttp { fun get(url, from: Long, until: Long?, connectMs, readMs): HttpReply }`;`HttpReply(code, contentRange: ContentRange?, contentLength, finalHost, body: InputStream): Closeable`;`ContentRange.parse()` | 否 |
| `OkRangeHttp.kt` | `RangeHttp` 的 OkHttp 实现(沿用 `HybridTls.on(OkHttpClient.Builder())`,每次调用用 `newBuilder()` 设超时) | 否(OkHttp 是纯 JVM) |
| `Prober.kt` | 并行测速,返回 `List<ProbeResult>` 和第一名的缓冲字节 | 否 |
| `SourceRanker.kt` | 纯函数:`rank(spec, local: LocalState, probes, memory, region, metered) → List<Ranked>` | 否 |
| `FailoverPlan.kt` | 第 7.4 节的状态机,纯逻辑 | 否 |
| `FailoverDownloader.kt` | 照 `FailoverPlan` 发请求、写 `.part`、算速度、判断太慢;时钟用接口 `MonoClock` | 否 |
| `FileVerifier.kt` | sha256 + 字节数;`.verified.json` 读写 | 否 |
| `Extractor.kt` | 现有 `extract()` 挪过来,改成写 `.part`、只取 `members` | 否 |
| `WinnerMemory.kt` | 接口 + `SharedPreferences` 实现(实现那个依赖 Android) | 接口否 |
| `ModelDownloadJob.kt` | JobScheduler 任务(第 10.3 节) | 是 |
| `../ModelDownloader.kt` | 对外的门面,**保持现有公开函数名和 `StateFlow`**(`ensureSherpa/ensurePunct/ensureQwen`、`isXReady`、`sherpaDir`、`punctModelFile`、`refreshStatus`、`sherpa/punct/qwen`),里面改成调上面这些;负责 `NetKind`、地区判断、空间检查(`StatFs`,要求剩余空间 ≥ 还要下的字节 + 整包大小(如果用整包)+ 10%) | 是 |

调用方(`AacApplication`、`RecordingService`、`SettingsPages`、`MainActivity`、`ConversationController`、`MainScaffold`、`TimelineFeedDebug`)除了 `AacApplication` 改成排队、`SettingsPages` 显示新状态以外不用动。

调试:加一个调试动作 `model_dl_probe`(照现有 debug actions 的写法),只测速、只写日志不下载,方便在国内的手机上用 adb 看各地址的情况。

## 15. 测试(都在 `app/src/sharedTest/java/com/jetzhu/aac/stt/download/`,JVM 上跑)

**`ModelCatalogTest`**
- 每个 spec 的每个文件 sha256 是 64 位小写十六进制、size > 0;sherpa 4 个文件总和 = 199,056,205。
- 每个 PerFile 来源的网址都是 `https://`;按 commit 的 HF / hf-mirror 网址里的 commit 两边一致;同一 `probeGroup` 的来源相邻。
- 每个 Archive 的 `members` 值都在 `files` 里。

**`ContentRangeTest`**
- 解析 `bytes 0-65535/181895032`、`bytes 100-199/*`(总长未知 → 当不认识)、大小写和空格变化、坏格式回 null。

**`SourceRankerTest`**
- 国内样例(ms 8 MB/s、hfm 7 MB/s、aac-gh 26 KB/s、hf 连不上)→ ms, hfm, aac-gh, hf, k2-gh。
- 国外样例(aac-gh 整包 vs hf 按文件,速度相同)→ aac-gh 在前(字节少)。
- 差 15% 以内按记忆;记忆也没有按默认顺序;CN / GLOBAL 默认顺序不同。
- `WRONG_FILE`、404 不进列表;没测出来的排在测通的后面;`lastResort` 永远最后。
- 已有 `.part` 时"还要下的字节数"减掉续传部分,排名随之变化。
- 计费网络 + 7 天内记忆 ≥ 1 MB/s → `needProbe = false`;记忆过期或太慢 → `needProbe = true`。
- 自定义来源测通就排第一,哪怕它最慢;测不通不出现。

**`ProberTest`**(假 `RangeHttp`,能设每个来源的首字节延迟、速度、返回码)
- 并行:3 个来源各慢 3 秒,总用时 < 5 秒(用假时钟)。
- 到 4 秒还没收完的按已收字节算速度;5 秒硬上限后没回的标没测出来。
- 206 但总长不对 → `WRONG_FILE`;200 且 `Content-Length` 对 → 通过。
- 同组只发一次请求,组里其余沿用结果。
- 第一名的缓冲字节原样交出。

**`FailoverPlanTest`**(纯逻辑,喂结果看下一步)
- 第一来源 404 → 同一文件换第二来源;第二来源对下一个文件仍然先用(404 只判死那个文件)。
- `NET` → 同来源再试一次、从 `.part` 长度续 → 再 `NET` → 换下一个,`from` 不变。
- `HTTP_RETRY` → 先 `Wait(2000)` 再同来源。
- `BAD_HASH` → 删 `.part`(`from` 变 0)、这个来源对后面所有文件都不再用。
- `TOO_SLOW` → 换下一个;同一来源第二次不会再因为太慢被换;总共第 4 次太慢不再换。
- 一轮用完 → `Wait(5000)` 第二轮 → `Wait(15000)` 第三轮 → `Fail`,`tried` 里每个来源一条原因。
- Archive 来源排第一:一次 `Fetch(整包)`,完成后 4 个文件都标好;整包里缺 tokens.txt → 只剩 tokens.txt 走下一个 PerFile 来源。
- 已校验的文件不出现在计划里;全部已校验 → 直接 `Done`。
- `lastResort` 只在其余全部判死 / 降级用完后才出现。

**`SlowSwitchRuleTest`**(把 7.3 的判断抽成纯函数 `shouldSwitch(elapsed, cur, nextBps, remaining, history)`)
- 五个条件各缺一个都不换;都满足才换;`nextBps` 未知不换。

**`FailoverDownloaderTest`**(用 `MockWebServer`,`okhttp.mockwebserver` 已在依赖里)
- 正常 206 续传:服务器检查 `Range` 头,`.part` 原有 1000 字节,最后文件完整、sha 对。
- 服务器不理 Range 回 200 → `.part` 被截断从头写,结果正确。
- 416 且 `.part` 已满 → 直接校验通过。
- 第一台服务器下到一半断开(`SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY`)、再试也断 → 换第二台从断点续,最终 sha 对,第二台收到的 `Range` 起点 = 断点。
- 第一台服务器下完但内容被改一个字节 → `BAD_HASH`,第二台从 0 下完。
- 卡住不发字节(`throttleBody` 设成极慢)→ 20 秒读超时(测试里把超时设成 200 毫秒)→ 换源。
- 302 跳到另一个路径(模拟 HF/ModelScope 的跳转)→ 正常;`finalHost` 记的是跳转后的。
- 取消协程 → 停在检查点、`.part` 留着、`.part.json` 对。

**`FileVerifierTest`**
- 已知内容的 sha256;字节数不对时不算哈希直接判不对;`.verified.json` 写了再读一致;文件 mtime 变了记录作废。

**`ExtractorTest`**
- 用测试里现造的小 zip、tar.bz2:只解 `members` 里的、写成 `.part`、不碰最终文件名;包里多出来的文件忽略;嵌在子目录里的按 basename 取。

**`ReadyCheckTest`**(JVM 上用临时目录)
- 文件在但比目录表短一个字节 → 不就位;全部字节数对 → 就位。

测试命令:`bash scripts/dev.sh test`。

## 16. 以后:从配对的电脑取

**这一步不做**,只说清接到哪里:

- 电脑上的 companion 加一个按 sha256 取文件的接口(比如 `GET /v1/models/<sha256>`,支持 Range),走现有的直连 / 中继通道,认手机的设备钥匙。
- 手机上加一种 `Source.Peer(id = "pc", label = "我的电脑")`:地址不是网址,`RangeHttp` 换一个走 link 的实现。测速、排名、换源、校验全都照用,因为身份是 sha256。
- 好处:外婆家里的电脑先从快的地方下好一份,同一个家里的几部手机都从局域网取。要动 `protocol/`,另起设计。

## 17. 没验证过的事

1. hf-mirror 上**按 commit 固定的路径**(`/resolve/<commit>/`)在国内能不能用:这台电脑在美国,hf-mirror 一律跳回 huggingface.co,核不到。2026-12-17 在国内用的是 `main` 路径。
   要在国内的手机上 `curl -I` 一次;不行就把 hf-mirror 的路径换成 `main`(sha256 校验照样兜底)。
2. hf-mirror 在国内对大文件是不是也跳到别的主机(比如它自己的 CDN 子域名),跳过去以后支不支持 Range:要在国内用 `curl -r 0-65535 -L -D -` 看一次。续传依赖这一条;不支持也不会出错(回 200 → 从头写),只是续传失效。
3. ModelScope 从国内的实际速度:只知道"能连上";从美国首字节 1.5–2 秒、能回 206。
4. ModelScope 的 resolve 支不支持写 commit,没核;现在用 `master`。
5. Pixel 上 180 MB 算 sha256 要多久(第 8.4 节说的 1–2 秒是估计)。
6. 256 KB 的测速在国内能不能分出 ModelScope 和 hf-mirror 谁更快(两个都快的时候只能分出"都很快")。这不影响结果好坏,只影响先用哪个。
7. 外婆那台 Android 16 上 JobScheduler 任务的时间限制和后台冻结对下载的影响(测试机是 Android 12 / 13);第 10.3 节的设计靠续传兜底。

## 18. 要 jet 定的

1. **sherpa 在 GitHub 上要不要也放成 4 个单独的文件**(aac-models 新开 `models-v2`,或者在 `models-v1` 里加 4 个资源)。
   建议:**加**。这样国外的首选也能按文件续传、和别的来源互相接力,zip 只当备份。要 jet 自己上传(Claude 不能动那个仓)。上传后在清单里加一个 `aac-gh` PerFile 来源,排在 zip 前面。
2. **自定义地址测通了是不是一定排第一**,还是和别的一样按速度排。建议:排第一(用户特意填的,多半是局域网或自己的服务器);它出事照样自动换走。
3. **局域网 `http://` 要不要放开**。要放开得加 `networkSecurityConfig`,只放开私有网段做不到(Android 只能按域名放开),等于全局允许明文。
   建议:**不放开**;要从家里电脑取,走第 16 节的"从电脑取",那条有加密和认证。
4. **k2-fsa 的 511 MB sherpa 整包要不要留**。建议:留着当最后一招(`lastResort`),它是唯一一个不依赖 HF / ModelScope / AAC 自己仓的来源。
5. **要不要做远程地址清单**(地址放在 aac-models 的一个 JSON 里,App 启动时取,带签名)。建议:**先不做**;现在 5 个来源分属 4 家,同时都坏的可能小,改地址发新版就行。
6. **Qwen 用不用第三方 HF 仓**(screenpipe、OpenVoiceOS、FlippyDora,文件 sha256 和 aac-models 上的完全一样)。不用的话国内下 Qwen 只能走 26 KB/s 的 GitHub(1.35 GB 要十几个小时)。
   建议:**用**,sha256 校验保证拿到的就是同一个文件;同时考虑把它也传一份到 ModelScope(要 jet 的 ModelScope 账号),那样国内多一个来源。
7. **国内要不要加 GitHub 加速代理**(各种 `ghproxy` 类网站)。建议:**不加**:它们来来去去、不是这些文件的正式托管方;有了 ModelScope 和 hf-mirror 用不上。这次也没去核它们。
