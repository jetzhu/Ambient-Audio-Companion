#!/usr/bin/env bash
# 取 sherpa-onnx 端侧流式 STT 所需的二进制(不进 git):
#   1) 预编译 native 库 (.so) → app/src/main/jniLibs/arm64-v8a/
#   2) 双语 zh-en 流式模型(int8)→ adb push 到设备 externalFilesDir/models/sherpa-stream-zh-en/
#
# 用法:
#   bash scripts/fetch-sherpa.sh           # 取库 + (若连了设备)推模型
#   bash scripts/fetch-sherpa.sh libs      # 只取 native 库
#   bash scripts/fetch-sherpa.sh model     # 只推模型(需 adb 设备)
#
# 版本锁定:sherpa-onnx v1.13.2(Kotlin API 在 com/k2fsa/ 里,改版本要同步更新)。
set -euo pipefail

SHERPA_VER="v1.13.2"
MODEL="sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JNILIBS="$ROOT/app/src/main/jniLibs/arm64-v8a"
# 设备上的模型目录(debug 包)。release 包改成 com.jetzhu.aac
DEVICE_MODEL_DIR="/sdcard/Android/data/com.jetzhu.aac.debug/files/models/sherpa-stream-zh-en"

fetch_libs() {
  echo "==> 取 sherpa-onnx $SHERPA_VER native 库 (arm64-v8a)"
  local tmp; tmp="$(mktemp -d)"
  curl -sL -o "$tmp/sherpa.tar.bz2" \
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/$SHERPA_VER/sherpa-onnx-$SHERPA_VER-android.tar.bz2"
  ( cd "$tmp" && tar xjf sherpa.tar.bz2 ./jniLibs/arm64-v8a )
  mkdir -p "$JNILIBS"
  cp "$tmp/jniLibs/arm64-v8a/"*.so "$JNILIBS/"
  rm -rf "$tmp"
  echo "    → $JNILIBS"
  ls -1 "$JNILIBS"
}

push_model() {
  echo "==> 取双语流式模型并 adb push 到设备"
  command -v adb >/dev/null || { echo "adb 不在 PATH,跳过推模型"; return 1; }
  adb get-state >/dev/null 2>&1 || { echo "无 adb 设备,跳过推模型"; return 1; }
  local tmp; tmp="$(mktemp -d)"
  curl -sL -o "$tmp/model.tar.bz2" \
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$MODEL.tar.bz2"
  ( cd "$tmp" && tar xjf model.tar.bz2 )
  adb shell mkdir -p "$DEVICE_MODEL_DIR"
  for f in encoder-epoch-99-avg-1.int8.onnx decoder-epoch-99-avg-1.onnx \
           joiner-epoch-99-avg-1.int8.onnx tokens.txt; do
    adb push "$tmp/$MODEL/$f" "$DEVICE_MODEL_DIR/$f"
  done
  rm -rf "$tmp"
  echo "    → $DEVICE_MODEL_DIR"
}

case "${1:-all}" in
  libs)  fetch_libs ;;
  model) push_model ;;
  all)   fetch_libs; push_model || true ;;
  *) echo "用法: $0 [libs|model|all]"; exit 1 ;;
esac
echo "done."
