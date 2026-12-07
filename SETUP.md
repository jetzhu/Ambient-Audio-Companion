# 在 Windows 上初始化 AAC 项目

> 本文最初是 v0.1 时为 jet 的 Windows 机器写的首次搭建指南,2026-12-07 按 app v0.4.5 订正。
> 下面的 `C:\Users\jetzhu\AndroidStudioProjects\AAC` 只是示例路径,换成你自己的。
>
> **Linux 用户**:不需要 Android Studio,见 [`docs/dev-setup-linux.md`](./docs/dev-setup-linux.md)(入口 `bash scripts/dev.sh`)。

## 0. 取代码
```cmd
:: 在 PowerShell 或 cmd 中
cd C:\Users\jetzhu\AndroidStudioProjects
:: git clone 本仓库到这里(或把 ZIP 解压到这里),得到项目文件夹
```

确认项目文件夹里看到:
```
C:\Users\jetzhu\AndroidStudioProjects\AAC\
├── AAC_PROJECT_CONTEXT.md
├── README.md
├── build.gradle.kts
├── settings.gradle.kts
├── gradlew.bat
├── gradle\
├── app\
├── companion\
├── protocol\
├── scripts\
└── docs\
```

native STT 库和 Whisper 模型不在 git 里,首次构建前取一次:
```powershell
pwsh scripts/fetch-models.ps1        # Whisper 模型 → app/src/main/assets/models/
bash scripts/fetch-sherpa.sh libs    # sherpa-onnx native 库 → app/src/main/jniLibs/arm64-v8a/
```
`fetch-sherpa.sh` 是 bash 脚本,没有 PowerShell 版,Windows 上要在一个 bash 环境里跑(如 Git Bash 或 WSL)。

## 1. 在 Android Studio 中打开

1. 启动 **Android Studio**(版本要支持 AGP 8.5.0,见 `gradle/libs.versions.toml`)
2. **File → Open** → 选 `C:\Users\jetzhu\AndroidStudioProjects\AAC`
3. 弹出 "Trust Project" 对话框 → 点 **Trust Project**
4. Android Studio 会自动开始 Gradle Sync
   - 第一次 Sync 可能花 5-10 分钟,下载 Gradle 8.7 + 所有依赖
   - `gradle-wrapper.jar` 已在仓库里,不需要另外生成
   - 构建包含 native 代码,需要 NDK 26.1.10909125 和 CMake 3.22.1(见 `app/build.gradle.kts`)
5. 如果 Sync 失败,看下方"常见问题"

## 2. 第一次运行

### 准备 Pixel 6a

1. **开启开发者模式**:Settings → About phone → 连点 7 次 "Build number"
2. **开启 USB 调试**:Settings → System → Developer options → USB debugging = ON
3. USB 线连到电脑,弹出 "Allow USB debugging" → 勾选 "Always allow" → OK
4. 在 Android Studio 顶部下拉设备列表,应该能看到 Pixel 6a

### 跑

1. 点 ▶ 绿色三角(Run 'app')
2. App(debug 包,`com.jetzhu.aac.debug`)应该装到 Pixel 6a 并自动启动
3. 看到的画面:
   - 先是**同意屏**:"在你开始用 AAC 之前"。读完,两个复选框都勾上,点"同意,开始使用"
   - 然后是主界面:顶栏"全天候音频助手",底部三个 tab —— 时间线 / 问答 / 设置
   - 时间线上有"开始录音"按钮;第一次点会申请麦克风、通知、电话状态权限

✅ 能进主界面并开始录音就成功了。

首次启动后,app 会在 Wi-Fi 下自动下载 sherpa 实时转写模型和标点模型(几百 MB),下完之前实时转写可能还出不来文字。

## 3. 启动 Claude Code

打开一个 cmd 或 PowerShell 窗口(或者 Android Studio 内置 Terminal 标签):

```cmd
cd C:\Users\jetzhu\AndroidStudioProjects\AAC
claude
```

第一句对 Claude 说:

> 请先读 `AAC_PROJECT_CONTEXT.md`,这是项目背景。然后告诉我当前进度。

Claude 应该:
- 读完 context 文件
- 回应它已了解项目的定位(邀请制原型)、约束和现状
- 在规划具体工作前去读 `docs/requirements.md`

## 4. 常见问题

### Q1: Gradle Sync 失败,提示找不到 gradle-wrapper.jar
**A**: `gradle/wrapper/gradle-wrapper.jar` 现在随仓库提交,正常不会缺。缺了说明代码没取全,先重新 clone / 解压。实在要重新生成:
1. 在 Android Studio 里,Tools → Sync Project with Gradle Files,IDE 会自动下载 wrapper jar
2. **手工**:在 PowerShell 里运行:
   ```powershell
   cd C:\Users\jetzhu\AndroidStudioProjects\AAC
   gradle wrapper --gradle-version 8.7
   ```
   (前提:本机装了 Gradle 8.7 或更高。如果没装,跳过这步,用方法 1。)

### Q2: Gradle Sync 报 JDK 版本错误
**A**: 项目要求 JDK 17。
- File → Settings → Build, Execution, Deployment → Build Tools → Gradle → Gradle JDK 选一个 JDK 17

### Q3: 部署到 Pixel 6a 失败
**A**: 检查:
- USB 线是否是数据线(有的线只能充电)
- 手机弹出的 "Allow USB debugging" 是否点了 OK
- `adb devices` 在 cmd 里能否看到设备(在 `%LOCALAPPDATA%\Android\Sdk\platform-tools\` 下)

### Q4: 第一次 Build 卡住
**A**: 国内网络环境下,Gradle 下载可能慢。在 `gradle.properties` 末尾加上(临时):
```properties
systemProp.http.proxyHost=your-proxy
systemProp.http.proxyPort=your-port
systemProp.https.proxyHost=your-proxy
systemProp.https.proxyPort=your-port
```
或者用阿里云镜像(在 `settings.gradle.kts` 顶部加 Maven 镜像)。如果你需要,告诉 Claude。

### Q5: 包名 / 应用 ID 想改
**A**: `app/build.gradle.kts` 里的 `applicationId` 和 `namespace`。但 `com.jetzhu.aac` 是固定的,全部代码都基于此(debug 包另加 `.debug` 后缀)。要改先问 jet。

## 5. 下一步

跑通之后:
1. 读 [`AAC_PROJECT_CONTEXT.md`](./AAC_PROJECT_CONTEXT.md)(现状和约束)和 [`docs/requirements.md`](./docs/requirements.md)(目标、需求;第 7 节是构建顺序)。
2. 要用 PC companion,见 [`companion/README.md`](./companion/README.md)。
3. 单元测试的 Gradle 任务是 `:app:testDebugUnitTest`(JVM 上跑,不需要手机)。它在 Linux 上验证过,Windows 上没有验证记录。
