# 决策日志(ADR-style)

## ADR-001:选 Kotlin + Compose
- **日期**:2026-05-17
- **决策**:用 Kotlin 而非 Java,UI 用 Jetpack Compose 而非 XML
- **理由**:现代 Android 标准;AI 辅助生成代码时 Kotlin/Compose 表达力更强
- **替代方案**:React Native(被否,性能 + 后台服务复杂度高)

## ADR-002:录音用 MediaRecorder + Opus  ⚠️ 已被 ADR-006 取代
- **日期**:2026-05-17
- **决策**:直接用系统 MediaRecorder API + Opus 编码
- **理由**:省电、原生支持、压缩率好(~64kbps 即可)
- **替代方案**:AudioRecord + 自己编码(更灵活但工作量大 3 倍)
- **后续**:见 ADR-006 — 为拿到 raw PCM 喂 VAD,最终切到 AudioRecord 自编码方案。

## ADR-003:STT 用端侧 Whisper.cpp
- **日期**:2026-05-17
- **决策**:端侧 Whisper.cpp 作为 v0.1 主路径
- **理由**:用户(jet)明确要求隐私一致性;Huawei Nova 9 没 GMS 也能跑
- **代价**:JNI 集成耗时 1-2 周;模型文件占空间(~140MB)
- **抽象层**:通过 `SttProvider` 接口预留,方便切换

## ADR-004:查询用 Claude API
- **日期**:2026-05-17
- **决策**:用 Anthropic API(Claude)做问答
- **理由**:jet 已有账号;ZDR 默认行为;中英文都好
- **未来**:通过 `LLMProvider` 接口(v0.2 引入)可切换

## ADR-005:单 Activity + Foreground Service
- **日期**:2026-05-17
- **决策**:标准 Android 架构
- **理由**:v0.1 范围简单,过度架构(DI/Clean Architecture/MVI)反而拖慢
- **复杂度上限**:当代码量超过 5000 行时重新评估
- **2026-05-30 复盘**:代码量已 ~7100 行,触发了这条 trigger。结论:object 单例 +
  FGS 结构仍合适,**不上 DI**;真正的债是 STT 调度层耦合,已由 ADR-009 处理。

## ADR-006:录音改 AudioRecord + 自编码 Opus + VAD-driven 切片(取代 ADR-002)
- **日期**:2026-05-19(commit `0cb5fb1` "H 方案")
- **决策**:弃用 MediaRecorder,改 `AudioRecorderEngine`(AudioRecord 出 raw PCM)
  → 一路 `OpusEncoder` 编码落盘,一路 `VadFrameChecker` 决策切片
- **理由**:MediaRecorder 只给编码后文件,拿不到 PCM。端侧 STT 要 PCM 喂 VAD /
  Whisper,且切片边界要落在自然停顿处(避免切断句子触发 Whisper 幻觉)。
- **切片策略**:软目标时长到了后等 VAD 静音 ≥ 2s 才切;最多多录 30s 强切。
- **代价**:自己管 AudioRecord 生命周期 + Opus 编解码 + 优雅停止(NonCancellable 收尾)。

## ADR-007:双模型 STT — Whisper 主(实时)+ Qwen 离线重转
- **日期**:2026-05-19(Qwen 集成)
- **决策**:Whisper base-q5_1 做实时主转写;Qwen3-ASR-0.6B 在设备空闲 + 充电时
  静默重转,把高质量文本写回 `qwenText`,UI / 查询优先用它。
- **理由**:Qwen 质量碾压 Whisper(中文 WER ~30%→~0%)但长会议 RTF 1.55 跟不上录音
  (热限频);Whisper RTF 稳但错字多。两者互补。
- **设备选主**:首启动按 SOC 白名单推荐主模型(`DeviceCapability`),Settings 里
  可跑 JIT benchmark 精确确认。详见 [[device-capability-auto-select]] 记忆。
- **现状**:Qwen 重转 pipeline MVP 完成,但**仅手动 / adb 触发**;自动触发 +
  thermal-aware 调度是 v0.3 #57。

## ADR-008:查询用全量 context,不做 FTS5 / 向量 RAG
- **日期**:2026-05-(Step 4)
- **决策**:`QueryEngine` 把时间窗内所有转写段直接拼进 system prompt 喂 Claude,
  不建 FTS5 索引、不做 embedding。
- **理由**:Claude 有 200K context,日常 24h 转写 ~50K tokens 内,够用。提前上
  检索是过早优化。
- **退出条件**:当某时间窗转写量逼近 context 上限再上 FTS5 / 向量(backlog)。

## ADR-009:STT 语言路由抽到 LanguageRouter
- **日期**:2026-05-30
- **决策**:把 "一个 batch 用什么语言转" 的逻辑从 `TranscriptionScheduler` 抽到
  独立的 `LanguageRouter`;按 provider 能力(`handlesAutoLanguage` /
  `detectLanguage`)分派,不再 `p !is WhisperCppProvider` 认具体类。
- **理由**:Scheduler 之前 435 行,把解密 / 解码 / VAD / 4 分支语言决策 / 双跑 /
  落盘全揽了,且对具体 provider 类型硬编码,破坏 SttProvider 抽象。
- **附带**:删 SttProvider 里没人用的 `transcribeFile` / `transcribeStream`;
  汉字占比工具提到共享的 `LangText`;修了 `RecordingService.completedSlices` 的并发
  自增竞态(改 AtomicInteger)。

## ADR-013:分层处理架构(手机薄采集 + 近端 PC + 云)
- **日期**:2026-06-01
- **背景**:全本地工作流导致手机发热 + 耗电,无法稳定坚持 24h。
- **决策**:把工作流拆成阶段(采集→实时STT→高质量STT→翻译→落盘文本→分析/RAG→问答),
  每阶段的执行层可配 📱手机 / 💻近端PC / ☁️云;核心是**采集与处理解耦**——手机只做
  薄采集 + 队列,重活外包。用**预设档**(纯本地隐私 / 极速 / 最高质量 / 最省 / 仅文字)
  映射到各阶段的执行层,满足隐私/速度/价格/准确/无音频五类用户。完整设计见
  [`docs/tiered-architecture.md`](./tiered-architecture.md)。
- **已定子决策**:
  - PC companion = 跨平台小 daemon(Python/Go)+ mDNS LAN 发现 + HTTPS/局域网直连 +
    手机配对一次;首版做最小同步 POC(手机推切片 → PC 回写转写),后期支持 internet HTTPS。
  - 同步触发:现阶段仅 Wi-Fi+充电自动;配好 HTTPS 后再加手动/随时自动选项。
  - 预设实现顺序(2026-06 更新,覆盖全部四档):最高质量 → 纯本地隐私 → 极速 → 最省
    (把「最高质量」提到首位:复用已有 Claude 通路、最快拿到质量标杆且不依赖 PC;
    再端侧隐私闭环,最后极速/最省中间档)。
- **取代/演进**:阶段 6 的 RAG/LLM-Wiki 将取代 ADR-008 的「全量 context 喂 Claude」,
  解决长期 context 膨胀。现有 sherpa/Qwen/MLKit/Claude/Gemini 各落到本架构的某个格子。

## ADR-014:Monorepo 布局(方案 A)+ companion 用 Python
- **日期**:2026-06-01
- **背景**:原仓只为手机 app 设计,没考虑 PC companion 的代码位置(ADR-013 引入近端层)。
- **决策**:本仓改为 **monorepo**;**方案 A** —— Android 工程留在根**不动**,根目录旁加
  `companion/`(PC 近端,**Python**)+ `protocol/`(语言中立同步契约,两端单一真相源)。
  Gradle 忽略这两个目录,Android 构建零影响。约定细节见
  [`docs/repo-structure.md`](./repo-structure.md)。
- **理由**:同步协议在两端协同演进 → monorepo 单一真相源 + 原子提交,避免两仓飘移;
  单人开发不需要分仓权限;`docs/` 已共享。模型二进制继续独立托管在 `jetzhu/aac-models`。
- **版本**:两条独立 tag 线 —— 手机 `vX.Y.Z`,PC `companion-vX.Y.Z`。
- **否决 B**:把 Android 挪进 `android/` 求对称 —— 正在出版本期间搬带 NDK/CMake 的工程 churn 不值。
- **现状**:companion/、protocol/ 先放占位骨架(README + .gitignore)钉死决策;实体待 POC 开工。

## ADR-015:最高质量预设 — 云端 LLM/STT 兜底链 + 云端实时 + 屏幕感知分级
- **日期**:2026-06-01
- **背景**:最高质量场景下用户要关本地实时转写、全用云端转写+翻译;看屏时要即时,熄屏后可延后。
- **已实现(slice 1+2)**:
  - **文本 LLM 兜底链** `query/LlmRouter`(Claude / Gemini / OpenRouter),供翻译 + 问答;顺序/开关/key 可配。
  - **音频 STT 兜底链** `stt/CloudSttRouter`(Gemini-audio / DashScope-Qwen3-ASR);目前仅接入**离线批量重转**槽(`OfflineSttModel=CLOUD`)。
- **Qwen3-ASR 走 DashScope 直连 vs OpenRouter**:
  - **选 DashScope 直连**为主——拿到 Qwen3-ASR 原生 `asr_options`(语言/ITN/热词偏置),无中间商加价/加跳,价更低。
  - OpenRouter 现也上了 `qwen/qwen3-asr-flash`,优点是与文本侧同一把 key/账单、接入更省;但它是 chat 接口、ASR 专属选项暴露有限、有加价。**留作可选交付方式**,不作默认。
- **一次调用完成 STT+翻译**:**只多模态 LLM(Gemini-audio)成立**——prompt 同时出原文+译文。**专用 ASR(Qwen3-ASR,任何交付方式)只转写**,需翻译则再走一次 [LlmRouter] 文本翻译。
- **已实现(slice 3,提交 fb9b818;详见 [`tiered-architecture.md`](./tiered-architecture.md) §9)**:
  - R1 ✅ `CloudLiveTranscriber` 云端实时(设置「实时转写用云端」,无 key 回退 sherpa)。
  - R2 ✅ `GeminiAudioProvider.transcribeAndTranslate` 单次出 `{原文,译文}`,经 `TranslationManager.seedTranslation` 注入显示缓存。
  - R3 ✅ `ScreenStateMonitor` + SCREEN_ON/OFF 广播:熄屏>1min 发 needsQwen 空占位,屏亮补跑 `QwenReprocessor.runOnce(forceCloud)`。
- **待办**:OpenRouter 选模型 UI(让其指 Qwen 等 slug);云端批量重转自动触发(#57);实时云端逐 utterance 调用的延迟/批量优化。

## ADR-016:设置页三区 IA + 用途预设(Profile)体系 + 设置清理
- **日期**:2026-06-03
- **背景**:设置页已膨胀成 ~16 段平铺流水账,凭据与工作流混杂;缺转写语言选项;有僵尸设置;
  且 ADR-013 的 5 类预设一直只在文档里,没有"一键套用"的 UI 落地。
- **决策**:
  - **三区 IA**:
    - **A 用途预设(Profile)**:头部单选 纯本地隐私/极速/最高质量/最省/仅文字/自定义,一键套餐(枚举内部名仍 CHEAP)。
    - **B 工作流(Advanced)**:按管线阶段分组 —— 1采集 / 2实时转写(引擎) / 3转写语言 / 4高质量重转 / 5翻译 / 6分析·RAG(占位) / 7问答。Profile 设它,用户可手动覆盖。
    - **C 系统与凭据**:界面语言 · API Keys(Claude/Gemini/OpenRouter+model/DashScope + 测试 + 两条兜底链)· 数据(导出/清除)。与工作流解耦。
  - **Profile 数据模型**:`enum Profile{PRIVACY,FAST,QUALITY,CHEAP,TEXT_ONLY,CUSTOM}` + `selected_profile`;
    `applyProfile(p)` 把预设行写进**现有细粒度 pref**(单一真相不变,Profile 只是上层便利层);
    用户手动改 B 区任一工作流项 → `selected_profile=CUSTOM`(避免静默吞掉用户选择)。
  - **预设落地**:照 ADR-013/tiered §4 的表;💻 近端 PC 未就的格子暂退化到端侧(Qwen)/云,UI 诚实标注,PC companion 落地后升级。
  - **清理**:删僵尸 `VAD 灵敏度`(getVadSilenceMs 无 live 消费者,本是喂已退役 Whisper Scheduler);
    新增**转写语言 zh/en/auto**(接 Google SODA locale + 云端 STT 语言提示;sherpa 双语自动忽略);
    `TranscriptionLanguage` 去 whisperHint 语义;`getPrimarySttModel` 收编进"实时引擎"单一选择器;
    更新 `set_intro` 多家凭据文案;新增**仅文字(丢音频)**采集开关。
  - **一次调用合并规则**:当 `高质量STT` 与 `翻译引擎` 同指一个**多模态 LLM**(目前仅 Gemini)→ 自动合并为一次调用(`transcribeAndTranslate`)并提示;否则分两步。
- **分阶段**:① IA 重排 + 凭据分区 + 删僵尸 + 补转写语言(低风险,先做)→ ② Profile 体系 →
  ③ CloudLiveTranscriber v2(标点句界切块,见 §9 细化)→ ④ 仅文字 + 合并规则收尾。
- **进度**:① ✅(v0.4.1:1a `a1bac5d` + 1b `a61b658`)。② ✅(`4bea86b`:Profile 枚举 + applyProfile +
  区 A 选择器 + 手动改→CUSTOM;预设映射到现有旋钮,PC 未就退化端侧)。③ ✅(`14b0ad3`:CloudLiveTranscriber
  v2,sherpa scout 句界切块 + PcmTimeBuffer + 4s 最小批量 + 即时 interim;无 sherpa 退回 VAD)。
  ④ ✅(`431449a`:仅文字 keepAudio=false 不落盘音频[装机实证无 .enc];一次调用合并规则
  TranslationManager.oneCallTarget 仅后端=云端 LLM 才请求 STT 出译文)。**ADR-016 全部完成。**
- **取代**:`set_vad` 设置删除;§4 预设表自此有 UI 载体(Profile)。

## ADR-017:速率限制感知 — 批量/缓冲 + 每供应商限速器 + 自适应
- **日期**:2026-06-03
- **背景**:实测(2026-06-03)用户 Claude org rate limit 仅 **5 req/min**;**逐段云端 LLM 翻译**很快打满 → 大量 429
  回退 Gemini。光加限速器会把翻译排长队(5/min 下 20 段排 4 分钟)→ **减量是主杠杆,限速器是安全网**。
- **决策(A→B→C 推进)**:
  - **A 减少调用量(主,先做)**:云端 LLM 翻译**批量化**——N 段攒一次调用(20 段→1 次,RPM 降 ~20×);
    **仅可见 + 去抖**(LazyColumn 本就只组合可见项;~400ms 合并窗口);缓存(已有)。端侧 ML Kit 无限额不批。
  - **B 每供应商限速器(安全网)**:令牌桶,按供应商(Claude 5 / Gemini~15 / OpenRouter 高 各异);
    容量 = `RPM×(1−余量)`,余量默认 **15%**,极低额度(5)用 20–25% 且至少留 1 空位。
    RPM 三级来源:① **响应头**(`retry-after`/`anthropic-ratelimit-*`/`x-ratelimit-*`,最准)→ ② **AIMD 自适应**
    (成功加性升、429 乘性减半,自动收敛带余量)→ ③ **手动覆盖**(设置每供应商 RPM 框,默认 auto)。
  - **C 工作负载路由 + 降级**:交互(问答)可用小额度 Claude;**批量/后台(翻译/重转)走高额度档或端侧**,
    别饿死交互;某档耗尽 → 翻译**降级端侧 ML Kit**(不死等);优先级队列(交互插队);TPM/RPD 随后;429 退避+jitter;UI 状态提示。
- **进度**:**A ✅**(`f9c4394`:翻译批量化,装机实测多段合并一次调用 system=364/user=1534)。
  **B ✅**(`391d40f` core:RateLimiter 令牌桶+AIMD+tryAcquire 跳过,接 LlmRouter/CloudSttRouter;
  `e70cb78` ui:设置每供应商 RPM 输入,留空=自动)。**C ✅**(`5c82a6d`:tryAcquire(bulk) 批量为交互
  预留 30% 容量=轻量优先级;翻译/STT 标 bulk、问答交互享全额;耗尽降级 ML Kit)。**ADR-017 全部完成。**

## ADR-018:PC companion POC — 协议 v1 + Python daemon(镜像 CloudSttProvider)
- **日期**:2026-06-03
- **背景**:ADR-013/014 定了近端 PC 层(解隐私/准确/省钱三类用户 + 「最省」💻 升级路径),
  但 `companion/`、`protocol/` 一直是占位骨架。本次开工最小同步 POC。
- **关键设计**:companion 的转写端点**刻意镜像手机端 `CloudSttProvider` 接口**
  (`transcribe(wav,lang)` + `transcribeAndTranslate(wav,lang,target)`)。
  → 手机侧只需一个 `PcCompanionSttProvider : CloudSttProvider`,POST WAV 到局域网 daemon,
  **复用整条 `CloudSttRouter` / 离线重转管线**。companion 本质 = 住在局域网里的云端 STT provider。
  好处:两端契约小、手机侧改动极小、companion 可直接顶替/并列云端 STT。
- **协议 v1**(`protocol/sync-protocol.md`):HTTP(TLS 推迟到 slice 4,先信任局域网);
  WAV(16k mono PCM16,对齐 `WavEncoder`)走 `application/octet-stream`;mDNS `_aac-sync._tcp.`(TXT v/name/engine);
  一次性 PIN 配对下发 bearer token(`data/paired.json` 持久化);`translated=null` 时手机端再走文本翻译(同 DashScope 档语义)。
- **daemon 选型**:FastAPI + uvicorn + zeroconf(AsyncZeroconf,避免同步注册阻塞 uvicorn 事件循环);
  引擎可插拔 —— **stub**(无模型,联调协议/配对/发现)/ **faster-whisper**(真转写,模型懒加载)。
- **slice 切分**:**1 ✅** daemon+协议(冒烟 12/12 + 真服务启动+mDNS 验证);
  **2 ✅** 手机 `PcCompanionSttProvider`(镜像接口)+`CompanionDiscovery`(NSD)+`CompanionClient`(配对/探活)+配对对话框;
  `CloudSttRouter` 云端链前优先试 PC(无限速);真机 Pixel 6a 发现→PIN 配对→探活 `在线·stub` 通过。
  3(拆 4 小步)**3a ✅** 实例 ID 基座(daemon 持久 UUID→TXT/health/pair;手机存 id;发现列表列全部+按 id 高亮「已配对」+#id6 短码;真机验证)、
  **3b ✅** 连接按 id 校验+重解析(`CompanionConnector`+`resolveById`;IP 漂移自愈+不发错机器;真机双向漂移验证,放行防火墙后往返 77ms。部署注意:companion 端口需放行入站防火墙,daemon 日志已提示)、
  **3c ✅** `OfflineSttModel.PC_ONLY`(只走 companion 不回退付费云端;applyProfile/reapplyOfflineForProfile companion-aware:最省/隐私配对后自动切 PC_ONLY、动态重评估;真机 20 段真实音频经 companion 回写 ✨,零云端)、
  **3d-i ✅** PIN 加固(daemon:配对窗口默认关/首启或 --pair 开 5min/到点关、每窗轮换 PIN、连错 5 次锁 429+60s 指数退避、关窗 403、id 短码核对;冒烟 17/17)、
  **3d-ii ✅** 重转触发时机(用户可控,非硬编码):`RepassTrigger{ASAP/WIFI_CHARGING/MANUAL}`+「立即重转」按钮;RecordingService 30s ticker+屏亮+插电→maybeRunRepass 门控→drain(每轮重读时机);applyProfile 默认最省/最高质量=尽快、隐私=省电;真机 ASAP 自动逐段送 PC 命中回写,不等充电。**slice 3 全部完成。**
  + 新增 `OfflineSttModel.PC_ONLY`(**只走近端 PC、绝不回退付费云端**);「最省」配对后自动切 PC_ONLY、未配对→NONE,「隐私」配对后→PC_ONLY、未配对→端侧 Qwen;
  映射**动态**(配对/取消配对时重评估,非仅选预设那一刻)+ 回写;
  **4 ✅** TLS(自签 HTTPS + 配对 TOFU 抓证书指纹 pin),按**分层信任**模型(tiered §5.2)实现:
  daemon 持久自签证书(cert.pem)+ uvicorn HTTPS,health/pair 回带 cert_fp;手机 CompanionTls TOFU 抓指纹(空退回 body)+ 之后 pin 校验(X509TrustManager,不校验主机名);
  移除 usesCleartextTraffic(代码无 http://)彻底关明文。reach/transport/identity 三层正交,信任按端点(现 LAN_SELFSIGNED,后期 REMOTE_CA/TUNNEL 可加);pin 绑 id 非 IP。
  真机:HTTPS 配对抓 `50bbb0d6…`→pinned 转写 95ms 命中,空/错指纹被拒。**companion slice 1–4 全部完成。**
- **同网防串台(已定,slice 3 实现)**:PIN(配对门槛)+ token(调用门槛)已让"连错=401 fail-safe";再加**持久实例 ID**(daemon UUID 进 mDNS TXT `id=`,
  配对存下,连接按 id 校验/重解析)做到**只认身份不认 IP**;TLS 证书 pin(slice 4)再堵明文窗口。发现列表 UX:**永远列全部、绝不按 id 过滤**(换机看得到新的;信任靠 PIN+ID,不靠藏),已配对那台仅高亮置顶标「已配对」(按 id 识别)当便利提示。
  **PIN 加固(C,slice 3)**:配对默认关,**首启自动开窗 5min**(`paired.json` 空时)到点关、`--pair` 重开;每次开窗轮换新 6 位 PIN;失败 **5 次→锁 60s+指数退避**;开窗时 PC 打印 PIN+服务器名+id 短码、手机配对框显示名+id 短码供两边核对(证书指纹随 slice 4)。
- **版本线**:companion 独立 tag `companion-vX.Y.Z`;slice 1 = `companion-v0.1.0`;slice 2–4 = `companion-v0.2.0`(已打、已推 jetzhu/Ambient-Audio-Companion)。

## ADR-019:companion 高质量重转引擎选型 + RAG 输入质量(hotwords / diarization / GER)
- **日期**:2026-06-04
- **背景**:companion 重转引擎当前仅 stub,需选真引擎降 WER;但下游是**知识库/RAG + LLM 问答**,
  经 ASR 专家评审(2026-06-04)结论:**裸 WER 不是北极星 —— 实体/专名/数字准确度 + 说话人 + 标点**
  对检索质量影响更大(LLM 容忍虚词错,但实体错会毒化检索)。语言场景:**中英 + zh↔en 句内混说**,长时全天音频,多说话人。
- **决策(全图)**:
  - **引擎按机器档可插拔**:GPU 档 zh/zh-en 候选 **FireRedASR2-LLM**(自带 punct/LID/VAD)或 **Qwen3-ASR-1.7B**;
    CPU 档 **FireRedASR2-AED(1.1B)/ Qwen3-ASR-0.6B / faster-whisper int8**(Qwen3-ASR-1.7B 实际 GPU-only,不在 CPU 承诺)。
    Qwen3-ASR 已集成 = **起步默认**;**FireRedASR2 作为挑战者,先在自有 zh-en 数据上 benchmark,再定最终默认**(用户定:benchmark first)。
  - **不做 per-language 硬路由**:zh↔en 句内混说会切错;用**单个 bilingual code-switch-native 模型**。英文专路(Canary-Qwen)仅在实测有差距才加。
  - **不做 ROVER ensemble**:LLM-decoder 输出对齐脆弱常抬 CER;"max"档改为 **post-ASR LLM GER**(N-best + hotwords → 标点+实体订正+顺滑),复用已有 LLM 通路(实测 NE WER 可降 ~30%)。
  - **RAG 输入三大杠杆(比裸 WER 更关键)**:① **context biasing / hotwords** —— 注入用户人名/项目/术语(从联系人 + KB 收割),最高 ROI,top LLM-ASR 均支持热词;
    ② **diarization(谁说的)** —— pyannote 3.1(CPU)/ NVIDIA Sortformer v2(GPU,Mandarin/重叠更强),说话人标签进 RAG 元数据;③ **GER LLM 清洗**(见上)。
  - **引擎选择 PC 侧自管**(PC 才知道自己 CPU/GPU/装了哪些模型);手机只传 **audio + lang 提示 + quality 提示**(由 `RepassTrigger` 派生:尽快→fast,省电/overnight→accurate)。`lang` 只作热词/路由偏置,不硬切。
  - **capability detection**:GPU → LLM 引擎 + Sortformer + overnight GER;CPU → AED/0.6B + pyannote,GER 限插电/空闲。
- **分阶段**:**P1** 引擎(benchmark Qwen3-ASR vs FireRedASR2 定默认)+ **hotword/context 注入**(先上,RAG 最高 ROI);
  **P2** diarization + 说话人元数据(英文专路仅实测后加);**P3** opt-in **GER pass**(N-best+hotwords)。**丢弃 ROVER**。
- **否决**:per-language 硬路由(code-switch 不利)、ROVER ensemble、把 Qwen3-ASR-1.7B 当 CPU 可跑、SODA/Google 进 PC 引擎集(那是☁️云端档,违近端免费/私有)。
- **注意**:专家评审引用了**早-2026 web 来源**的具体 SOTA(FireRedASR2 版本/许可/数值、部分 arXiv ID 在知识截止之后),
  **实现时须在自有 zh-en 数据复核**;但**策略稳健**(bilingual>router、GER>ROVER、实体/说话人>裸 WER、PC 侧自管引擎)。
- **协议增量(未做)**:`/v1/transcribe` 加可选 `quality`(fast/accurate);配对/推送时手机下发 **hotword 列表**;回写携 **N-best + 说话人标签**;见 protocol §6。
