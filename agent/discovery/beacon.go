package discovery

import (
	"context"
	"encoding/json"
	"net"
	"os"
	"runtime"
	"sort"
	"strings"
	"time"

	"github.com/mai/keywake/agent/identity"
)

// Beacon 是电脑端向局域网广播的签名认主信标。
type Beacon struct {
	Version   int      `json:"v"`
	KeyID     string   `json:"key_id"`
	SessionID string   `json:"session_id"`
	Host      string   `json:"host"`
	OS        string   `json:"os"`
	IPs       []string `json:"ips"`
	Port      int      `json:"port"`
	TS        int64    `json:"ts"`
	Sig       string   `json:"sig"`
}

// LocalIPv4List 枚举当前机器所有活跃的非回环局域网 IPv4 地址（优先 Wi-Fi/以太网内网段）。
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

// broadcastTargets 计算所有活跃局域网网卡的定向广播地址 + 全局广播地址。
func broadcastTargets(port int) []*net.UDPAddr {
	targets := []*net.UDPAddr{
		{IP: net.IPv4bcast, Port: port},
	}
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
			bcast := net.IPv4(
				v4[0]|^mask[0],
				v4[1]|^mask[1],
				v4[2]|^mask[2],
				v4[3]|^mask[3],
			)
			s := bcast.String()
			if !seen[s] {
				seen[s] = true
				targets = append(targets, &net.UDPAddr{IP: bcast, Port: port})
			}
		}
	}
	return targets
}

// StartBroadcaster 持续广播携带本次启动唯一 session_id 与 HMAC 签名的认主信标。
func StartBroadcaster(ctx context.Context, cfg *identity.KeyConfig, sessionID string) {
	conn, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4zero, Port: 0})
	if err != nil {
		return
	}
	defer conn.Close()

	hostname, _ := os.Hostname()
	if hostname == "" {
		hostname = "KeyWake-Host"
	}

	sendOnce := func() {
		ips := LocalIPv4List()
		if len(ips) == 0 {
			return
		}
		ts := time.Now().Unix()
		b := Beacon{
			Version:   1,
			KeyID:     cfg.KeyID,
			SessionID: sessionID,
			Host:      hostname,
			OS:        runtime.GOOS,
			IPs:       ips,
			Port:      cfg.Port,
			TS:        ts,
			Sig:       cfg.SignBeacon(ts, cfg.Port),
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
