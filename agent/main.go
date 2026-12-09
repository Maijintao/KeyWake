package main

import (
	"bytes"
	"context"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"encoding/json"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"github.com/mai/keywake/agent/capture"
	"github.com/mai/keywake/agent/discovery"
	"github.com/mai/keywake/agent/identity"
	"github.com/mai/keywake/agent/transfer"
	"github.com/mai/keywake/agent/tunnel"
	"github.com/mai/keywake/agent/web"
	"github.com/mai/keywake/agent/ws"
)

// streamHub 管理 Pad 上行 H.264 硬件编码流与电脑全屏展示端（可多开）之间的零延迟转发。
type streamHub struct {
	mu            sync.RWMutex
	padConn       *ws.Conn
	viewers       map[*ws.Conn]bool
	cachedConfig  []byte // 最新 [0x10][w][h][SPS+PPS]
	cachedKey     []byte // 最新 [0x11][flags][pts][IDR]
	presenterHTML []byte // 演讲者模式推送的原生 HTML 课件（纯内存零磁盘残留）
	presenterRev  atomic.Int64
	rxFrames      atomic.Int64
	lastFps       atomic.Int64
}

func newStreamHub() *streamHub {
	h := &streamHub{
		viewers: make(map[*ws.Conn]bool),
	}
	go func() {
		tk := time.NewTicker(time.Second)
		defer tk.Stop()
		for range tk.C {
			n := h.rxFrames.Swap(0)
			h.lastFps.Store(n)
		}
	}()
	return h
}

func (h *streamHub) viewerCount() int {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return len(h.viewers)
}

func (h *streamHub) setPad(c *ws.Conn) {
	h.mu.Lock()
	old := h.padConn
	h.padConn = c
	h.mu.Unlock()
	if old != nil && old != c {
		_ = old.Close()
	}
}

func (h *streamHub) clearPad(c *ws.Conn) {
	h.mu.Lock()
	if h.padConn != c {
		h.mu.Unlock()
		return
	}
	h.padConn = nil
	h.cachedKey = nil
	viewers := h.snapshotViewersLocked()
	h.mu.Unlock()

	notice := []byte(`{"type":"pad_disconnected"}`)
	for _, v := range viewers {
		_ = v.WriteFrame(ws.OpText, notice)
	}
}

func (h *streamHub) addViewer(v *ws.Conn) {
	h.mu.Lock()
	h.viewers[v] = true
	cfg := h.cachedConfig
	key := h.cachedKey
	pad := h.padConn
	h.mu.Unlock()

	// 新展示窗口连上时立即补发缓存配置帧与关键帧，0.05 秒秒出画面
	if len(cfg) > 0 {
		_ = v.WriteFrame(ws.OpBinary, cfg)
	}
	if len(key) > 0 {
		_ = v.WriteFrame(ws.OpBinary, key)
	}
	if pad != nil {
		_ = pad.WriteFrame(ws.OpText, []byte(`{"type":"req_keyframe"}`))
	}
}

func (h *streamHub) removeViewer(v *ws.Conn) {
	h.mu.Lock()
	delete(h.viewers, v)
	h.mu.Unlock()
}

func (h *streamHub) requestPadKeyframe() {
	h.mu.RLock()
	pad := h.padConn
	h.mu.RUnlock()
	if pad != nil {
		_ = pad.WriteFrame(ws.OpText, []byte(`{"type":"req_keyframe"}`))
	}
}

func (h *streamHub) broadcastBinary(pkt []byte) {
	if len(pkt) < 2 {
		return
	}
	h.mu.Lock()
	if pkt[0] == 0x10 {
		h.cachedConfig = append([]byte(nil), pkt...)
		h.cachedKey = nil
	} else if pkt[0] == 0x11 {
		h.rxFrames.Add(1)
		if (pkt[1] & 1) != 0 {
			h.cachedKey = append([]byte(nil), pkt...)
		}
	}
	viewers := h.snapshotViewersLocked()
	h.mu.Unlock()

	for _, v := range viewers {
		if err := v.WriteFrame(ws.OpBinary, pkt); err != nil {
			h.removeViewer(v)
			_ = v.Close()
		}
	}
}

func (h *streamHub) notifyFileReceived(name string) {
	h.mu.RLock()
	viewers := h.snapshotViewersLocked()
	h.mu.RUnlock()
	raw, _ := json.Marshal(map[string]string{"type": "file_received", "name": name})
	for _, v := range viewers {
		_ = v.WriteFrame(ws.OpText, raw)
	}
}

func (h *streamHub) setPresenterHTML(raw []byte) int64 {
	h.mu.Lock()
	h.presenterHTML = append([]byte(nil), raw...)
	h.mu.Unlock()
	return h.presenterRev.Add(1)
}

func (h *streamHub) getPresenterHTML() []byte {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return h.presenterHTML
}

func (h *streamHub) broadcastViewerText(raw []byte) {
	h.mu.RLock()
	viewers := h.snapshotViewersLocked()
	h.mu.RUnlock()
	for _, v := range viewers {
		_ = v.WriteFrame(ws.OpText, raw)
	}
}

func (h *streamHub) sendPadText(raw []byte) {
	h.mu.RLock()
	pad := h.padConn
	h.mu.RUnlock()
	if pad != nil {
		_ = pad.WriteFrame(ws.OpText, raw)
	}
}

func (h *streamHub) snapshotViewersLocked() []*ws.Conn {
	list := make([]*ws.Conn, 0, len(h.viewers))
	for v := range h.viewers {
		list = append(list, v)
	}
	return list
}

func main() {
	keyPathFlag := flag.String("key", "", "预绑定 Pad 身份钥匙路径")
	usbRootFlag := flag.String("usb", "", "U 盘根目录")
	portFlag := flag.Int("port", 0, "监听端口")
	cfBinFlag := flag.String("cf", "", "便携 cloudflared 路径（用于跨网段零配置自动反代）")
	logPathFlag := flag.String("log", "", "可选：将诊断与延迟遥测日志同步写入指定文件（如 U 盘 keywake-win.log）")
	noBrowser := flag.Bool("no-browser", false, "启动时不自动打开电脑大屏展示页")
	flag.Parse()

	if lp := strings.TrimSpace(*logPathFlag); lp != "" {
		if lf, lerr := os.OpenFile(lp, os.O_CREATE|os.O_WRONLY|os.O_TRUNC, 0o644); lerr == nil {
			defer lf.Close()
			log.SetOutput(io.MultiWriter(os.Stdout, lf))
			log.SetFlags(log.Ldate | log.Ltime | log.Lmicroseconds)
			log.Printf("[KeyWake-Diag] 日志收集已启动 -> %s (OS=%s/%s)", lp, runtime.GOOS, runtime.GOARCH)
		}
	}

	exePath, _ := os.Executable()
	exeDir := filepath.Dir(exePath)

	keyPath := strings.TrimSpace(*keyPathFlag)
	if keyPath == "" {
		keyPath = filepath.Join(exeDir, "key.json")
	}
	usbRoot := strings.TrimSpace(*usbRootFlag)
	if usbRoot == "" {
		usbRoot = exeDir
	}
	// 定位与 KeyWake-Win.bat / KeyWake-Mac.command 同级的 videos/ 目录（若不存在则自动创建）
	keyDir := filepath.Dir(keyPath)
	appDir := keyDir
	if strings.EqualFold(filepath.Base(keyDir), "bin") {
		appDir = filepath.Dir(keyDir)
	}
	videosDir := filepath.Join(appDir, "videos")
	_ = os.MkdirAll(videosDir, 0755)

	isVideoExt := func(name string) bool {
		ext := strings.ToLower(filepath.Ext(name))
		return ext == ".mp4" || ext == ".mov" || ext == ".webm" || ext == ".m4v" || ext == ".mkv"
	}
	listUsbVideos := func() []map[string]any {
		entries, err := os.ReadDir(videosDir)
		out := make([]map[string]any, 0)
		if err != nil {
			return out
		}
		for _, e := range entries {
			if e.IsDir() {
				continue
			}
			n := e.Name()
			if strings.HasPrefix(n, ".") || strings.HasPrefix(n, "._") || !isVideoExt(n) {
				continue
			}
			info, err := e.Info()
			if err != nil {
				continue
			}
			out = append(out, map[string]any{
				"name": n,
				"size": info.Size(),
			})
		}
		sort.Slice(out, func(i, j int) bool {
			return strings.ToLower(out[i]["name"].(string)) < strings.ToLower(out[j]["name"].(string))
		})
		return out
	}

	cfg, created, err := identity.LoadOrCreate(keyPath)
	if err != nil {
		log.Fatalf("[KeyWake] 钥匙读取失败: %v", err)
	}
	if *portFlag > 0 {
		cfg.Port = *portFlag
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	// 先尝试绑定监听端口（若默认端口被旧进程占用则自动顺延至可用端口，绝不崩溃退出）
	var ln net.Listener
	basePort := cfg.Port
	for p := basePort; p < basePort+15; p++ {
		l, lerr := net.Listen("tcp", fmt.Sprintf("0.0.0.0:%d", p))
		if lerr == nil {
			ln = l
			cfg.Port = p
			break
		}
	}
	if ln == nil {
		log.Fatalf("[KeyWake] 端口 %d-%d 均被占用，无法启动服务", basePort, basePort+14)
	}

	// 为本次 U 盘插入启动生成唯一演讲会话 ID（插新电脑即刷新，Pad 凭此秒切最新电脑）
	rnd := make([]byte, 3)
	_, _ = rand.Read(rnd)
	sessionID := fmt.Sprintf("S-%d-%s", time.Now().Unix(), strings.ToUpper(hex.EncodeToString(rnd)))

	// 物理拔盘守卫：每秒检测 U 盘上的 key.json 是否仍在，拔出 U 盘 1 秒内自动退出停止广播，绝不残留抢平板！
	go func() {
		tk := time.NewTicker(time.Second)
		defer tk.Stop()
		missing := 0
		for {
			select {
			case <-ctx.Done():
				return
			case <-tk.C:
				if _, err := os.Stat(keyPath); err != nil {
					missing++
					if missing >= 2 {
						log.Println("[KeyWake] 检测到 U 盘已拔出，自动退出并释放本次演讲会话。")
						stop()
						return
					}
				} else {
					missing = 0
				}
			}
		}
	}()

	var tunnelMu sync.RWMutex
	var tunnelURL string
	getTunnel := func() string {
		tunnelMu.RLock()
		defer tunnelMu.RUnlock()
		return tunnelURL
	}
	signalTrigger := make(chan struct{}, 4)

	// 1. 启动局域网签名信标广播（同 Wi-Fi 优先 <15ms 直连）
	go discovery.StartBroadcaster(ctx, cfg, sessionID, getTunnel)

	// 2. 启动跨网段端到端加密公共信令（彻底无视校园网 VLAN / 5G 隔离）
	go discovery.StartCloudSignaler(ctx, cfg, sessionID, getTunnel, signalTrigger)

	// 3. 后台自动拉起免账号 Cloudflare Quick Tunnel 反代，就绪后 0.1 秒推送加密信令通知平板！
	cfBin := tunnel.FindBinary(strings.TrimSpace(*cfBinFlag), exeDir)
	go tunnel.StartQuickTunnel(ctx, cfBin, cfg.Port, func(u string) {
		tunnelMu.Lock()
		tunnelURL = u
		tunnelMu.Unlock()
		select {
		case signalTrigger <- struct{}{}:
		default:
		}
	})

	hub := newStreamHub()
	fsHandler := &transfer.Handler{USBRoot: usbRoot}
	mux := http.NewServeMux()
	hostName, _ := os.Hostname()
	if hostName == "" {
		hostName = "KeyWake-PC"
	}
	tok := cfg.SessionToken()
	localURL := fmt.Sprintf("http://127.0.0.1:%d/?token=%s", cfg.Port, tok)
	var shuttingDown atomic.Bool

	// 统一 Pad 会话处理引擎（同时服务于正向 /ws/ingest 与 Windows 主动出站反连平板通道！）
	handlePadSession := func(conn *ws.Conn, remoteDesc string) {
		defer conn.Close()
		hub.setPad(conn)
		defer hub.clearPad(conn)

		// 若中途大屏窗口被手动关闭但后台仍在运行，平板再次连上时自动重新拉起全屏大屏
		if !*noBrowser && !shuttingDown.Load() && hub.viewerCount() == 0 {
			go capture.OpenBrowser(localURL)
		}

		welcome, _ := json.Marshal(map[string]any{
			"type":       "welcome",
			"session_id": sessionID,
			"host":       hostName,
			"viewers":    hub.viewerCount(),
		})
		_ = conn.WriteFrame(ws.OpText, welcome)
		hub.broadcastViewerText([]byte(`{"type":"remote_cmd","cmd":"pair_done"}`))
		log.Printf("[KeyWake] ● Pad 握手成功并接入本次演讲 [%s]: %s", sessionID, remoteDesc)

		padDone := make(chan struct{})
		defer close(padDone)
		go func() {
			tk := time.NewTicker(2 * time.Second)
			defer tk.Stop()
			for {
				select {
				case <-padDone:
					return
				case <-tk.C:
					hb, _ := json.Marshal(map[string]any{
						"type":       "pong",
						"session_id": sessionID,
						"viewers":    hub.viewerCount(),
						"rx_fps":     hub.lastFps.Load(),
					})
					if err := conn.WriteFrame(ws.OpText, hb); err != nil {
						return
					}
				}
			}
		}()

		var rxSeq int64
		var winFrames int64
		var winBytes int64
		var maxGapMs int64
		var maxWriteMs int64
		lastFrameAt := time.Now()
		lastStatAt := time.Now()
		for {
			op, payload, err := conn.ReadMessage()
			if err != nil {
				log.Printf("[KeyWake] Pad 停止投屏: %s (totalFrames=%d, err=%v)", remoteDesc, rxSeq, err)
				return
			}
			if op == ws.OpBinary && len(payload) > 0 {
				now := time.Now()
				if payload[0] == 0x11 {
					gap := now.Sub(lastFrameAt).Milliseconds()
					if rxSeq > 0 && gap > maxGapMs {
						maxGapMs = gap
					}
					lastFrameAt = now
					winFrames++
					winBytes += int64(len(payload))
				}
				wt0 := time.Now()
				hub.broadcastBinary(payload)
				wMs := time.Since(wt0).Milliseconds()
				if wMs > maxWriteMs {
					maxWriteMs = wMs
				}
				if payload[0] == 0x11 {
					rxSeq++
					ack := fmt.Sprintf(`{"type":"ack","seq":%d}`, rxSeq)
					_ = conn.WriteFrame(ws.OpText, []byte(ack))
				}
				if time.Since(lastStatAt) >= 4*time.Second {
					avgKB := int64(0)
					if winFrames > 0 {
						avgKB = (winBytes / winFrames) / 1024
					}
					log.Printf("[KeyWake-Diag] route=%s viewers=%d fps=%d avgFrame=%dKB maxRxGap=%dms maxBrowserWrite=%dms",
						remoteDesc, hub.viewerCount(), hub.lastFps.Load(), avgKB, maxGapMs, maxWriteMs)
					winFrames, winBytes, maxGapMs, maxWriteMs = 0, 0, 0, 0
					lastStatAt = time.Now()
				}
			} else if op == ws.OpText && len(payload) > 0 {
				var msg map[string]any
				if json.Unmarshal(payload, &msg) == nil {
					typ, _ := msg["type"].(string)
					if typ == "hello" {
						w2, _ := json.Marshal(map[string]any{
							"type":       "welcome",
							"session_id": sessionID,
							"host":       hostName,
							"viewers":    hub.viewerCount(),
						})
						_ = conn.WriteFrame(ws.OpText, w2)
					} else if typ == "ping" {
						pong, _ := json.Marshal(map[string]any{
							"type":       "pong",
							"ts":         msg["ts"],
							"session_id": sessionID,
							"viewers":    hub.viewerCount(),
							"rx_fps":     hub.lastFps.Load(),
						})
						_ = conn.WriteFrame(ws.OpText, pong)
					} else if typ == "presenter_html_push" {
						htmlStr, _ := msg["html"].(string)
						if htmlStr != "" {
							rev := hub.setPresenterHTML([]byte(htmlStr))
							openNotice, _ := json.Marshal(map[string]any{
								"type": "remote_cmd",
								"cmd":  "html_open",
								"rev":  rev,
							})
							hub.broadcastViewerText(openNotice)
							log.Printf("[KeyWake] 收到 Pad 演讲者原生 HTML 课件（%d KB, rev=%d），已交由电脑浏览器满血直渲！", len(htmlStr)/1024, rev)
						}
					} else if typ == "usb_video_list" {
						resp, _ := json.Marshal(map[string]any{
							"type":   "usb_video_list",
							"dir":    videosDir,
							"videos": listUsbVideos(),
						})
						_ = conn.WriteFrame(ws.OpText, resp)
					} else if typ == "remote_cmd" {
						cmdStr, _ := msg["cmd"].(string)
						if cmdStr == "fullscreen" {
							go capture.ToggleFullscreen()
						} else if cmdStr == "shutdown_pc" {
							if shuttingDown.CompareAndSwap(false, true) {
								log.Printf("[KeyWake] 收到 Pad 结束投屏指令，正在自动关闭大屏窗口并退出电脑端...")
								hub.broadcastViewerText([]byte(`{"type":"remote_cmd","cmd":"shutdown"}`))
								go func() {
									time.Sleep(220 * time.Millisecond)
									capture.CloseStageBrowser()
									time.Sleep(180 * time.Millisecond)
									stop()
								}()
							}
							continue
						}
						hub.broadcastViewerText(payload)
					}
				}
			}
		}
	}

	// 4. 启动反向出站内网直连监听（穿透 Windows 公用网络入站防火墙，0 设置跑满 10ms 局域网 2K/3K 60FPS！）
	go discovery.StartReverseListener(ctx, cfg, sessionID, func(req discovery.ReverseDialRequest) {
		if req.Purpose == "probe" {
			log.Printf("[KeyWake] 收到 Pad 反向内网预检请求 -> 正在主动出站探测 %v:%d", req.PadIPs, req.PadPort)
			httpClient := &http.Client{
				Timeout:   2500 * time.Millisecond,
				Transport: &http.Transport{Proxy: nil},
			}
			for _, ip := range req.PadIPs {
				go func(targetIP string) {
					u := fmt.Sprintf("http://%s:%d/probe?token=%s&session_id=%s&host=%s",
						targetIP, req.PadPort, tok, sessionID, hostName)
					r, err := httpClient.Get(u)
					if err == nil {
						_ = r.Body.Close()
					}
				}(ip)
			}
			return
		}
		log.Printf("[KeyWake] 收到 Pad 反向内网投屏请求 -> 正在主动出站反连 %v:%d（穿透 Windows 防火墙）", req.PadIPs, req.PadPort)
		dialCtx, cancel := context.WithTimeout(ctx, 3500*time.Millisecond)
		defer cancel()
		winCh := make(chan struct {
			conn *ws.Conn
			addr string
		}, len(req.PadIPs))
		for _, ip := range req.PadIPs {
			go func(targetIP string) {
				addr := fmt.Sprintf("%s:%d", targetIP, req.PadPort)
				path := "/ws/reverse?token=" + tok + "&session_id=" + sessionID
				c, err := ws.Dial(dialCtx, addr, path)
				if err != nil {
					return
				}
				select {
				case winCh <- struct {
					conn *ws.Conn
					addr string
				}{conn: c, addr: addr}:
				default:
					_ = c.Close()
				}
			}(ip)
		}
		select {
		case win := <-winCh:
			cancel()
			handlePadSession(win.conn, "reverse-lan://"+win.addr)
		case <-dialCtx.Done():
			log.Printf("[KeyWake] 反向出站直连 %v:%d 超时，Pad 将自动降级跨网反代", req.PadIPs, req.PadPort)
		}
	})

	auth := func(next http.HandlerFunc) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			w.Header().Set("Access-Control-Allow-Origin", "*")
			w.Header().Set("Access-Control-Allow-Headers", "Content-Type, X-KeyWake-Token")
			w.Header().Set("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
			if r.Method == http.MethodOptions {
				w.WriteHeader(http.StatusNoContent)
				return
			}
			tok := r.Header.Get("X-KeyWake-Token")
			if tok == "" {
				tok = r.URL.Query().Get("token")
			}
			if !cfg.VerifyToken(tok) {
				http.Error(w, "unauthorized", http.StatusUnauthorized)
				return
			}
			next(w, r)
		}
	}

	// 大屏全屏展示页（内置 WebCodecs H.264 GPU 硬解）
	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = w.Write(web.IndexHTML)
	})

	// 跨平台零安装 Web/PWA 演讲遥控端（iPhone / iPad / 任意浏览器扫码即用，需携带有效 token）
	mux.HandleFunc("/remote", auth(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		_, _ = w.Write(web.RemoteHTML)
	}))

	// 仅本机大屏可访问的网页遥控扫码信息接口（返回局域网 IP 列表与当前鉴权 token，供前端本地纯 JS 生成二维码）
	mux.HandleFunc("/api/remote/info", func(w http.ResponseWriter, r *http.Request) {
		host, _, err := net.SplitHostPort(r.RemoteAddr)
		if err != nil {
			host = r.RemoteAddr
		}
		ip := net.ParseIP(strings.Trim(host, "[]"))
		if ip == nil || !ip.IsLoopback() {
			http.Error(w, "loopback only", http.StatusForbidden)
			return
		}
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"ips":        discovery.LocalIPv4List(),
			"port":       cfg.Port,
			"token":      cfg.SessionToken(),
			"host":       hostName,
			"tunnel_url": getTunnel(),
		})
	})

	// 演讲者模式原生 HTML 课件直渲接口（纯内存读写，拔盘零残留，浏览器 120Hz 原生渲染 GSAP 动画零卡顿！）
	mux.HandleFunc("/api/presenter/html", auth(func(w http.ResponseWriter, r *http.Request) {
		raw := hub.getPresenterHTML()
		if len(raw) == 0 {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Header().Set("Cache-Control", "no-store")
		_, _ = w.Write(raw)
	}))

	// U 盘 videos/ 目录本地视频流式播放接口（原生支持 HTTP Range 206 分片，4K 60fps 秒开与任意拖进度）
	mux.HandleFunc("/api/usb/video", auth(func(w http.ResponseWriter, r *http.Request) {
		name := strings.TrimSpace(r.URL.Query().Get("name"))
		if name == "" || strings.ContainsAny(name, `/\`) || strings.Contains(name, "..") || !isVideoExt(name) {
			http.Error(w, "invalid video name", http.StatusBadRequest)
			return
		}
		fullPath := filepath.Join(videosDir, name)
		st, err := os.Stat(fullPath)
		if err != nil || st.IsDir() {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Cache-Control", "no-store")
		http.ServeFile(w, r, fullPath)
	}))

	// 仅允许本机大屏页面访问的 6 位数字码认主配对服务（纯局域网 UDP 19734 + 跨网加密云信令双通道，5 分钟有效）
	isLoopback := func(remoteAddr string) bool {
		host, _, err := net.SplitHostPort(remoteAddr)
		if err != nil {
			host = remoteAddr
		}
		ip := net.ParseIP(strings.Trim(host, "[]"))
		return ip != nil && ip.IsLoopback()
	}

	var pairMu sync.RWMutex
	var activePairHash string
	var activePairCipher string
	var activePairExpire time.Time

	pairEncrypt := func(code string, plain []byte) (string, error) {
		k := sha256.Sum256([]byte("kw-pair-key|" + code))
		blk, err := aes.NewCipher(k[:])
		if err != nil {
			return "", err
		}
		gcm, err := cipher.NewGCM(blk)
		if err != nil {
			return "", err
		}
		nonce := make([]byte, gcm.NonceSize())
		if _, err := rand.Read(nonce); err != nil {
			return "", err
		}
		ct := gcm.Seal(nonce, nonce, plain, nil)
		return base64.StdEncoding.EncodeToString(ct), nil
	}

	pairTopicForCode := func(code string) string {
		hourTag := time.Now().UTC().Format("2006010215")
		sum := sha256.Sum256([]byte("kw-pair-topic|" + code + "|" + hourTag))
		return "kwp-" + hex.EncodeToString(sum[:])[:24]
	}

	// 通道 A：局域网 UDP 19734 响应平板的 6 位码绑定请求（断外网 5ms 秒绑）
	go func() {
		pc, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: 19734})
		if err != nil {
			return
		}
		go func() {
			<-ctx.Done()
			_ = pc.Close()
		}()
		buf := make([]byte, 1024)
		for {
			n, raddr, err := pc.ReadFromUDP(buf)
			if err != nil {
				return
			}
			msg := strings.TrimSpace(string(buf[:n]))
			if !strings.HasPrefix(msg, "PAIR_REQ|") {
				continue
			}
			reqHash := strings.TrimPrefix(msg, "PAIR_REQ|")
			pairMu.RLock()
			ok := activePairCipher != "" && time.Now().Before(activePairExpire) && reqHash == activePairHash
			respCipher := activePairCipher
			pairMu.RUnlock()
			if ok {
				_, _ = pc.WriteToUDP([]byte("PAIR_RESP|"+respCipher), raddr)
				hub.broadcastViewerText([]byte(`{"type":"remote_cmd","cmd":"pair_done"}`))
			}
		}
	}()

	issueNewPairCode := func() map[string]any {
		var b [4]byte
		_, _ = rand.Read(b[:])
		num := binary.BigEndian.Uint32(b[:]) % 900000 + 100000
		code := fmt.Sprintf("%06d", num)
		hSum := sha256.Sum256([]byte("kw-pair-req|" + code))
		reqHash := hex.EncodeToString(hSum[:12])

		ips := discovery.LocalIPv4List()
		payloadObj := map[string]any{
			"key_id":     cfg.KeyID,
			"secret":     cfg.Secret,
			"port":       cfg.Port,
			"host":       hostName,
			"ips":        strings.Join(ips, ","),
			"tunnel_url": getTunnel(),
			"ts":         time.Now().Unix(),
		}
		plain, _ := json.Marshal(payloadObj)
		cipherB64, _ := pairEncrypt(code, plain)

		pairMu.Lock()
		activePairHash = reqHash
		activePairCipher = cipherB64
		activePairExpire = time.Now().Add(5 * time.Minute)
		pairMu.Unlock()

		// 通道 B：并发推送至 3 个公共加密中继（彻底避免 ntfy.sh 单点 429 配额上限导致配对失败！）
		topic := pairTopicForCode(code)
		pairRelays := []string{
			"https://ntfy.adminforge.de",
			"https://ntfy.envs.net",
			"https://ntfy.sh",
		}
		for _, base := range pairRelays {
			go func(relayBase, tp, body string) {
				hc := &http.Client{Timeout: 4 * time.Second}
				req, err := http.NewRequestWithContext(ctx, http.MethodPost, relayBase+"/"+tp, bytes.NewBufferString(body))
				if err != nil {
					return
				}
				req.Header.Set("Title", "kwp")
				if resp, err := hc.Do(req); err == nil {
					_ = resp.Body.Close()
					if resp.StatusCode == http.StatusOK {
						log.Printf("[KeyWake] 6 位配对码已发布至中继 [%s]", relayBase)
					} else {
						log.Printf("[KeyWake] 中继 [%s] 拒绝发布: HTTP %d", relayBase, resp.StatusCode)
					}
				}
			}(base, topic, cipherB64)
		}

		log.Printf("[KeyWake] 已生成 6 位认主配对码: %s（5 分钟有效，局域网 UDP + 跨网加密双通道就绪）", code)
		return map[string]any{
			"code":   code,
			"key_id": cfg.KeyID,
			"token":  cfg.SessionToken(),
		}
	}

	mux.HandleFunc("/api/pair/code", auth(func(w http.ResponseWriter, r *http.Request) {
		if !isLoopback(r.RemoteAddr) {
			http.Error(w, "local only", http.StatusForbidden)
			return
		}
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		_ = json.NewEncoder(w).Encode(issueNewPairCode())
	}))

	mux.HandleFunc("/api/pair/reset", auth(func(w http.ResponseWriter, r *http.Request) {
		if r.Method != http.MethodPost || !isLoopback(r.RemoteAddr) {
			http.Error(w, "forbidden", http.StatusForbidden)
			return
		}
		fresh, err := identity.Generate(cfg.PadName)
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		fresh.Port = cfg.Port
		if err := identity.Save(keyPath, fresh); err != nil {
			http.Error(w, "save key.json failed: "+err.Error(), http.StatusInternalServerError)
			return
		}
		cfg.KeyID = fresh.KeyID
		cfg.Secret = fresh.Secret
		select {
		case signalTrigger <- struct{}{}:
		default:
		}
		log.Printf("[KeyWake] 已重新生成 U 盘身份钥匙并持久化至 %s: %s", keyPath, cfg.KeyID)
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		_ = json.NewEncoder(w).Encode(issueNewPairCode())
	}))

	mux.HandleFunc("/api/info", auth(func(w http.ResponseWriter, r *http.Request) {
		host, _ := os.Hostname()
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"key_id":     cfg.KeyID,
			"session_id": sessionID,
			"host":       host,
			"os":         runtime.GOOS,
			"arch":       runtime.GOARCH,
			"ips":        discovery.LocalIPv4List(),
			"port":       cfg.Port,
			"tunnel_url": getTunnel(),
			"mode":       "pad_to_pc_h264",
		})
	}))

	// Pad 推流入口：复用统一会话引擎（严格 HELLO/WELCOME 握手 + 主动保活 + 遥控 + 60FPS H.264 转发）
	mux.HandleFunc("/ws/ingest", auth(func(w http.ResponseWriter, r *http.Request) {
		conn, err := ws.Upgrade(w, r)
		if err != nil {
			log.Printf("[KeyWake] Pad 推流握手失败: %v", err)
			return
		}
		handlePadSession(conn, r.RemoteAddr)
	}))

	// 跨平台 Web/PWA 遥控端 WebSocket 通道（完全复用 Pad 全双工信令引擎）
	mux.HandleFunc("/ws/remote", auth(func(w http.ResponseWriter, r *http.Request) {
		conn, err := ws.Upgrade(w, r)
		if err != nil {
			log.Printf("[KeyWake] Web 遥控端握手失败: %v", err)
			return
		}
		handlePadSession(conn, "web-remote://"+r.RemoteAddr)
	}))

	// 电脑大屏观战页入口：零延迟转发 Pad 推上来的 H.264 硬件流 + 回传遥控状态给 Pad
	mux.HandleFunc("/ws/view", auth(func(w http.ResponseWriter, r *http.Request) {
		conn, err := ws.Upgrade(w, r)
		if err != nil {
			return
		}
		defer conn.Close()
		hub.addViewer(conn)
		defer hub.removeViewer(conn)

		for {
			op, payload, err := conn.ReadMessage()
			if err != nil {
				return
			}
			if op == ws.OpText && len(payload) > 0 {
				txt := string(payload)
				if strings.Contains(txt, "req_keyframe") {
					hub.requestPadKeyframe()
				} else if strings.Contains(txt, "display_state") || strings.Contains(txt, "usb_video_state") {
					hub.sendPadText(payload)
				}
			}
		}
	}))

	// 双向高速文件传输与剪贴板接口（Pad 上传文件时大屏同步弹窗通知）
	mux.HandleFunc("/api/pair/ack", auth(func(w http.ResponseWriter, r *http.Request) {
		hub.broadcastViewerText([]byte(`{"type":"remote_cmd","cmd":"pair_done"}`))
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte("OK"))
	}))
	mux.HandleFunc("/api/fs/roots", auth(fsHandler.HandleRoots))
	mux.HandleFunc("/api/fs/list", auth(fsHandler.HandleList))
	mux.HandleFunc("/api/fs/download", auth(fsHandler.HandleDownload))
	mux.HandleFunc("/api/fs/open", auth(fsHandler.HandleOpenFile))
	mux.HandleFunc("/api/clipboard", auth(fsHandler.HandleClipboard))
	mux.HandleFunc("/api/fs/upload", auth(func(w http.ResponseWriter, r *http.Request) {
		fsHandler.HandleUpload(w, r)
		fname := r.URL.Query().Get("filename")
		if fname == "" {
			fname = "新文件"
		}
		hub.notifyFileReceived(fname)
	}))

	srv := &http.Server{
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
	}

	printBanner(cfg, keyPath, created, localURL)

	if !*noBrowser {
		go func() {
			time.Sleep(250 * time.Millisecond)
			capture.OpenBrowser(localURL)
		}()
	}

	go func() {
		<-ctx.Done()
		shCtx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = srv.Shutdown(shCtx)
	}()

	if err := srv.Serve(ln); err != nil && err != http.ErrServerClosed {
		log.Fatalf("[KeyWake] 服务启动失败: %v", err)
	}
	fmt.Println("\n[KeyWake] 已安全退出，讲台电脑零残留。")
}

func printBanner(cfg *identity.KeyConfig, keyPath string, created bool, localURL string) {
	ips := discovery.LocalIPv4List()
	fmt.Println("============================================================")
	fmt.Println("  ● KEYWAKE v1.0 — 穿透 Win 公用防火墙 · 2K 无黑边自动全屏")
	fmt.Println("============================================================")
	fmt.Printf("  钥匙 ID  : %s  (等待 %s 自动认主...)\n", cfg.KeyID, cfg.PadName)
	fmt.Printf("  钥匙文件 : %s%s\n", keyPath, map[bool]string{true: " [已新铸造]", false: ""}[created])
	fmt.Printf("  本机地址 : %v:%d\n", ips, cfg.Port)
	fmt.Printf("  大屏窗口 : %s\n", localURL)
	fmt.Println("------------------------------------------------------------")
	fmt.Println("  零驱动 · 零系统弹窗 · 关闭本窗口即退出零残留")
	fmt.Println("============================================================")
}
