# KeyWake 架构设计文档

## 1. 整体拓扑与零残留原则

```
[ KeyWake U 盘 (exFAT) ]
 ├── KeyWake-Win.bat          --> 启动隐藏目录中的 keywake-win-amd64.exe
 ├── KeyWake-Mac.command      --> 拷至 /tmp 秒启 keywake-mac，退出自动删除 /tmp 副本
 └── .keywake/
      ├── key.json            --> 预绑定 Pad 身份钥匙 (key_id + 256-bit secret)
      ├── keywake-win-amd64.exe
      └── keywake-mac-arm64
```

目标电脑不需要安装任何运行时（Python / Node / 虚拟显卡驱动），退出窗口即彻底释放进程，不写注册表与持久化系统目录。

## 2. 预绑定身份自动认主协议

1. **身份凭证 (`key.json`)**：
   - `key_id`：如 `KW-A1B2-C3D4`，唯一标识这把 U 盘钥匙；
   - `secret`：32 字节随机主密钥（Hex 编码），仅保存在 U 盘与已绑定的 Pad 本地安全存储中。
2. **局域网零扫码发现（UDP 19730）**：
   - 电脑端启动后每 `800ms` 向所有活跃局域网接口广播加密信标：
     ```json
     {
       "v": 1,
       "key_id": "KW-A1B2-C3D4",
       "host": "Classroom-PC",
       "os": "windows",
       "ips": ["192.168.1.25"],
       "port": 19731,
       "ts": 1733570000,
       "sig": "hmac_sha256(secret, key_id|ts|port)"
     }
     ```
   - Pad 客户端监听 `UDP 19730`，收到信标后比对 `key_id`、校验时间戳窗口（±60s 防重放）并验证 `HMAC-SHA256` 签名；通过后毫秒级自动发起连接，跳过扫码与手动输 IP。
3. **会话令牌鉴权**：
   - 所有控制 WebSocket 与文件/剪贴板 REST API 均要求携带 `token = HMAC-SHA256(secret, "session|" + key_id)`，阻断同局域网未授权设备访问。

## 3. 画面清晰度与滑动流畅度（双模动态帧引擎）

- **采集层**：
  - Windows：纯 `syscall` 调用 `user32.dll` / `gdi32.dll`（开启 `SetProcessDPIAware` 防止高分屏坐标漂移），直接抓取 BGRA 显存像素；
  - macOS：原生 `CoreGraphics` (`CGDisplayCreateImage`) 直接读取显存像素，C 层高速下采样。
- **双模编码策略**：
  - **静止跳过**：对采样像素计算快速 FNV-1a 哈希，画面未变化时不重复发帧；
  - **动态流畅帧**：检测画面变化时立刻推送流畅帧（`maxW=1440`, `JPEG Q62`），优先保障翻页、拖动和滚动的跟手度；
  - **静止高清补帧**：画面停止变化 `240ms` 后自动补发一帧超清锐利关键帧（`maxW=2160`, `JPEG Q88`），确保 PPT 公式与代码小字完全清晰。

## 4. 控制与双向文件传输协议

- **WebSocket `/ws/control`**：
  - 服务端 → 平板：二进制帧 `[0x01][uint16 screenW][uint16 screenH][uint8 isHiRes][JPEG payload]`；
  - 平板 → 服务端：JSON 操控指令（`move`, `down`, `up`, `click`, `rclick`, `dblclick`, `scroll`, `key`, `text`, `laser`, `ping`）。
- **REST 文件与剪贴板接口**：
  - `GET /api/info`：设备信息与屏幕尺寸
  - `GET /api/fs/roots`：快捷目录（桌面、下载、文档、U 盘根目录）
  - `GET /api/fs/list?path=...`：浏览目录
  - `GET /api/fs/download?path=...`：流式极速下载（支持 Range）
  - `POST /api/fs/upload?dir=...&open=1`：流式上传文件至电脑指定目录，支持上传后直接调用系统默认程序打开（答辩极速展演）
  - `GET/POST /api/clipboard`：双向实时剪贴板同步
