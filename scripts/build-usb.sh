#!/usr/bin/env bash
set -euo pipefail

# KeyWake v0.5 一键构建脚本（含零配置跨网自动反代 cloudflared + 同源密钥注入 Android APK）
# 用法: ./scripts/build-usb.sh [/Volumes/你的U盘]

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
USB_TARGET="${1:-}"
DIST="$ROOT/dist"
TP="$ROOT/third_party"
KEY_LOCAL="$ROOT/.keywake/key.json"

mkdir -p "$DIST" "$TP" "$ROOT/.keywake" "$ROOT/android/assets"

if [ ! -f "$KEY_LOCAL" ]; then
  python3 - <<PY
import json, secrets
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

echo "[1/3] 零 CGO 交叉编译 Mac(ARM64 + AMD64) 与 Windows(AMD64) 单文件核心..."
(cd "$ROOT" && CGO_ENABLED=0 GOOS=darwin GOARCH=arm64 go build -ldflags="-s -w" -o "$DIST/keywake-mac-arm64" ./agent)
(cd "$ROOT" && CGO_ENABLED=0 GOOS=darwin GOARCH=amd64 go build -ldflags="-s -w" -o "$DIST/keywake-mac-amd64" ./agent)
(cd "$ROOT" && CGO_ENABLED=0 GOOS=windows GOARCH=amd64 go build -ldflags="-s -w" -o "$DIST/keywake-win-amd64.exe" ./agent)

echo "[2/3] 注入同源钥匙并编译 OPPO Pad Mini v0.5 跨网双模硬件投屏 APK..."
cp "$KEY_LOCAL" "$ROOT/android/assets/default_key.json"
chmod +x "$ROOT/android/build.sh" "$ROOT/scripts/KeyWake-Mac.command"
"$ROOT/android/build.sh" --install
cp "$ROOT/android/build/KeyWake.apk" "$DIST/KeyWake.apk"

if [ -n "$USB_TARGET" ] && [ -d "$USB_TARGET" ]; then
  KW_OUT="$USB_TARGET/KeyWake"
  echo "[3/3] 正在整洁部署至 U 盘单一文件夹: $KW_OUT ..."
  mkdir -p "$KW_OUT/bin"
  cp "$DIST/keywake-mac-arm64" "$KW_OUT/bin/"
  cp "$DIST/keywake-mac-amd64" "$KW_OUT/bin/"
  cp "$DIST/keywake-win-amd64.exe" "$KW_OUT/bin/"
  [ -f "$TP/cloudflared-mac-arm64" ] && [ ! -f "$KW_OUT/bin/cloudflared-mac-arm64" ] && cp "$TP/cloudflared-mac-arm64" "$KW_OUT/bin/"
  [ -f "$TP/cloudflared-win-amd64.exe" ] && [ ! -f "$KW_OUT/bin/cloudflared-win-amd64.exe" ] && cp "$TP/cloudflared-win-amd64.exe" "$KW_OUT/bin/"
  cp "$KEY_LOCAL" "$KW_OUT/bin/key.json"
  cp "$DIST/KeyWake.apk" "$KW_OUT/bin/KeyWake.apk"
  cp "$ROOT/scripts/prompt-mac.js" "$KW_OUT/bin/prompt-mac.js"
  cp "$ROOT/scripts/watch-mac.sh" "$KW_OUT/bin/watch-mac.sh"
  cp "$ROOT/scripts/prompt-win.ps1" "$KW_OUT/bin/prompt-win.ps1"
  cp "$ROOT/scripts/watch-win.ps1" "$KW_OUT/bin/watch-win.ps1"
  cp "$ROOT/scripts/setup-win.ps1" "$KW_OUT/bin/setup-win.ps1"
  cp "$ROOT/scripts/KeyWake-Win.bat" "$KW_OUT/KeyWake-Win.bat"
  cp "$ROOT/scripts/KeyWake-Mac.command" "$KW_OUT/KeyWake-Mac.command"
  cp "$ROOT/scripts/KeyWake-AutoMode-Win.bat" "$KW_OUT/KeyWake-AutoMode-Win.bat"
  cp "$ROOT/scripts/KeyWake-AutoMode-Mac.command" "$KW_OUT/KeyWake-AutoMode-Mac.command"
  chmod +x "$KW_OUT/KeyWake-Mac.command" "$KW_OUT/KeyWake-AutoMode-Mac.command" "$KW_OUT/bin/watch-mac.sh" 2>/dev/null || true
  dot_clean -m "$KW_OUT" 2>/dev/null || true
  rm -f "$USB_TARGET/._KeyWake" 2>/dev/null || true
  echo "U 盘部署完成！所有文件已整洁收拢至 $KW_OUT/"
fi

echo "ALL_DONE: $DIST"
