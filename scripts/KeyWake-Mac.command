#!/usr/bin/env bash
set -euo pipefail

# macOS exFAT U 盘默认可能受挂载权限限制，复制到 /tmp 秒启，退出自动清理做到真·零残留
USB_ROOT="$(cd "$(dirname "$0")" && pwd)"
ARCH="$(uname -m)"
if [ "$ARCH" = "arm64" ]; then
  SRC_BIN="$USB_ROOT/.keywake/keywake-mac-arm64"
else
  SRC_BIN="$USB_ROOT/.keywake/keywake-mac-amd64"
fi
KEY_FILE="$USB_ROOT/.keywake/key.json"

TMP_DIR="$(mktemp -d /tmp/keywake.XXXXXX)"
cleanup() {
  rm -rf "$TMP_DIR"
}
trap cleanup EXIT INT TERM

cp "$SRC_BIN" "$TMP_DIR/keywake"
chmod +x "$TMP_DIR/keywake"
"$TMP_DIR/keywake" -key "$KEY_FILE" -usb "$USB_ROOT"
