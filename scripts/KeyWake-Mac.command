#!/usr/bin/env bash
set -euo pipefail

# 自动清理残留的旧 KeyWake 与临时隧道进程
pkill -f "/tmp/keywake\." 2>/dev/null || true
sleep 0.2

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

cp "$SRC_BIN" "$TMP_DIR/keywake"
chmod +x "$TMP_DIR/keywake"
CF_ARG=()
if [ -f "$SRC_CF" ]; then
  cp "$SRC_CF" "$TMP_DIR/cloudflared"
  chmod +x "$TMP_DIR/cloudflared"
  CF_ARG=(-cf "$TMP_DIR/cloudflared")
fi
"$TMP_DIR/keywake" -key "$KEY_FILE" -usb "$USB_ROOT" "${CF_ARG[@]}"
