<p align="center">
  <img src="docs/icon.png" width="112" height="112" alt="KeyWake Icon" style="border-radius: 24px;" />
</p>

<h1 align="center">KeyWake</h1>

<p align="center">
  <strong>面向答辩与演讲场景的「U 盘即插即用 · 跨端无线投屏与演讲者控制台」</strong>
</p>

<p align="center">
  纯 Go 标准库零依赖 · 原生 Android SDK · Win / Mac 免安装拔盘零残留 · 3K 60FPS / 120Hz HTML 直渲
</p>

---

## 为什么做 KeyWake？

在课堂答辩、毕业答辩或线下技术分享现场，讲台电脑通常权限受限、无法安装投屏软件、甚至开启了严格的校园网防火墙。用传统 U 盘拷 PPT 无法在台下边翻页边看演讲稿；直接投屏平板又容易暴露桌面通知或讲稿。

**KeyWake** 用一根普通 U 盘解决所有痛点：
- **插入讲台电脑双击即启**：无需安装驱动、无需管理员权限，拔掉 U 盘不留任何软件或后台残留。
- **一根 U 盘即数字钥匙**：首次通过 6 位数字码绑定平板后，以后把 U 盘插到任意 Windows / macOS 电脑，平板自动发现、加密认主、一键连接。
- **台下看稿、台上纯净**：电脑大屏 100% 纯净无遮挡；停留在主控页时大屏自动进入 `WAITING FOR SIGNAL` 隐私黑屏，切入演讲者模式或指定 App 才实时上屏。

---

## 核心特性

- **双端零依赖、免安装秒启**
  - **电脑端 (`agent/`)**：纯 Go 标准库静态编译单文件（约 7 MB），支持 Windows (AMD64) 与 macOS (Apple Silicon / Intel)，内嵌纯净 Web 大屏接收端，拔盘零残留。
  - **平板端 (`android/`)**：纯原生 Android SDK 编译（约 230 KB），零第三方 SDK 依赖，启动即用。
- **剧场级纯净演讲者模式（`PPTX` / `PDF` / `HTML`）**
  - 平板左侧实时预览当前页 + 下一页缩略图 + 触控激光笔，右侧大字号逐页提词讲稿与演讲计时器；电脑大屏 100% 纯净输出，绝不露稿。
  - `.pptx` 课件自动解析版面并提取内置「演讲者备注」；支持导入外部 `.md` / `.txt` 逐页讲稿并自动本地持久化。
  - **HTML 课件 120Hz 原生矢量直渲**：支持动效 HTML 课件（Reveal.js / GSAP / 自定义网页）直推源码至电脑本地浏览器全屏渲染，4K 零压缩画质 + 5ms 无线翻页与激光笔同步。
- **隐私遮罩 + 自绘「打开应用」无缝切换**
  - 开场只需点击一次全屏授权；停留在 KeyWake 主控页时，电脑大屏自动切入 `WAITING FOR SIGNAL` 秘密隐私界面。
  - 点击主控页 **「打开应用」**，在 KeyWake 自绘剧场级黑底白字应用选择器中点选任意 App（支持搜索、最近使用自动置顶），切入即自动解除隐私黑屏展示该 App，滑回 KeyWake 瞬间恢复黑屏遮罩。
- **三阶智能穿透与端到端加密**
  - 并发自动择优：**局域网直连** → **反向出站内网穿透**（穿透 Windows 公用网络防火墙，无需手动放行） → **跨网反代**。
  - **6 位数字配对码**：局域网 UDP 与三节点云信令并发容灾，全程采用 AES-256-GCM 与 HMAC-SHA256 双向签名校验。
- **超低延迟 3K 60FPS 硬件投屏与极速甩文件**
  - Android 硬件编码强制 `AVCProfileConstrainedBaseline` 零重排帧 + WebSocket 整包写出 + 浏览器 WebCodecs 硬件解码，支持 `3K / 2K / 1.6K` 三档实时热切换。
  - 支持从平板一键 **「甩文件」** 直接发送到讲台电脑桌面并自动打开。

---

## 完整使用教程

### 第一步：零编译开箱即用（直接拷贝 `KeyWake-USB/` 到 U 盘）

普通用户**无需安装 Go、JDK 或 Android SDK**，仓库已内置编译好的开箱即用包 [`KeyWake-USB/`](./KeyWake-USB)：

```text
KeyWake-USB/
├── KeyWake.apk                 # Android 平板/手机安装包（安装到平板）
├── KeyWake-Win.bat             # Windows 免安装双击启动入口
├── KeyWake-Mac.command         # macOS 免安装双击启动入口
└── bin/                        # Win / Mac 静态单文件核心（脚本自动调用，勿删）
```

1. **拷贝到 U 盘**：直接下载本仓库（点击右上角 `Code` → `Download ZIP` 解压），把整个 **`KeyWake-USB/`** 文件夹复制到任意 U 盘中即可。
2. **安装平板端**：将 `KeyWake-USB/KeyWake.apk` 发送到 Android 平板/手机并安装（支持 Android 8.0+，推荐 Android 14/15 平板）。
   > macOS 首次双击 `KeyWake-Mac.command` 若提示无法打开未签名脚本，右键点击选择「打开」或在终端执行 `chmod +x KeyWake-Mac.command` 即可。

> 如你是开发者希望自行修改源码并重编写入 U 盘，可直接运行 `./scripts/build-usb.sh /Volumes/你的U盘名称`（详见下方「从源码构建」）。

---

### 第二步：首次绑定 U 盘（6 位数字配对码，绑定一次终身免再配）

1. 将 U 盘插入任意一台 Windows 或 macOS 电脑：
   - **Windows**：打开 U 盘 `KeyWake` 目录，双击 **`KeyWake-Win.bat`**。
   - **macOS**：打开 U 盘 `KeyWake` 目录，双击 **`KeyWake-Mac.command`**。
   > 启动后电脑会自动全屏打开 KeyWake 纯黑待机大屏。
2. 在电脑大屏左下角点击 **「绑定 / 重新绑定平板」**，屏幕中央会显示一个 5 分钟内有效的 **6 位数字配对码**。
3. 在平板打开 **KeyWake**，点击 **「新建连接」**，输入电脑大屏上的 **6 位数字** 并点击 **「立即绑定」**。
4. 绑定成功后，平板会自动记住这根 U 盘的数字钥匙，并在下方「ONLINE STAGE COMPUTERS」列表自动发现该电脑。
   - **后续使用**：只要带着这根 U 盘插到任意答辩教室的电脑上双击启动，平板打开就能直接看到并连接，**不再需要输入配对码**。
   - **解绑 / 换 U 盘**：点击平板主控卡片右上角 **「删除配对」** 即可清空当前钥匙；如需作废旧平板权限，可在电脑大屏点击 **「重置 U 盘新钥匙」** 重新配对。

---

### 第三步：上台答辩工作流

#### 1. 开场连接（默认全屏，整场仅需确认一次）
- 在平板主控页点击 **「投屏至 xxx」**（或在在线电脑列表点击 **「连接」**）。
- KeyWake 会先自动完成网络握手预检，确认 100% 连通后再拉起系统录屏确认框，点击确认即完成全屏连接。
- 连上后只要你停留在 KeyWake 主控页，**电脑大屏会自动保持 `WAITING FOR SIGNAL` 秘密黑屏**，不会暴露平板主控界面。

#### 2. 场景一：演讲者模式（翻页 + 看演讲稿 + 激光笔）
- 点击主控页 **「演讲者模式」**，电脑大屏进入纯净等待页 `KEYWAKE 演讲者模式`。
- 点击顶部 **「打开课件」** 选择平板本地的 `.pptx`、`.pdf` 或 `.html` 文件：
  - **PPTX / PDF**：平板左侧预览当前页与下一页，电脑大屏通过独立 16:9 高清通道纯净展示。
  - **HTML 动效课件**：自动将 HTML 源码推送到电脑本地浏览器，以 **120Hz 原生矢量满屏渲染**，平板触控翻页与激光笔实时同步。
- 点击顶部 **「加载讲稿」** 可导入 `.md` / `.txt` 演讲稿（若加载的是 `.pptx`，会自动提取每页内置的演讲者备注）；右侧支持调节字号大小与开启演讲计时器。
- 在左侧课件预览区**左右滑动/点击切页**，**按住拖动**即可在电脑大屏实时投射激光笔红点。
- 答辩结束点击左上角 **「退出」** 返回主控页，电脑大屏立刻自动恢复 `WAITING FOR SIGNAL` 隐私黑屏。

#### 3. 场景二：展示平板上的任意 App（如 Demo / 代码 / 浏览器 / WPS）
- 在主控页（此时大屏处于秘密黑屏状态）点击 **「打开应用」**。
- 在 KeyWake 自绘黑底白字应用选择器中搜索或点选目标 App（最近打开过的应用会自动置顶）。
- 切入目标 App 后，电脑大屏自动解除隐私黑屏并全屏实时展示该应用；演示完滑回 KeyWake，大屏瞬间恢复隐私黑屏。

#### 4. 快捷大屏遥控与极速甩文件
- **STAGE DISPLAY CONTROL**：在平板主控页直接一键控制讲台电脑大屏的 **「电脑全屏」**、**「比例（铺满/完整）」**、**「超清锐化」** 与 **「刷新画面」**。
- **画质切换**：点击 **「画质」** 可在 `3K (18Mbps)` / `2K (12Mbps)` / `1.6K (8Mbps)` 之间实时无感热切换。
- **甩文件**：点击 **「甩文件」** 选择平板上的任意文件（PDF、压缩包、视频、文档等），直接高速传至讲台电脑桌面并自动调用默认程序打开。

---

## 演讲稿格式说明（`.md` / `.txt`）

在演讲者模式中加载外部 `.md` 或 `.txt` 讲稿时，支持用分隔线或标题自动分页对应每一页幻灯片：

```markdown
开场白：各位评委老师好，今天我汇报的题目是 KeyWake……

---

第二页重点介绍我们的系统架构，特别是零依赖与低延迟设计……

---

第三页进入现场 Demo 演示环节，这里展示 HTML 120Hz 原生渲染效果……
```

> 使用 `.pptx` 课件时，直接将讲稿写在 PowerPoint / Keynote / WPS 的「演讲者备注」中即可，KeyWake 会自动按真实页码精准提取。

---

## 从源码构建

### 环境要求
- **电脑端**：Go 1.21+（零第三方依赖，无需 CGO）
- **Android 端**：JDK 17 + Android SDK（Platform 35 & Build-Tools 35.0.0）

### 常用构建命令

```bash
# 1. 编译 Android 客户端（输出 android/build/KeyWake.apk）
bash android/build.sh

# 2. 编译三端电脑端单文件（瘦身去除调试符号）
CGO_ENABLED=0 GOOS=windows GOARCH=amd64 go build -ldflags="-s -w" -o dist/keywake-win-amd64.exe ./agent
CGO_ENABLED=0 GOOS=darwin  GOARCH=arm64 go build -ldflags="-s -w" -o dist/keywake-mac-arm64 ./agent
CGO_ENABLED=0 GOOS=darwin  GOARCH=amd64 go build -ldflags="-s -w" -o dist/keywake-mac-amd64 ./agent

# 3. 运行 Go 单元测试
go test ./...

# 4. 一键构建全部产物并同步部署到 U 盘
./scripts/build-usb.sh /Volumes/你的U盘名称
```

---

## 仓库目录结构

```text
KeyWake/
├── KeyWake-USB/            # 【开箱即用】直接拷入 U 盘即可使用（含 APK、Win/Mac 启动脚本与预编译核心）
├── agent/                  # 跨平台 Go 讲台电脑端源码（零第三方依赖）
│   ├── main.go             # HTTP/WS 服务、6 位码配对、HTML 直渲接口
│   ├── capture/            # Win/Mac 浏览器独立全屏拉起与系统工具
│   ├── discovery/          # 局域网广播、UDP 反向触发与三节点云信令容灾
│   ├── web/index.html      # 内嵌纯净大屏接收端（WebCodecs + HTML 120Hz 直渲）
│   └── ws/                 # 纯标准库低延迟整包 WebSocket 实现
├── android/                # 原生 Android 平板端（零第三方依赖）
│   ├── src/com/mai/keywake/
│   │   ├── MainActivity.java        # 纯黑剧场主控页、6 位码配对与自绘应用选择器
│   │   ├── PresenterActivity.java   # 演讲者控制台（课件预览 + 讲稿 + 计时 + 激光笔）
│   │   ├── ScreenCastService.java   # 3K 60FPS 硬件编码、独立 16:9 副屏与三阶穿透
│   │   ├── PptxSlideParser.java     # 零依赖原生 .pptx 版面与图片解析器
│   │   ├── PresenterNotesParser.java# 零依赖 .pptx 备注与 .md/.txt 讲稿引擎
│   │   └── BeaconListener.java      # 多通道主机发现与身份校验
│   └── build.sh            # 极简原生构建脚本（aapt2 + javac + d8 + apksigner）
├── scripts/                # U 盘免安装启动脚本（Win/Mac）与一键部署脚本
├── docs/                   # 文档与图标资源
└── ARCHITECTURE.md         # 协议规范、安全鉴权与低延迟传输架构说明
```

---

## 常见问题（FAQ）

1. **Windows 启动时弹出防火墙拦截提示，没有管理员权限点“允许”怎么办？**
   直接关闭或忽略防火墙弹窗即可。KeyWake 内置「反向出站内网穿透」，电脑会主动出站连接平板，无需放行入站端口即可毫秒级内网直连。
2. **平板和讲台电脑不在同一个局域网/跨子网，能连上吗？**
   可以。KeyWake 会自动尝试内网直连、反向内网穿透与跨网加密反代；如已知电脑内网 IP，也可点击主控页 **「直连 IP」** 手动连接。
3. **6 位配对码安全吗？别人猜到怎么办？**
   配对码仅在点击后 5 分钟内有效，且密钥载荷使用基于 6 位码派生的 AES-256-GCM 加密传输；日常使用建议在电脑大屏点击一次 **「重置 U 盘新钥匙」** 生成专属于你物理 U 盘的独立密钥，与开源仓库默认配置彻底隔离。
4. **为什么在 Android 端首次点「投屏」必须点一次系统确认弹窗？**
   这是 Android 操作系统的底层隐私安全限制（非 Root 应用无法静默开启屏幕投射）。KeyWake 已优化为**开场默认全屏只需确认一次**，整场答辩后续切换演讲者模式或通过「打开应用」切换其他 App 均不再弹出任何系统窗口。
