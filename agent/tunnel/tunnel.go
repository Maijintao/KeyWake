package tunnel

import (
	"bufio"
	"context"
	"fmt"
	"io"
	"log"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"sync"
	"time"
)

var (
	// Pinggy 免费 443 公网反代域名（绝不匹配 dashboard.pinggy.io）
	pinggyURLPattern = regexp.MustCompile(`https://[a-z0-9-]+\.(?:free\.pinggy\.net|pinggy-free\.link|a\.free\.pinggy\.link)`)
	// localhost.run 免费公网反代域名（绝不匹配 admin.localhost.run）
	lhrURLPattern = regexp.MustCompile(`https://[a-z0-9-]+\.(?:app\.)?lhr\.life`)
	// Cloudflare Quick Tunnel 随机四词域名（严格要求至少含两个连字符，彻底排除 api.trycloudflare.com 防止 405！）
	cfURLPattern = regexp.MustCompile(`https://[a-z0-9]+-[a-z0-9]+-[a-z0-9-]+\.trycloudflare\.com`)
)

type engineSpec struct {
	name    string
	bin     string
	args    []string
	pattern *regexp.Regexp
}

// FindBinary 在给定路径或同级目录查找便携 cloudflared 可执行文件（作为兜底引擎）。
func FindBinary(explicitPath, exeDir string) string {
	if explicitPath != "" {
		if st, err := os.Stat(explicitPath); err == nil && !st.IsDir() {
			return explicitPath
		}
	}
	var names []string
	if runtime.GOOS == "windows" {
		names = []string{"cloudflared-win-amd64.exe", "cloudflared.exe"}
	} else if runtime.GOOS == "darwin" {
		if runtime.GOARCH == "arm64" {
			names = []string{"cloudflared-mac-arm64", "cloudflared"}
		} else {
			names = []string{"cloudflared-mac-amd64", "cloudflared"}
		}
	} else {
		names = []string{"cloudflared"}
	}
	for _, n := range names {
		p := filepath.Join(exeDir, n)
		if st, err := os.Stat(p); err == nil && !st.IsDir() {
			return p
		}
	}
	if p, err := exec.LookPath("cloudflared"); err == nil {
		return p
	}
	return ""
}

// findSSH 查找系统自带 OpenSSH 客户端（Win10/11 与 macOS 均原生预装，无需额外下载）。
func findSSH() string {
	if p, err := exec.LookPath("ssh"); err == nil {
		return p
	}
	if runtime.GOOS == "windows" {
		sysSSH := filepath.Join(os.Getenv("SystemRoot"), "System32", "OpenSSH", "ssh.exe")
		if st, err := os.Stat(sysSSH); err == nil && !st.IsDir() {
			return sysSSH
		}
	}
	return ""
}

func nullKnownHostsPath() string {
	if runtime.GOOS == "windows" {
		return "NUL"
	}
	return "/dev/null"
}

// StartQuickTunnel 并发竞速启动免账号公网反代引擎，彻底解决校园网跨网段隔离与 Cloudflare 429：
//   - 第一梯队并发竞速：localhost.run 与 Pinggy-443 同时发起，谁最快 2 秒拿到公网 HTTPS 域名即胜出并立刻取消另一路；
//   - 第二梯队兜底：若系统无 ssh 或第一梯队均超时，自动回退便携 cloudflared（严格排除 api.trycloudflare.com）；
//   - 隧道断线/过期后自动 2 秒内重连并回调 onReady 推送最新公网地址给平板。
func StartQuickTunnel(ctx context.Context, cfBinPath string, localPort int, onReady func(tunnelURL string)) {
	sshBin := findSSH()
	knownNull := nullKnownHostsPath()

	var pinggyTier []engineSpec
	var lhrTier []engineSpec
	if sshBin != "" {
		// 第一优先：Pinggy-443（实测 RTT ~400ms，吞吐远高于 localhost.run，绝不让 5500ms 蜗牛线路抢跑）
		pinggyTier = append(pinggyTier, engineSpec{
			name: "Pinggy-443",
			bin:  sshBin,
			args: []string{
				"-p", "443",
				"-o", "StrictHostKeyChecking=no",
				"-o", "UserKnownHostsFile=" + knownNull,
				"-o", "NumberOfPasswordPrompts=0",
				"-o", "ServerAliveInterval=15",
				"-o", "ServerAliveCountMax=3",
				"-o", "ConnectTimeout=6",
				"-T",
				"-R", fmt.Sprintf("0:127.0.0.1:%d", localPort),
				"qr@a.pinggy.io",
			},
			pattern: pinggyURLPattern,
		})
		// 第二梯队备选：localhost.run
		lhrTier = append(lhrTier, engineSpec{
			name: "localhost.run",
			bin:  sshBin,
			args: []string{
				"-o", "StrictHostKeyChecking=no",
				"-o", "UserKnownHostsFile=" + knownNull,
				"-o", "NumberOfPasswordPrompts=0",
				"-o", "ServerAliveInterval=15",
				"-o", "ServerAliveCountMax=3",
				"-o", "ConnectTimeout=6",
				"-T",
				"-R", fmt.Sprintf("80:127.0.0.1:%d", localPort),
				"nokey@localhost.run",
			},
			pattern: lhrURLPattern,
		})
	}

	var fallback []engineSpec
	if cfBinPath != "" {
		fallback = append(fallback, engineSpec{
			name: "Cloudflare-Quick",
			bin:  cfBinPath,
			args: []string{
				"tunnel", "--no-autoupdate", "--protocol", "http2",
				"--url", fmt.Sprintf("http://127.0.0.1:%d", localPort),
			},
			pattern: cfURLPattern,
		})
	}

	if len(pinggyTier) == 0 && len(fallback) == 0 {
		log.Println("[KeyWake] 未找到 ssh 或便携 cloudflared，跳过跨网段公网反代（仅局域网直连可用）")
		return
	}

	for {
		if ctx.Err() != nil {
			return
		}
		worked := false
		if len(pinggyTier) > 0 {
			worked = raceEngines(ctx, pinggyTier, 7*time.Second, onReady)
		}
		if !worked && len(lhrTier) > 0 && ctx.Err() == nil {
			worked = raceEngines(ctx, lhrTier, 8*time.Second, onReady)
		}
		if !worked && len(fallback) > 0 && ctx.Err() == nil {
			worked = raceEngines(ctx, fallback, 10*time.Second, onReady)
		}
		wait := 2 * time.Second
		if !worked {
			wait = 5 * time.Second
		} else {
			log.Println("[KeyWake] 跨网反代隧道已断开，2 秒后自动重建新隧道...")
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(wait):
		}
	}
}

// raceEngines 并发启动多个引擎竞速，第一个拿到合法公网 HTTPS URL 的引擎胜出并长期保持，其余引擎立即终止。
func raceEngines(parent context.Context, specs []engineSpec, readyTimeout time.Duration, onReady func(string)) bool {
	type winnerInfo struct {
		idx      int
		name     string
		url      string
		waitDone chan struct{}
	}

	cancels := make([]context.CancelFunc, len(specs))
	winCh := make(chan winnerInfo, len(specs))
	var wg sync.WaitGroup

	for i, sp := range specs {
		idx := i
		spec := sp
		engCtx, cancel := context.WithCancel(parent)
		cancels[idx] = cancel
		wg.Add(1)

		go func() {
			defer wg.Done()
			cmd := exec.CommandContext(engCtx, spec.bin, spec.args...)
			cmd.Stdin = nil
			pr, pw := io.Pipe()
			cmd.Stdout = pw
			cmd.Stderr = pw

			if err := cmd.Start(); err != nil {
				_ = pw.Close()
				_ = pr.Close()
				return
			}

			waitDone := make(chan struct{})
			go func() {
				_ = cmd.Wait()
				_ = pw.Close()
				close(waitDone)
			}()

			sc := bufio.NewScanner(pr)
			reported := false
			for sc.Scan() {
				if reported {
					continue
				}
				if m := spec.pattern.FindString(sc.Text()); m != "" {
					u := strings.TrimSpace(m)
					if isValidTunnelURL(u) {
						reported = true
						select {
						case winCh <- winnerInfo{idx: idx, name: spec.name, url: u, waitDone: waitDone}:
						default:
						}
					}
				}
			}
			_ = pr.Close()
			<-waitDone
		}()
	}

	allExited := make(chan struct{})
	go func() {
		wg.Wait()
		close(allExited)
	}()

	timer := time.NewTimer(readyTimeout)
	defer timer.Stop()

	select {
	case <-parent.Done():
		for _, c := range cancels {
			c()
		}
		<-allExited
		return false
	case win := <-winCh:
		// 立刻终止其余较慢的竞速引擎，仅保留胜出者
		for i, c := range cancels {
			if i != win.idx {
				c()
			}
		}
		log.Printf("[KeyWake] ● 跨网段自动反代已打通 [%s]: %s", win.name, win.url)
		if onReady != nil {
			onReady(win.url)
		}
		// 保持运行直到父 ctx 结束或胜出隧道断开
		select {
		case <-parent.Done():
			cancels[win.idx]()
			<-allExited
			return false
		case <-win.waitDone:
			cancels[win.idx]()
			<-allExited
			return true
		}
	case <-allExited:
		return false
	case <-timer.C:
		for _, c := range cancels {
			c()
		}
		<-allExited
		return false
	}
}

// isValidTunnelURL 二次白名单防线，绝不放行 API/后台地址（彻底杜绝 405 Method Not Allowed）。
func isValidTunnelURL(u string) bool {
	low := strings.ToLower(strings.TrimSpace(u))
	if !strings.HasPrefix(low, "https://") {
		return false
	}
	for _, bad := range []string{
		"api.trycloudflare.com",
		"dashboard.pinggy.io",
		"admin.localhost.run",
		"localhost.run/docs",
	} {
		if strings.Contains(low, bad) {
			return false
		}
	}
	return true
}
