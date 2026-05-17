# AAC — Ambient Audio Companion

> 全天候音频助手 · 私人玩具版 · v0.1

一款 Android 应用,被动聆听 → 转写 → 加密本地存储 → 自然语言查询。

## 当前状态
🚧 **个人验证阶段(玩具版)** — 不是商业产品,不会上架,不接受陌生用户。

## 给协作者
开发协作请先读:
- [`AAC_PROJECT_CONTEXT.md`](./AAC_PROJECT_CONTEXT.md) — 项目背景与约束
- [`docs/v0.1-design.md`](./docs/v0.1-design.md) — 当前版本设计
- [`docs/decisions.md`](./docs/decisions.md) — 决策日志

## 构建

需要:
- Android Studio Hedgehog (2023.1.1) 或更高
- JDK 17
- Android SDK 34

```bash
gradlew.bat assembleDebug
```

## 测试设备
见 `AAC_PROJECT_CONTEXT.md`

## 项目结构
```
AAC/
├── AAC_PROJECT_CONTEXT.md    ⭐ Claude 必读
├── build.gradle.kts          根 Gradle
├── settings.gradle.kts       模块声明
├── gradle.properties         Gradle 全局配置
├── gradle/
│   ├── libs.versions.toml    版本目录
│   └── wrapper/              Gradle Wrapper (AS 首次同步自动生成 jar)
├── docs/                     设计文档
│   ├── v0.1-design.md
│   ├── decisions.md
│   └── friend-test-kit/
└── app/                      Android 应用模块
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── java/com/jetzhu/aac/
        │   ├── AacApplication.kt
        │   ├── MainActivity.kt
        │   ├── core/         统一日志和 Result
        │   ├── stt/          ⭐ STT 抽象接口
        │   ├── ui/           Compose UI
        │   ├── audio/        (Step 2)
        │   ├── crypto/       (Step 2)
        │   ├── data/         (Step 2)
        │   └── query/        (Step 4)
        └── res/              资源文件
```
