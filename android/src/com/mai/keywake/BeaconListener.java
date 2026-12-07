package com.mai.keywake;

import android.content.Context;
import android.net.wifi.WifiManager;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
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
 * 全局唯一单实例 U 盘认主信标中心（UDP 19730）：
 * - 整个 App 进程只绑定唯一一个 UDP Socket，彻底杜绝 Activity 与 Service 抢端口冲突；
 * - 识别每次插盘启动的唯一 session_id，永远把最新插入 U 盘的那台电脑置顶为当前演讲目标；
 * - 5 秒无心跳自动清理离线电脑，做到真正的即插即连、拔盘即忘。
 */
public final class BeaconListener {

    public static final class DiscoveredHost {
        public final String keyId;
        public final String sessionId;
        public final String host;
        public final String os;
        public final String ip;
        public final int port;
        public final long bootTs;
        public final long seenAt;

        public DiscoveredHost(String keyId, String sessionId, String host, String os,
                              String ip, int port, long bootTs, long seenAt) {
            this.keyId = keyId;
            this.sessionId = sessionId;
            this.host = host;
            this.os = os;
            this.ip = ip;
            this.port = port;
            this.bootTs = bootTs;
            this.seenAt = seenAt;
        }
    }

    public interface Callback {
        void onHostFound(DiscoveredHost host);
    }

    private static final long HOST_TTL_MS = 5000L;
    private static final Object LOCK = new Object();
    private static final CopyOnWriteArrayList<Callback> CALLBACKS = new CopyOnWriteArrayList<>();
    private static final ConcurrentHashMap<String, DiscoveredHost> LIVE = new ConcurrentHashMap<>();

    private static volatile boolean running = false;
    private static DatagramSocket socket;
    private static WifiManager.MulticastLock multicastLock;

    public static void addListener(Context ctx, Callback cb) {
        if (cb != null && !CALLBACKS.contains(cb)) {
            CALLBACKS.add(cb);
        }
        ensureStarted(ctx.getApplicationContext());
    }

    public static void removeListener(Callback cb) {
        if (cb != null) CALLBACKS.remove(cb);
    }

    /** 返回当前所有实时在线主机，按最新启动/最新心跳倒序排列（第 0 项永远是最新插 U 盘的那台！） */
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

    /** 直接返回最新插 U 盘且当前在线的那台电脑 */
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

            Thread t = new Thread(() -> {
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
                        handlePacket(appCtx, raw, srcIp);
                    }
                } catch (Exception ignored) {
                    running = false;
                }
            }, "KeyWake-GlobalBeaconHub");
            t.start();
        }
    }

    private static void handlePacket(Context appCtx, String raw, String srcIp) {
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

            String ip = srcIp;
            if (ip == null || ip.isEmpty()) {
                JSONArray ips = obj.optJSONArray("ips");
                if (ips != null && ips.length() > 0) ip = ips.optString(0, "");
            }
            if (ip == null || ip.isEmpty()) return;

            String host = obj.optString("host", "KeyWake-PC");
            String os = obj.optString("os", "unknown");
            String sessionId = obj.optString("session_id", ip + ":" + port);

            // 解析 session_id 中的启动时间戳（S-<unixSec>-<hex>），确保新插盘启动的电脑永远排第一
            long bootTs = ts;
            if (sessionId.startsWith("S-")) {
                String[] parts = sessionId.split("-");
                if (parts.length >= 2) {
                    try { bootTs = Long.parseLong(parts[1]); } catch (Exception ignored) {}
                }
            }

            DiscoveredHost dh = new DiscoveredHost(
                    keyId, sessionId, host, os, ip, port, bootTs, System.currentTimeMillis());
            // 以 sessionId 为键，若同 IP 重启换了新 sessionId 自动替换旧条目
            for (Map.Entry<String, DiscoveredHost> e : LIVE.entrySet()) {
                if (e.getValue().ip.equals(ip) && !e.getKey().equals(sessionId)) {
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
}
