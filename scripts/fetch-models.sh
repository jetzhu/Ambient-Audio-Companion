#!/usr/bin/env bash
# Fetch Whisper.cpp 模型到 assets/models/(Linux/macOS 版,Windows 用 .ps1)。
# .gitignore 排除了 assets/models/;clone 后首次构建前跑一次。

set -euo pipefail

declare -a MODELS=(
    "ggml-base-q5_1.bin|https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-base-q5_1.bin"
    "ggml-tiny-q5_1.bin|https://huggingface.co/ggerganov/whisper.cpp/resolve/main/ggml-tiny-q5_1.bin"
)

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEST_DIR="$SCRIPT_DIR/../app/src/main/assets/models"
mkdir -p "$DEST_DIR"

for entry in "${MODELS[@]}"; do
    name="${entry%%|*}"
    url="${entry##*|}"
    dest="$DEST_DIR/$name"
    if [[ -f "$dest" ]]; then
        size_mb=$(du -m "$dest" | cut -f1)
        echo "[skip] $name 已存在 (${size_mb} MB)"
        continue
    fi
    echo "[fetch] $name <- $url"
    curl -L -o "$dest" "$url"
    size_mb=$(du -m "$dest" | cut -f1)
    echo "[done]  $name (${size_mb} MB)"
done

echo
echo "所有模型就位。可以跑 ./gradlew assembleDebug 了。"
