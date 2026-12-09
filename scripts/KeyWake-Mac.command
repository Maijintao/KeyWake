#!/usr/bin/env bash
set -euo pipefail

# 自动清理残留的旧 KeyWake 与临时隧道进程
pkill -f "/tmp/keywake\." 2>/dev/null || true
sleep 0.15

KW_DIR="$(cd "$(dirname "$0")" && pwd)"
USB_ROOT="$(cd "$KW_DIR/.." && pwd)"
ARCH="$(uname -m)"
if [ "$ARCH" = "arm64" ]; then
  SRC_BIN="$KW_DIR/bin/keywake-mac-arm64"
  SRC_CF="$KW_DIR/bin/cloudflared-mac-arm64"
else
  SRC_BIN="$KW_DIR/bin/keywake-mac-amd64"
  SRC_CF="$KW_DIR/bin/cloudflared-mac-amd64"
fi
KEY_FILE="$KW_DIR/bin/key.json"

TMP_DIR="$(mktemp -d /tmp/keywake.XXXXXX)"
cleanup() {
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT INT TERM

# 仅拷贝瘦身后的核心二进制（~6.5MB），不再预拷贝 38MB cloudflared，慢速 USB 2.0 U 盘启动提速 7 倍！
cp "$SRC_BIN" "$TMP_DIR/keywake"
chmod +x "$TMP_DIR/keywake"
if [ -f "$SRC_CF" ]; then
  "$TMP_DIR/keywake" -key "$KEY_FILE" -usb "$USB_ROOT" -cf "$SRC_CF"
else
  "$TMP_DIR/keywake" -key "$KEY_FILE" -usb "$USB_ROOT"
fi
