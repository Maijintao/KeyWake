package transfer

import (
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"sort"
	"strings"
	"time"

	"github.com/mai/keywake/agent/capture"
)

// RootEntry 表示一个便捷文件系统入口（桌面 / 下载 / U 盘根目录等）。
type RootEntry struct {
	Label string `json:"label"`
	Path  string `json:"path"`
}

// FileEntry 表示目录中的单个文件或子文件夹。
type FileEntry struct {
	Name    string `json:"name"`
	Path    string `json:"path"`
	IsDir   bool   `json:"is_dir"`
	Size    int64  `json:"size"`
	ModTime int64  `json:"mod_time"`
}

// Handler 封装电脑侧文件浏览、极速流式上传下载与剪贴板接口。
type Handler struct {
	USBRoot string
}

// Roots 返回电脑侧快捷入口列表。
func (h *Handler) Roots() []RootEntry {
	var list []RootEntry
	seen := map[string]bool{}
	add := func(label, p string) {
		if p == "" {
			return
		}
		abs, err := filepath.Abs(p)
		if err != nil {
			return
		}
		st, err := os.Stat(abs)
		if err != nil || !st.IsDir() {
			return
		}
		if seen[abs] {
			return
		}
		seen[abs] = true
		list = append(list, RootEntry{Label: label, Path: abs})
	}

	home, _ := os.UserHomeDir()
	if home != "" {
		add("桌面 Desktop", filepath.Join(home, "Desktop"))
		add("下载 Downloads", filepath.Join(home, "Downloads"))
		add("文档 Documents", filepath.Join(home, "Documents"))
	}
	if h.USBRoot != "" {
		add("KeyWake U 盘", h.USBRoot)
	}
	if home != "" {
		add("用户目录 Home", home)
	}

	if runtime.GOOS == "windows" {
		for _, drive := range []string{"C:\\", "D:\\", "E:\\", "F:\\", "G:\\"} {
			if st, err := os.Stat(drive); err == nil && st.IsDir() {
				add("磁盘 "+drive[:2], drive)
			}
		}
	} else if runtime.GOOS == "darwin" {
		if entries, err := os.ReadDir("/Volumes"); err == nil {
			for _, e := range entries {
				if e.Name() == "Macintosh HD" {
					continue
				}
				add("外接卷 "+e.Name(), filepath.Join("/Volumes", e.Name()))
			}
		}
	}
	return list
}

// HandleRoots GET /api/fs/roots
func (h *Handler) HandleRoots(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, map[string]any{"roots": h.Roots()})
}

// HandleList GET /api/fs/list?path=...
func (h *Handler) HandleList(w http.ResponseWriter, r *http.Request) {
	p := strings.TrimSpace(r.URL.Query().Get("path"))
	if p == "" {
		roots := h.Roots()
		if len(roots) > 0 {
			p = roots[0].Path
		} else {
			p, _ = os.UserHomeDir()
		}
	}
	abs, err := filepath.Abs(p)
	if err != nil {
		http.Error(w, "invalid path", http.StatusBadRequest)
		return
	}
	entries, err := os.ReadDir(abs)
	if err != nil {
		http.Error(w, err.Error(), http.StatusForbidden)
		return
	}

	items := make([]FileEntry, 0, len(entries))
	for _, e := range entries {
		name := e.Name()
		if strings.HasPrefix(name, ".") && name != ".keywake" {
			continue
		}
		info, err := e.Info()
		if err != nil {
			continue
		}
		items = append(items, FileEntry{
			Name:    name,
			Path:    filepath.Join(abs, name),
			IsDir:   e.IsDir(),
			Size:    info.Size(),
			ModTime: info.ModTime().Unix(),
		})
	}
	sort.Slice(items, func(i, j int) bool {
		if items[i].IsDir != items[j].IsDir {
			return items[i].IsDir
		}
		return strings.ToLower(items[i].Name) < strings.ToLower(items[j].Name)
	})

	parent := filepath.Dir(abs)
	if parent == abs {
		parent = ""
	}
	writeJSON(w, map[string]any{
		"path":   abs,
		"parent": parent,
		"items":  items,
	})
}

// HandleDownload GET /api/fs/download?path=...
func (h *Handler) HandleDownload(w http.ResponseWriter, r *http.Request) {
	p := strings.TrimSpace(r.URL.Query().Get("path"))
	if p == "" {
		http.Error(w, "missing path", http.StatusBadRequest)
		return
	}
	st, err := os.Stat(p)
	if err != nil || st.IsDir() {
		http.Error(w, "file not found", http.StatusNotFound)
		return
	}
	name := filepath.Base(p)
	w.Header().Set("Content-Disposition", fmt.Sprintf("attachment; filename=\"%s\"", sanitizeFilename(name)))
	http.ServeFile(w, r, p)
}

// HandleUpload POST /api/fs/upload?dir=...&open=1 (支持 multipart/form-data 或原始流 + filename 参数)
func (h *Handler) HandleUpload(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	dir := strings.TrimSpace(r.URL.Query().Get("dir"))
	if dir == "" {
		home, _ := os.UserHomeDir()
		dir = filepath.Join(home, "Desktop")
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	autoOpen := r.URL.Query().Get("open") == "1"

	var savedPath string
	var written int64

	ct := r.Header.Get("Content-Type")
	if strings.HasPrefix(ct, "multipart/form-data") {
		mr, err := r.MultipartReader()
		if err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		for {
			part, err := mr.NextPart()
			if err == io.EOF {
				break
			}
			if err != nil {
				http.Error(w, err.Error(), http.StatusBadRequest)
				return
			}
			fname := filepath.Base(strings.TrimSpace(part.FileName()))
			if fname == "" || fname == "." {
				_ = part.Close()
				continue
			}
			target := uniqueTargetPath(dir, fname)
			out, err := os.Create(target)
			if err != nil {
				_ = part.Close()
				http.Error(w, err.Error(), http.StatusInternalServerError)
				return
			}
			n, copyErr := io.Copy(out, part)
			_ = out.Close()
			_ = part.Close()
			if copyErr != nil {
				http.Error(w, copyErr.Error(), http.StatusInternalServerError)
				return
			}
			savedPath = target
			written += n
		}
	} else {
		fname := filepath.Base(strings.TrimSpace(r.URL.Query().Get("filename")))
		if fname == "" || fname == "." {
			fname = fmt.Sprintf("keywake_%d.bin", time.Now().Unix())
		}
		target := uniqueTargetPath(dir, fname)
		out, err := os.Create(target)
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		n, copyErr := io.Copy(out, r.Body)
		_ = out.Close()
		if copyErr != nil {
			http.Error(w, copyErr.Error(), http.StatusInternalServerError)
			return
		}
		savedPath = target
		written = n
	}

	if savedPath == "" {
		http.Error(w, "no file received", http.StatusBadRequest)
		return
	}
	if autoOpen {
		_ = capture.OpenPath(savedPath)
	}
	writeJSON(w, map[string]any{
		"ok":     true,
		"path":   savedPath,
		"name":   filepath.Base(savedPath),
		"bytes":  written,
		"opened": autoOpen,
	})
}

// HandleOpenFile POST /api/fs/open?path=... 直接在电脑屏幕上打开指定文件（答辩秒开 PPT）
func (h *Handler) HandleOpenFile(w http.ResponseWriter, r *http.Request) {
	p := strings.TrimSpace(r.URL.Query().Get("path"))
	if p == "" {
		http.Error(w, "missing path", http.StatusBadRequest)
		return
	}
	if err := capture.OpenPath(p); err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	writeJSON(w, map[string]any{"ok": true, "path": p})
}

// HandleClipboard GET/POST /api/clipboard 双向实时剪贴板同步
func (h *Handler) HandleClipboard(w http.ResponseWriter, r *http.Request) {
	if r.Method == http.MethodGet {
		txt, err := capture.ReadClipboard()
		if err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		writeJSON(w, map[string]any{"text": txt})
		return
	}
	if r.Method == http.MethodPost {
		var req struct {
			Text string `json:"text"`
		}
		if err := json.NewDecoder(io.LimitReader(r.Body, 2*1024*1024)).Decode(&req); err != nil {
			http.Error(w, err.Error(), http.StatusBadRequest)
			return
		}
		if err := capture.WriteClipboard(req.Text); err != nil {
			http.Error(w, err.Error(), http.StatusInternalServerError)
			return
		}
		writeJSON(w, map[string]any{"ok": true})
		return
	}
	http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
}

func uniqueTargetPath(dir, name string) string {
	clean := sanitizeFilename(name)
	target := filepath.Join(dir, clean)
	if _, err := os.Stat(target); os.IsNotExist(err) {
		return target
	}
	ext := filepath.Ext(clean)
	base := strings.TrimSuffix(clean, ext)
	for i := 1; i < 1000; i++ {
		cand := filepath.Join(dir, fmt.Sprintf("%s_%d%s", base, i, ext))
		if _, err := os.Stat(cand); os.IsNotExist(err) {
			return cand
		}
	}
	return filepath.Join(dir, fmt.Sprintf("%s_%d%s", base, time.Now().Unix(), ext))
}

func sanitizeFilename(name string) string {
	name = strings.ReplaceAll(name, "\"", "_")
	name = strings.ReplaceAll(name, "/", "_")
	name = strings.ReplaceAll(name, "\\", "_")
	if name == "" {
		return "file"
	}
	return name
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json; charset=utf-8")
	_ = json.NewEncoder(w).Encode(v)
}
