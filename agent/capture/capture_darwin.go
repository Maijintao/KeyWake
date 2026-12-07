//go:build darwin

package capture

/*
#cgo LDFLAGS: -framework CoreGraphics -framework CoreFoundation -framework ApplicationServices
#include <CoreGraphics/CoreGraphics.h>
#include <ApplicationServices/ApplicationServices.h>
#include <stdlib.h>
#include <string.h>

// 读取主屏幕逻辑尺寸（用于 Retina 下精准坐标映射）
static void kw_screen_bounds(int *outW, int *outH) {
    CGDirectDisplayID mainId = CGMainDisplayID();
    CGRect bounds = CGDisplayBounds(mainId);
    *outW = (int)bounds.size.width;
    *outH = (int)bounds.size.height;
}

// 高速截取主屏幕并直接按目标宽度下采样输出 RGBA 缓冲区
static unsigned char* kw_capture_rgba(int maxW, int *outW, int *outH, int *logW, int *logH) {
    CGDirectDisplayID mainId = CGMainDisplayID();
    CGRect bounds = CGDisplayBounds(mainId);
    *logW = (int)bounds.size.width;
    *logH = (int)bounds.size.height;

    CGImageRef img = CGDisplayCreateImage(mainId);
    if (!img) {
        return NULL;
    }

    size_t srcW = CGImageGetWidth(img);
    size_t srcH = CGImageGetHeight(img);
    if (srcW == 0 || srcH == 0) {
        CGImageRelease(img);
        return NULL;
    }

    size_t dstW = srcW;
    size_t dstH = srcH;
    if (maxW > 0 && (int)srcW > maxW) {
        dstW = (size_t)maxW;
        dstH = (size_t)((double)srcH * (double)maxW / (double)srcW);
        if (dstH < 1) dstH = 1;
    }

    size_t bytesPerRow = dstW * 4;
    unsigned char *buf = (unsigned char*)malloc(bytesPerRow * dstH);
    if (!buf) {
        CGImageRelease(img);
        return NULL;
    }

    CGColorSpaceRef cs = CGColorSpaceCreateDeviceRGB();
    CGContextRef ctx = CGBitmapContextCreate(
        buf, dstW, dstH, 8, bytesPerRow, cs,
        kCGImageAlphaPremultipliedLast | kCGBitmapByteOrder32Big
    );
    CGColorSpaceRelease(cs);

    if (!ctx) {
        free(buf);
        CGImageRelease(img);
        return NULL;
    }

    CGContextSetInterpolationQuality(ctx, kCGInterpolationLow);
    CGContextDrawImage(ctx, CGRectMake(0, 0, (CGFloat)dstW, (CGFloat)dstH), img);
    CGContextRelease(ctx);
    CGImageRelease(img);

    *outW = (int)dstW;
    *outH = (int)dstH;
    return buf;
}

// 鼠标事件注入（type: 0=move, 1=down, 2=up, 3=click, 4=rclick, 5=dblclick, 6=drag）
static void kw_mouse_event(int kind, double x, double y) {
    CGPoint pt = CGPointMake(x, y);
    if (kind == 0) {
        CGEventRef e = CGEventCreateMouseEvent(NULL, kCGEventMouseMoved, pt, kCGMouseButtonLeft);
        if (e) { CGEventPost(kCGHIDEventTap, e); CFRelease(e); }
    } else if (kind == 1) {
        CGEventRef e = CGEventCreateMouseEvent(NULL, kCGEventLeftMouseDown, pt, kCGMouseButtonLeft);
        if (e) { CGEventPost(kCGHIDEventTap, e); CFRelease(e); }
    } else if (kind == 2) {
        CGEventRef e = CGEventCreateMouseEvent(NULL, kCGEventLeftMouseUp, pt, kCGMouseButtonLeft);
        if (e) { CGEventPost(kCGHIDEventTap, e); CFRelease(e); }
    } else if (kind == 6) {
        CGEventRef e = CGEventCreateMouseEvent(NULL, kCGEventLeftMouseDragged, pt, kCGMouseButtonLeft);
        if (e) { CGEventPost(kCGHIDEventTap, e); CFRelease(e); }
    } else if (kind == 3) {
        CGEventRef d = CGEventCreateMouseEvent(NULL, kCGEventLeftMouseDown, pt, kCGMouseButtonLeft);
        CGEventRef u = CGEventCreateMouseEvent(NULL, kCGEventLeftMouseUp, pt, kCGMouseButtonLeft);
        if (d) { CGEventPost(kCGHIDEventTap, d); CFRelease(d); }
        if (u) { CGEventPost(kCGHIDEventTap, u); CFRelease(u); }
    } else if (kind == 4) {
        CGEventRef d = CGEventCreateMouseEvent(NULL, kCGEventRightMouseDown, pt, kCGMouseButtonRight);
        CGEventRef u = CGEventCreateMouseEvent(NULL, kCGEventRightMouseUp, pt, kCGMouseButtonRight);
        if (d) { CGEventPost(kCGHIDEventTap, d); CFRelease(d); }
        if (u) { CGEventPost(kCGHIDEventTap, u); CFRelease(u); }
    } else if (kind == 5) {
        for (int i = 1; i <= 2; i++) {
            CGEventRef d = CGEventCreateMouseEvent(NULL, kCGEventLeftMouseDown, pt, kCGMouseButtonLeft);
            CGEventRef u = CGEventCreateMouseEvent(NULL, kCGEventLeftMouseUp, pt, kCGMouseButtonLeft);
            if (d) { CGEventSetIntegerValueField(d, kCGMouseEventClickState, i); CGEventPost(kCGHIDEventTap, d); CFRelease(d); }
            if (u) { CGEventSetIntegerValueField(u, kCGMouseEventClickState, i); CGEventPost(kCGHIDEventTap, u); CFRelease(u); }
        }
    }
}

static void kw_scroll_event(int dy, int dx) {
    CGEventRef e = CGEventCreateScrollWheelEvent(NULL, kCGScrollEventUnitPixel, 2, dy, dx);
    if (e) {
        CGEventPost(kCGHIDEventTap, e);
        CFRelease(e);
    }
}

static void kw_key_event(CGKeyCode keyCode, CGEventFlags flags) {
    CGEventRef d = CGEventCreateKeyboardEvent(NULL, keyCode, true);
    CGEventRef u = CGEventCreateKeyboardEvent(NULL, keyCode, false);
    if (d) {
        if (flags != 0) CGEventSetFlags(d, flags);
        CGEventPost(kCGHIDEventTap, d);
        CFRelease(d);
    }
    if (u) {
        if (flags != 0) CGEventSetFlags(u, flags);
        CGEventPost(kCGHIDEventTap, u);
        CFRelease(u);
    }
}

static void kw_unicode_text(const UniChar *chars, size_t len) {
    CGEventRef d = CGEventCreateKeyboardEvent(NULL, 0, true);
    CGEventRef u = CGEventCreateKeyboardEvent(NULL, 0, false);
    if (d) {
        CGEventKeyboardSetUnicodeString(d, len, chars);
        CGEventPost(kCGHIDEventTap, d);
        CFRelease(d);
    }
    if (u) {
        CGEventKeyboardSetUnicodeString(u, len, chars);
        CGEventPost(kCGHIDEventTap, u);
        CFRelease(u);
    }
}

static int kw_has_screen_perm() {
    return CGPreflightScreenCaptureAccess() ? 1 : 0;
}

static int kw_has_ax_perm() {
    return AXIsProcessTrusted() ? 1 : 0;
}
*/
import "C"

import (
	"errors"
	"image"
	"os/exec"
	"strings"
	"sync"
	"unicode/utf16"
	"unsafe"
)

var (
	mouseDownMu sync.Mutex
	isLeftDown  bool
)

// ScreenSize 返回 macOS 主屏幕逻辑尺寸。
func ScreenSize() (int, int) {
	var w, h C.int
	C.kw_screen_bounds(&w, &h)
	return int(w), int(h)
}

// PermissionStatus 返回当前 macOS 屏幕录制与辅助功能授权状态。
func PermissionStatus() (screenOK bool, controlOK bool) {
	return C.kw_has_screen_perm() != 0, C.kw_has_ax_perm() != 0
}

// CaptureScreen 截取主屏幕并按 maxW 下采样返回 FrameResult。
func CaptureScreen(maxW int) (*FrameResult, error) {
	var outW, outH, logW, logH C.int
	ptr := C.kw_capture_rgba(C.int(maxW), &outW, &outH, &logW, &logH)
	if ptr == nil || outW <= 0 || outH <= 0 {
		return nil, errors.New("无法截取 macOS 屏幕，请在 系统设置 -> 隐私与安全性 -> 屏幕录制 中允许当前终端/KeyWake")
	}
	defer C.free(unsafe.Pointer(ptr))

	w, h := int(outW), int(outH)
	size := w * h * 4
	pix := make([]byte, size)
	copy(pix, unsafe.Slice((*byte)(unsafe.Pointer(ptr)), size))

	img := &image.RGBA{
		Pix:    pix,
		Stride: w * 4,
		Rect:   image.Rect(0, 0, w, h),
	}
	return &FrameResult{
		Img:     img,
		ScreenW: int(logW),
		ScreenH: int(logH),
		Hash:    FastHashRGBA(img),
	}, nil
}

// InjectInput 向 macOS 注入精准鼠标、滚轮与键盘事件。
func InjectInput(ev InputEvent) error {
	sw, sh := ScreenSize()
	if sw <= 0 || sh <= 0 {
		return errors.New("invalid screen bounds")
	}
	x := Clamp01(ev.X) * float64(sw)
	y := Clamp01(ev.Y) * float64(sh)

	switch ev.Type {
	case "move":
		mouseDownMu.Lock()
		dragging := isLeftDown
		mouseDownMu.Unlock()
		if dragging {
			C.kw_mouse_event(6, C.double(x), C.double(y))
		} else {
			C.kw_mouse_event(0, C.double(x), C.double(y))
		}
	case "down":
		mouseDownMu.Lock()
		isLeftDown = true
		mouseDownMu.Unlock()
		C.kw_mouse_event(1, C.double(x), C.double(y))
	case "up":
		mouseDownMu.Lock()
		isLeftDown = false
		mouseDownMu.Unlock()
		C.kw_mouse_event(2, C.double(x), C.double(y))
	case "click":
		C.kw_mouse_event(3, C.double(x), C.double(y))
	case "rclick":
		C.kw_mouse_event(4, C.double(x), C.double(y))
	case "dblclick":
		C.kw_mouse_event(5, C.double(x), C.double(y))
	case "scroll":
		C.kw_scroll_event(C.int(ev.DY*28), C.int(ev.DX*28))
	case "key":
		injectMacKey(strings.ToLower(strings.TrimSpace(ev.Key)))
	case "text":
		if ev.Text != "" {
			u16 := utf16.Encode([]rune(ev.Text))
			if len(u16) > 0 {
				C.kw_unicode_text((*C.UniChar)(unsafe.Pointer(&u16[0])), C.size_t(len(u16)))
			}
		}
	}
	return nil
}

func injectMacKey(k string) {
	switch k {
	case "left":
		C.kw_key_event(123, 0)
	case "right":
		C.kw_key_event(124, 0)
	case "down":
		C.kw_key_event(125, 0)
	case "up":
		C.kw_key_event(126, 0)
	case "esc":
		C.kw_key_event(53, 0)
	case "space":
		C.kw_key_event(49, 0)
	case "enter":
		C.kw_key_event(36, 0)
	case "back":
		C.kw_key_event(51, 0)
	case "tab":
		C.kw_key_event(48, 0)
	case "f5":
		// macOS Keynote/PPT 常用开始播放快捷键或 F5
		C.kw_key_event(96, 0)
	case "copy":
		C.kw_key_event(8, C.kCGEventFlagMaskCommand)
	case "paste":
		C.kw_key_event(9, C.kCGEventFlagMaskCommand)
	case "undo":
		C.kw_key_event(6, C.kCGEventFlagMaskCommand)
	case "selectall":
		C.kw_key_event(0, C.kCGEventFlagMaskCommand)
	case "desktop":
		C.kw_key_event(103, 0) // F11 显示桌面
	}
}

// ReadClipboard 读取 macOS 剪贴板文本。
func ReadClipboard() (string, error) {
	out, err := exec.Command("pbpaste").Output()
	if err != nil {
		return "", err
	}
	return string(out), nil
}

// WriteClipboard 写入 macOS 剪贴板文本。
func WriteClipboard(text string) error {
	cmd := exec.Command("pbcopy")
	cmd.Stdin = strings.NewReader(text)
	return cmd.Run()
}

// OpenPath 使用 macOS 默认程序打开刚传到电脑上的文件（答辩一键展演）。
func OpenPath(path string) error {
	return exec.Command("open", path).Start()
}
