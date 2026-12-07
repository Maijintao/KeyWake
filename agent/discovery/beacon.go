package discovery

import (
	"bufio"
	"bytes"
	"context"
	"crypto/hmac"
	"encoding/json"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"runtime"
	"sort"
	"strings"
	"time"

	"github.com/mai/keywake/agent/identity"
)

// Beacon 是电脑端广播/推送的签名认主信标（同时支持局域网 UDP 与跨网段加密信令）。
type Beacon struct {
	Version   int      `json:"v"`
	KeyID     string   `json:"key_id"`
	SessionID string   `json:"session_id"`
	Host      string   `json:"host"`
	OS        string   `json:"os"`
	IPs       []string `json:"ips"`
	Port      int      `json:"port"`
	TunnelURL string   `json:"tunnel_url,omitempty"`
	TS        int64    `json:"ts"`
	Sig       string   `json:"sig"`
}

// LocalIPv4List 枚举当前机器所有活跃的非回环局域网 IPv4 地址。
func LocalIPv4List() []string {
	ifaces, err := net.Interfaces()
	if err != nil {
		return nil
	}
	var ips []string
	seen := map[string]bool{}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 {
			continue
		}
		lower := strings.ToLower(iface.Name)
		if strings.Contains(lower, "utun") || strings.Contains(lower, "tun") ||
			strings.Contains(lower, "docker") || strings.Contains(lower, "vbox") ||
			strings.Contains(lower, "vmnet") || strings.Contains(lower, "awdl") ||
			strings.Contains(lower, "llw") {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			ipNet, ok := a.(*net.IPNet)
			if !ok {
				continue
			}
			v4 := ipNet.IP.To4()
			if v4 == nil || v4.IsLoopback() || v4.IsLinkLocalUnicast() {
				continue
			}
			s := v4.String()
			if !seen[s] {
				seen[s] = true
				ips = append(ips, s)
			}
		}
	}
	sort.Slice(ips, func(i, j int) bool {
		return ipPriority(ips[i]) < ipPriority(ips[j])
	})
	return ips
}

func ipPriority(ip string) int {
	if strings.HasPrefix(ip, "192.168.") {
		return 0
	}
	if strings.HasPrefix(ip, "10.") {
		return 1
	}
	if strings.HasPrefix(ip, "172.") {
		return 2
	}
	return 3
}

func broadcastTargets(port int) []*net.UDPAddr {
	targets := []*net.UDPAddr{{IP: net.IPv4bcast, Port: port}}
	seen := map[string]bool{"255.255.255.255": true}
	ifaces, err := net.Interfaces()
	if err != nil {
		return targets
	}
	for _, iface := range ifaces {
		if iface.Flags&net.FlagUp == 0 || iface.Flags&net.FlagLoopback != 0 || iface.Flags&net.FlagBroadcast == 0 {
			continue
		}
		addrs, err := iface.Addrs()
		if err != nil {
			continue
		}
		for _, a := range addrs {
			ipNet, ok := a.(*net.IPNet)
			if !ok {
				continue
			}
			v4 := ipNet.IP.To4()
			mask := ipNet.Mask
			if v4 == nil || len(mask) != 4 || v4.IsLoopback() || v4.IsLinkLocalUnicast() {
				continue
			}
			bcast := net.IPv4(v4[0]|^mask[0], v4[1]|^mask[1], v4[2]|^mask[2], v4[3]|^mask[3])
			s := bcast.String()
			if !seen[s] {
				seen[s] = true
				targets = append(targets, &net.UDPAddr{IP: bcast, Port: port})
			}
		}
	}
	return targets
}

func buildBeacon(cfg *identity.KeyConfig, sessionID, tunnelURL string) Beacon {
	hostname, _ := os.Hostname()
	if hostname == "" {
		hostname = "KeyWake-Host"
	}
	ts := time.Now().Unix()
	return Beacon{
		Version:   2,
		KeyID:     cfg.KeyID,
		SessionID: sessionID,
		Host:      hostname,
		OS:        runtime.GOOS,
		IPs:       LocalIPv4List(),
		Port:      cfg.Port,
		TunnelURL: tunnelURL,
		TS:        ts,
		Sig:       cfg.SignBeacon(ts, cfg.Port),
	}
}

// StartBroadcaster 持续向局域网广播签名认主信标。
func StartBroadcaster(ctx context.Context, cfg *identity.KeyConfig, sessionID string, getTunnel func() string) {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: 0})
	if err != nil {
		return
	}
	defer conn.Close()

	sendOnce := func() {
		b := buildBeacon(cfg, sessionID, getTunnel())
		if len(b.IPs) == 0 && b.TunnelURL == "" {
			return
		}
		raw, err := json.Marshal(b)
		if err != nil {
			return
		}
		for _, dst := range broadcastTargets(identity.DefaultDiscoveryPort) {
			_, _ = conn.WriteToUDP(raw, dst)
		}
	}

	sendOnce()
	ticker := time.NewTicker(700 * time.Millisecond)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			return
		case <-ticker.C:
			sendOnce()
		}
	}
}

// StartCloudSignaler 通过免账号公共信令 (ntfy.sh) 定期推送 AES-256-GCM 端到端加密后的电脑最新地址与反代隧道，
// 彻底穿透校园网 VLAN / 跨网段隔离，且第三方抓包只能看到不可解密的随机密文。
func StartCloudSignaler(ctx context.Context, cfg *identity.KeyConfig, sessionID string, getTunnel func() string, trigger <-chan struct{}) {
	topic := cfg.CloudTopic()
	endpoint := "https://ntfy.sh/" + topic
	client := &http.Client{Timeout: 6 * time.Second}

	pushOnce := func() {
		b := buildBeacon(cfg, sessionID, getTunnel())
		plain, err := json.Marshal(b)
		if err != nil {
			return
		}
		cipherB64, err := cfg.EncryptSignal(plain)
		if err != nil {
			return
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewBufferString(cipherB64))
		if err != nil {
			return
		}
		req.Header.Set("Title", "kw")
		resp, err := client.Do(req)
		if err != nil {
			return
		}
		_ = resp.Body.Close()
	}

	pushOnce()
	log.Printf("[KeyWake] 跨网段隐形加密信令已就绪 (AES-256-GCM E2EE)")

	ticker := time.NewTicker(8 * time.Second)
	defer ticker.Stop()

	for {
		select {
		case <-ctx.Done():
			return
		case <-trigger:
			pushOnce()
		case <-ticker.C:
			pushOnce()
		}
	}
}

// ReverseDialRequest 是平板经由端到端加密信令发给电脑的“主动出站反连”指令（100% 穿透 Windows 公用网络入站防火墙）。
type ReverseDialRequest struct {
	Type          string   `json:"type"`
	KeyID         string   `json:"key_id"`
	TargetSession string   `json:"target_session"`
	Purpose       string   `json:"purpose"` // "probe" 或 "cast"
	PadIPs        []string `json:"pad_ips"`
	PadPort       int      `json:"pad_port"`
	Nonce         string   `json:"nonce"`
	TS            int64    `json:"ts"`
	Sig           string   `json:"sig"`
}

// StartReverseListener 订阅同一隐形加密信令频道，收到合法平板发来的反连指令后立即回调 onReq 让电脑主动出站直连平板。
func StartReverseListener(ctx context.Context, cfg *identity.KeyConfig, sessionID string, onReq func(ReverseDialRequest)) {
	topic := cfg.CloudTopic()
	endpoint := "https://ntfy.sh/" + topic + "/json?since=10s"
	seen := map[string]bool{}

	for {
		if ctx.Err() != nil {
			return
		}
		req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
		if err != nil {
			return
		}
		req.Header.Set("Accept", "application/x-ndjson")
		resp, err := http.DefaultClient.Do(req)
		if err != nil {
			select {
			case <-ctx.Done():
				return
			case <-time.After(2 * time.Second):
				continue
			}
		}

		sc := bufio.NewScanner(resp.Body)
		sc.Buffer(make([]byte, 64*1024), 256*1024)
		for sc.Scan() {
			var ev struct {
				Event   string `json:"event"`
				Message string `json:"message"`
			}
			if json.Unmarshal(sc.Bytes(), &ev) != nil || ev.Event != "message" || ev.Message == "" {
				continue
			}
			plain, err := cfg.DecryptSignal(ev.Message)
			if err != nil {
				continue
			}
			var r ReverseDialRequest
			if json.Unmarshal(plain, &r) != nil || r.Type != "reverse_dial" {
				continue
			}
			if r.KeyID != cfg.KeyID || r.PadPort <= 0 || len(r.PadIPs) == 0 {
				continue
			}
			if r.TargetSession != "" && r.TargetSession != sessionID {
				continue
			}
			nowSec := time.Now().Unix()
			if nowSec-r.TS > 180 || r.TS-nowSec > 180 {
				continue
			}
			expectedSig := identity.SignHMAC(cfg.Secret, fmt.Sprintf("rev|%s|%s|%d|%d", r.KeyID, r.TargetSession, r.PadPort, r.TS))
			if !hmac.Equal([]byte(expectedSig), []byte(strings.TrimSpace(r.Sig))) {
				continue
			}
			dedupKey := fmt.Sprintf("%s|%s|%d|%d", r.Purpose, r.Nonce, r.PadPort, r.TS)
			if seen[dedupKey] {
				continue
			}
			seen[dedupKey] = true
			if onReq != nil {
				go onReq(r)
			}
		}
		_ = resp.Body.Close()

		select {
		case <-ctx.Done():
			return
		case <-time.After(2 * time.Second):
		}
	}
}
