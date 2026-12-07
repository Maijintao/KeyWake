#!/usr/bin/env bash
set -euo pipefail

# 一键构建 KeyWake 全平台产物（macOS arm64/amd64 + Windows amd64 + 预绑定同源钥匙的 Android APK）
# 用法: ./scripts/build-usb.sh [/Volumes/你的U盘]

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
USB_TARGET="${1:-}"
DIST="$ROOT/dist"
KEY_LOCAL="$ROOT/.keywake/key.json"

mkdir -p "$DIST" "$ROOT/.keywake" "$ROOT/android/assets"

# 1. 若本地尚无专属钥匙，则自动铸造一把高熵同源钥匙（同时写入 U 盘与 Pad APK）
if [ ! -f "$KEY_LOCAL" ]; then
  python3 - <<PY
import json, os, secrets
id_hex = secrets.token_hex(4).upper()
cfg = {
    "key_id": f"KW-{id_hex[:4]}-{id_hex[4:]}",
    "secret": secrets.token_hex(32),
    "pad_name": "OPPO Pad Mini",
    "port": 19731
}
with open("$KEY_LOCAL", "w", encoding="utf-8") as f:
    json.dump(cfg, f, indent=2, ensure_ascii=False)
print("已铸造专属钥匙:", cfg["key_id"])
PY
fi

# 2. 编译跨平台电脑端单文件核心
echo "[1/3] 编译 macOS (arm64 + amd64) 与 Windows (amd64) 单文件核心..."
(cd "$ROOT" && CGO_ENABLED=1 GOOS=darwin GOARCH=arm64 go build -ldflags="-s -w" -o "$DIST/keywake-mac-arm64" ./agent)
(cd "$ROOT" && CGO_ENABLED=0 GOOS=windows GOARCH=amd64 go build -ldflags="-s -w" -o "$DIST/keywake-win-amd64.exe" ./agent)

# 3. 将同源钥匙注入 Android 客户端并编译 APK
echo "[2/3] 注入同源钥匙并编译 OPPO Pad Mini 原生客户端 APK..."
cp "$KEY_LOCAL" "$ROOT/android/assets/default_key.json"
chmod +x "$ROOT/android/build.sh" "$ROOT/scripts/KeyWake-Mac.command"
"$ROOT/android/build.sh"
cp "$ROOT/android/build/KeyWake.apk" "$DIST/KeyWake.apk"

# 4. 可选：直接增量写入插入的 U 盘（绝不触碰 U 盘原有文件）
if [ -n "$USB_TARGET" ] && [ -d "$USB_TARGET" ]; then
  echo "[3/3] 正在部署 KeyWake 到 U 盘: $USB_TARGET ..."
  mkdir -p "$USB_TARGET/.keywake"
  cp "$DIST/keywake-mac-arm64" "$USB_TARGET/.keywake/"
  cp "$DIST/keywake-win-amd64.exe" "$USB_TARGET/.keywake/"
  cp "$KEY_LOCAL" "$USB_TARGET/.keywake/key.json"
  cp "$ROOT/scripts/KeyWake-Win.bat" "$USB_TARGET/KeyWake-Win.bat"
  cp "$ROOT/scripts/KeyWake-Mac.command" "$USB_TARGET/KeyWake-Mac.command"
  chmod +x "$USB_TARGET/KeyWake-Mac.command" 2>/dev/null || true
  cp "$DIST/KeyWake.apk" "$USB_TARGET/.keywake/KeyWake.apk"
  echo "U 盘部署完成！根目录已生成 KeyWake-Win.bat 与 KeyWake-Mac.command。"
fi

echo "ALL_DONE: 产物目录 $DIST"
