# AAC — Ambient Audio Companion

> 全天候音频助手 · 邀请制原型 · 手机 app v0.4.5

一款 Android 应用,加一个可选的 PC companion:被动聆听 → 转写 → 存在用户自己的设备上(音频加密)→ 自然语言问答。
目标是把采集到的一切自动记成笔记,并能就全部内容回答问题,见 [`docs/requirements.md`](./docs/requirements.md)。

## 当前状态
**邀请制原型**(2026-12-07 起,取代原来的"玩具版"说法)— 只给 jet 邀请的亲友 sideload 使用,不上架,不接受陌生用户。

- 已有:后台连续录音、端侧实时转写(sherpa-onnx)、高质量重转(端侧 Qwen3-ASR / 云端 / 自己的 PC)、翻译、按时间窗问答、PC companion(转写)。
- 2026-12-07 新增:手机端记录库(笔记 / 页面 / 链接 + 全文检索,契约见 [`protocol/records.md`](./protocol/records.md)),有单元测试;界面还没有功能用它。
- 2026-12-07 新增:录音保留期和自动清理(至少 30 天、最多 60 天)、手机上文字的存储预算(1 GB)。都在 设置 → 存储 里可改。单元测试在 JVM 和模拟器上都通过,还没在真机上跑过。
- 2026-12-10 改:设置分成 7 组(录音、转写、笔记和问答、我的电脑、隐私和数据、模型和服务、通用),点进各自一页;改了就生效,不再有「保存并应用」。
- 还没有:笔记和页面的自动生成、基于检索的问答、PC 端的归档与同步。完整状态见 `docs/requirements.md` 第 3 节。

## 给协作者
开发协作请先读:
- [`AAC_PROJECT_CONTEXT.md`](./AAC_PROJECT_CONTEXT.md) — 项目背景、约束、现状
- [`docs/requirements.md`](./docs/requirements.md) — 目标、需求、状态、决策(规划工作前先读)
- [`protocol/records.md`](./protocol/records.md) — 记录模型(采集 / 转写 / 笔记 / 页面),手机与 PC 共用
- [`protocol/sync-protocol.md`](./protocol/sync-protocol.md) — 手机 ↔ PC 的配对与转写 API v1
- [`docs/tiered-architecture.md`](./docs/tiered-architecture.md) — 分层处理架构(手机+近端PC+云,ADR-013)
- [`docs/decisions.md`](./docs/decisions.md) — 决策日志
- [`docs/repo-structure.md`](./docs/repo-structure.md) — monorepo 布局与约定(ADR-014)
- [`docs/v0.1-design.md`](./docs/v0.1-design.md) — v0.1 的历史设计(不代表现状)

> 本仓是 **monorepo**:`app/` 手机 app(Android/Kotlin)+ `companion/` PC 近端(Python,已实现转写 daemon)+ `protocol/` 两端共用契约(已有同步协议 v1 和记录模型 v1)+ `docs/` 共享文档。版本两条线:手机 `vX.Y.Z`、PC `companion-vX.Y.Z`。

## 构建

需要:
- JDK 17
- Android SDK 34
- Android Studio(只有走 IDE 流程才需要;版本要支持 AGP 8.5.0,见 `gradle/libs.versions.toml`)

native STT 库和 Whisper 模型不在 git 里,首次构建前取一次:

```bash
bash scripts/fetch-sherpa.sh libs
bash scripts/fetch-models.sh        # Windows: pwsh scripts/fetch-models.ps1
```

**Linux**(不需要 Android Studio,不需要手机)— 环境准备见 [`docs/dev-setup-linux.md`](./docs/dev-setup-linux.md),统一入口 `scripts/dev.sh`:

```bash
bash scripts/dev.sh test            # JVM 单元测试
bash scripts/dev.sh build           # debug APK
bash scripts/dev.sh companion-test  # companion 冒烟测试 + 直连测试 + 碰头点自检
bash scripts/dev.sh check           # 以上所有不需要设备的检查
bash scripts/dev.sh emu start       # Android 模拟器(另有 stop / status)
bash scripts/dev.sh device-test     # 同一批测试在模拟器或手机上跑
```

底层命令:`bash ./gradlew :app:testDebugUnitTest`、`bash ./gradlew :app:assembleDebug`。

**Windows** — 见 [`SETUP.md`](./SETUP.md):

```bash
gradlew.bat assembleDebug
```

## 测试设备
主开发机 Pixel 6a。其它设备的验证情况见 `docs/requirements.md` 的 CAP-1、Q-5。

## 项目结构
```
Ambient-Audio-Companion/
├── AAC_PROJECT_CONTEXT.md    ⭐ Claude 必读
├── SETUP.md                  Windows 首次搭建
├── build.gradle.kts          根 Gradle
├── settings.gradle.kts       模块声明
├── gradle.properties         Gradle 全局配置
├── gradle/
│   ├── libs.versions.toml    版本目录
│   └── wrapper/              Gradle Wrapper(jar 已在仓库里)
├── docs/                     设计文档
│   ├── requirements.md       目标、需求、状态、决策
│   ├── tiered-architecture.md 分层架构(手机+近端PC+云)
│   ├── decisions.md          决策日志(ADR)
│   ├── repo-structure.md     monorepo 布局与约定
│   ├── dev-setup-linux.md    Linux 开发环境
│   ├── v0.1-design.md        v0.1 历史设计
│   └── friend-test-kit/      知情同意书、风险清单、安装指南
├── scripts/                  dev.sh(开发入口)、fetch-sherpa.sh、fetch-models.sh / .ps1
├── companion/                PC 近端服务(Python,转写 daemon — 见 companion/README.md)
├── protocol/                 两端共用契约(语言中立)
│   ├── sync-protocol.md      配对 + 转写 API v1
│   └── records.md            记录模型 v1
└── app/                      Android 应用模块
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── cpp/              native 代码(whisper.cpp、qwen3-asr)
        ├── java/com/jetzhu/aac/
        │   ├── AacApplication.kt
        │   ├── MainActivity.kt
        │   ├── core/         统一日志、Result、限速
        │   ├── audio/        录音服务、Opus、VAD 切片
        │   ├── stt/          实时转写、重转、云端 STT、翻译
        │   ├── companion/    PC 发现 / 配对 / 连接
        │   ├── query/        LLM 链、问答、导出、设置存储
        │   ├── data/         Room 实体、DAO、数据库
        │   ├── records/      记录库 + 检索索引
        │   ├── crypto/       加密文件
        │   └── ui/           Compose UI
        └── res/              资源文件
```
