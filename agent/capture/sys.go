package capture

import (
	"os"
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

// OpenBrowser 自动在讲台电脑弹出全屏大屏展示窗口（优先无地址栏沉浸窗口，失败必定回退默认浏览器）。
func OpenBrowser(url string) {
	if runtime.GOOS == "windows" {
		// 优先尝试系统自带 Edge 的无地址栏 App 窗口模式
		edgePaths := []string{
			`C:\Program Files (x86)\Microsoft\Edge\Application\msedge.exe`,
			`C:\Program Files\Microsoft\Edge\Application\msedge.exe`,
			`C:\Program Files\Google\Chrome\Application\chrome.exe`,
		}
		for _, p := range edgePaths {
			if _, err := os.Stat(p); err == nil {
				if err := exec.Command(p, "--app="+url, "--start-maximized").Start(); err == nil {
					return
				}
			}
		}
		_ = exec.Command("cmd", "/c", "start", "", url).Start()
		return
	}
	if runtime.GOOS == "darwin" {
		// 优先 Chrome / Edge 无地址栏沉浸窗口，确认 App 存在且 Run 成功，否则回退默认浏览器
		if _, err := os.Stat("/Applications/Google Chrome.app"); err == nil {
			if err := exec.Command("open", "-na", "Google Chrome", "--args", "--app="+url).Run(); err == nil {
				return
			}
		}
		if _, err := os.Stat("/Applications/Microsoft Edge.app"); err == nil {
			if err := exec.Command("open", "-na", "Microsoft Edge", "--args", "--app="+url).Run(); err == nil {
				return
			}
		}
		_ = exec.Command("open", url).Run()
		return
	}
	_ = exec.Command("xdg-open", url).Start()
}

// ToggleFullscreen 通过系统级快捷键切换当前讲台大屏窗口的全屏状态（绕开浏览器非手势限制）。
func ToggleFullscreen() {
	if runtime.GOOS == "windows" {
		// 对前台 Edge/Chrome --app 窗口发送 F11 切换真·无边框全屏（静默无弹窗）
		cmd := exec.Command("powershell", "-NoProfile", "-WindowStyle", "Hidden", "-Command",
			"$ws = New-Object -ComObject WScript.Shell; $ws.SendKeys('{F11}')")
		_ = cmd.Start()
		return
	}
	if runtime.GOOS == "darwin" {
		// macOS Chrome/Edge/Safari 通用系统全屏快捷键 Control+Command+F
		cmd := exec.Command("osascript", "-e",
			`tell application "System Events" to keystroke "f" using {control down, command down}`)
		_ = cmd.Start()
	}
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
