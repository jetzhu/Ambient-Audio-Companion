# 在 Windows 上初始化 AAC 项目

> 解压本 ZIP 到 `C:\Users\jetzhu\AndroidStudioProjects\AAC` 之后,按本指南执行一次。

## 0. 解压
```cmd
:: 在 PowerShell 或 cmd 中
cd C:\Users\jetzhu\AndroidStudioProjects
:: 把 AAC.zip 解压到这里,得到 AAC\ 文件夹
:: 或者直接用 Windows 资源管理器右键 "解压到 AAC\"
```

确认解压后看到:
```
C:\Users\jetzhu\AndroidStudioProjects\AAC\
├── AAC_PROJECT_CONTEXT.md
├── README.md
├── build.gradle.kts
├── settings.gradle.kts
├── gradle\
├── app\
└── docs\
```

## 1. 在 Android Studio 中打开

1. 启动 **Android Studio**(建议 Hedgehog 2023.1.1 或更高)
2. **File → Open** → 选 `C:\Users\jetzhu\AndroidStudioProjects\AAC`
3. 弹出 "Trust Project" 对话框 → 点 **Trust Project**
4. Android Studio 会自动开始 Gradle Sync
   - 第一次 Sync 可能花 5-10 分钟,下载 Gradle 8.7 + 所有依赖
   - **gradle-wrapper.jar 由 Android Studio 自动生成**(我没法把它放进 ZIP,因为我的沙盒环境不能下载二进制)
5. 如果 Sync 失败,看下方"常见问题"

## 2. 第一次运行(空 App)

### 准备 Pixel 6a

1. **开启开发者模式**:Settings → About phone → 连点 7 次 "Build number"
2. **开启 USB 调试**:Settings → System → Developer options → USB debugging = ON
3. USB 线连到电脑,弹出 "Allow USB debugging" → 勾选 "Always allow" → OK
4. 在 Android Studio 顶部下拉设备列表,应该能看到 Pixel 6a

### 跑

1. 点 ▶ 绿色三角(Run 'app')
2. App 应该装到 Pixel 6a 并自动启动
3. 看到的画面:
   - 顶栏:"AAC"
   - 中央:"全天候音频助手 / v0.1.0-dev · 玩具版"
   - 卡片:"🚧 项目骨架就绪 / 下一步:Step 2..."

✅ 看到这个画面就成功了。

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
- 回应它已了解项目是玩具版、知道约束、知道当前在 Step 1
- 准备开始 Step 2

## 4. 常见问题

### Q1: Gradle Sync 失败,提示找不到 gradle-wrapper.jar
**A**: 这是预期的。两种修复:
1. **推荐**:在 Android Studio 里,Tools → Sync Project with Gradle Files,IDE 会自动下载 wrapper jar
2. **手工**:在 PowerShell 里运行:
   ```powershell
   cd C:\Users\jetzhu\AndroidStudioProjects\AAC
   gradle wrapper --gradle-version 8.7
   ```
   (前提:本机装了 Gradle 8.7 或更高。如果没装,跳过这步,用方法 1。)

### Q2: Gradle Sync 报 JDK 版本错误
**A**: 项目要求 JDK 17。
- Android Studio Hedgehog 自带 JDK 17 — File → Settings → Build, Execution, Deployment → Build Tools → Gradle → Gradle JDK 选 "Embedded JDK 17"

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
**A**: `app/build.gradle.kts` 里的 `applicationId` 和 `namespace`。但目前 `com.jetzhu.aac` 是固定的,Step 2/3/4 代码都基于此。如果一定要改,等 Step 5 一起改。

## 5. 下一步

跑通空 App 之后,回到对话告诉我:
1. App 启动成功 ✅
2. (可选)在 Huawei Nova 9 / Samsung S21 上也跑了一次

然后我们开始 **Step 2:录音 ForegroundService + 本地加密存储**。
