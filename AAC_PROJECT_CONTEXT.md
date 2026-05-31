# AAC 项目上下文 — 给 Claude 读

> **如果你（Claude）刚加入这个项目，先读完这份。**

## 项目代号
AAC = Ambient Audio Companion（全天候音频助手）

## 当前阶段
**v0.1 玩具版 / 个人验证阶段**

不是 MVP,不是商业产品。是一个 **创始人本人 + 朋友 sideload** 的私人工具,用来验证产品形态是否值得继续投入。

## 团队
- **jet (用户)**:唯一人类,写代码 + 跑设备 + 做产品决定
- **Claude**:写代码 + 设计 + 文档 + 调试

没有其他工程师、没有 DevOps、没有法务、没有客服。这是约束条件,不是抱怨。

## 玩具版的核心约束(必须记住)

❌ **不做的事**(哪怕 FRD v0.4 里写过):
- 多用户系统、账号、登录
- 云端服务、服务器、API gateway
- 用户口令派生(Argon2id 等)— 用 Keystore 自动密钥
- Zero-Knowledge 架构的复杂部分
- 可审计账本、Warrant Canary
- 多供应商 LLM 抽象(先一个能用就行)
- iOS、桌面、硬件
- App Store 上架、Play Store 发布
- 商业化、付费、订阅
- GDPR / PIPL / BIPA 全套合规

✅ **要做的事**:
- 一个能在 Android 上跑的 App
- 后台连续录音不被杀
- 录音本地加密存
- 转写本地存
- 一个查询接口能问"今天和谁谈了什么"
- 给 5-10 个朋友 sideload 用

## 技术决策(已锁定)

| 项 | 决策 | 理由 |
|---|---|---|
| 平台 | Android only | jet 的所有测试设备都是 Android |
| 语言 | Kotlin | 一等公民 |
| UI | Jetpack Compose | 现代 Android 标准 |
| 录音 | **AudioRecord + 自编码 Opus + VAD-driven 切片**(原 MediaRecorder,见 ADR-006) | 端侧 STT 要 raw PCM 喂 VAD |
| STT | 端侧 **双模型**:Whisper.cpp 主 + Qwen3-ASR 离线重转(SttProvider 接口,见 ADR-007) | Whisper 实时稳、Qwen 质量高,互补 |
| 存储 | Room + AndroidX Security EncryptedFile | 不手搓 AES |
| 查询 | Anthropic API (Claude),全量 context 无 FTS5(ADR-008) | jet 已有账号;200K context 够用 |
| 后台 | ForegroundService + MediaSessionCompat | Android 标准做法 |
| 最低 SDK | API 29 (Android 10) | 覆盖 95%+ 设备 |
| 目标 SDK | API 34 (Android 14) | 应付最新权限模型 |

## 测试设备

| 设备 | SoC | RAM | 角色 | 优先级 |
|---|---|---|---|---|
| Pixel 6a | Tensor G1 | 6GB | **主开发** | P0 |
| Huawei Nova 9 | SD 778G 4G | 8GB | **HarmonyOS / 国产 ROM 杀后台早期验证** | P0 |
| Samsung S21 5G | SD 888 | 8GB | OneUI 兼容性 | P1 |
| Samsung S26 Ultra | TBD | TBD | 拿到后再说 | P2 |
| Moto G Play | 入门 SoC | 4GB | 入门底线 | P3 |

## ⚠️ Huawei Nova 9 特殊约束
- **没有 Google Play 服务(无 GMS)** — 不能用 Firebase、Play Services Location 等
- HarmonyOS / EMUI 基于 Android 10
- 国产 ROM 杀后台严重,需要早期适配
- sideload 没问题,但首次安装有更多警告

## 代码组织约定
- 包名根:`com.jetzhu.aac`
- 一个功能一个子包(`audio` / `stt` / `crypto` / `query` / `data` / `ui`)
- 接口抽象优先(特别是 STT、LLM、Storage)— 让玩具版能演进
- 注释中文优先(用户母语,省脑力)
- 日志用 `Logger` 单例(不要直接 `Log.d`)

## 当前进度(截至 2026-05-30)
- [x] Step 1:项目骨架
- [x] Step 2:录音 ForegroundService + 本地加密存储(已演进成 AudioRecord+VAD,ADR-006)
- [x] Step 3:端侧 STT 管线(Whisper 主 + Qwen 重转,ADR-007)
- [x] Step 4:Claude API 查询管线(全量 context,ADR-008)
- [x] Step 5:朋友测试套件(告知书 + 同意屏 + 风险清单)
- [x] 额外:来电自动暂停、设备能力自动选主模型、Whisper 幻觉三层防御、语言路由抽离(ADR-009)
- [ ] v0.3 backlog:Qwen 重转自动触发 + thermal-aware(#57)、自适应 VAD 阈值、FTS5(按需)

> 已发 v0.1 release tag。代码量 ~7100 行。设计现状以 `docs/v0.1-design.md` 数据流图 +
> `docs/decisions.md` ADR-006~009 为准(初版草案部分已过时,相应处已标注)。

## 禁止做的事(Claude 你不要主动做)
1. ❌ 不要建议把 App 发到 Google Play
2. ❌ 不要建议加云端后端
3. ❌ 不要建议做付费 / 订阅 / 商业化
4. ❌ 不要建议 iOS 端
5. ❌ 不要在没问 jet 的情况下大改架构
6. ❌ 不要建议加 OAuth、用户系统、多账号

## 必读上下文文件
当 jet 让你做某件事时,先看:
- `docs/v0.1-design.md` — v0.1 设计
- `docs/decisions.md` — 历史决策
- 相关代码文件
