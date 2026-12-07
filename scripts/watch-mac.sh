#!/usr/bin/env bash
# KeyWake macOS 插盘自动检测守护脚本（由 launchd WatchPaths: /Volumes 零常驻按需唤醒）
set -u

AUTO_DIR="$HOME/.keywake-auto"
STATE_FILE="/tmp/keywake_usb_present"
LOCK_DIR="/tmp/keywake_prompt.lock"

# 查找当前已挂载且带有 KeyWake/bin/key.json 的专属 U 盘
FOUND_KW=""
for vol in /Volumes/*; do
  if [ -f "$vol/KeyWake/bin/key.json" ] && [ -f "$vol/KeyWake/KeyWake-Mac.command" ]; then
    FOUND_KW="$vol/KeyWake"
    break
  fi
done

# 若 U 盘已拔出，清理标记退出，等待下次插盘重新唤醒
if [ -z "$FOUND_KW" ]; then
  rm -f "$STATE_FILE"
  exit 0
fi

# 若本次插盘已经弹过一次框，或者 KeyWake 正在运行中，绝不重复打扰
if [ -f "$STATE_FILE" ]; then
  exit 0
fi
if pgrep -f "/tmp/keywake\." >/dev/null 2>&1; then
  touch "$STATE_FILE"
  exit 0
fi

# 简单文件锁防止 /Volumes 连续事件并发弹出两个窗口
if ! mkdir "$LOCK_DIR" 2>/dev/null; then
  exit 0
fi
trap 'rmdir "$LOCK_DIR" 2>/dev/null || true' EXIT
touch "$STATE_FILE"

# 弹出 Nothing 黑红原生弹窗：“今天要演讲嘛！”（Enter=0 连接，×/Esc=1 无事发生）
PROMPT_JS="$AUTO_DIR/prompt-mac.js"
[ -f "$FOUND_KW/bin/prompt-mac.js" ] && PROMPT_JS="$FOUND_KW/bin/prompt-mac.js"

if osascript -l JavaScript "$PROMPT_JS"; then
  # 用户敲了 Enter 或点击“开始连接” → 直接进入 KeyWake 连接！
  nohup bash "$FOUND_KW/KeyWake-Mac.command" >/tmp/keywake-autostart.log 2>&1 &
fi
