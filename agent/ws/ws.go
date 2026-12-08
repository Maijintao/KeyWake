package ws

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
)

const (
	OpText   byte = 0x1
	OpBinary byte = 0x2
	OpClose  byte = 0x8
	OpPing   byte = 0x9
	OpPong   byte = 0xA
)

const wsGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

// Conn 表示一条基于纯标准库实现的 RFC 6455 WebSocket 连接（同时支持服务端接入与主动出站反连客户端）。
type Conn struct {
	netConn  net.Conn
	br       *bufio.Reader
	wmu      sync.Mutex
	wbuf     []byte // 复用发送缓冲，合并 WS 帧头与负载为单次 Write，彻底消除 Windows TCP Delayed ACK (+40ms)
	closed   bool
	isClient bool
}

// Dial 主动出站发起 RFC 6455 WebSocket 连接（用于 Windows 公用网络下主动出站反连平板，100% 绕开入站防火墙）。
func Dial(ctx context.Context, hostPort, path string) (*Conn, error) {
	var d net.Dialer
	nc, err := d.DialContext(ctx, "tcp", hostPort)
	if err != nil {
		return nil, err
	}
	if tc, ok := nc.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
		_ = tc.SetReadBuffer(512 * 1024)
		_ = tc.SetWriteBuffer(512 * 1024)
	}
	keyBytes := make([]byte, 16)
	_, _ = rand.Read(keyBytes)
	wsKey := base64.StdEncoding.EncodeToString(keyBytes)

	req := fmt.Sprintf("GET %s HTTP/1.1\r\nHost: %s\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: %s\r\nSec-WebSocket-Version: 13\r\n\r\n",
		path, hostPort, wsKey)
	if _, err := nc.Write([]byte(req)); err != nil {
		_ = nc.Close()
		return nil, err
	}

	br := bufio.NewReaderSize(nc, 64*1024)
	statusLine, err := br.ReadString('\n')
	if err != nil || !strings.Contains(statusLine, "101") {
		_ = nc.Close()
		return nil, fmt.Errorf("reverse ws handshake failed: %s (%v)", strings.TrimSpace(statusLine), err)
	}
	for {
		line, err := br.ReadString('\n')
		if err != nil {
			_ = nc.Close()
			return nil, err
		}
		if strings.TrimSpace(line) == "" {
			break
		}
	}
	return &Conn{
		netConn:  nc,
		br:       br,
		isClient: true,
	}, nil
}

// Upgrade 将标准 HTTP 请求升级为 WebSocket 连接。
func Upgrade(w http.ResponseWriter, r *http.Request) (*Conn, error) {
	if !strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
		return nil, errors.New("missing websocket upgrade header")
	}
	key := strings.TrimSpace(r.Header.Get("Sec-WebSocket-Key"))
	if key == "" {
		return nil, errors.New("missing Sec-WebSocket-Key")
	}
	hj, ok := w.(http.Hijacker)
	if !ok {
		return nil, errors.New("response writer does not support hijacking")
	}
	nc, rw, err := hj.Hijack()
	if err != nil {
		return nil, err
	}
	if tc, ok := nc.(*net.TCPConn); ok {
		_ = tc.SetNoDelay(true)
		_ = tc.SetReadBuffer(512 * 1024)
		_ = tc.SetWriteBuffer(512 * 1024)
	}

	h := sha1.New()
	h.Write([]byte(key + wsGUID))
	accept := base64.StdEncoding.EncodeToString(h.Sum(nil))

	resp := "HTTP/1.1 101 Switching Protocols\r\n" +
		"Upgrade: websocket\r\n" +
		"Connection: Upgrade\r\n" +
		"Sec-WebSocket-Accept: " + accept + "\r\n\r\n"
	if _, err := rw.WriteString(resp); err != nil {
		_ = nc.Close()
		return nil, err
	}
	if err := rw.Flush(); err != nil {
		_ = nc.Close()
		return nil, err
	}

	return &Conn{
		netConn: nc,
		br:      rw.Reader,
	}, nil
}

// ReadMessage 读取一条完整客户端消息（自动处理掩码与 Ping/Close 控制帧）。
func (c *Conn) ReadMessage() (byte, []byte, error) {
	for {
		var hdr [2]byte
		if _, err := io.ReadFull(c.br, hdr[:]); err != nil {
			return 0, nil, err
		}
		opcode := hdr[0] & 0x0F
		masked := (hdr[1] & 0x80) != 0
		length := uint64(hdr[1] & 0x7F)

		if length == 126 {
			var ext [2]byte
			if _, err := io.ReadFull(c.br, ext[:]); err != nil {
				return 0, nil, err
			}
			length = uint64(binary.BigEndian.Uint16(ext[:]))
		} else if length == 127 {
			var ext [8]byte
			if _, err := io.ReadFull(c.br, ext[:]); err != nil {
				return 0, nil, err
			}
			length = binary.BigEndian.Uint64(ext[:])
		}
		if length > 32*1024*1024 {
			return 0, nil, errors.New("frame too large")
		}

		var maskKey [4]byte
		if masked {
			if _, err := io.ReadFull(c.br, maskKey[:]); err != nil {
				return 0, nil, err
			}
		}

		payload := make([]byte, length)
		if length > 0 {
			if _, err := io.ReadFull(c.br, payload); err != nil {
				return 0, nil, err
			}
			if masked {
				for i := range payload {
					payload[i] ^= maskKey[i%4]
				}
			}
		}

		switch opcode {
		case OpPing:
			_ = c.WriteFrame(OpPong, payload)
		case OpPong:
			continue
		case OpClose:
			_ = c.Close()
			return OpClose, payload, io.EOF
		default:
			return opcode, payload, nil
		}
	}
}

// WriteFrame 线程安全地发送一个 WebSocket 帧（服务端非掩码，反向客户端自动附零掩码头）。
func (c *Conn) WriteFrame(opcode byte, payload []byte) error {
	c.wmu.Lock()
	defer c.wmu.Unlock()
	if c.closed {
		return net.ErrClosed
	}

	var head [14]byte
	head[0] = 0x80 | (opcode & 0x0F)
	maskBit := byte(0)
	if c.isClient {
		maskBit = 0x80
	}
	n := len(payload)
	hl := 2
	switch {
	case n < 126:
		head[1] = maskBit | byte(n)
	case n <= 65535:
		head[1] = maskBit | 126
		binary.BigEndian.PutUint16(head[2:4], uint16(n))
		hl = 4
	default:
		head[1] = maskBit | 127
		binary.BigEndian.PutUint64(head[2:10], uint64(n))
		hl = 10
	}
	if c.isClient {
		// 局域网直连零掩码快速路径（4 字节均为 0）
		head[hl] = 0
		head[hl+1] = 0
		head[hl+2] = 0
		head[hl+3] = 0
		hl += 4
	}

	total := hl + n
	if cap(c.wbuf) < total {
		c.wbuf = make([]byte, total+65536)
	}
	pkt := c.wbuf[:total]
	copy(pkt[:hl], head[:hl])
	if n > 0 {
		copy(pkt[hl:], payload)
	}
	_, err := c.netConn.Write(pkt)
	return err
}

// Close 关闭底层连接。
func (c *Conn) Close() error {
	c.wmu.Lock()
	defer c.wmu.Unlock()
	if c.closed {
		return nil
	}
	c.closed = true
	return c.netConn.Close()
}
