package com.mai.keywake;

import android.content.Context;
import android.net.wifi.WifiManager;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 局域网认主信标监听器（UDP 19730）：
 * 仅响应与本机 KeyIdentity 匹配的 HMAC-SHA256 合法电脑信标，实现插盘零扫码秒连。
 */
public final class BeaconListener {

    public static final class DiscoveredHost {
        public final String keyId;
        public final String host;
        public final String os;
        public final String ip;
        public final int port;
        public final long seenAt;

        public DiscoveredHost(String keyId, String host, String os, String ip, int port, long seenAt) {
            this.keyId = keyId;
            this.host = host;
            this.os = os;
            this.ip = ip;
            this.port = port;
            this.seenAt = seenAt;
        }
    }

    public interface Callback {
        void onHostFound(DiscoveredHost host);
    }

    private final Context ctx;
    private final Callback callback;
    private volatile boolean running;
    private Thread worker;
    private DatagramSocket socket;
    private WifiManager.MulticastLock multicastLock;

    public BeaconListener(Context ctx, Callback callback) {
        this.ctx = ctx.getApplicationContext();
        this.callback = callback;
    }

    public void start() {
        if (running) return;
        running = true;
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                multicastLock = wm.createMulticastLock("KeyWakeBeaconLock");
                multicastLock.setReferenceCounted(false);
                multicastLock.acquire();
            }
        } catch (Exception ignored) {
        }

        worker = new Thread(() -> {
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
                    handlePacket(raw, pkt.getAddress() != null ? pkt.getAddress().getHostAddress() : "");
                }
            } catch (Exception ignored) {
            }
        }, "KeyWake-BeaconListener");
        worker.start();
    }

    private void handlePacket(String raw, String srcIp) {
        try {
            JSONObject obj = new JSONObject(raw);
            String keyId = obj.optString("key_id", "");
            long ts = obj.optLong("ts", 0L);
            int port = obj.optInt("port", KeyIdentity.DEFAULT_SERVICE_PORT);
            String sig = obj.optString("sig", "");

            KeyIdentity id = KeyIdentity.load(ctx);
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
            callback.onHostFound(new DiscoveredHost(keyId, host, os, ip, port, System.currentTimeMillis()));
        } catch (Exception ignored) {
        }
    }

    public void stop() {
        running = false;
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        socket = null;
        try {
            if (multicastLock != null && multicastLock.isHeld()) multicastLock.release();
        } catch (Exception ignored) {
        }
        multicastLock = null;
    }
}
