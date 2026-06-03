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
| **省钱** | 📱sherpa | 📱端侧 Qwen | 📱ML Kit | 留 | 价格③ |
| **仅文字** | 📱sherpa | —(NONE) | 默认关 | **丢音频** | 不能录音⑤ |

**关键差异/确认点**:
- **实时引擎走云端**仅「最高质量」(`realtimeSttCloud=true`);其余端侧 sherpa 即时。
- **翻译后端=云端 LLM** 仅「极速 / 最高质量」;「隐私 / 省钱」= ML Kit;「仅文字」默认关。
- **链顺序重排 Gemini 首**仅「最高质量」;其余沿用用户当前链序(默认 Claude 首)—— 即**极速翻译引擎不钉死**(确认)。
- **分析·RAG** 未实现;**问答**恒走云端 LLM 兜底链(`LlmRouter`,不随预设变)。
- 💻 **近端 PC 未就** → 「隐私 / 省钱」高质量重转暂退化为**端侧 Qwen**;PC companion 落地后升级到 💻。
- 「仅文字」= 转写照常(吃内存 PCM),**不编码/不落盘音频**;无音频则无法事后高质量重转。

## 5. PC Companion(近端服务器)— 已定方案

- **形态**:跨平台小 daemon(Python 或 Go)。
- **发现/连接**:LAN 上 **mDNS 发现** + **HTTPS / 局域网直连**;**手机配对一次**。
- **首版 = 最小同步 POC**:手机把加密切片**推**到 PC,PC 做转写后**回写转写段**给手机。
- **后期**:支持 internet 上的 HTTPS 连接(异地也能用自己的 PC)。

## 6. 同步触发 — 已定

- **现阶段**:仅 **Wi-Fi + 充电** 时自动同步(最省心、最省电)。
- **以后**(配好 HTTPS 连接后):提供设置选项 —— 手动触发 / 随时自动。

## 7. 落地顺序(增量)

1. **手机侧**:把「处理」做成可延迟 job + 实时 STT 可关(立刻缓解 24h/发热,纯 app 内,不依赖 PC)。
2. **PC companion**:mDNS + LAN HTTPS + 配对;最小同步 POC(推切片 / 回写转写)。**解锁隐私+准确+省钱三类**。
3. **云层**:已有一半(Claude 问答、计划中 Gemini);补成可选最高质量档。

**预设实现顺序**(2026-06 更新,覆盖全部四档):**最高质量 → 纯本地隐私 → 极速 → 省钱**。
1. **最高质量** — 先做云端天花板档(高质量STT ☁️Gemini-audio + 翻译 ☁️Claude + 问答 ☁️):复用已有 Claude 通路、最快拿到"质量标杆"体验,且不依赖 PC companion。
2. **纯本地隐私** — 再打通端侧闭环(📱sherpa + 💻/📱Qwen + 💻本地 LLM),给隐私优先用户一条不出端的路。
3. **极速** — ☁️ 直出、跳过重转(大半已有,补齐路由即可)。
4. **省钱** — 重活全压 💻 近端(零 token)。

(顺序演进:纯本地隐私+极速+省钱 三档 → 纯本地隐私→最高质量→极速→省钱 → 现版 **最高质量** 提到首位。"仅文字"档随采集层附带,不单列。)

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
- **A 用途预设**:头部单选(纯本地隐私/极速/最高质量/省钱/仅文字/自定义),一键套餐。
- **B 工作流(Advanced)**:按管线阶段分组 —— 采集 / 实时转写(引擎) / **转写语言 zh·en·auto**(新增) / 高质量重转 / 翻译 / 分析·RAG(占位) / 问答。
- **C 系统与凭据**:界面语言 · API Keys(+ 两条兜底链)· 数据。与工作流解耦。

**Profile 机制**:`applyProfile(p)` 把预设行写进现有细粒度 pref(单一真相不变);手动改 B 区任一项 → `CUSTOM`。
**一次调用合并**:高质量STT 与 翻译 同指一个多模态 LLM(目前仅 Gemini)→ 自动 `transcribeAndTranslate` 合并。
**清理**:删僵尸 VAD 灵敏度;补转写语言;`getPrimarySttModel` 收编进实时引擎选择器;新增仅文字(丢音频)。
**分阶段**:① IA 重排+补转写语言+删僵尸(先做)② Profile ③ CloudLiveTranscriber v2 ④ 仅文字+合并收尾。
