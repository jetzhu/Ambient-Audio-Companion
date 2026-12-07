# 仓库结构与约定(Monorepo)

> 对应 ADR-014。本仓为 **monorepo**,容纳手机 app + PC companion + 共享协议 + 文档。
> 改仓库布局/约定前先读这里,保持后期一致。

## 布局(方案 A:不动 Android,根目录旁加 companion/ + protocol/)

```
Ambient-Audio-Companion/
├── app/  gradle/  gradlew  build.gradle.kts  settings.gradle.kts   ← Android 手机 app(在根,原样)
├── companion/     ← PC 近端服务(Python),见 companion/README.md
├── protocol/      ← 语言中立契约,两端单一真相源:sync-protocol.md(配对 + 转写 API v1)、records.md(记录模型 v1)
├── docs/          ← 共享设计 / ADR / 架构;requirements.md = 目标、需求、状态、决策
├── scripts/       ← dev.sh(Linux 开发入口:构建 / 测试 / 模拟器)+ 取 native 库和模型的脚本
└── aac-models     ← 不在本仓:模型二进制独立托管在 github.com/jetzhu/aac-models
```

## 约定(后期一致)

1. **不移动 Android**:Android Gradle 工程留在根。Gradle 只认 `settings.gradle.kts` 里的 `app`,
   **完全忽略** `companion/`、`protocol/` → Android 构建/tag/release 零影响。不要为"对称"把 app 挪进
   `android/`(churn 不值)。
2. **companion = Python**:ML/STT/LLM 生态最全。依赖装在 `companion/.venv/`(已 gitignore)。
3. **protocol/ 是胶水**:手机(Kotlin)与 PC(Python)的同步契约只此一份;改契约 = 改 `protocol/`
   + 一次原子提交同时改两端,避免飘移(这是用 monorepo 的核心理由)。
4. **版本号两条独立线**:
   - 手机 app:`vX.Y.Z`(如 `v0.3.3`)
   - PC companion:`companion-vX.Y.Z`
   - 同一仓两条 tag 线,互不干扰。
5. **模型二进制不进本仓**:大模型托管在 `jetzhu/aac-models`(public release)。本仓只放代码 + 文档。
6. **.gitignore**:Android(Gradle/AS/NDK)+ Python(`__pycache__`、`.venv/` 等)+ companion 本地
   配置/密钥(`companion/.env`、`*.pem`、`companion/data/`)都已忽略。
7. **GitHub 账户**:推送用 jetzhu 个人号(推前 `gh auth status` 确认 active)。

## 现状(2026-12-07)
companion/ 与 protocol/ 都已不是占位:

- **companion/**:转写 daemon 已实现(mDNS 发现、PIN 配对、bearer token、实例 ID、自签 TLS + 指纹 pin;
  引擎 `stub` / `faster-whisper`)。它是无状态的转写端点,**不存任何东西**;归档、索引、同步还没做。
- **protocol/**:`sync-protocol.md`(配对 + 转写 API v1,两端已实现)和 `records.md`(记录模型 v1,
  手机端已实现,PC 端未实现)。记录的同步协议还没定。
- **单元测试**:app 有 JVM 单元测试(记录库、检索分词、数据库 Migration),不需要手机;companion 有冒烟测试
  `companion/tests/smoke_test.py`。
- **Linux 开发**:`bash scripts/dev.sh <命令>`(`test` / `build` / `companion-test` / `emu start|stop|status` /
  `device-test` / `check`),环境准备见 [`dev-setup-linux.md`](./dev-setup-linux.md)。

目标、需求和整体进度见 [`requirements.md`](./requirements.md)。
