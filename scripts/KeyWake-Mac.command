#!/usr/bin/env bash
set -euo pipefail

# 自动清理上次可能残留的旧 KeyWake 后台进程，避免端口冲突
pkill -f "/tmp/keywake\." 2>/dev/null || true
sleep 0.2

KW_DIR="$(cd "$(dirname "$0")" && pwd)"
USB_ROOT="$(cd "$KW_DIR/.." && pwd)"
ARCH="$(uname -m)"
if [ "$ARCH" = "arm64" ]; then
  SRC_BIN="$KW_DIR/bin/keywake-mac-arm64"
else
  SRC_BIN="$KW_DIR/bin/keywake-mac-amd64"
fi
KEY_FILE="$KW_DIR/bin/key.json"

TMP_DIR="$(mktemp -d /tmp/keywake.XXXXXX)"
cleanup() {
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT INT TERM

cp "$SRC_BIN" "$TMP_DIR/keywake"
chmod +x "$TMP_DIR/keywake"
"$TMP_DIR/keywake" -key "$KEY_FILE" -usb "$USB_ROOT"
