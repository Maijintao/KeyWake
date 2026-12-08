package com.mai.keywake;

import android.content.Context;
import android.net.wifi.WifiManager;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 全局唯一双通道 U 盘认主信标中心（v0.5）：
 * 1. 局域网通道：UDP 19730（同 Wi-Fi 秒发现，<15ms 直连）
 * 2. 跨网段隐形通道：长连 https://ntfy.sh/<SHA256隐形频道>/json（AES-256-GCM 端到端解密），
 *    彻底无视校园网 VLAN / 5G 隔离，插上 U 盘自动回传最新电脑内网 IP 与免费公网反代地址！
 */
public final class BeaconListener {

    public static final class DiscoveredHost {
        public final String keyId;
        public final String sessionId;
        public final String host;
        public final String os;
        public final String ip;
        public final String ipsCsv;
        public final int port;
        public final String tunnelUrl;
        public final long bootTs;
        public final long seenAt;

        public DiscoveredHost(String keyId, String sessionId, String host, String os,
                              String ip, String ipsCsv, int port, String tunnelUrl, long bootTs, long seenAt) {
            this.keyId = keyId;
            this.sessionId = sessionId;
            this.host = host;
            this.os = os;
            this.ip = ip == null ? "" : ip;
            this.ipsCsv = (ipsCsv == null || ipsCsv.isEmpty()) ? this.ip : ipsCsv;
            this.port = port;
            this.tunnelUrl = tunnelUrl == null ? "" : tunnelUrl;
            this.bootTs = bootTs;
            this.seenAt = seenAt;
        }
    }

    public interface Callback {
        void onHostFound(DiscoveredHost host);
    }

    // 匹配 8s 云心跳周期，18s 无任何局域网或云端心跳自动清除离线电脑
    private static final long HOST_TTL_MS = 18000L;
    private static final Object LOCK = new Object();
    private static final CopyOnWriteArrayList<Callback> CALLBACKS = new CopyOnWriteArrayList<>();
    private static final ConcurrentHashMap<String, DiscoveredHost> LIVE = new ConcurrentHashMap<>();

    private static volatile boolean running = false;
    private static DatagramSocket socket;
    private static WifiManager.MulticastLock multicastLock;
    private static volatile HttpURLConnection activeCloudConn;

    /** 切换/重新绑定 U 盘钥匙后立即清空旧在线列表并打断旧云信令长连，秒切新钥匙频道！ */
    public static void resetForNewKey(Context ctx) {
        LIVE.clear();
        HttpURLConnection c = activeCloudConn;
        if (c != null) {
            new Thread(() -> {
                try { c.disconnect(); } catch (Exception ignored) {}
            }, "KeyWake-ResetCloud").start();
        }
        if (ctx != null) {
            ensureStarted(ctx.getApplicationContext());
        }
    }

    /** 扫码绑定后直接将二维码里携带的当前讲台电脑注入在线列表（0.1 秒秒现，不等云信令） */
    public static void injectPairedHost(
            String keyId, String host, String ipsCsv, int port, String tunnelUrl) {
        if ((ipsCsv == null || ipsCsv.trim().isEmpty()) && (tunnelUrl == null || tunnelUrl.trim().isEmpty())) {
            return;
        }
        String firstIp = "";
        if (ipsCsv != null && !ipsCsv.trim().isEmpty()) {
            firstIp = ipsCsv.split(",")[0].trim();
        }
        String safeHost = (host == null || host.trim().isEmpty()) ? (firstIp.isEmpty() ? "KeyWake-PC" : firstIp) : host.trim();
        long now = System.currentTimeMillis();
        DiscoveredHost dh = new DiscoveredHost(
                keyId == null ? "" : keyId,
                "PAIR-" + now,
                safeHost,
                "PC",
                firstIp,
                ipsCsv == null ? "" : ipsCsv.trim(),
                port > 0 ? port : KeyIdentity.DEFAULT_SERVICE_PORT,
                tunnelUrl == null ? "" : tunnelUrl.trim(),
                now / 1000L,
                now);
        LIVE.put(keyId + "|pair|" + safeHost, dh);
        for (Callback cb : CALLBACKS) {
            try { cb.onHostFound(dh); } catch (Exception ignored) {}
        }
    }

    public static void addListener(Context ctx, Callback cb) {
        if (cb != null && !CALLBACKS.contains(cb)) {
            CALLBACKS.add(cb);
        }
        ensureStarted(ctx.getApplicationContext());
    }

    public static void removeListener(Callback cb) {
        if (cb != null) CALLBACKS.remove(cb);
    }

    public static List<DiscoveredHost> getLiveHosts() {
        long now = System.currentTimeMillis();
        List<DiscoveredHost> list = new ArrayList<>();
        for (Map.Entry<String, DiscoveredHost> e : LIVE.entrySet()) {
            if (now - e.getValue().seenAt > HOST_TTL_MS) {
                LIVE.remove(e.getKey());
            } else {
                list.add(e.getValue());
            }
        }
        Collections.sort(list, (a, b) -> {
            int c = Long.compare(b.bootTs, a.bootTs);
            return c != 0 ? c : Long.compare(b.seenAt, a.seenAt);
        });
        return list;
    }

    public static DiscoveredHost getLatestHost() {
        List<DiscoveredHost> list = getLiveHosts();
        return list.isEmpty() ? null : list.get(0);
    }

    private static void ensureStarted(Context appCtx) {
        synchronized (LOCK) {
            if (running) return;
            running = true;
            try {
                WifiManager wm = (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    multicastLock = wm.createMulticastLock("KeyWakeGlobalBeacon");
                    multicastLock.setReferenceCounted(false);
                    multicastLock.acquire();
                }
            } catch (Exception ignored) {
            }

            // 通道 1：局域网 UDP 19730 监听线程
            new Thread(() -> {
                try {
                    socket = new DatagramSocket(null);
                    socket.setReuseAddress(true);
                    socket.setBroadcast(true);
                    socket.bind(new InetSocketAddress(KeyIdentity.DISCOVERY_PORT));

                    byte[] buf = new byte[4096];
                    while (running) {
                        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                        socket.receive(pkt);
                        String raw = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                        String srcIp = pkt.getAddress() != null ? pkt.getAddress().getHostAddress() : "";
                        handleBeaconJson(appCtx, raw, srcIp);
                    }
                } catch (Exception ignored) {
                }
            }, "KeyWake-LanBeacon").start();

            // 通道 2：多节点跨网段 AES-256-GCM 隐形公共信令并发订阅（免疫 ntfy.sh 429 限流！）
            String[] relays = new String[]{
                    "https://ntfy.adminforge.de",
                    "https://ntfy.envs.net",
                    "https://ntfy.sh"
            };
            for (String relayBase : relays) {
                new Thread(() -> cloudSubscribeLoop(appCtx, relayBase), "KeyWake-Cloud-" + relayBase).start();
            }
        }
    }

    private static void cloudSubscribeLoop(Context appCtx, String relayBase) {
        while (running) {
            HttpURLConnection conn = null;
            try {
                KeyIdentity id = KeyIdentity.load(appCtx);
                if (!id.isValid()) {
                    Thread.sleep(3000L);
                    continue;
                }
                String url = relayBase + "/" + id.cloudTopic() + "/json?since=25s";
                conn = (HttpURLConnection) new URL(url).openConnection();
                activeCloudConn = conn;
                conn.setConnectTimeout(3500);
                conn.setReadTimeout(65000);
                conn.setRequestProperty("Accept", "application/x-ndjson");
                if (conn.getResponseCode() == 200) {
                    try (BufferedReader br = new BufferedReader(
                            new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                        String line;
                        while (running && (line = br.readLine()) != null) {
                            if (line.trim().isEmpty()) continue;
                            try {
                                JSONObject ev = new JSONObject(line);
                                if (!"message".equals(ev.optString("event", ""))) continue;
                                String cipherB64 = ev.optString("message", "");
                                if (cipherB64.isEmpty()) continue;
                                String plain = id.decryptSignal(cipherB64);
                                if (plain != null && !plain.isEmpty()) {
                                    handleBeaconJson(appCtx, plain, "");
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            } finally {
                if (activeCloudConn == conn) activeCloudConn = null;
                if (conn != null) conn.disconnect();
            }
            try { Thread.sleep(1000L); } catch (InterruptedException e) { break; }
        }
    }

    private static void handleBeaconJson(Context appCtx, String raw, String srcIp) {
        try {
            JSONObject obj = new JSONObject(raw);
            String keyId = obj.optString("key_id", "");
            long ts = obj.optLong("ts", 0L);
            int port = obj.optInt("port", KeyIdentity.DEFAULT_SERVICE_PORT);
            String sig = obj.optString("sig", "");

            KeyIdentity id = KeyIdentity.load(appCtx);
            if (!id.verifyBeacon(keyId, ts, port, sig)) {
                return;
            }

            List<String> ipList = new ArrayList<>();
            if (srcIp != null && !srcIp.isEmpty()) {
                ipList.add(srcIp);
            }
            JSONArray ips = obj.optJSONArray("ips");
            if (ips != null) {
                for (int i = 0; i < ips.length(); i++) {
                    String s = ips.optString(i, "").trim();
                    if (!s.isEmpty() && !ipList.contains(s)) {
                        ipList.add(s);
                    }
                }
            }
            String ip = ipList.isEmpty() ? "" : ipList.get(0);
            StringBuilder csv = new StringBuilder();
            for (int i = 0; i < ipList.size(); i++) {
                if (i > 0) csv.append(',');
                csv.append(ipList.get(i));
            }
            String ipsCsv = csv.toString();

            String tunnelUrl = sanitizeTunnelUrl(obj.optString("tunnel_url", ""));
            if (ip.isEmpty() && tunnelUrl.isEmpty()) return;

            String host = obj.optString("host", "KeyWake-PC");
            String os = obj.optString("os", "unknown");
            String sessionId = obj.optString("session_id", ip + ":" + port);

            long bootTs = ts;
            if (sessionId.startsWith("S-")) {
                String[] parts = sessionId.split("-");
                if (parts.length >= 2) {
                    try { bootTs = Long.parseLong(parts[1]); } catch (Exception ignored) {}
                }
            }

            // 合并同一 session 的已有字段（防止局域网包把云端拿到的 tunnelUrl 冲掉）
            DiscoveredHost old = LIVE.get(sessionId);
            if (old != null) {
                if (tunnelUrl.isEmpty() && !old.tunnelUrl.isEmpty()) tunnelUrl = old.tunnelUrl;
                if (ip.isEmpty() && !old.ip.isEmpty()) ip = old.ip;
                if (ipsCsv.isEmpty() && !old.ipsCsv.isEmpty()) ipsCsv = old.ipsCsv;
            }

            DiscoveredHost dh = new DiscoveredHost(
                    keyId, sessionId, host, os, ip, ipsCsv, port, tunnelUrl, bootTs, System.currentTimeMillis());

            // 同主机新 session 自动顶替旧条目
            for (Map.Entry<String, DiscoveredHost> e : LIVE.entrySet()) {
                if (!e.getKey().equals(sessionId) && e.getValue().host.equals(host) && e.getValue().bootTs < bootTs) {
                    LIVE.remove(e.getKey());
                }
            }
            LIVE.put(sessionId, dh);

            for (Callback cb : CALLBACKS) {
                try { cb.onHostFound(dh); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {
        }
    }

    /** 过滤非有效公网隧道地址（防御旧版误推 api.trycloudflare.com 等导致 405） */
    private static String sanitizeTunnelUrl(String raw) {
        if (raw == null) return "";
        String u = raw.trim();
        String low = u.toLowerCase();
        if (!low.startsWith("https://")) return "";
        if (low.contains("api.trycloudflare.com")
                || low.contains("dashboard.pinggy.io")
                || low.contains("admin.localhost.run")) {
            return "";
        }
        return u;
    }
}
