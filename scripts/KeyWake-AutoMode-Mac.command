#!/usr/bin/env bash
# KeyWake macOS 自动/手动模式设置工具（位于 U 盘 KeyWake 外层，与启动脚本同级）
set -u

KW_DIR="$(cd "$(dirname "$0")" && pwd)"
AUTO_DIR="$HOME/.keywake-auto"
PLIST="$HOME/Library/LaunchAgents/com.mai.keywake.automount.plist"

is_auto_enabled() {
  [ -f "$PLIST" ]
}

install_auto() {
  mkdir -p "$AUTO_DIR" "$HOME/Library/LaunchAgents"
  cp "$KW_DIR/bin/prompt-mac.js" "$AUTO_DIR/prompt-mac.js"
  cp "$KW_DIR/bin/watch-mac.sh" "$AUTO_DIR/watch-mac.sh"
  chmod +x "$AUTO_DIR/watch-mac.sh"

  cat > "$PLIST" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key>
  <string>com.mai.keywake.automount</string>
  <key>ProgramArguments</key>
  <array>
    <string>/bin/bash</string>
    <string>$AUTO_DIR/watch-mac.sh</string>
  </array>
  <key>WatchPaths</key>
  <array>
    <string>/Volumes</string>
  </array>
  <key>RunAtLoad</key>
  <false/>
</dict>
</plist>
EOF

  launchctl unload "$PLIST" >/dev/null 2>&1 || true
  launchctl load "$PLIST" >/dev/null 2>&1 || true
  rm -f /tmp/keywake_usb_present
  echo ""
  echo "  ● 已切换为【自动模式】！"
  echo "    - 零后台常驻占用（利用 macOS 系统 WatchPaths 监听 U 盘插入）"
  echo "    - 下次插入此 U 盘将自动弹出「今天要演讲嘛！」"
  echo "    - 键盘直接敲 Enter 立即进入连接，点右上角 × 或按 Esc 当无事发生。"
  echo ""
}

uninstall_auto() {
  launchctl unload "$PLIST" >/dev/null 2>&1 || true
  rm -f "$PLIST" /tmp/keywake_usb_present
  rm -rf "$AUTO_DIR"
  echo ""
  echo "  ● 已切回【手动模式】并清理全部监听配置（本机 100% 零残留）。"
  echo "    下次演讲请直接双击 KeyWake-Mac.command 启动。"
  echo ""
}

while true; do
  clear
  echo "============================================================"
  echo "  ● KEYWAKE — 插盘自动唤醒模式设置 (macOS)"
  echo "============================================================"
  if is_auto_enabled; then
    echo "  当前状态 : ● 【自动模式】已开启（插 U 盘自动弹「今天要演讲嘛！」）"
  else
    echo "  当前状态 : ○ 【手动模式】（需要双击 KeyWake-Mac.command 启动）"
  fi
  echo "------------------------------------------------------------"
  echo "  [1] 开启自动模式（插盘自动弹窗 · Enter 直接开连 · × 无事发生）"
  echo "  [2] 切回手动模式（彻底卸载本机监听，还原 100% 零残留）"
  echo "  [3] 立即预览「今天要演讲嘛！」弹窗效果"
  echo "  [0] 退出"
  echo "============================================================"
  printf "请输入选项 [1/2/3/0]: "
  read -r choice
  case "$choice" in
    1)
      install_auto
      printf "按任意键继续..."
      read -r _
      ;;
    2)
      uninstall_auto
      printf "按任意键继续..."
      read -r _
      ;;
    3)
      echo ""
      echo "正在弹出预览窗口（按 Enter 直接进入连接，点 × 或按 Esc 取消）..."
      if osascript -l JavaScript "$KW_DIR/bin/prompt-mac.js"; then
        echo "● 你按下了 Enter！正在立即启动 KeyWake 连接..."
        nohup bash "$KW_DIR/KeyWake-Mac.command" >/tmp/keywake-autostart.log 2>&1 &
        sleep 1
        exit 0
      else
        echo "○ 已关闭弹窗（无事发生）。"
        sleep 1
      fi
      ;;
    0)
      exit 0
      ;;
  esac
done
