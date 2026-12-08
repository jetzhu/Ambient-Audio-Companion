# 在 Linux 上开发和测试 AAC

> 不需要 Android Studio;大部分工作不需要手机。入口只有一个:`bash scripts/dev.sh <命令>`。
> Windows 上用 Android Studio 的流程见 [`../SETUP.md`](../SETUP.md)。
> 最后核对:2026-12-07(Ubuntu 24.04,x86_64)。

## 1. 三层测试

| 层 | 命令 | 需要 | 测什么 | 耗时 |
|---|---|---|---|---|
| JVM 单元测试 | `dev.sh test` | 只要 JDK + SDK | 记录库、检索、保留与清理、数据库升级。Robolectric 自带真实的 SQLite(含 FTS4) | 1–3 分钟 |
| 设备测试 | `dev.sh device-test` | 模拟器或手机 | **同一套测试**跑在真实 Android 的 SQLite 上 | 几分钟 |
| 手动 / 端到端 | `dev.sh install`、`dev.sh action …`、`dev.sh logcat` | 模拟器或手机 | 录音、转写、界面、和 companion 联调 | — |

`dev.sh check` = 不需要设备的全部检查(单元测试 + release 编译 + companion 冒烟测试)。**提交前跑它。**

同一套测试能两处跑,是因为测试放在 `app/src/sharedTest/`,`test` 和 `androidTest` 两个 source set 都包含它。写共用测试时的两条约束:

- 方法名不能带空格(设备上的 DEX 不允许),用下划线。
- 不要用 Robolectric 专有的注解;配置放 `app/src/test/resources/robolectric.properties`,runner 用 `AndroidJUnit4`。

只在 JVM 上跑的测试放 `app/src/test/`,只在设备上跑的放 `app/src/androidTest/`。

## 2. 一次性准备

需要自己装好的:

- **JDK 17**。脚本依次找 `$JAVA_HOME`、`~/jdk17`、`/usr/lib/jvm/java-17-*`。
- **Android SDK**,带 `cmdline-tools`、`platforms;android-34`、`build-tools`。脚本依次找 `$ANDROID_HOME`、`~/android-sdk`、`~/Android/Sdk`。
  NDK 26.1 和 CMake 3.22.1 首次构建时 Gradle 会自己装。
- `adb`、`python3`(3.11+),可选 `uv`。

路径不在上面这些位置时,写进 `scripts/dev-env.local.sh`(已 gitignore):

```bash
export JAVA_HOME=/path/to/jdk17
export ANDROID_HOME=/path/to/android-sdk
```

然后:

```bash
bash scripts/dev.sh doctor   # 看缺什么
bash scripts/dev.sh setup    # 取 sherpa-onnx 库和 Whisper 模型、建 companion 虚拟环境、装模拟器和系统镜像、建 AVD
bash scripts/dev.sh check
```

`setup` 可以重复跑,已有的会跳过。它不会替你接受 SDK 许可:有没接受过的许可时会失败,自己跑 `sdkmanager --licenses` 看过再接受。
下载量:系统镜像约 1.5 GB(解开 4 GB 多),STT 库和模型约 120 MB,companion 依赖约 300 MB。

### 模拟器需要 KVM 权限

模拟器要能读写 `/dev/kvm`。`doctor` 报"KVM 权限"缺失时,一次性修复(需要 sudo):

```bash
sudo usermod -aG kvm "$USER"
```

之后**不用重新登录**就能用:脚本发现你已在 `kvm` 组而当前会话还没生效时,会通过 `sg kvm` 启动模拟器。

没有 KVM 时可以 `AAC_EMU_NO_ACCEL=1 bash scripts/dev.sh emu start` 用纯软件模拟,但**别指望它**:2026-12-07 在一台 4 线程的 i7-6600U 上试过,启动用了 26 分钟,之后系统慢到 Android 自己的看门狗反复重启系统服务,App 装不上,设备测试一次也没跑成。要跑设备测试,就得有 KVM 权限或接一台手机。

## 3. 日常命令

```bash
bash scripts/dev.sh test                                   # 全部单元测试
bash scripts/dev.sh test --tests '*RetentionManagerTest'   # 只跑一个类(参数原样传给 Gradle)
bash scripts/dev.sh build                                  # debug APK → app/build/outputs/apk/debug/
bash scripts/dev.sh companion-test                         # companion 冒烟测试(进程内,不开端口)
bash scripts/dev.sh companion-run                          # 前台跑 companion(监听 0.0.0.0:8765,局域网可见)

bash scripts/dev.sh emu start                              # 无界面模拟器 aac-test(Android 14,x86_64 + arm64 转译)
bash scripts/dev.sh device-test                            # 在模拟器上跑同一套测试
bash scripts/dev.sh install                                # 装 debug 包(保留数据)
bash scripts/dev.sh action records_search --es q 预算       # 触发 App 的 debug 动作
bash scripts/dev.sh action retention_status                # 保留与清理的现状和预演(不删东西)
bash scripts/dev.sh action llm_local --es url http://10.0.2.2:8089 --es model 模型名   # 配置"自己的模型"并试一次调用
bash scripts/dev.sh action llm_local --ei slot 2 --es url http://10.0.2.2:8090 --es model 模型名   # 同上,配第二个(备用)
bash scripts/dev.sh action tailscale_wake                  # 看得见 Tailscale App 吗、能不能叫它连接
bash scripts/dev.sh action tailscale_wake --es host 100.64.0.1 --ei port 11434   # 对这个地址走一遍"探测 → 叫醒 → 再探测"
# 注意:App 已经开着时,再发一个动作可能没反应(日志里没有"处理 debug action")。
# 在模拟器上先停掉再发:adb shell am force-stop com.jetzhu.aac.debug(不要对正在录音的手机这么做)
bash scripts/dev.sh logcat                                 # 只看本 App 的日志
bash scripts/dev.sh emu stop
```

不用脚本也行:设好 `JAVA_HOME` / `ANDROID_HOME` 后直接跑 `bash ./gradlew :app:testDebugUnitTest`。
(`gradlew` 在仓库里没有可执行位,所以前面要加 `bash`。)

## 4. 对着真机

`device-test`、`install` 默认**只认模拟器**。要对真机操作得显式加 `--phone`:

```bash
ANDROID_SERIAL=<序列号> bash scripts/dev.sh device-test --phone
```

要知道它会做什么:

- 覆盖安装 debug 包(`adb install -r`)。数据保留,但**数据库会升级到当前开发版本**,而且不能再装回旧版本(没有降级迁移,旧版本会启动失败)。
- 测试本身只用内存数据库和单独命名的测试库文件,不碰 App 自己的 `aac.db`。
- 脚本**从不卸载** App。不要用 Gradle 的 `connectedAndroidTest`:它跑完会卸载 App,手机上的录音和转写就全没了。

## 5. 模拟器上哪些能测、哪些不能

- 能:记录库、检索、清理、数据库升级、界面、设置、同意流程、和 companion 的 HTTP 联调(模拟器里用 `10.0.2.2` 访问宿主机)。
- 不好说:端侧 STT。APK 只有 arm64 的 native 库,在 x86_64 模拟器上靠转译运行;Whisper 编译时用了 `armv8.2-a+fp16`,转译层未必支持。**这一项还没有在模拟器上验证过。**
- 不能:mDNS 发现 companion(模拟器在 NAT 后面)、真实麦克风环境、耗电和发热、国产 ROM 杀后台。这些要真机。

## 6. 还没有的

- CI:没有。现在靠本机 `dev.sh check`。
- 调真模型的测试:没有。用哪个模型是 App 里的用户配置(云端 key,或自己模型的地址),仓库里不放 key。
  自动测试用 MockWebServer 冒充一个 OpenAI 兼容的服务;在模拟器上手动验证可以在宿主机起一个模型服务(或假的),用上面的 `llm_local` 动作指过去。
  这台机器没有 GPU,跑不了像样的本地模型;要评估笔记和回答的质量,需要 jet 提供一个可用的端点。
- companion 的测试只有一个冒烟脚本。
