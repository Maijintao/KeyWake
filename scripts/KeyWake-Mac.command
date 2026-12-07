#!/usr/bin/env bash
set -euo pipefail

# 拷贝到 /tmp 秒启，退出自动清理做到真·零残留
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
