# AAC 项目上下文 — 给 Claude 读

> **如果你(Claude)刚加入这个项目,先读完这份。** 更新于 2026-12-07,对应 app v0.4.5、分支 `dev`。
> 这份只讲"现在是什么样"。**规划任何工作之前,先读 [`docs/requirements.md`](docs/requirements.md)** ——
> 目标、需求、完成状态和决策都以它为准。

## 这是什么

AAC = Ambient Audio Companion(全天候音频助手)。

**目标(jet,2026-12-07)**:一个跑在手机上的助手,把采集到的一切记成笔记,并能根据收集到的内容回答任何问题。
采集从音频开始,以后可能扩展到照片和视频。它是持续运行的服务,最终长成一个个人助理。按顺序分四步:

1. **H1 音频 → 笔记**:手机听到的都自动变成笔记,用户什么都不用做。
2. **H2 随便问**:任意问题、任意时间段,根据收集到的内容回答,带出处。
3. **H3 更多输入**:照片,然后视频,接进同一套笔记和问答。
4. **H4 个人助理**:从回答问题走到帮忙做事(提醒、准备、代办)。

## 定位

**邀请制原型**:给 jet 和很亲近的朋友、家人用,sideload 安装。
"玩具版 / 个人验证阶段"的说法已在 2026-12-07 作废;git tag `AAC-personalToy` 标记玩具版阶段的最后一个提交。

团队只有两个:**jet**(唯一的人,做产品决定、跑设备)和 **Claude**(写代码、设计、文档、调试)。

## 仍然有效的约束

- 不做 iOS,不做自研硬件。平台 = Android 手机 app(Kotlin + Compose)+ PC companion(Python)。
- 不做账号、登录。**几个人可以共用一台电脑**(jet 2026-12-09 定,还没做):每人在电脑上有自己的一份归档,
  别人的手机看不到;每台设备一把钥匙;每个人都能用自己的设备直接问电脑。成员只是电脑上的一条记录,不是账号。
  设计见 `docs/household-design.md`。
- 不上 Google Play,不上任何应用商店。
- **现在没有我们自己的服务后端。** 录音、转写、笔记、索引只放在用户自己的手机和电脑上。
  处理可以离开设备(用户用自己的 key 调第三方模型 API),存储不离开。
- **现在不做商业化。** 以后可能有托管选项:付费、只处理请求、不存用户数据。现在不为它写代码,
  但设计上给它留位置(`docs/requirements.md` 第 5.4 节)。
- 不做正式的 GDPR / PIPL / BIPA 合规工作。
- 密钥由 Android Keystore 管,不要用户口令。
- PC 是可选的,只有手机也必须能用。
- 不能依赖 Google Play 服务(测试机 Huawei Nova 9 没有 GMS)。
- **没问过 jet,不要大改架构。**

## 现状(2026-12-07)

**手机 app** — v0.4.5(versionCode 13),minSdk 29 / targetSdk 34,只打 arm64-v8a。

| 环节 | 状态 |
|---|---|
| 采集 | 已有。后台连续录音,Opus,加密落盘,按自然停顿切片;来电自动暂停;可选"仅文字"(不留音频) |
| 实时转写 | 已有。端侧 sherpa-onnx 流式(中英);"最高质量"预设改走云端 |
| 高质量重转 | 已有。端侧 Qwen3-ASR、云端 STT(Gemini audio、DashScope)或已配对的 PC。触发时机用户可选:尽快 / Wi-Fi + 充电 / 手动 |
| 翻译 | 已有。端侧 ML Kit 或云端 LLM 链 |
| 问答 | 2026-12-09 起走检索(构建顺序第 3 步,`ask/`,规则见 `protocol/records.md` §7a):问题里的时间由代码算成日期,模型调用只读工具(检索、列笔记、列条目、读原话)最多 4 次,回答每句带出处编号,代码核对出处、点出处看原话;能追问;用问题的语言回答;点出处能听那一刻的录音。每次发给模型都记一笔账(只有字数和时间段,设置页能看,`protocol/records.md` §7b);评测脚本在 `eval/`。模型走 LLM 链。链上每一档都是用户在设置里配的:自己的模型(填地址,OpenAI 兼容,2026-12-07 新增,可填两个,默认排最前;同一台机器可填最多三个地址 —— 家里局域网 / Tailscale / 公网 https —— 调用前一起探测,排在前面的优先,哪个通用哪个)→ Claude → Gemini → OpenRouter。调用自己的模型前先探测地址(约 5 秒内放弃);地址在 Tailscale 里而 Tailscale 没连着时先请 Tailscale App 连接(最多约 20 秒);每一步都有时限,到点就试下一档(`tailscale/TailscaleWake`,可关;没在登录了 Tailscale 的真机上验证过)。2026-12-08 新增**直连**(`link` 包 + `companion/aac_companion/link`):在自己的模型那里再填一串电脑端给出的「直连码」,填的地址都不通时,手机和电脑各自在路由器上打洞(WebRTC 数据通道)直接连上,不靠 Tailscale;最多等 6 秒,开着的直连闲 60 秒关掉。模拟器上、跨两个网络、真机(Samsung,5G,锁屏;16 次成功 16 次)都验证过;真机上屏幕亮着在前台用、录音的同时用还没验证;碰头点是 `meeting-point/` 里的常驻服务。同一天又加了三样:**中继**(打洞不通时,加密流量经碰头点转发;手机先试打洞、不通再走中继,模拟器挡掉 UDP 和真机 5G 都验证过);碰头点的**邀请码**(谁可以用碰头点;没有账号、不收邮箱,jet 2026-12-08 定;可单独作废,作废后一两秒内断开);**二维码**(电脑端 `link code --qr` 显示,App 设置里「扫码填入直连码」;App 因此多了相机权限,只在扫码时用;真手机对着真屏幕还没扫过)。**STUN 分两档**(jet 2026-12-08 定):先用公共的(内置 Cloudflare、Google、Twilio 三家,可换),它们一个都问不到时才用自己的;手机和电脑建连接前各自先问一遍来挑,问不到公共的会记 2 分钟(`link/Stun.kt`、`link/stun.py`;Pixel 4 的 LTE 上三种情况都验证过)。中继的密钥协商是项目自己拼的,没有第三方审查。**抗量子**(jet 2026-12-08 定):打洞直连的握手和 App 发出去的 HTTPS 握手用混合密钥交换 X25519MLKEM768(经典 + 抗量子,对方支持才用上;电脑端要 OpenSSL 4.1 以上,日志里有每条连接的协商结果);细节和没覆盖到的地方见 `docs/requirements.md` 8.2 |
| 记录库 | 2026-12-07 新建(Room 数据库 v5 起,现在是 v8):笔记、页面、链接,加上对转写 / 笔记 / 页面的全文检索,有单元测试。笔记、每日摘要和问答在用它 |
| 笔记和每日摘要 | 2026-12-09 新建(构建顺序第 2 步),只在手机上:转写按时间切段(静 5 分钟或满 30 分钟),每段经 LLM 链写一条笔记(标题、摘要、人物 / 决定 / 待办 / 关键事实),一天的笔记汇总成每日摘要;「笔记」页按天看,可以勾待办、改 / 删条目、删笔记、看原话;一天从凌晨 4 点算起,按录音时的时区。什么时候写跟"高质量重转"的触发时机走;「允许云端模型写笔记」开关(「纯本地隐私」默认关)。代码在 `notes/`,规则在 `protocol/records.md` §2a。**没有用真模型验证过质量**(这台机器上没有模型);只在模拟器上跑过,没在真机上跑过 |
| 忘掉一段、抹掉记录 | 2026-12-09 新建(jet 定了提前做,`docs/requirements.md` 6.9 节和 HH-12)。「忘掉一段」:最近 10 分钟 / 1 小时 / 一条笔记的时间 / 自己选一段,从录音通知、时间线和笔记页的 `⋮`、笔记卡片、设置页进;录音、转写、笔记、索引一起删,摘要重写,留一个只有时间的记号挡住重新生成;正在录音时也能用(录音不停)。「抹掉这部手机上的记录」在设置页,要先停录音、再打字确认。两样都只动手机这一份(电脑现在不存记录);不能撤销。规则在 `protocol/records.md` §5a,代码在 `records/`(`Forgetter`、`PhoneEraser`、`ForgetRunner`)。**只在模拟器上验证过,没装到真机上** |
| 人物页 / 项目页、PC 端生成笔记 | 没有 |
| 保留期 | 2026-12-07 新建,单元测试在 JVM 和模拟器上都通过,还没在真机上跑过。音频有两个期限(设置里可改):至少留 30 天,最多留 60 天;删的只是音频,文字留着。60 天是硬期限:没存到 PC、没重转、甚至有话没转出文字的也删,手机上的转写就是记录。手机上的文字有存储预算(默认 1 GB,可改)。PC 归档还没做,没人能确认"PC 已有一份",所以配了 PC 的手机:音频到 60 天才删,文字不删(`docs/requirements.md` 的 CAP-7、STO-2、STO-3、STO-3a) |

另外:Whisper 不再是实时引擎,代码里只剩基准和调试工具在用它。数据库去掉了"缺 Migration 就清库"的兜底。
同意屏带版本号,文本有实质变化时会再次询问。主开发机是 Pixel 6a;其它设备没有验证记录(`docs/requirements.md` 的 CAP-1、Q-5)。

**PC companion** — Python FastAPI daemon:mDNS 发现、PIN 配对、bearer token、持久实例 ID、自签 TLS + 指纹 pin;
引擎只有 `stub` 和 `faster-whisper`。它是**无状态的转写端点,什么都不存**。
归档、索引、双向同步(`docs/requirements.md` 第 5 节)都还没做。
做的时候从一开始就按"几个人共用一台电脑"来(`docs/requirements.md` 第 5.5 节、`docs/household-design.md`):
现在可以配对多部手机,但 token 不知道是谁的,直连是全机一把配对密钥、直接转给模型服务,转写在请求里一次跑一个。

## 东西在哪

| 路径 | 内容 |
|---|---|
| `app/` | Android app,源码在 `app/src/main/java/com/jetzhu/aac/` |
| `companion/` | PC companion(`aac_companion/` + `tests/smoke_test.py`) |
| `meeting-point/` | 直连用的碰头点(一个小服务,跑在有公网地址的机器上:信箱 + 中继 + 邀请码;`meetingpoint.py` + 安装脚本 + 自检;说明见里面的 README) |
| `protocol/` | 两端共用的契约:`sync-protocol.md`(配对 + 转写 API v1)、`records.md`(记录模型 v1) |
| `docs/requirements.md` | 目标、需求、状态、决策 —— **先读这个** |
| `docs/household-design.md` | 几个人共用一台电脑的设计:成员 / 设备 / 钥匙、每人一份归档、直接问电脑、排队(2026-12-09 定了方向,没做) |
| `docs/tiered-architecture.md`、`docs/decisions.md` | 分层架构设计;ADR 日志(历史记录) |
| `docs/v0.1-design.md` | v0.1 的历史设计,不代表现状 |
| `docs/friend-test-kit/` | 知情同意书、风险清单、安装指南 |
| `docs/dev-setup-linux.md`、`SETUP.md` | 开发环境:Linux / Windows |
| `scripts/` | `dev.sh`(开发入口)、`fetch-sherpa.sh`、`fetch-models.sh`(取 native 库和模型) |

app 的子包:`audio`(录音服务、Opus、VAD 切片)· `stt`(实时转写、重转、云端 STT、翻译、模型下载)·
`companion`(PC 发现 / 配对 / 连接 / TLS)· `query`(LLM 链、问答、导出、设置存储 `ApiKeyStore`)·
`data`(Room 实体、DAO、`AacDatabase`)· `records`(记录库 `RecordStore` + 检索索引)·
`crypto`(加密文件;`HybridTls`:App 发出去的 TLS 握手带抗量子混合密钥交换)· `core`(`Logger`、`AacResult`、限速)· `ui`(Compose 界面)。

## 代码约定

- 包名根 `com.jetzhu.aac`,一个功能一个子包。
- 代码注释用中文。
- 日志用 `Logger` 单例(`core/Logger.kt`),不要直接 `Log.d`。
- 引擎和供应商走接口(`SttProvider`、`LiveTranscriber`、`CloudSttProvider`、`LLMProvider`),新增实现不要绕开。
- 笔记 / 页面 / 链接的写入都走 `RecordStore`,不要直接用 DAO。
- 日志里不写转写和笔记的内容(只写数量、长度、状态)。
- 改写笔记 / 摘要的提示词:`NotePrompts` 里的版本号(`note-1`、`digest-1`)跟着 +1。
- 改表必须写 Migration,并在 `AacDatabaseMigrationTest` 里加上升级路径。
- 改两端契约 = 改 `protocol/`,并在同一次提交里改手机和 PC 两端。
- 同意屏文案涉及数据去向或风险的改动:`CONSENT_VERSION` +1,并同步 `docs/friend-test-kit/` 里的两份文档。
- 版本号两条线:手机 `vX.Y.Z`,PC `companion-vX.Y.Z`。

## 构建和测试

在 Linux 上不需要 Android Studio、不需要手机,就能构建 app 并跑单元测试。环境怎么装见 `docs/dev-setup-linux.md`。
统一入口是 `bash scripts/dev.sh <命令>`:

| 命令 | 做什么 |
|---|---|
| `test` | JVM 单元测试 |
| `build` | 打 debug APK |
| `companion-test` | companion 冒烟测试 |
| `emu start` / `stop` / `status` | Android 模拟器 |
| `device-test` | 同一批测试在模拟器或手机上跑 |
| `check` | 所有不需要设备的检查 |

底层命令(JDK 17 + Android SDK):`bash ./gradlew :app:testDebugUnitTest`、`bash ./gradlew :app:assembleDebug`。
native STT 库和 Whisper 模型不在 git 里,用 `bash scripts/fetch-sherpa.sh libs` 和 `bash scripts/fetch-models.sh` 取。
Windows + Android Studio 的做法见 `SETUP.md`。

## 开工前读什么

1. `docs/requirements.md` —— 第 3 节现状、第 7 节构建顺序、第 8 节决策。
2. `protocol/records.md` —— 要碰笔记、页面、检索时。
3. `docs/household-design.md` —— 要碰 companion 的配对、直连、存储、问答,或者碰头点的上限时。
4. `docs/tiered-architecture.md` 和 `docs/decisions.md` —— 要了解某个设计为什么是现在这样时。
5. 相关代码。文档和代码对不上时,以代码为准,并把文档改对。
