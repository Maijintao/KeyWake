//go:build windows

package capture

import (
	"errors"
	"image"
	"os/exec"
	"strings"
	"syscall"
	"unicode/utf16"
	"unsafe"
)

var (
	user32                  = syscall.NewLazyDLL("user32.dll")
	gdi32                   = syscall.NewLazyDLL("gdi32.dll")
	kernel32                = syscall.NewLazyDLL("kernel32.dll")
	procSetProcessDPIAware  = user32.NewProc("SetProcessDPIAware")
	procGetSystemMetrics    = user32.NewProc("GetSystemMetrics")
	procGetDC               = user32.NewProc("GetDC")
	procReleaseDC           = user32.NewProc("ReleaseDC")
	procSendInput           = user32.NewProc("SendInput")
	procOpenClipboard       = user32.NewProc("OpenClipboard")
	procCloseClipboard      = user32.NewProc("CloseClipboard")
	procEmptyClipboard      = user32.NewProc("EmptyClipboard")
	procGetClipboardData    = user32.NewProc("GetClipboardData")
	procSetClipboardData    = user32.NewProc("SetClipboardData")
	procCreateCompatibleDC  = gdi32.NewProc("CreateCompatibleDC")
	procDeleteDC            = gdi32.NewProc("DeleteDC")
	procCreateCompatibleBmp = gdi32.NewProc("CreateCompatibleBitmap")
	procSelectObject        = gdi32.NewProc("SelectObject")
	procDeleteObject        = gdi32.NewProc("DeleteObject")
	procBitBlt              = gdi32.NewProc("BitBlt")
	procStretchBlt          = gdi32.NewProc("StretchBlt")
	procSetStretchBltMode   = gdi32.NewProc("SetStretchBltMode")
	procGetDIBits           = gdi32.NewProc("GetDIBits")
	procGlobalAlloc         = kernel32.NewProc("GlobalAlloc")
	procGlobalLock          = kernel32.NewProc("GlobalLock")
	procGlobalUnlock        = kernel32.NewProc("GlobalUnlock")
)

func init() {
	// 启用进程 DPI 感知，确保高分屏教学电脑抓屏与鼠标坐标 1:1 精准不偏移
	_, _, _ = procSetProcessDPIAware.Call()
}

type bitmapInfoHeader struct {
	biSize          uint32
	biWidth         int32
	biHeight        int32
	biPlanes        uint16
	biBitCount      uint16
	biCompression   uint32
	biSizeImage     uint32
	biXPelsPerMeter int32
	biYPelsPerMeter int32
	biClrUsed       uint32
	biClrImportant  uint32
}

type mouseInput struct {
	dx          int32
	dy          int32
	mouseData   uint32
	dwFlags     uint32
	time        uint32
	dwExtraInfo uintptr
}

type keybdInput struct {
	wVk         uint16
	wScan       uint16
	dwFlags     uint32
	time        uint32
	dwExtraInfo uintptr
}

type inputUnion struct {
	inputType uint32
	pad       uint32
	mi        mouseInput
}

type keyInputUnion struct {
	inputType uint32
	pad       uint32
	ki        keybdInput
	pad2      [8]byte
}

const (
	smCxScreen = 0
	smCyScreen = 1
	srcCopy    = 0x00CC0020
	halftone   = 4

	inputMouse    = 0
	inputKeyboard = 1

	mouseEventMove       = 0x0001
	mouseEventLeftDown   = 0x0002
	mouseEventLeftUp     = 0x0004
	mouseEventRightDown  = 0x0008
	mouseEventRightUp    = 0x0010
	mouseEventWheel      = 0x0800
	mouseEventAbsolute   = 0x8000
	keyEventKeyUp        = 0x0002
	keyEventUnicode      = 0x0004
	cfUnicodeText        = 13
	gmemMoveable         = 0x0002
)

// ScreenSize 返回 Windows 主显示器真实像素分辨率。
func ScreenSize() (int, int) {
	w, _, _ := procGetSystemMetrics.Call(smCxScreen)
	h, _, _ := procGetSystemMetrics.Call(smCyScreen)
	return int(w), int(h)
}

// PermissionStatus Windows 普通用户态抓屏与 SendInput 默认直接可用。
func PermissionStatus() (bool, bool) {
	return true, true
}

// CaptureScreen 使用纯 Win32 GDI 高速截取桌面并下采样为 RGBA。
func CaptureScreen(maxW int) (*FrameResult, error) {
	sw, sh := ScreenSize()
	if sw <= 0 || sh <= 0 {
		return nil, errors.New("无法读取 Windows 屏幕尺寸")
	}

	dstW, dstH := sw, sh
	if maxW > 0 && sw > maxW {
		dstW = maxW
		dstH = sh * maxW / sw
		if dstH < 1 {
			dstH = 1
		}
	}

	hdcScreen, _, _ := procGetDC.Call(0)
	if hdcScreen == 0 {
		return nil, errors.New("GetDC 失败")
	}
	defer procReleaseDC.Call(0, hdcScreen)

	hdcMem, _, _ := procCreateCompatibleDC.Call(hdcScreen)
	if hdcMem == 0 {
		return nil, errors.New("CreateCompatibleDC 失败")
	}
	defer procDeleteDC.Call(hdcMem)

	hBmp, _, _ := procCreateCompatibleBmp.Call(hdcScreen, uintptr(dstW), uintptr(dstH))
	if hBmp == 0 {
		return nil, errors.New("CreateCompatibleBitmap 失败")
	}
	defer procDeleteObject.Call(hBmp)

	oldObj, _, _ := procSelectObject.Call(hdcMem, hBmp)
	defer procSelectObject.Call(hdcMem, oldObj)

	if dstW == sw && dstH == sh {
		_, _, _ = procBitBlt.Call(hdcMem, 0, 0, uintptr(dstW), uintptr(dstH), hdcScreen, 0, 0, srcCopy)
	} else {
		_, _, _ = procSetStretchBltMode.Call(hdcMem, halftone)
		_, _, _ = procStretchBlt.Call(
			hdcMem, 0, 0, uintptr(dstW), uintptr(dstH),
			hdcScreen, 0, 0, uintptr(sw), uintptr(sh), srcCopy,
		)
	}

	var bi bitmapInfoHeader
	bi.biSize = uint32(unsafe.Sizeof(bi))
	bi.biWidth = int32(dstW)
	bi.biHeight = -int32(dstH) // 负值表示自顶向下扫描行
	bi.biPlanes = 1
	bi.biBitCount = 32
	bi.biCompression = 0

	buf := make([]byte, dstW*dstH*4)
	ret, _, _ := procGetDIBits.Call(
		hdcMem, hBmp, 0, uintptr(dstH),
		uintptr(unsafe.Pointer(&buf[0])),
		uintptr(unsafe.Pointer(&bi)),
		0,
	)
	if ret == 0 {
		return nil, errors.New("GetDIBits 抓取失败")
	}

	// Win32 DIB 输出为 BGRA，原地转换为标准 RGBA
	for i := 0; i < len(buf); i += 4 {
		buf[i], buf[i+2] = buf[i+2], buf[i]
		buf[i+3] = 255
	}

	img := &image.RGBA{
		Pix:    buf,
		Stride: dstW * 4,
		Rect:   image.Rect(0, 0, dstW, dstH),
	}
	return &FrameResult{
		Img:     img,
		ScreenW: sw,
		ScreenH: sh,
		Hash:    FastHashRGBA(img),
	}, nil
}

func sendMouse(flags uint32, absX, absY int32, wheel uint32) {
	in := inputUnion{
		inputType: inputMouse,
		mi: mouseInput{
			dx:        absX,
			dy:        absY,
			mouseData: wheel,
			dwFlags:   flags,
		},
	}
	_, _, _ = procSendInput.Call(1, uintptr(unsafe.Pointer(&in)), unsafe.Sizeof(in))
}

func sendKey(vk uint16, flags uint32) {
	in := keyInputUnion{
		inputType: inputKeyboard,
		ki: keybdInput{
			wVk:     vk,
			dwFlags: flags,
		},
	}
	_, _, _ = procSendInput.Call(1, uintptr(unsafe.Pointer(&in)), unsafe.Sizeof(in))
}

func tapKey(vk uint16) {
	sendKey(vk, 0)
	sendKey(vk, keyEventKeyUp)
}

func tapCombo(modVk, keyVk uint16) {
	sendKey(modVk, 0)
	sendKey(keyVk, 0)
	sendKey(keyVk, keyEventKeyUp)
	sendKey(modVk, keyEventKeyUp)
}

// InjectInput 向 Windows 注入原生鼠标、滚轮与键盘事件。
func InjectInput(ev InputEvent) error {
	ax := int32(Clamp01(ev.X) * 65535.0)
	ay := int32(Clamp01(ev.Y) * 65535.0)

	switch ev.Type {
	case "move":
		sendMouse(mouseEventMove|mouseEventAbsolute, ax, ay, 0)
	case "down":
		sendMouse(mouseEventMove|mouseEventAbsolute|mouseEventLeftDown, ax, ay, 0)
	case "up":
		sendMouse(mouseEventMove|mouseEventAbsolute|mouseEventLeftUp, ax, ay, 0)
	case "click":
		sendMouse(mouseEventMove|mouseEventAbsolute|mouseEventLeftDown, ax, ay, 0)
		sendMouse(mouseEventMove|mouseEventAbsolute|mouseEventLeftUp, ax, ay, 0)
	case "rclick":
		sendMouse(mouseEventMove|mouseEventAbsolute|mouseEventRightDown, ax, ay, 0)
		sendMouse(mouseEventMove|mouseEventAbsolute|mouseEventRightUp, ax, ay, 0)
	case "dblclick":
		for i := 0; i < 2; i++ {
			sendMouse(mouseEventMove|mouseEventAbsolute|mouseEventLeftDown, ax, ay, 0)
			sendMouse(mouseEventMove|mouseEventAbsolute|mouseEventLeftUp, ax, ay, 0)
		}
	case "scroll":
		delta := int32(ev.DY * 120)
		sendMouse(mouseEventWheel, 0, 0, uint32(delta))
	case "key":
		injectWinKey(strings.ToLower(strings.TrimSpace(ev.Key)))
	case "text":
		for _, r := range utf16.Encode([]rune(ev.Text)) {
			d := keyInputUnion{inputType: inputKeyboard, ki: keybdInput{wScan: r, dwFlags: keyEventUnicode}}
			u := keyInputUnion{inputType: inputKeyboard, ki: keybdInput{wScan: r, dwFlags: keyEventUnicode | keyEventKeyUp}}
			_, _, _ = procSendInput.Call(1, uintptr(unsafe.Pointer(&d)), unsafe.Sizeof(d))
			_, _, _ = procSendInput.Call(1, uintptr(unsafe.Pointer(&u)), unsafe.Sizeof(u))
		}
	}
	return nil
}

func injectWinKey(k string) {
	switch k {
	case "left":
		tapKey(0x25)
	case "up":
		tapKey(0x26)
	case "right":
		tapKey(0x27)
	case "down":
		tapKey(0x28)
	case "esc":
		tapKey(0x1B)
	case "space":
		tapKey(0x20)
	case "enter":
		tapKey(0x0D)
	case "back":
		tapKey(0x08)
	case "tab":
		tapKey(0x09)
	case "f5":
		tapKey(0x74)
	case "copy":
		tapCombo(0x11, 'C')
	case "paste":
		tapCombo(0x11, 'V')
	case "undo":
		tapCombo(0x11, 'Z')
	case "selectall":
		tapCombo(0x11, 'A')
	case "desktop":
		tapCombo(0x5B, 'D') // Win + D
	}
}

// ReadClipboard 读取 Windows 剪贴板 Unicode 文本。
func ReadClipboard() (string, error) {
	r, _, _ := procOpenClipboard.Call(0)
	if r == 0 {
		return "", errors.New("OpenClipboard 失败")
	}
	defer procCloseClipboard.Call()
	h, _, _ := procGetClipboardData.Call(cfUnicodeText)
	if h == 0 {
		return "", nil
	}
	ptr, _, _ := procGlobalLock.Call(h)
	if ptr == 0 {
		return "", nil
	}
	defer procGlobalUnlock.Call(h)
	return syscall.UTF16ToString((*[1 << 20]uint16)(unsafe.Pointer(ptr))[:]), nil
}

// WriteClipboard 写入 Windows 剪贴板 Unicode 文本。
func WriteClipboard(text string) error {
	u16 := utf16.Encode([]rune(text))
	u16 = append(u16, 0)
	size := uintptr(len(u16) * 2)

	hMem, _, _ := procGlobalAlloc.Call(gmemMoveable, size)
	if hMem == 0 {
		return errors.New("GlobalAlloc 失败")
	}
	ptr, _, _ := procGlobalLock.Call(hMem)
	if ptr == 0 {
		return errors.New("GlobalLock 失败")
	}
	dst := (*[1 << 20]uint16)(unsafe.Pointer(ptr))[:len(u16)]
	copy(dst, u16)
	_, _, _ = procGlobalUnlock.Call(hMem)

	r, _, _ := procOpenClipboard.Call(0)
	if r == 0 {
		return errors.New("OpenClipboard 失败")
	}
	defer procCloseClipboard.Call()
	_, _, _ = procEmptyClipboard.Call()
	_, _, _ = procSetClipboardData.Call(cfUnicodeText, hMem)
	return nil
}

// OpenPath 使用 Windows 默认关联程序打开刚上传到讲台电脑的文件。
func OpenPath(path string) error {
	return exec.Command("cmd", "/c", "start", "", path).Start()
}
