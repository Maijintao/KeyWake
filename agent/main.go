package main

import (
	"context"
	"encoding/binary"
	"encoding/json"
	"flag"
	"fmt"
	"log"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strings"
	"sync"
	"syscall"
	"time"

	"github.com/mai/keywake/agent/capture"
	"github.com/mai/keywake/agent/discovery"
	"github.com/mai/keywake/agent/identity"
	"github.com/mai/keywake/agent/transfer"
	"github.com/mai/keywake/agent/web"
	"github.com/mai/keywake/agent/ws"
)

func main() {
	keyPathFlag := flag.String("key", "", "预绑定 Pad 身份钥匙文件路径 (.keywake/key.json)")
	usbRootFlag := flag.String("usb", "", "KeyWake U 盘根目录（用于文件管理器快捷入口）")
	portFlag := flag.Int("port", 0, "监听服务端口（默认读取 key.json 或 19731）")
	flag.Parse()

	exePath, _ := os.Executable()
	exeDir := filepath.Dir(exePath)

	keyPath := strings.TrimSpace(*keyPathFlag)
	if keyPath == "" {
		// 默认查找与可执行文件同目录的 key.json
		keyPath = filepath.Join(exeDir, "key.json")
	}
	usbRoot := strings.TrimSpace(*usbRootFlag)
	if usbRoot == "" {
		if filepath.Base(exeDir) == ".keywake" {
			usbRoot = filepath.Dir(exeDir)
		} else {
			usbRoot = exeDir
		}
	}

	cfg, created, err := identity.LoadOrCreate(keyPath)
	if err != nil {
		log.Fatalf("[KeyWake] 无法读取或生成钥匙 %s: %v", keyPath, err)
	}
	if *portFlag > 0 {
		cfg.Port = *portFlag
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	// 1. 启动局域网签名信标广播（Pad 自动认主零扫码秒连）
	go discovery.StartBroadcaster(ctx, cfg)

	// 2. 启动 HTTP + WebSocket 控制与极速传输服务
	fsHandler := &transfer.Handler{USBRoot: usbRoot}
	mux := http.NewServeMux()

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
				http.Error(w, "unauthorized: invalid keywake token", http.StatusUnauthorized)
				return
			}
			next(w, r)
		}
	}

	mux.HandleFunc("/", func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path != "/" {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = w.Write(web.IndexHTML)
	})

	mux.HandleFunc("/api/info", auth(func(w http.ResponseWriter, r *http.Request) {
		host, _ := os.Hostname()
		sw, sh := capture.ScreenSize()
		scrOK, ctlOK := capture.PermissionStatus()
		w.Header().Set("Content-Type", "application/json; charset=utf-8")
		_ = json.NewEncoder(w).Encode(map[string]any{
			"key_id":      cfg.KeyID,
			"host":        host,
			"os":          runtime.GOOS,
			"arch":        runtime.GOARCH,
			"screen_w":    sw,
			"screen_h":    sh,
			"screen_perm": scrOK,
			"ctrl_perm":   ctlOK,
			"ips":         discovery.LocalIPv4List(),
			"port":        cfg.Port,
		})
	}))

	mux.HandleFunc("/api/fs/roots", auth(fsHandler.HandleRoots))
	mux.HandleFunc("/api/fs/list", auth(fsHandler.HandleList))
	mux.HandleFunc("/api/fs/download", auth(fsHandler.HandleDownload))
	mux.HandleFunc("/api/fs/upload", auth(fsHandler.HandleUpload))
	mux.HandleFunc("/api/fs/open", auth(fsHandler.HandleOpenFile))
	mux.HandleFunc("/api/clipboard", auth(fsHandler.HandleClipboard))
	mux.HandleFunc("/ws/control", auth(handleControlWS))

	addr := fmt.Sprintf("0.0.0.0:%d", cfg.Port)
	srv := &http.Server{
		Addr:              addr,
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
	}

	printBanner(cfg, keyPath, created)

	go func() {
		<-ctx.Done()
		shCtx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
		defer cancel()
		_ = srv.Shutdown(shCtx)
	}()

	if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
		log.Fatalf("[KeyWake] 服务启动失败: %v", err)
	}
	fmt.Println("\n[KeyWake] 已安全退出，未在目标电脑留下后台残留。")
}

// handleControlWS 处理单连接实时画面双模推流 + 低延迟触控/键盘事件回传。
func handleControlWS(w http.ResponseWriter, r *http.Request) {
	conn, err := ws.Upgrade(w, r)
	if err != nil {
		log.Printf("[KeyWake] WS 握手失败: %v", err)
		return
	}
	defer conn.Close()
	log.Printf("[KeyWake] Pad 已通过密钥鉴权并接管控制: %s", r.RemoteAddr)

	done := make(chan struct{})
	var once sync.Once
	closeDone := func() { once.Do(func() { close(done) }) }

	// 1. 下行推流协程：双模动态帧引擎（滑动流畅 + 停稳 240ms 自动补发超清锐利关键帧）
	go func() {
		defer closeDone()
		var lastHash uint64
		var lastChangeAt time.Time
		hiResSent := false
		ticker := time.NewTicker(36 * time.Millisecond) // 最高 ~27fps 节拍
		defer ticker.Stop()

		for {
			select {
			case <-done:
				return
			case <-ticker.C:
				fr, err := capture.CaptureScreen(1440)
				if err != nil {
					time.Sleep(500 * time.Millisecond)
					continue
				}

				now := time.Now()
				if fr.Hash != lastHash || lastHash == 0 {
					// 画面正在变化（翻页/滑动）：优先推送流畅低延迟帧
					lastHash = fr.Hash
					lastChangeAt = now
					hiResSent = false
					jpg, err := capture.EncodeJPEG(fr.Img, 64)
					if err != nil {
						continue
					}
					if err := sendFramePacket(conn, fr.ScreenW, fr.ScreenH, false, jpg); err != nil {
						return
					}
				} else if !hiResSent && now.Sub(lastChangeAt) >= 240*time.Millisecond {
					// 画面已停稳：自动补发一帧超清锐利关键帧（PPT 小字/公式/代码极致清晰）
					hiResSent = true
					hiFr, err := capture.CaptureScreen(2160)
					if err != nil {
						continue
					}
					jpg, err := capture.EncodeJPEG(hiFr.Img, 88)
					if err != nil {
						continue
					}
					if err := sendFramePacket(conn, hiFr.ScreenW, hiFr.ScreenH, true, jpg); err != nil {
						return
					}
				}
			}
		}
	}()

	// 2. 上行指令读取循环：实时注入鼠标/触控/滚轮/PPT 快捷键与文字输入
	for {
		op, payload, err := conn.ReadMessage()
		if err != nil {
			closeDone()
			log.Printf("[KeyWake] Pad 已断开连接: %s", r.RemoteAddr)
			return
		}
		if op != ws.OpText || len(payload) == 0 {
			continue
		}
		var ev capture.InputEvent
		if err := json.Unmarshal(payload, &ev); err != nil {
			continue
		}
		if ev.Type == "ping" {
			_ = conn.WriteFrame(ws.OpText, []byte(`{"type":"pong"}`))
			continue
		}
		_ = capture.InjectInput(ev)
	}
}

func sendFramePacket(conn *ws.Conn, screenW, screenH int, hiRes bool, jpg []byte) error {
	pkt := make([]byte, 6+len(jpg))
	pkt[0] = 0x01
	binary.BigEndian.PutUint16(pkt[1:3], uint16(screenW))
	binary.BigEndian.PutUint16(pkt[3:5], uint16(screenH))
	if hiRes {
		pkt[5] = 1
	} else {
		pkt[5] = 0
	}
	copy(pkt[6:], jpg)
	return conn.WriteFrame(ws.OpBinary, pkt)
}

func printBanner(cfg *identity.KeyConfig, keyPath string, created bool) {
	ips := discovery.LocalIPv4List()
	scrOK, ctlOK := capture.PermissionStatus()
	fmt.Println("============================================================")
	fmt.Println("  ● KEYWAKE v0.1 — 便携 U 盘零残留屏幕接管与极速传输引擎")
	fmt.Println("============================================================")
	fmt.Printf("  钥匙 ID  : %s  (目标设备: %s)\n", cfg.KeyID, cfg.PadName)
	fmt.Printf("  钥匙文件 : %s%s\n", keyPath, map[bool]string{true: " [已新铸造]", false: ""}[created])
	fmt.Printf("  系统平台 : %s/%s | 屏幕权限:%v 操控权限:%v\n", runtime.GOOS, runtime.GOARCH, scrOK, ctlOK)
	fmt.Println("  认主广播 : UDP 19730 正在自动呼叫已绑定的 Pad...")
	tok := cfg.SessionToken()
	if len(ips) > 0 {
		fmt.Printf("  备用网页 : http://%s:%d/?token=%s\n", ips[0], cfg.Port, tok)
	} else {
		fmt.Printf("  本地端口 : http://127.0.0.1:%d/?token=%s\n", cfg.Port, tok)
	}
	fmt.Println("------------------------------------------------------------")
	fmt.Println("  按 Ctrl+C 或直接关闭本窗口即可彻底退出（不留后台残留）")
	fmt.Println("============================================================")
}
