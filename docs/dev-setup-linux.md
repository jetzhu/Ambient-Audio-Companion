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
bash scripts/dev.sh action notes_seed                      # 造一天的转写(两场谈话 + 一句零碎的话)。只在模拟器上起作用,真手机上什么都不做
bash scripts/dev.sh action notes_plan [--es day 2026-12-08] # 看这一天:几段、各是什么状态、几条笔记、有没有日摘要(只看,不问模型)
bash scripts/dev.sh action notes_run  [--es day 2026-12-08] # 等于在笔记页点「现在写」
bash scripts/dev.sh action notes_remote --es allow off     # 「允许云端模型写笔记」开关(不带 allow 只打印现状)
bash scripts/dev.sh action llm_local --es url http://10.0.2.2:8089 --es model 模型名   # 配置"自己的模型"并试一次调用
bash scripts/dev.sh action llm_local --ei slot 2 --es url http://10.0.2.2:8090 --es model 模型名   # 同上,配第二个(备用)
bash scripts/dev.sh action llm_local --es url http://192.168.1.20:11434 --es url2 http://10.0.2.2:8089 --es model 模型名   # 同一个模型的几个地址(url2、url3),哪个通用哪个
bash scripts/dev.sh action llm_local --es model 模型名 --es link_file link.txt   # 只用直连码(见下面"直连"一节);可以和 url 一起给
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

## 6. 直连(手机不靠 Tailscale 连到电脑上的模型)

手机端在 `app/src/main/java/com/jetzhu/aac/link/`,电脑端在 `companion/aac_companion/link/`(说明见 `companion/README.md`)。

在这台机器上从头到尾跑一遍(模拟器 ↔ 本机的直连服务 ↔ 一个假的模型服务):

```bash
# 1. 一个假的或真的模型服务,比如在 8089 端口;然后起直连服务(前台)
AAC_LINK_MAILBOX=https://<碰头点>/aac-mailbox AAC_LINK_STUN_OWN=stun:<自己的 STUN 主机>:3478 \
AAC_LINK_UPSTREAM=http://127.0.0.1:8089 bash scripts/dev.sh companion-link run
# 2. 生成直连码(写到 companion/data/link-code.txt,不显示),放进模拟器里 App 自己的目录
AAC_LINK_MAILBOX=… AAC_LINK_STUN_OWN=… bash scripts/dev.sh companion-link code
adb -s emulator-5554 shell "run-as com.jetzhu.aac.debug sh -c 'cat > files/link.txt'" < companion/data/link-code.txt
# 3. 让 App 只凭直连码调用一次,看日志里的"直连已建立"和"走 直连"
adb -s emulator-5554 shell am force-stop com.jetzhu.aac.debug
bash scripts/dev.sh action llm_local --es model 模型名 --es link_file link.txt
# 4. 中继:跳过打洞再调一次,看"中继已接通"和"走 中继"(这个开关到进程结束前一直有效;--ez udp_off false 关掉)
adb -s emulator-5554 shell am force-stop com.jetzhu.aac.debug
bash scripts/dev.sh action llm_local --ez udp_off true
```

- 碰头点要邀请码(这台机器上的就是):先发一个,放到 `companion/data/link_invite.txt`(只有自己能读),再起直连服务、再生成直连码。
  邀请码会被打进直连码。`bash meeting-point/install.sh invite add <名字> --out <文件>` 发的时候不在屏幕上显示。
  **邀请码和直连码一样是钥匙**:不放在命令行上,不贴进日志。
- 要看"网络真的不让 UDP 通过时自己退到中继",在模拟器里把 UDP 挡掉(DNS 留着),测完删掉这两条规则:
  `adb root`,然后 `adb shell 'iptables -I OUTPUT -p udp ! --dport 53 -j DROP; ip6tables -I OUTPUT -p udp ! --dport 53 -j DROP'`
  (删:把 `-I` 换成 `-D`)。第一次调用会先花几秒发现打洞不通,之后 5 分钟内直接走中继。
- STUN 分两档:公共的先用(不设 `AAC_LINK_STUN_PUBLIC` 就是内置的三个),自己的(`AAC_LINK_STUN_OWN`)只在公共的一个都问不到时才用。
  两档都在直连码里,**改了要重新生成直连码、重新放进手机**。看现在用的是哪一档:电脑端每条连接的日志里有 `STUN:公共的(…)`
  或 `STUN:自己的(…)`,手机端在"直连已建立"那行里;`bash scripts/dev.sh companion-link stun` 把配好的都问一遍。
  要看"公共的问不到时退到自己的":把 `AAC_LINK_STUN_PUBLIC` 设成一个不会应答的地址(`stun:192.0.2.1:3478`,文档专用地址段),
  重新生成直连码再连——第一次两头各多等 0.8 秒,之后 2 分钟内不再等。把 `AAC_LINK_STUN_OWN` 也设成这样的地址,
  手机就该在 1.6 秒左右改走中继。
- 二维码:`bash scripts/dev.sh companion-link code --qr`(终端要够大,大约 77 列 × 42 行),或 `code --qr-png <文件>`。
  App 里是 设置 → 自己的模型 →「扫码填入直连码」。模拟器的摄像头默认是一块动的色块,扫不了码;
  真要在模拟器上扫,得用 `-camera-back virtualscene` 启动(`AAC_EMU_FLAGS`),并把二维码图片挂成虚拟场景里的一张海报
  (改模拟器安装目录下的 `resources/Toren1BD.posters`,测完改回去)。软件渲染下这样启动不太稳,系统界面可能报无响应,等一下就好。

- 看密钥交换是不是抗量子混合的(X25519MLKEM768):
  - 打洞直连:看**电脑端**直连服务的日志,每条连接一行 `密钥交换 DTLSv1.3 X25519MLKEM768(抗量子混合)`。
    手机这头读不到用的是哪个组,它的"直连已建立"那行里只有 `DTLS 1.3` 和加密套件。协商出来是经典的,电脑端会警告一次并说原因。
  - App 发出去的 HTTPS:`HybridTlsTest` 在设备上读 App 自己的握手(ClientHello),没报混合的就红。它只在设备上有意义,
    JVM 上那两条会跳过(原因见下一条),所以**改了 TLS 相关的东西要跑 `device-test`**,只跑 `test` 不够。
  - JVM 单元测试的类路径里特意排除了 `conscrypt-android`(`app/build.gradle.kts` 里有说明):它的类和 Robolectric 自己带的
    Conscrypt 同名,放在一起所有 Robolectric 测试都起不来(`UnsatisfiedLinkError: no conscrypt_jni`)。
  - 电脑端自己的那一半由 `tests/link_test.py` 把关:本机回环的数据通道协商不出混合的,那一项就不过(OpenSSL 要 4.1 以上)。
- **直连码就是钥匙**,不要放在命令行上、不要贴进日志:用上面的 `link_file`(模型服务的 key 同理,用 `key_file`)。
- 带着 debug 动作启动的 App 不显示界面;要看设置页,先 `force-stop`,再不带动作启动。
- 模拟器只有 2 个核,录音时端侧语音识别(转译运行)就把它占满了:录音的同时测直连,耗时和丢帧都不说明问题。
- 这台机器和第二台测试机在同一个 tailnet 里,而且这台机器把对方的内网地址路由到 Tailscale 上:
  两台之间测打洞时,要让客户端只用公网候选地址(原型客户端的 `--offer-only srflx --remote-only srflx`),
  否则连接可能悄悄走了 Tailscale,测的就不是打洞了。

### 在真机上测直连

2026-12-08 在 jet 的 Samsung 手机(Android 12,5G,USB 只用来走 adb)上跑过。做法和模拟器一样,只是目标换成手机:

```bash
export ANDROID_SERIAL=<手机序列号>
bash scripts/dev.sh build && bash scripts/dev.sh install --phone        # 覆盖安装 debug 包,不卸载
adb shell "run-as com.jetzhu.aac.debug sh -c 'mkdir -p files && cat > files/link.txt'" < companion/data/link-code.txt
adb shell am force-stop com.jetzhu.aac.debug
bash scripts/dev.sh action llm_local --es model 模型名 --es link_file link.txt
# 测完把测试配置清掉(空的 model 和 url),并删掉那个文件
adb shell "am start -n com.jetzhu.aac.debug/com.jetzhu.aac.MainActivity --es aac_action llm_local --es model '' --es url ''"
adb shell "run-as com.jetzhu.aac.debug sh -c 'rm -f files/link.txt'"
```

- 电脑端要不要转发的端口都测:带 `AAC_LINK_PORT=<转发的 UDP 端口>` 起一次直连服务,不带再起一次(纯打洞)。
- **先确认只有一个直连服务在跑。** 同一个配对密钥下的几个服务会轮流应答,测出来的就不是你以为的那个配置。
- 手机锁屏时也能跑 debug 动作。但 Samsung 会在动作跑完几秒后把进程冻住(`/proc/<pid>/cgroup` 里是 `freezer:/frozen`):
  直连在冻住期间断掉,下一次调用重新建立。要测"同一条直连被复用",两次调用之间隔几秒就行,别隔几十秒。
- 不要在别人的手机上开麦克风权限做录音测试,除非对方同意。
- 2026-12-08 起测试机换成了一部 Pixel 4(Android 13,LTE)。它不像 Samsung 那样冻住进程:屏幕亮着时,隔 30 秒再调用,直连还在。
  它有锁屏密码:锁着的时候 debug 动作(`llm_local`、`start` / `stop` 录音)照样能跑,但要点界面的(同意屏、设置、扫码)得先有人解锁。
- 手机在移动网络上时 App 不会自己下语音模型(只在不计流量的网络上下)。要测录音和识别,把模型从电脑经 USB 推过去,不花手机流量:
  下载 `ModelDownloader.kt` 里 sherpa 的那个 zip,解开,把四个文件推到
  `/sdcard/Android/data/com.jetzhu.aac.debug/files/models/sherpa-stream-zh-en/`。之后 `dev.sh action test_sherpa_provider`
  会拿 App 自带的一段公开录音(jfk.wav)跑一遍识别,不用麦克风。
- 日志里有转写出来的文字(`实时段[…]`):在别人的环境里录过音之后,贴日志前先把这些行去掉。

### 碰头点

程序和说明在 `meeting-point/`。这台机器上它是常驻服务(开机自启):

```bash
bash meeting-point/install.sh status     # 在不在跑
bash meeting-point/install.sh install    # 改了 meeting-point/meetingpoint.py 以后,重新装一次才生效
bash meeting-point/install.sh logs
bash meeting-point/install.sh invite list                      # 有哪些邀请码(只有编号、日期、状态、名字)
bash meeting-point/install.sh invite add <名字> --out <文件>    # 发一个,写进文件,不显示
bash meeting-point/install.sh invite revoke <编号或名字>        # 作废;一两秒内生效,正连着的中继会被断开
```

装好的服务要邀请码:信箱和中继都是,没有有效邀请码的请求一律 401。测试时发一个临时的,测完作废。

## 7. 还没有的

- CI:没有。现在靠本机 `dev.sh check`。
- 调真模型的测试:没有。用哪个模型是 App 里的用户配置(云端 key,或自己模型的地址),仓库里不放 key。
  自动测试用 MockWebServer 冒充一个 OpenAI 兼容的服务;在模拟器上手动验证可以在宿主机起一个模型服务(或假的),用上面的 `llm_local` 动作指过去。
  这台机器没有 GPU,跑不了像样的本地模型;要评估笔记和回答的质量,需要 jet 提供一个可用的端点。
  笔记的流程(切段 → 问模型 → 写入 → 日摘要 → 界面)在模拟器上是用一个**照约定的 JSON 格式回答的假模型**验证的:
  宿主机上起一个 OpenAI 兼容的假服务,`llm_local --es url http://10.0.2.2:<端口>` 指过去,`notes_seed` 造转写,再打开「笔记」页或 `notes_run`。
  这只能说明流程是通的,说明不了笔记写得好不好。
- debug 动作的两个坑:(1) 冷启动时带动作,App 只执行动作、**不显示界面**,之后再发动作也不会被处理 —— 要看界面就先正常打开 App,再发动作;
  (2) `dev.sh action` 带了 `--activity-single-top`,App 已经开着时动作才送得到(Android 14 上不带这个参数只会把窗口提到前面)。
- companion 的测试只有两个脚本:转写 daemon 的冒烟测试,和直连的测试(`tests/link_test.py`,本机回环上建真的数据通道、真的走一遍中继,加上二维码的点阵样本)。碰头点另有自己的自检(`meeting-point/selftest.py`)。三个都由 `dev.sh companion-test` 和 `check` 跑。
