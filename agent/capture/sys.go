package capture

import (
	"os/exec"
	"runtime"
	"strings"
)

// OpenPath 使用目标电脑默认程序打开刚传上来的文件（答辩一键展演），零 CGO 跨平台支持。
func OpenPath(path string) error {
	if runtime.GOOS == "windows" {
		return exec.Command("cmd", "/c", "start", "", path).Start()
	}
	if runtime.GOOS == "darwin" {
		return exec.Command("open", path).Start()
	}
	return exec.Command("xdg-open", path).Start()
}

// OpenBrowser 自动在讲台电脑拉起默认浏览器全屏大屏展示页。
func OpenBrowser(url string) {
	if runtime.GOOS == "windows" {
		// 优先尝试 Edge / Chrome 的无地址栏 App 沉浸窗口模式，失败自动回退默认浏览器
		if err := exec.Command("cmd", "/c", "start", "", "msedge", "--app="+url).Start(); err == nil {
			return
		}
		_ = exec.Command("cmd", "/c", "start", "", url).Start()
		return
	}
	if runtime.GOOS == "darwin" {
		// 若装有 Chrome，直接以纯净无地址栏窗口打开；否则用系统默认浏览器
		if err := exec.Command("open", "-na", "Google Chrome", "--args", "--app="+url).Start(); err == nil {
			return
		}
		_ = exec.Command("open", url).Start()
		return
	}
	_ = exec.Command("xdg-open", url).Start()
}

// ReadClipboard 读取本机剪贴板文本（跨平台无 CGO）。
func ReadClipboard() (string, error) {
	if runtime.GOOS == "darwin" {
		out, err := exec.Command("pbpaste").Output()
		return string(out), err
	}
	if runtime.GOOS == "windows" {
		out, err := exec.Command("powershell", "-NoProfile", "-Command", "Get-Clipboard").Output()
		return strings.TrimRight(string(out), "\r\n"), err
	}
	return "", nil
}

// WriteClipboard 写入本机剪贴板文本（跨平台无 CGO）。
func WriteClipboard(text string) error {
	if runtime.GOOS == "darwin" {
		cmd := exec.Command("pbcopy")
		cmd.Stdin = strings.NewReader(text)
		return cmd.Run()
	}
	if runtime.GOOS == "windows" {
		cmd := exec.Command("cmd", "/c", "clip")
		cmd.Stdin = strings.NewReader(text)
		return cmd.Run()
	}
	return nil
}
