#!/usr/bin/env bash
# AAC 开发 / 测试入口(Linux)。不需要 Android Studio;大部分命令不需要手机。
#
#   bash scripts/dev.sh doctor          检查本机环境,缺什么说什么
#   bash scripts/dev.sh setup           一次性准备:取 STT 库和模型、建 companion 虚拟环境、装模拟器、建 AVD
#   bash scripts/dev.sh test [参数]     JVM 单元测试(Robolectric,不需要设备);参数原样传给 Gradle
#   bash scripts/dev.sh build           打 debug APK
#   bash scripts/dev.sh companion-test  companion 冒烟测试 + 直连测试 + 碰头点自检
#   bash scripts/dev.sh companion-run   前台跑 companion(Ctrl-C 结束)
#   bash scripts/dev.sh companion-link [run|code|new-secret]   直连服务(手机不靠 Tailscale 连到这台电脑的模型;见 companion/README.md)
#   bash scripts/dev.sh check           不需要设备的全部检查:单元测试 + release 编译 + companion 冒烟
#   bash scripts/dev.sh emu start|stop|status   无界面模拟器(需要 KVM 权限,见 doctor)
#   bash scripts/dev.sh install         把 debug APK 装到设备(保留数据)
#   bash scripts/dev.sh device-test     在设备上跑同一套测试(默认只认模拟器)
#   bash scripts/dev.sh action <名字> [am 参数…]   触发 App 的 debug 动作,如: action records_search --es q 预算
#   bash scripts/dev.sh logcat          只看本 App 的日志
#
# 本机路径自动探测;探测不到时用环境变量,或写进 scripts/dev-env.local.sh(不进 git):
#   export JAVA_HOME=…  ANDROID_HOME=…
# 详见 docs/dev-setup-linux.md。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
# shellcheck disable=SC1091
[ -f "$ROOT/scripts/dev-env.local.sh" ] && source "$ROOT/scripts/dev-env.local.sh"

APP_ID="com.jetzhu.aac.debug"
TEST_ID="$APP_ID.test"
MAIN_ACTIVITY="$APP_ID/com.jetzhu.aac.MainActivity"
AVD="${AAC_AVD:-aac-test}"
SYSIMG="system-images;android-34;google_apis;x86_64"   # x86_64 镜像自带 arm64 转译,能装 arm64 的 APK
EMU_SERIAL="emulator-5554"
STATE_DIR="$ROOT/build/dev"                             # build/ 已 gitignore
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
TEST_APK="$ROOT/app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"

say()  { printf '%s\n' "$*"; }
ok()   { printf '  [ok]   %s\n' "$*"; }
miss() { printf '  [缺]   %s\n' "$*"; }
die()  { printf '错误: %s\n' "$*" >&2; exit 1; }

# ---------------------------------------------------------------- 环境探测

java_major() { "$1/bin/java" -version 2>&1 | sed -n 's/.*version "\([0-9]*\).*/\1/p' | head -1; }

find_java() {
  local c
  for c in "${JAVA_HOME:-}" "$HOME/jdk17" /usr/lib/jvm/java-17-openjdk-amd64 /usr/lib/jvm/java-17-openjdk /usr/lib/jvm/temurin-17-jdk-amd64; do
    if [ -n "$c" ] && [ -x "$c/bin/java" ] && [ "$(java_major "$c")" = "17" ]; then echo "$c"; return 0; fi
  done
  return 1
}

find_sdk() {
  local c
  for c in "${ANDROID_HOME:-}" "${ANDROID_SDK_ROOT:-}" "$HOME/android-sdk" "$HOME/Android/Sdk"; do
    if [ -n "$c" ] && [ -d "$c/platforms" ]; then echo "$c"; return 0; fi
  done
  return 1
}

need_env() {
  JAVA_HOME="$(find_java)" || die "找不到 JDK 17。装一个,或设 JAVA_HOME(见 docs/dev-setup-linux.md)"
  ANDROID_HOME="$(find_sdk)" || die "找不到 Android SDK。设 ANDROID_HOME(见 docs/dev-setup-linux.md)"
  export JAVA_HOME ANDROID_HOME ANDROID_SDK_ROOT="$ANDROID_HOME"
  export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$PATH"
}

gradle() { bash "$ROOT/gradlew" --console=plain ${AAC_GRADLE_ARGS:-} "$@"; }

sdkmanager() { "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" "$@"; }

# KVM:模拟器要能读写 /dev/kvm。三种情况:能直接用 / 已在 kvm 组但当前会话还没生效 / 没权限
kvm_mode() {
  if [ -r /dev/kvm ] && [ -w /dev/kvm ]; then echo direct
  elif getent group kvm | tr ':,' '\n\n' | tail -n +4 | grep -qx "$(id -un)"; then echo sg
  else echo none; fi
}

# ---------------------------------------------------------------- 设备选择

devices() { adb devices | awk 'NR>1 && $2=="device" {print $1}'; }

is_emulator() { [[ "$1" == emulator-* ]]; }

# 选目标设备:ANDROID_SERIAL 优先;否则只连了一台就用它。$1=1 表示允许真机。
pick_device() {
  local allow_phone="${1:-0}" serial="${ANDROID_SERIAL:-}" list
  if [ -z "$serial" ]; then
    list="$(devices)"
    [ -n "$list" ] || die "没有连接的设备。先 'bash scripts/dev.sh emu start',或接上手机"
    [ "$(printf '%s\n' "$list" | wc -l)" = 1 ] || die "连了多台设备,用 ANDROID_SERIAL=<序列号> 指定: $(echo $list)"
    serial="$list"
  fi
  if ! is_emulator "$serial" && [ "$allow_phone" != 1 ]; then
    die "目标 $serial 是真机。这会覆盖安装 debug 包(数据保留,但数据库会升级到当前版本)。确认要这样做就加 --phone"
  fi
  echo "$serial"
}

# ---------------------------------------------------------------- 命令

cmd_doctor() {
  say "AAC 开发环境检查($ROOT)"
  local j s
  if j="$(find_java)"; then ok "JDK 17: $j"; else miss "JDK 17(设 JAVA_HOME,或解压到 ~/jdk17)"; fi
  if s="$(find_sdk)"; then
    ok "Android SDK: $s"
    [ -d "$s/platforms/android-34" ] && ok "platform android-34" || miss "platforms;android-34(sdkmanager 安装)"
    [ -d "$s/ndk/26.1.10909125" ] && ok "NDK 26.1.10909125" || miss "NDK 26.1.10909125(首次 build 时 Gradle 会自动装)"
    [ -d "$s/cmake/3.22.1" ] && ok "CMake 3.22.1" || miss "cmake;3.22.1"
    [ -x "$s/emulator/emulator" ] && ok "模拟器" || miss "模拟器(dev.sh setup 会装)"
    [ -d "$s/system-images/android-34/google_apis/x86_64" ] && ok "系统镜像 android-34 google_apis x86_64" || miss "系统镜像(dev.sh setup 会装,约 1.5 GB 下载)"
    if [ -x "$s/emulator/emulator" ] && "$s/emulator/emulator" -list-avds 2>/dev/null | grep -qx "$AVD"; then ok "AVD $AVD"; else miss "AVD $AVD(dev.sh setup 会建)"; fi
  else
    miss "Android SDK(设 ANDROID_HOME)"
  fi
  case "$(kvm_mode)" in
    direct) ok "KVM 可用(模拟器能硬件加速)" ;;
    sg)     ok "KVM:已在 kvm 组,当前会话未生效 —— dev.sh 会用 sg 启动模拟器;重新登录后就不需要了" ;;
    none)   miss "KVM 权限:当前用户读写不了 /dev/kvm,模拟器跑不起来。一次性修复(需要 sudo):"
            say  "         sudo usermod -aG kvm $(id -un)     # 然后重新登录,或直接再跑 dev.sh" ;;
  esac
  ls "$ROOT"/app/src/main/jniLibs/arm64-v8a/*.so >/dev/null 2>&1 && ok "sherpa-onnx 库" || miss "sherpa-onnx 库(dev.sh setup,或 bash scripts/fetch-sherpa.sh libs)"
  ls "$ROOT"/app/src/main/assets/models/*.bin >/dev/null 2>&1 && ok "Whisper 模型" || miss "Whisper 模型(dev.sh setup,或 bash scripts/fetch-models.sh)"
  [ -x "$ROOT/companion/.venv/bin/python" ] && ok "companion 虚拟环境" || miss "companion 虚拟环境(dev.sh setup)"
  if command -v adb >/dev/null 2>&1 || [ -n "${s:-}" ]; then
    local d; d="$(PATH="${s:-}/platform-tools:$PATH" adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1}' | tr '\n' ' ')"
    [ -n "$d" ] && ok "已连接设备: $d" || say "  [--]   没有连接的设备(单元测试不需要)"
  fi
}

cmd_setup() {
  need_env
  say "==> STT 库和模型"
  ls app/src/main/jniLibs/arm64-v8a/*.so >/dev/null 2>&1 || bash scripts/fetch-sherpa.sh libs
  ls app/src/main/assets/models/*.bin >/dev/null 2>&1 || bash scripts/fetch-models.sh

  say "==> companion 虚拟环境"
  if [ ! -x companion/.venv/bin/python ]; then
    if command -v uv >/dev/null 2>&1; then
      uv venv --python 3.12 companion/.venv
      uv pip install --python companion/.venv/bin/python -r companion/requirements.txt
    else
      python3 -m venv companion/.venv
      companion/.venv/bin/pip install -r companion/requirements.txt
    fi
  fi

  say "==> 模拟器和系统镜像"
  if [ ! -x "$ANDROID_HOME/emulator/emulator" ] || [ ! -d "$ANDROID_HOME/system-images/android-34/google_apis/x86_64" ]; then
    # 不自动接受许可:有没接受过的许可时这里会失败,请自己跑 sdkmanager --licenses 看过再接受
    sdkmanager --install emulator "$SYSIMG" < /dev/null
  fi
  if ! "$ANDROID_HOME/emulator/emulator" -list-avds 2>/dev/null | grep -qx "$AVD"; then
    echo no | "$ANDROID_HOME/cmdline-tools/latest/bin/avdmanager" create avd -n "$AVD" -k "$SYSIMG" -d pixel_6
  fi
  # 默认的 1.5 GB 内存 / 800 MB 数据分区装不下带模型的 debug 包
  local cfg="$HOME/.android/avd/$AVD.avd/config.ini"
  if [ -f "$cfg" ]; then
    sed -i -e 's/^hw.ramSize=.*/hw.ramSize=3072M/' -e 's/^disk.dataPartition.size=.*/disk.dataPartition.size=8G/' \
           -e 's/^vm.heapSize=.*/vm.heapSize=384M/' -e 's/^hw.keyboard=.*/hw.keyboard=yes/' "$cfg"
  fi
  say "==> 完成。再跑一次 'bash scripts/dev.sh doctor' 看还缺什么"
}

cmd_test() {
  need_env
  local rc=0
  gradle :app:testDebugUnitTest "$@" || rc=$?
  python3 -I - "$ROOT/app/build/test-results/testDebugUnitTest" <<'PY' || true
import glob, sys, xml.etree.ElementTree as ET
total = bad = 0
for path in sorted(glob.glob(sys.argv[1] + "/*.xml")):
    root = ET.parse(path).getroot()
    total += int(root.get("tests"))
    for case in root.findall("testcase"):
        for kind in ("failure", "error"):
            node = case.find(kind)
            if node is not None:
                bad += 1
                print("  失败: %s.%s\n        %s" % (root.get("name").split(".")[-1], case.get("name"), (node.get("message") or "")[:300]))
print("单元测试: %d 个,失败 %d 个" % (total, bad))
PY
  return $rc
}

cmd_build() {
  need_env
  gradle :app:assembleDebug "$@"
  say "APK: $APK ($(du -h "$APK" | cut -f1))"
}

cmd_companion_test() {
  [ -x companion/.venv/bin/python ] || die "没有 companion 虚拟环境,先跑 'bash scripts/dev.sh setup'"
  ( cd companion && .venv/bin/python -m tests.smoke_test && .venv/bin/python -m tests.link_test && .venv/bin/python -m tests.household_test && .venv/bin/python -m tests.archive_test && .venv/bin/python -m tests.recordtools_test && .venv/bin/python -m tests.notewriter_test && .venv/bin/python -m tests.people_test && .venv/bin/python -m tests.timeresolve_test && .venv/bin/python -m tests.ask_test && .venv/bin/python -m tests.replylimits_test && .venv/bin/python -m tests.oggfix_test && .venv/bin/python -m tests.web_test && .venv/bin/python -m tests.speech_test && .venv/bin/python -m tests.speech_node_test && .venv/bin/python -m tests.repass_test && .venv/bin/python -m tests.web_speech_test )
  # 碰头点只依赖 aiohttp,借 companion 的虚拟环境跑它的自检;没装 aiohttp(没装直连的依赖)就跳过
  if companion/.venv/bin/python -c "import aiohttp" 2>/dev/null; then
    companion/.venv/bin/python meeting-point/selftest.py
  else
    echo "跳过碰头点自检:companion 的虚拟环境里没有 aiohttp"
  fi
}

cmd_companion_link() {
  [ -x companion/.venv/bin/python ] || die "没有 companion 虚拟环境,先跑 'bash scripts/dev.sh setup'"
  ( cd companion && exec .venv/bin/python -m aac_companion.link "$@" )
}

cmd_companion_run() {
  [ -x companion/.venv/bin/python ] || die "没有 companion 虚拟环境,先跑 'bash scripts/dev.sh setup'"
  say "companion 会监听 0.0.0.0:8765 并在局域网广播(mDNS)。Ctrl-C 结束。"
  ( cd companion && exec .venv/bin/python -m aac_companion "$@" )
}

cmd_check() {
  need_env
  cmd_test
  say "==> release 编译"
  gradle :app:compileReleaseKotlin -q
  say "==> companion 冒烟测试 + 直连测试 + 碰头点自检"
  cmd_companion_test | grep -E "^(✅|跳过)"
  say "==> check 通过"
}

emu_running() { adb devices 2>/dev/null | grep -q "^$EMU_SERIAL[[:space:]]"; }

cmd_emu() {
  need_env
  local emulator="$ANDROID_HOME/emulator/emulator"
  case "${1:-status}" in
    start)
      [ -x "$emulator" ] || die "没装模拟器,先跑 'bash scripts/dev.sh setup'"
      if emu_running; then say "模拟器已在运行($EMU_SERIAL)"; else
        mkdir -p "$STATE_DIR"
        local flags="-avd $AVD -no-window -no-audio -no-boot-anim -gpu swiftshader_indirect -memory 3072 -cores 2 ${AAC_EMU_FLAGS:-}"
        local wait_s=420
        case "$(kvm_mode)" in
          direct) nohup "$emulator" $flags > "$STATE_DIR/emulator.log" 2>&1 & ;;
          sg)     nohup sg kvm -c "$emulator $flags" > "$STATE_DIR/emulator.log" 2>&1 & ;;
          none)
            if [ "${AAC_EMU_NO_ACCEL:-0}" = 1 ]; then
              say "没有 KVM:用纯软件模拟(-accel off)。启动要几十分钟,而且可能慢到系统服务被看门狗反复重启、装不了 App —— 只是试试,别指望"
              ANDROID_I_WANT_MY_TCG=yes nohup "$emulator" $flags -accel off > "$STATE_DIR/emulator.log" 2>&1 &
              wait_s=3600
            else
              die "没有 KVM 权限,模拟器起不来。一次性修复: sudo usermod -aG kvm $(id -un)(之后直接重跑本命令即可)"
            fi ;;
        esac
        say "模拟器启动中(日志: $STATE_DIR/emulator.log)…"
        local t=0
        until [ "$(adb -s "$EMU_SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; do
          sleep 5; t=$((t + 5))
          if ! pgrep -f "qemu-system.*-avd $AVD|emulator.*-avd $AVD" >/dev/null; then
            tail -5 "$STATE_DIR/emulator.log" >&2; die "模拟器进程退出了"
          fi
          [ "$t" -lt "$wait_s" ] || die "等了 ${wait_s}s 还没启动完,看 $STATE_DIR/emulator.log"
        done
        say "模拟器就绪: $EMU_SERIAL(启动用了 ${t}s)"
      fi ;;
    stop)
      if emu_running; then adb -s "$EMU_SERIAL" emu kill >/dev/null; say "已让模拟器关机"; else say "模拟器没在运行"; fi ;;
    status)
      if emu_running; then
        say "运行中: $EMU_SERIAL  Android $(adb -s "$EMU_SERIAL" shell getprop ro.build.version.release | tr -d '\r')  ABI $(adb -s "$EMU_SERIAL" shell getprop ro.product.cpu.abilist | tr -d '\r')"
      else say "模拟器没在运行(KVM: $(kvm_mode))"; fi ;;
    *) die "用法: dev.sh emu start|stop|status" ;;
  esac
}

cmd_install() {
  need_env
  local allow=0; [ "${1:-}" = "--phone" ] && allow=1
  local serial; serial="$(pick_device "$allow")"
  # 每次都先构建(增量,没改动时几秒):只在 APK 不存在时才构建,会悄悄装上旧版本
  gradle :app:assembleDebug
  # -r 覆盖安装,保留 App 数据;绝不卸载
  adb -s "$serial" install -r "$APK"
}

cmd_device_test() {
  need_env
  local allow=0; [ "${1:-}" = "--phone" ] && { allow=1; shift; }
  local serial; serial="$(pick_device "$allow")"
  gradle :app:assembleDebug :app:assembleDebugAndroidTest
  # 手动安装 + am instrument,而不是 Gradle 的 connectedAndroidTest:后者跑完会卸载 App,把设备上的数据一起带走
  adb -s "$serial" install -r "$APK" >/dev/null
  adb -s "$serial" install -r "$TEST_APK" >/dev/null
  mkdir -p "$STATE_DIR"
  local out="$STATE_DIR/device-test.log"
  adb -s "$serial" shell am instrument -w "$@" "$TEST_ID/androidx.test.runner.AndroidJUnitRunner" | tee "$out"
  if grep -q '^OK (' "$out" && ! grep -q 'FAILURES!!!\|INSTRUMENTATION_FAILED\|Process crashed' "$out"; then
    say "设备测试通过($serial): $(grep '^OK (' "$out")"
  else
    die "设备测试失败($serial),完整输出在 $out"
  fi
}

cmd_action() {
  need_env
  [ $# -ge 1 ] || die "用法: dev.sh action <名字> [am 参数…],如: dev.sh action records_search --es q 预算"
  local name="$1"; shift
  local serial; serial="$(pick_device 1)"
  # --activity-single-top:App 已经开着时也把动作送到(否则 Android 14 只把窗口提到前面,不送新的 intent)
  adb -s "$serial" shell am start --activity-single-top -n "$MAIN_ACTIVITY" --es aac_action "$name" "$@"
  say "结果在日志里: bash scripts/dev.sh logcat"
}

cmd_logcat() {
  need_env
  local serial; serial="$(pick_device 1)"
  local pid; pid="$(adb -s "$serial" shell pidof "$APP_ID" | tr -d '\r')"
  [ -n "$pid" ] || die "App 没在运行"
  adb -s "$serial" logcat --pid="$pid" "$@"
}

case "${1:-help}" in
  doctor)         shift; cmd_doctor "$@" ;;
  setup)          shift; cmd_setup "$@" ;;
  test)           shift; cmd_test "$@" ;;
  build)          shift; cmd_build "$@" ;;
  companion-test) shift; cmd_companion_test "$@" ;;
  companion-run)  shift; cmd_companion_run "$@" ;;
  companion-link) shift; cmd_companion_link "$@" ;;
  check)          shift; cmd_check "$@" ;;
  emu)            shift; cmd_emu "$@" ;;
  install)        shift; cmd_install "$@" ;;
  device-test)    shift; cmd_device_test "$@" ;;
  action)         shift; cmd_action "$@" ;;
  logcat)         shift; cmd_logcat "$@" ;;
  help|-h|--help) sed -n '2,22p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//' ;;
  *) die "不认识的命令 '$1'。看 'bash scripts/dev.sh help'" ;;
esac
