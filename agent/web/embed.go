package web

import _ "embed"

// IndexHTML 内嵌的纯黑剧场风电脑全屏接收大屏。
//go:embed index.html
var IndexHTML []byte

// RemoteHTML 内嵌的跨平台零安装 Web/PWA 演讲遥控端（iPhone / iPad / 任意浏览器扫码即用）。
//go:embed remote.html
var RemoteHTML []byte
