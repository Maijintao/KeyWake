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
)

var cfURLPattern = regexp.MustCompile(`https://[a-z0-9-]+\.trycloudflare\.com`)

// FindBinary 在给定路径或同级目录查找便携 cloudflared 可执行文件。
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

// StartQuickTunnel 启动免账号 Cloudflare Quick Tunnel（强制 http2 走 TCP 443 穿透高校校园网），
// 获取到临时公网反代域名后立即回调 onReady，随 ctx 退出自动终止子进程。
func StartQuickTunnel(ctx context.Context, binPath string, localPort int, onReady func(tunnelURL string)) {
	if binPath == "" {
		log.Println("[KeyWake] 未找到便携 cloudflared，跳过跨网段公网反代（仅局域网直连可用）")
		return
	}
	target := fmt.Sprintf("http://127.0.0.1:%d", localPort)
	cmd := exec.CommandContext(ctx, binPath,
		"tunnel", "--no-autoupdate", "--protocol", "http2", "--url", target)

	pr, pw := io.Pipe()
	cmd.Stdout = pw
	cmd.Stderr = pw

	if err := cmd.Start(); err != nil {
		log.Printf("[KeyWake] 启动免账号反代隧道失败: %v", err)
		_ = pw.Close()
		_ = pr.Close()
		return
	}

	go func() {
		defer pr.Close()
		sc := bufio.NewScanner(pr)
		found := false
		for sc.Scan() {
			line := sc.Text()
			if !found {
				if m := cfURLPattern.FindString(line); m != "" {
					found = true
					u := strings.TrimSpace(m)
					log.Printf("[KeyWake] ● 跨网段自动反代已打通（零配置免账号）: %s", u)
					if onReady != nil {
						onReady(u)
					}
				}
			}
		}
	}()

	_ = cmd.Wait()
	_ = pw.Close()
}
