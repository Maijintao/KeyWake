package capture

import (
	"bytes"
	"image"
	"image/jpeg"
)

// InputEvent 表示来自平板端的归一化操控事件（x/y 为 0.0~1.0 相对屏幕比例，跨分辨率精准映射）。
type InputEvent struct {
	Type  string  `json:"type"`            // move, down, up, click, rclick, dblclick, scroll, key, text, laser
	X     float64 `json:"x,omitempty"`     // 归一化 X (0..1)
	Y     float64 `json:"y,omitempty"`     // 归一化 Y (0..1)
	DX    float64 `json:"dx,omitempty"`    // 水平滚轮增量
	DY    float64 `json:"dy,omitempty"`    // 垂直滚轮增量
	Key   string  `json:"key,omitempty"`   // left, right, up, down, esc, space, enter, back, tab, f5, copy, paste, undo, desktop
	Text  string  `json:"text,omitempty"`  // 直接输入的文本
	State bool    `json:"state,omitempty"` // 激光笔/按压开关
}

// FrameResult 表示一帧抓取并采样去重后的原始图像。
type FrameResult struct {
	Img     *image.RGBA
	ScreenW int
	ScreenH int
	Hash    uint64
}

// FastHashRGBA 对图像做稀疏网格 FNV-1a 像素哈希，微秒级检测画面是否发生变化。
func FastHashRGBA(img *image.RGBA) uint64 {
	if img == nil {
		return 0
	}
	b := img.Bounds()
	w, h := b.Dx(), b.Dy()
	if w <= 0 || h <= 0 {
		return 0
	}
	var hash uint64 = 14695981039346656037
	stepX := w / 48
	if stepX < 1 {
		stepX = 1
	}
	stepY := h / 32
	if stepY < 1 {
		stepY = 1
	}
	pix := img.Pix
	stride := img.Stride
	for y := 0; y < h; y += stepY {
		row := y * stride
		for x := 0; x < w; x += stepX {
			off := row + x*4
			hash ^= uint64(pix[off]) | (uint64(pix[off+1]) << 8) | (uint64(pix[off+2]) << 16)
			hash *= 1099511628211
		}
	}
	return hash
}

// EncodeJPEG 将 RGBA 帧按指定画质编码为 JPEG 字节流。
func EncodeJPEG(img *image.RGBA, quality int) ([]byte, error) {
	if quality < 30 {
		quality = 30
	}
	if quality > 95 {
		quality = 95
	}
	var buf bytes.Buffer
	buf.Grow(96 * 1024)
	if err := jpeg.Encode(&buf, img, &jpeg.Options{Quality: quality}); err != nil {
		return nil, err
	}
	return buf.Bytes(), nil
}

// Clamp01 将归一化坐标钳位到 [0, 1]。
func Clamp01(v float64) float64 {
	if v < 0 {
		return 0
	}
	if v > 1 {
		return 1
	}
	return v
}
