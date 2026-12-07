# KeyWake

> **一根 U 盘即数字钥匙：插入任意 Windows / macOS 电脑，双击即唤醒你预先绑定的 Pad 秒速接管显示、触控/手写笔操控与双向极速文件传输，拔盘零残留。**

## 核心特性
- **预绑定身份自动认主（零扫码）**：U 盘内预存 `.keywake/key.json` 加密钥匙；插入电脑启动后自动广播 HMAC-SHA256 签名信标，只有已绑定的专属 Pad 会瞬间认主并全屏接管。
- **双端零安装、拔盘零残留**：Go 单文件静态编译，Windows 纯原生 Win32 API（零 CGO / 零驱动），macOS 原生 CoreGraphics，退出即释放所有进程。
- **答辩级清晰与跟手**：动态双模画质引擎——滑动翻页优先高帧率流畅跟手，画面停稳 240ms 自动补发超清锐利关键帧，PPT 公式与代码纤毫毕现。
- **答辩专属控制台**：内置 PPT 翻页胶囊、触屏/手写笔红点激光笔与临时批注、侧边文件抽屉（一键拉取电脑文件，或从 Pad 甩文件到讲台桌面并自动打开）、双向实时剪贴板同步。
- **跨平台全兼容**：配套 Android 原生客户端（自动雷达认主 + 极简黑红 UI），同时内嵌极简 Web/PWA 控制台，iPad/手机浏览器零安装同样可用。

## 仓库目录
- `agent/`：跨平台 Go 电脑端核心（Windows / macOS 单文件编译，零第三方 Go 依赖）
- `android/`：Android 平板原生接管端（Nothing 工业黑红极简风格）
- `scripts/`：U 盘一键部署与双平台免安装启动脚本（`KeyWake-Win.bat` / `KeyWake-Mac.command`）
- `ARCHITECTURE.md`：协议规范、安全鉴权与画质传输架构设计

## 快速构建并部署到 U 盘
```bash
# 一键编译 macOS / Windows 电脑端 + Android 客户端并写入已挂载的 U 盘
./scripts/build-usb.sh /Volumes/你的U盘名
```
