# 分层处理架构(Tiered Processing Architecture)

> 状态:设计已定向,分阶段落地中。对应 ADR-013。
> 起因:全本地工作流导致手机发热 + 耗电,设备无法稳定坚持 24h。

## 0. 核心认知:把「采集」和「处理」彻底解耦

手机当前持续跑 sherpa 实时 + 标点(+可选翻译),这是发热耗电的根源。但这些**不必在采集当下做**:

- **采集**(录音):必须在手机、必须常开、但**极轻**(Opus 编码几乎不耗电)。
- **处理**(STT / 翻译 / 分析 / RAG):**可延迟、可搬走** —— 搬到 PC、云,或"手机充电空闲时"。

→ 手机运行时只干:**录音 + 加密落盘 + 维护持久任务队列**(+ 可选「薄实时」给即时反馈)。其余皆为 **job**,丢给"此刻最划算的执行层"。仅把实时 STT 设为可关 / 改事后处理,重度用户的 24h 就稳。

## 1. 工作流 = 阶段 × 执行层

每个阶段的执行层可配:📱手机 / 💻近端 PC / ☁️云。

| 阶段 | 📱 手机 | 💻 PC(近端) | ☁️ 云 |
|---|---|---|---|
| 1 采集 | **永远** | — | — |
| 2 实时 STT(即时反馈) | sherpa(可关) | — | — |
| 3 高质量 STT 重转 | Qwen(慢/热) | 大 Whisper/Qwen(快/准) | Gemini / GPT-audio |
| 4 翻译(可选) | ML Kit(粗) | 本地 LLM | Claude / Gemini(最佳) |
| 5 落盘成文本文件 | ✅ 便携格式 | 同步副本 | — |
| 6 后期分析 → LLM-Wiki / RAG 索引 | ✗(太重) | **主场**(本地 LLM 建索引) | 云 LLM 建索引 |
| 7 问答(检索 + 生成) | — | 本地 LLM | Claude / Gemini |

**原则**:阶段 1、2 在手机;**3–7 全可外包**。手机重活清零 → 不热、能 24h。

> **2026-12-07 更新**(jet 的决定,详见 [`requirements.md`](./requirements.md) 第 5 节):上表第 6、7 行把手机标成"✗ / —",已不成立。
> 手机保留**自己的一份文字记录**(转写、笔记、页面)和**自己的检索索引**;PC 不可达或没有 PC 时,问答就基于手机上这一份。
> 有 PC 时,PC 仍持有完整归档和完整索引,两边不一致时**以 PC 为准**。
> "手机不跑重活"的原则不变:手机上的索引是轻量全文检索,不在手机上跑本地 LLM;笔记的生成交给 PC 或远程 LLM。
> 手机端的记录库和索引已在 2026-12-07 实现(见 [`../protocol/records.md`](../protocol/records.md)),界面尚未使用;PC 端的归档和索引尚未实现。

## 2. 三层拓扑 + 数据契约

- 📱 **手机**:随身、常开、薄。维护队列 + 路由。产出 artifacts。
- 💻 **PC(近端)**:用户自有、完全可控(=隐私)、无功耗限制、能跑大模型(=准确)、不花 token(=便宜)。**隐私/准确/省钱三类用户的解药**,也是 LLM-Wiki / RAG 的家。
- ☁️ **云**:最强最全;花钱、要联网、隐私让渡。
- 三层之间均可直连。

**标准产物(契约,任意层可消费):**
1. 加密 Opus 音频切片(📱→💻 做高质量重转)
2. **转写段(canonical)** — 📱↔💻 双向同步
3. **文本文件(阶段 4)** — 可移植纯文本 / JSONL,解耦关键载体,任意后期工具可读
4. **RAG 索引 / LLM-Wiki** — 住 💻(或云),由文本构建
5. 问答:query →(💻 检索 context)→(💻 本地 LLM 或 ☁️)生成

> **2026-12-07 更新**(详见 [`requirements.md`](./requirements.md) 第 4、5 节):产物 4、5 不再只住 💻。
> 记录分四层(采集 / 转写 / 笔记 / 页面),契约是 [`../protocol/records.md`](../protocol/records.md)。
> 转写、笔记、页面在 📱 和 💻 各存一份,📱 有自己的索引;问答在 PC 可达时用 PC 的完整索引,否则用手机自己的索引
> (STO-1、STO-3、QA-3)。索引和记录都不放云端:处理可以离开设备,存储不离开(P-2、P-3)。
> 上面 📱 一条里的"薄"指的是不跑重活,不再意味着手机不存记录、不建索引。

## 3. 调度引擎:job 队列 + 路由策略

每切片产生 jobs(transcribe / translate / index)。调度器按以下决定丢哪层:

- **用户 preset**(隐私档 → 永不上云)
- **可用性**(PC 在同网吗?有云 key 吗?)
- **资源状态**(充电中?Wi-Fi?温度?)→ 热了停手机端、等同步到 PC
- **预算**(云 token 上限)

**典型流**:白天手机薄采集 + 排队;回家连 Wi-Fi/充电时,自动同步音频+文本到 PC;PC 夜里慢慢做高质量重转 + 翻译 + 建 Wiki。手机全天不发热,质量第二天满血。

## 4. 预设档(已实现:`ApiKeyStore.applyProfile`,2026-06-03 确认)

用户选一个预设一键套用;高级用户再按工作流阶段微调(改任意项→CUSTOM,见 ADR-016)。
下表 = **applyProfile 实际写入的设置**(非纯设计愿景)。

| 预设 | 实时转写 | 高质量重转 | 翻译后端 | 音频 | 满足 |
|---|---|---|---|---|---|
| **纯本地隐私** | 📱sherpa | 📱端侧 Qwen | 📱ML Kit | 留 | 隐私① |
| **极速** | 📱sherpa(即时) | **跳过(NONE)** | ☁️云端 LLM(**不钉死链序**,默认 Claude 首,用户可调) | 留 | 速度② |
| **最高质量** | ☁️**云端实时**(sherpa 断句 scout → Gemini-audio) | ☁️云端(Gemini 首) | ☁️**Gemini**(开翻译时**一次调用**同出译文;LLM 链 Gemini 首) | 留 | 准确④ |
| **最省** | 📱sherpa | 无 PC→**跳过(NONE)**;有 PC→💻**PC_ONLY 重转**(只走近端 PC,**不回退付费云端**) | 📱ML Kit | 留 | 价格③(含省电) |
| **仅文字** | 📱sherpa | —(NONE) | 默认关 | **丢音频** | 不能录音⑤ |

**关键差异/确认点**:
- **实时引擎走云端**仅「最高质量」(`realtimeSttCloud=true`);其余端侧 sherpa 即时。
- **翻译后端=云端 LLM** 仅「极速 / 最高质量」;「隐私 / 最省」= ML Kit;「仅文字」默认关。
- **链顺序重排 Gemini 首**仅「最高质量」;其余沿用用户当前链序(默认 Claude 首)—— 即**极速翻译引擎不钉死**(确认)。
- **分析·RAG** 未实现;**问答**恒走云端 LLM 兜底链(`LlmRouter`,不随预设变)。
- 💻 **近端 PC 未就**:「隐私」高质量重转用**端侧 Qwen**(为质量付电,不出端);「最省」**跳过重转**(电池/算力也是成本)—— 两者由此区分。
  **PC companion 落地后(slice 3,已定 = 新增 `OfflineSttModel.PC_ONLY`)**:两者**配对 PC 后自动切 💻 PC_ONLY 重转**(用户自有机器,零 token + 不耗手机电),**未配对**则各自退化(「最省」→ NONE,「隐私」→ 端侧 Qwen)。
  **PC_ONLY 只走近端 PC,绝不回退付费云端 STT**——否则 PC 掉线会偷偷产生 token 费用(违背「最省」)/ 把音频送出局域网(违背「隐私」)。映射**动态**:配对/取消配对时重新评估,不止"选预设那一刻"(代码当前仍是静态 NONE,见 `applyProfile` TODO,slice 3 补)。
- 「仅文字」= 转写照常(吃内存 PCM),**不编码/不落盘音频**;无音频则无法事后高质量重转。

## 5. PC Companion(近端服务器)— 已定方案 + POC 进行中

> **2026-12-09 补**:一台电脑可以给几个人用(每人一份归档、每台设备一把钥匙、各人直接问电脑)。
> 这一节讲的配对和信任模型到时候要按 [`household-design.md`](./household-design.md) 改;本节下面的内容是现状。

- **形态**:跨平台小 daemon(**Python**,见 ADR-014)。
- **发现/连接**:LAN 上 **mDNS 发现** + **HTTPS / 局域网直连**;**手机配对一次**。
- **首版 = 最小同步 POC**:手机把加密切片**推**到 PC,PC 做转写后**回写转写段**给手机。
- **后期**:支持 internet 上的 HTTPS 连接(异地也能用自己的 PC)。

**关键设计**:companion 转写端点**镜像手机端 `CloudSttProvider` 接口**(`transcribe` / `transcribeAndTranslate`)
→ 手机端只加一个 `PcCompanionSttProvider`,复用整条 `CloudSttRouter` / 离线重转管线。
companion 本质 = **住在局域网里的云端 STT provider**。协议 v1 见 [`../protocol/sync-protocol.md`](../protocol/sync-protocol.md)。

**POC slice 进度**(对应 ADR-018):
- **slice 1 ✅**:协议 v1 + Python daemon(`companion/`):HTTP(`/health` `/v1/pair` `/v1/transcribe` `/v1/transcribe-translate`)
  + mDNS 广播(`_aac-sync._tcp.`)+ 一次性 PIN 配对 + bearer token + 可插拔引擎(stub / faster-whisper)。冒烟 12/12 通过,真服务启动+mDNS 验证 OK。
- **slice 2 ✅**:手机端 `PcCompanionSttProvider`(镜像 `CloudSttProvider`)+ `CompanionDiscovery`(NSD mDNS)
  + `CompanionClient`(配对/探活)+ 配对对话框(发现列表/手动输入/PIN)。`CloudSttRouter` 在云端链前**优先试 PC**(无速率限制)。
  真机联调通过:Pixel 6a 发现 Jet-PC → PIN 配对 → 探活 `在线·stub` → **转写** WAV 经 `CloudSttRouter`「companion 命中」往返 92ms
  (debug action `test_companion` 合成 WAV → daemon 收 64044B/2000ms)。(明文 HTTP + `usesCleartextTraffic`,TLS 是 slice 4。)
- **slice 3 ✅**(全 5 小步完成,见 §5.1):
  - **3a ✅ 实例 ID 基座**:daemon 持久 UUID(`data/instance.json`)→ mDNS TXT `id=` + `/health`/`/v1/pair`;手机存 `id`;发现列表**列全部 + 按 id 高亮置顶标「已配对」**+ 显示 `#id6` 短码;配对状态下加「搜索/配对其他 PC」入口。真机 Pixel 6a 验证通过(配前不亮、配后亮)。
  - **3b ✅ 按 id 校验 + 重解析**:`CompanionConnector` 连接前 `/health` 校验服务器 `id`==配对存下的 id(短期缓存避免每段往返);不可达/id 不符→`CompanionDiscovery.resolveById` 按 id 重新 mDNS 解析当前 host:port 写回;`CloudSttRouter` companion 路径失败则作废缓存+重解析重试一次。旧配对(无 id)自愈采纳。真机验证:`:8765↔:9999` 双向漂移均「不可达→按 id 重解析→更新」,放行防火墙后转写往返 77ms 命中。**部署注意**:companion 端口需放行入站防火墙(daemon 启动日志已提示命令;Windows 安装包应装机时自动加)。
  - **3c ✅ `OfflineSttModel.PC_ONLY`**:新增枚举档(只走 companion、`CloudSttRouter.transcribeCompanionOnly` 绝不回退付费云端;`QwenReprocessor` PC_ONLY 档,PC 不在则跳过)。`applyProfile`/`reapplyOfflineForProfile` companion-aware:最省/隐私 **配对后自动切 PC_ONLY、取消配对/停用退回 NONE/端侧 Qwen**(动态,pair/unpair/启停 即时重评估)。设置离线档增「近端 PC」单选(未配对置灰)。真机验证:套最省→自动选 PC_ONLY;触发重转「后端=pc-only」,20 段真实音频(最大 3.4MB/108s)经 companion 命中回写 ✨,全程零云端。
  - **3d-i ✅ PIN 加固**(daemon):配对窗口(默认关;首启无设备自动开 5min / `--pair` 强制开;到点自动关)+ 每次开窗轮换 PIN + 暴力锁定(连错 5 次→429+60s 指数退避,每次 0.3s 延时)+ 窗口关→403 `pairing_closed` + 启动日志/手机对话框显示 id 短码核对。冒烟 17/17(含锁定/关窗);真机 daemon 已有设备时启动即「🔒 窗口已关」。
  - **3d-ii ✅ 重转触发时机(用户可控)**:不再硬编码"仅 Wi-Fi+充电",改为正交设置 `RepassTrigger {ASAP 尽快 / WIFI_CHARGING 省电 / MANUAL 手动}`(与"引擎"独立)+「立即重转」按钮。`RecordingService` 30s ticker + 屏亮 + 插电广播 → `maybeRunRepass`(按时机门控:MANUAL 不自动、WIFI_CHARGING 需充电+不计费 Wi-Fi、ASAP 联网即跑)→ `QwenReprocessor.drain`(每轮重读时机,切手动/掉条件即停;引擎可达性自跳过)。`applyProfile` 默认:最省/最高质量→尽快,隐私→省电。真机:套最省→自动选尽快;ASAP 下 ticker **自动**把实时段(真实音频 ~0.5MB/17s)逐段送 companion「命中」回写 ✨,**不等充电**;切手动即停。
- **slice 4 ✅ TLS(自签 + 指纹 pin)**:daemon 持久自签证书(`data/cert.pem`,指纹稳)+ uvicorn HTTPS;`/health`/`/v1/pair` 回带 `cert_fp`。手机 `CompanionTls`:配对 TOFU(trust-all 抓握手指纹,空则退回 body `cert_fp`)+ 之后所有调用按指纹 pin(`X509TrustManager`,自签 IP 不校验主机名)。**移除 `usesCleartextTraffic`**(代码内已无 `http://`)→ 彻底关掉明文窗口。按 §5.2 分层信任落地(`LAN_SELFSIGNED` 档),为异地端点留 seam。真机:HTTPS 配对抓指纹 `50bbb0d6…`→ pinned 转写 95ms 命中;空/错指纹被拒(MITM 防护生效)。
- **companion 功能(slice 1–4)全部完成。**

### 5.1 多服务器同网防串台(实例 ID 绑定)— 已定,slice 3 实现

**场景**:单位 Wi-Fi 上你和同事各跑各的 companion。必须保证**你的 App 只连你配对过的那台**,音频绝不发到同事的 PC(反之亦然)。

**已有两道天然隔离(slice 2 就有)**:
- **配对门槛 = PIN**:只能配上你知道 PIN 的那台(PIN 在该服务器启动日志);同事没你的 PIN,配不上你的。
- **调用门槛 = token**:配对换的 bearer token 只存在签发它的那台 `paired.json` 里;请求打到别人服务器 → 不认 token → 401。**fail-safe:连错只失败,不静默串。**

**残留风险**:① 配对当下在发现列表里选错(PIN 兜底,选错配不成);② **IP 漂移/复用**——存的是配对当时的固定 IP,DHCP 重分配后该 IP 可能落到别的机器(甚至同事的);明文 HTTP 下音频 body 是**先发出去、再被 401 拒**,过了一遍别人机器。

**方案 A(slice 3)— 持久实例 ID,把连接跟 IP 解耦**:
- daemon 首次启动生成 **UUID** 存 `data/`(进程重启/IP 变都不变),写进 mDNS TXT `id=`。
- 配对时手机除 token 外**存下该 `id`**。
- 连接前/重连时**校验 `id` 一致**;不一致或 IP 不可达 → **按 `id` 重新 mDNS 解析**找回"我那台"的当前 IP。→ IP 漂移与"连到别人机器"一并解决,**只认身份不认 IP**。

**方案 B(slice 4)— TLS + 证书指纹 pin**:配对时回带服务器自签证书指纹,手机 pin;之后**TLS 握手阶段**即比对,错服务器握手就被拒,**音频在出手机前被拦**,关掉明文"先发后拒"窗口。

**发现列表 UX(已定)**:**永远列出全部**扫到的 companion,**绝不按 id 过滤**(换机器/加新机都看得到)——**信任靠 PIN + ID 兜底**(slice 4 起再加证书指纹),不靠"藏起别人那台"。已配对的那台仅做**高亮 + 置顶 + 标「已配对」当便利提示**(按 `id` 识别,非名字/IP),不影响"看到全部"。

**方案 C — PIN 加固(已定,主体 slice 3;证书指纹核对随 slice 4)**:
- **配对窗口**:默认**关闭**;**首启自动开窗 5 分钟**(尤其 `paired.json` 为空=还没配过任何设备时),到点自动关;之后要再配用 **`--pair` 重开**。窗口内可配多台,窗口外 `/v1/pair` 一律拒(不论 PIN 对错)。
- **PIN 轮换**:每次开窗**现生成新随机 6 位 PIN**(不复用旧的)并显示。
- **暴力防护**:连续失败 **5 次 → 锁定冷却 60s 起 + 指数退避**;每次尝试加小固定延迟。全局计数(配对稀有,不按 IP,避免换源绕开)。
- **身份核对(UI)**:开窗时 PC 端显眼打印 PIN + 服务器名 + **实例 ID 短码**(slice 3 的 `id` 前 6 位);手机配对框显示服务器名 + id 短码,两边短码一核对即确认配对的是自己那台(slice 4 起再加证书指纹)。

### 5.2 分层信任模型(slice 4 ✅ 已实现 `LAN_SELFSIGNED`;异地 HTTPS 端点不冲突)

**三层正交,别混为一谈**:
1. **可达(reach)**:怎么连到 —— 局域网 mDNS+IP(现在);异地 = 用户配的远程 URL / 隧道(后期)。
2. **传输安全(transport)**:这一跳的加密 + 防 MITM —— 自签+pin(局域网);真 CA 证书(公网端点);或隧道自带加密(WireGuard/Tailscale)。
3. **身份+鉴权(identity/auth)**:是不是我那台 + 准不准 —— **实例 id(3a)+ bearer token**,**与传输无关**,LAN/远程/隧道一致。

**slice 4 只动第 2 层的局域网档**;异地端点是第 1 层 + 它自己的第 2 层;第 3 层恒为粘合剂。三者叠加、不冲突。

**关键规则(避免把自己焊死)**:信任要**按端点/连接模式**存,**不是**全局"永远只信这一个指纹"。每台 companion 存一个 `connTrust` 模式:
- `LAN_SELFSIGNED`(slice 4 实现):pin 配对时抓到的证书 SHA-256 指纹(局域网 IP 无公共 CA)。
- `REMOTE_CA`(后期):公网域名/DDNS 上真 CA 证书 → 标准校验。
- `TUNNEL`(后期):隧道已加密,HTTP 可明文走隧道(同"信任链路"),token+id 仍鉴权。
→ 这是 3b "认身份不认地址"的自然延伸:一个身份(id)可经**多个端点**到达,各带自己的传输/信任;手机优先 LAN(mDNS),离网时回退到配置的远程端点。

**首次配对 = TOFU**:配对时手机用 trust-all(仍 HTTPS 加密)连 daemon,**PIN 通过(带外人工验证)**后抓取实际证书指纹存下 pin;此后所有调用按 pin 校验 → 挡 MITM。PIN + id 短码就是"你 pin 的是对的那台"的带外保证。

**与已建部分的衔接**:pin 绑 **id**(非 IP)→ 3b 的 IP 漂移重解析仍生效(同证书、新 IP、pin 仍匹配);自签证书**持久化**(`data/` 存,像 `instance.json`,指纹跨重启/IP 稳定),CN/SAN 内嵌 id。

### 5.3 近端 PC 高质量重转引擎 + RAG 输入质量(已定,对应 ADR-019)

companion 重转引擎当前仅 **stub**,需选真引擎。但下游是 **KB/RAG + LLM 问答** → **裸 WER 不是北极星**:
**实体/专名/数字 + 说话人 + 标点** 对检索质量影响更大(LLM 容忍虚词错,实体错毒化检索)。场景:中英 + **zh↔en 句内混说**、长时多说话人。

**引擎候选(自托管,按机器档)**:

| 档 | zh/zh-en 默认 | 英文(可选,仅实测有差距才加) | diarization |
|---|---|---|---|
| **GPU PC** | **FireRedASR2-LLM**(自带 punct/LID/VAD)/ Qwen3-ASR-1.7B | Canary-Qwen-2.5B | Sortformer v2 |
| **CPU PC** | **FireRedASR2-AED(1.1B)/ Qwen3-ASR-0.6B** + faster-whisper int8 兜底 | Parakeet-TDT-0.6B | pyannote 3.1 |

- **起步默认 = Qwen3-ASR**(已集成,低摩擦);**FireRedASR2 作挑战者,先在自有 zh-en 数据 benchmark 再定最终默认**(用户定)。
- **不做 per-language 硬路由**(句内混说会切错)→ 用单个 bilingual code-switch-native 模型。
- **不做 ROVER ensemble** → "max" 档改 **post-ASR LLM GER**(N-best+hotwords→标点+实体订正+顺滑;复用已有 LLM,NE WER 实测可降 ~30%)。

**RAG 输入三大杠杆(比裸 WER 更关键)**:
1. **context biasing / hotwords** —— 注入用户人名/项目/术语(从联系人 + KB 收割);最高 ROI,top LLM-ASR 均支持热词。
2. **diarization(谁说的)** —— pyannote 3.1(CPU)/ Sortformer v2(GPU);说话人标签进 RAG 元数据(支持"Alice 说了啥")。
3. **GER LLM 清洗** —— 见上;"max"质量档。

**引擎选择 PC 侧自管**(PC 才知道自己 CPU/GPU/模型);手机只传 audio + `lang` 提示 + `quality` 提示(由 `RepassTrigger` 派生:尽快→fast,省电/overnight→accurate)。capability detect:GPU→LLM 引擎+Sortformer+overnight GER;CPU→AED/0.6B+pyannote。

**分阶段**:**P1** 引擎(benchmark Qwen3-ASR vs FireRedASR2 定默认)+ hotword 注入;**P2** diarization + 说话人元数据;**P3** opt-in GER pass(丢弃 ROVER)。
⚠️ 专家评审的具体 SOTA(FireRedASR2 版本/许可/数值)来自早-2026 web,**实现时须自有数据复核**;策略稳健。

## 6. 同步触发 — 已定(2026-12-07 更新:改为用户可控)

- ~~**现阶段**:仅 **Wi-Fi + 充电** 时自动同步(最省心、最省电)。~~
- ~~**以后**(配好 HTTPS 连接后):提供设置选项 —— 手动触发 / 随时自动。~~
- **现在(slice 3d-ii 起,取代上面两条)**:触发时机由用户定。设置项 `RepassTrigger` 三选一 ——
  **尽快**(`ASAP`,联网即跑)/ **Wi-Fi + 充电**(`WIFI_CHARGING`,省电)/ **手动**(`MANUAL`),另有「立即重转」按钮。
  未设置时默认 Wi-Fi + 充电;套用预设时由预设改写(最省 / 最高质量 → 尽快,其余 → Wi-Fi + 充电)。
  它控制的是高质量重转何时跑(不论引擎是端侧 Qwen、云端还是近端 PC);手机与 PC 之间目前只传这一种数据(音频去、文字回)。
- **以后**:记录的双向同步尚未实现;[`requirements.md`](./requirements.md) 的 STO-4 提议它沿用同一个触发设置。

## 7. 落地顺序(增量)

1. **手机侧**:把「处理」做成可延迟 job + 实时 STT 可关(立刻缓解 24h/发热,纯 app 内,不依赖 PC)。
2. **PC companion**:mDNS + LAN HTTPS + 配对;最小同步 POC(推切片 / 回写转写)。**解锁隐私+准确+省钱三类**。
3. **云层**:已有一半(Claude 问答、计划中 Gemini);补成可选最高质量档。

**预设实现顺序**(2026-06 更新,覆盖全部四档):**最高质量 → 纯本地隐私 → 极速 → 最省**。
1. **最高质量** — 先做云端天花板档(高质量STT ☁️Gemini-audio + 翻译 ☁️Claude + 问答 ☁️):复用已有 Claude 通路、最快拿到"质量标杆"体验,且不依赖 PC companion。
2. **纯本地隐私** — 再打通端侧闭环(📱sherpa + 💻/📱Qwen + 💻本地 LLM),给隐私优先用户一条不出端的路。
3. **极速** — ☁️ 直出、跳过重转(大半已有,补齐路由即可)。
4. **最省** — 重活全压 💻 近端(零 token);PC 未就则跳过重转(省电)。

(顺序演进:纯本地隐私+极速+最省 三档 → 纯本地隐私→最高质量→极速→最省 → 现版 **最高质量** 提到首位。"仅文字"档随采集层附带,不单列。注:「省钱」已改名「最省」。)

## 8. 与现有实现的衔接

- 现有 sherpa 实时(阶段 2)、Qwen 离线重转(阶段 3 的📱档)、ML Kit/Claude/Gemini 翻译(阶段 4 多档)、Claude 全量问答(阶段 7 的☁️档)都已是本架构的某个格子;本设计是把它们统一进「阶段 × 执行层 + 调度 + 预设」框架,并新增 💻 近端层。
- 阶段 8 之 RAG/LLM-Wiki 取代当前「全量 context 喂 Claude」(ADR-008),解决长期 context 膨胀。

## 9. 最高质量预设 — 云端实时 + 屏幕感知分级(需求,对应 ADR-015)

**目标**:高质量场景下,用户关闭端侧实时转写,改用**云端**完成转写(+翻译);用户看着屏幕时给近实时支持,熄屏后转为延后批处理省钱省电。

**需求**:
- **R1 云端转写可替代本地实时**:`最高质量`预设允许关闭端侧 sherpa 实时,改由云端 STT 出文。不再受端侧 RTF/发热限制。
- **R2 一次调用完成 STT+翻译(尽量)**:若开启翻译,优先用**多模态 LLM(Gemini-audio)单次调用**同时产出原文+译文,省一次往返/一份延迟/一份费用。
  - ⚠️ **专用 ASR(Qwen3-ASR-Flash,无论 DashScope 还是 OpenRouter)只转写、不翻译**,做不到一次出译文 → 若链路命中 Qwen3-ASR 且需翻译,须再走一次文本翻译([LlmRouter])。"一次调用"只在 Gemini-audio 这类多模态 LLM 档成立。
- **R3 屏幕感知分级调度**:
  - **屏幕亮 + 最高质量**:音频按 VAD/句切成小块(数秒),逐块调云端**近实时**转写(+翻译),用户阅读区即时刷新。
  - **熄屏 > 1 分钟**:停止实时云端调用,转入**延后批处理**(空闲/充电时整段重转,即现有重转 pipeline),省调用/省电/省钱。
  - 阈值(1 分钟)可配;来电/暂停沿用既有 PAUSE 逻辑。

**现状支持矩阵(截至 slice 3)**:
| 能力 | 现状 |
|---|---|
| 云端 STT 引擎 + 兜底链 | ✅ 已建(`CloudSttRouter`:Gemini-audio / DashScope-Qwen3-ASR) |
| 云端翻译 + 兜底链 | ✅ 已建(`LlmRouter`) |
| 云端 STT 离线批量重转 | ✅ 已建(`OfflineSttModel=CLOUD`) |
| R1 云端替代本地**实时** | ✅ 已建(`CloudLiveTranscriber`;设置「实时转写用云端」,无 key 自动回退 sherpa) |
| R2 一次调用 STT+翻译 | ✅ 已建(`GeminiAudioProvider.transcribeAndTranslate` 出 `{original,translated}`,经 `TranslationManager.seedTranslation` 注入显示缓存;DashScope 不支持→默认只转写) |
| R3 屏幕感知分级(亮→实时/灭>1min→延后) | ✅ 已建(`ScreenStateMonitor` + `RecordingService` SCREEN_ON/OFF 广播;熄屏>1min 发 needsQwen 空占位,屏亮补跑 `QwenReprocessor.runOnce(forceCloud)`) |

**已实现(slice 3,提交 fb9b818)**:
1. **云端实时转写路径**:`CloudLiveTranscriber`(实现 `LiveTranscriber`)用 `VadSegmenter` 切 utterance → `CloudSttRouter` 近实时;内部 worker 协程跑网络,`feed` 只做 VAD 不阻塞录音主路。
2. **一次调用 STT+翻译**:`GeminiAudioProvider.transcribeAndTranslate` JSON 输出 `{original,translated}`;命中 DashScope(只转写)则 translated=null,显示层再走文本翻译。
3. **屏幕感知调度器**:`ScreenStateMonitor`(亮/灭+宽限);熄屏>1min 的 utterance 发空占位段(`needsQwen`),屏亮触发云端批量补全。

**仍待优化(backlog)**:实时云端目前逐 utterance 一次调用(延迟 ~1–2s);云端批量重转的**自动触发**(空闲/充电)仍是 #57;熄屏延后占位依赖屏亮/停止补跑,长期熄屏期间不补。

**R1 细化 — CloudLiveTranscriber v2(标点句界切块,ADR-016 阶段③)✅ 已实现(`14b0ad3`)**:
v1 用 `VadSegmenter` 纯静音切块,会切出极短碎片 → 云端 LLM 缺上下文易错。
v2 改为 **sherpa 当 scout**:sherpa StreamSession 产出标点句界分段 + 时间戳 → `PcmTimeBuffer`(ms→样本,120s 环形)
据**句子**时间窗 ±400ms 重叠切音频,不足 4s 向后合并(`MIN_CHUNK_MS`)→ 云端 LLM 拿到**句子对齐、长度受控、带上下文**的段;
sherpa 文本同时作**即时灰色 interim**。无 sherpa 退回 VAD(v1)。
即"最高质量"下 sherpa 不是关闭,而是降级为 **aligner/scout**。端到端待真 key 联调。

## 10. 设置页信息架构 + 用途预设(Profile)体系(ADR-016)

把 §4 的 5 类预设落成 UI。设置页三区:
- **A 用途预设**:头部单选(纯本地隐私/极速/最高质量/最省/仅文字/自定义),一键套餐。
- **B 工作流(Advanced)**:按管线阶段分组 —— 采集 / 实时转写(引擎) / **转写语言 zh·en·auto**(新增) / 高质量重转 / 翻译 / 分析·RAG(占位) / 问答。
- **C 系统与凭据**:界面语言 · API Keys(+ 两条兜底链)· 数据。与工作流解耦。

**Profile 机制**:`applyProfile(p)` 把预设行写进现有细粒度 pref(单一真相不变);手动改 B 区任一项 → `CUSTOM`。
**一次调用合并**:高质量STT 与 翻译 同指一个多模态 LLM(目前仅 Gemini)→ 自动 `transcribeAndTranslate` 合并。
**清理**:删僵尸 VAD 灵敏度;补转写语言;`getPrimarySttModel` 收编进实时引擎选择器;新增仅文字(丢音频)。
**分阶段**:① IA 重排+补转写语言+删僵尸(先做)② Profile ③ CloudLiveTranscriber v2 ④ 仅文字+合并收尾。
