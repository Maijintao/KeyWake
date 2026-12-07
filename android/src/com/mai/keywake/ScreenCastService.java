package com.mai.keywake;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.Toast;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/**
 * KeyWake v0.7 工业级 60FPS H.264 硬件投屏 + 讲台大屏远程遥控服务：
 * 1. 全内网 IP 并发竞速预检（给足 1800ms 超时，绝不把可直连的内网误踢进跨国公网反代成 PPT）；
 * 2. 先验证连通握手成功，再弹系统录屏框（彻底解决单应用投屏没确认成功就切进 App 的盲区）；
 * 3. 三档局域网画质热切（原生 3K 18Mbps / 2K 丝滑 12Mbps / 极速 1.6K 8Mbps），真公网反代自动切 1280P 2.2Mbps 30FPS 流畅档；
 * 4. 支持从 Pad 实时遥控电脑大屏（全屏、铺满比例、GPU 超清锐化、强制刷帧）并双向同步状态！
 */
public class ScreenCastService extends Service {

    public static final String ACTION_START = "com.mai.keywake.CAST_START";
    public static final String ACTION_STOP = "com.mai.keywake.CAST_STOP";
    public static final String ACTION_CONNECT_HOST = "com.mai.keywake.CONNECT_HOST";
    public static final String ACTION_SWITCH_QUALITY = "com.mai.keywake.SWITCH_QUALITY";
    public static final String ACTION_REMOTE_CMD = "com.mai.keywake.REMOTE_CMD";
    public static final String ACTION_STATE_CHANGED = "com.mai.keywake.CAST_STATE";

    public static final int QUALITY_3K = 0;   // 原生 3K (2520x1680 / 18Mbps / 60fps)
    public static final int QUALITY_2K = 1;   // 2K 丝滑 (1920x1280 / 12Mbps / 60fps)
    public static final int QUALITY_FAST = 2; // 极速 1.6K (1600x1066 / 8Mbps / 60fps)

    private static final String CHANNEL_ID = "keywake_cast_channel";
    private static final int NOTIF_ID = 19731;

    public static final class RouteProbeResult {
        public boolean ok;
        public boolean viaTunnel;
        public String bestIp = "";
        public int port = KeyIdentity.DEFAULT_SERVICE_PORT;
        public String tunnelUrl = "";
        public String host = "";
        public String sessionId = "";
        public long rttMs = 0L;
        public String error = "";
    }

    private static volatile boolean sRunning = false;
    private static volatile int sQualityTier = QUALITY_2K; // 默认 2K 丝滑画质 (1920x1280 / 12Mbps / 60FPS)
    private static volatile boolean sHandshakeOk = false;
    private static volatile boolean sViaTunnel = false;
    private static volatile boolean sRemoteSharp = false;
    private static volatile int sRemoteScale = 1; // 默认 1=零黑边自延展铺满 (cover)
    private static volatile String sBannerMsg = "";
    private static volatile boolean sBannerError = false;
    private static volatile long sBannerSeq = 0L;
    private static volatile String sStatusLine = "未启动投屏";
    private static volatile String sConnectedIp = "";
    private static volatile int sConnectedPort = KeyIdentity.DEFAULT_SERVICE_PORT;
    private static volatile String sConnectedTunnel = "";
    private static volatile String sConnectedHost = "";
    private static volatile String sConnectedSessionId = "";
    private static volatile int sEncW = 0, sEncH = 0;

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private MediaCodec codec;
    private Surface inputSurface;
    private WsClient wsClient;
    private Thread encodeThread;
    private Thread heartbeatThread;
    private volatile boolean encoding;
    private volatile boolean connecting;
    private volatile long lastPongAt = 0L;
    private volatile long lastRxFps = 0L;
    private volatile long lastRttMs = 0L;
    private volatile int lastViewers = 0;
    private volatile int lastRawW = 0, lastRawH = 0;
    // 跨网公网反代滑动窗口流控：跟踪已发送与电脑端已确认帧序号，绝不让公网管道积压超过 3 帧！
    private volatile long sentFrameSeq = 0L;
    private volatile long ackedFrameSeq = 0L;
    private volatile boolean waitingCleanKey = false;

    private DisplayManager displayManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object pipelineLock = new Object();

    private String targetIp = "";
    private String targetIpsCsv = "";
    private int targetPort = KeyIdentity.DEFAULT_SERVICE_PORT;
    private String targetTunnel = "";
    private String targetHost = "";
    private String targetSessionId = "";
    private volatile byte[] lastConfigPacket = null;

    /**
     * 前置真实连通性预检：
     * 1. 并发同时向所有候选内网 IP 探测 /api/info（1800ms 超时），只要任意内网网卡直连得通就立即锁定内网；
     * 2. 全部内网确实不通时，才验证跨网公网反代域名是否 200 OK（彻底拦截 405/超时）。
     */
    public static RouteProbeResult probeBestRoute(Context ctx, String ipsCsv, int port, String tunnelUrl) {
        RouteProbeResult res = new RouteProbeResult();
        res.port = port;
        res.tunnelUrl = tunnelUrl == null ? "" : tunnelUrl.trim();
        KeyIdentity id = KeyIdentity.load(ctx);
        String token = id.sessionToken();

        List<String> lanIps = parseIps(ipsCsv);
        if (!lanIps.isEmpty()) {
            AtomicReference<RouteProbeResult> winner = new AtomicReference<>(null);
            CountDownLatch doneAny = new CountDownLatch(1);
            CountDownLatch doneAll = new CountDownLatch(lanIps.size());

            for (String ip : lanIps) {
                new Thread(() -> {
                    try {
                        RouteProbeResult r = probeOneHttp(ctx, "http://" + ip + ":" + port, ip, port, "", false, token, 1800);
                        if (r.ok && winner.compareAndSet(null, r)) {
                            doneAny.countDown();
                        }
                    } finally {
                        doneAll.countDown();
                    }
                }, "KeyWake-LanProbe-" + ip).start();
            }
            try {
                // 等任一内网秒通，或最多等 1900ms 全部内网测完
                if (!doneAny.await(1900L, TimeUnit.MILLISECONDS)) {
                    doneAll.await(150L, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException ignored) {
            }
            RouteProbeResult win = winner.get();
            if (win != null && win.ok) {
                return win;
            }
        }

        if (!res.tunnelUrl.isEmpty()) {
            RouteProbeResult tun = probeOneHttp(ctx, res.tunnelUrl, "", 443, res.tunnelUrl, true, token, 5500);
            if (tun.ok) {
                return tun;
            }
            res.error = tun.error;
        } else {
            res.error = "所有内网 IP 无法直连，且跨网反代尚未就绪（请稍候 3 秒再试）";
        }
        return res;
    }

    private static RouteProbeResult probeOneHttp(
            Context ctx, String baseUrl, String ip, int port, String tunUrl, boolean viaTunnel, String token, int timeoutMs) {
        RouteProbeResult r = new RouteProbeResult();
        r.viaTunnel = viaTunnel;
        r.bestIp = ip;
        r.port = port;
        r.tunnelUrl = tunUrl;
        HttpURLConnection conn = null;
        long t0 = System.currentTimeMillis();
        try {
            String url = baseUrl + "/api/info?token=" + Uri.encode(token);
            conn = viaTunnel
                    ? (HttpURLConnection) new URL(url).openConnection()
                    : NetworkHelper.openLanHttp(ctx, url);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setRequestProperty("User-Agent", "KeyWake/0.8");
            int code = conn.getResponseCode();
            if (code == 200) {
                StringBuilder sb = new StringBuilder();
                try (BufferedReader br = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                }
                JSONObject obj = new JSONObject(sb.toString());
                r.ok = true;
                r.rttMs = Math.max(1L, System.currentTimeMillis() - t0);
                r.host = obj.optString("host", ip);
                r.sessionId = obj.optString("session_id", "");
                Log.i("KeyWake", "Probe OK [" + (viaTunnel ? "TUNNEL" : "LAN") + "] " + baseUrl + " in " + r.rttMs + "ms");
            } else {
                r.error = "HTTP " + code + " (" + baseUrl + ")";
            }
        } catch (Exception e) {
            r.error = e.getMessage();
        } finally {
            if (conn != null) conn.disconnect();
        }
        return r;
    }

    private static List<String> parseIps(String csv) {
        List<String> list = new ArrayList<>();
        if (csv == null || csv.trim().isEmpty()) return list;
        for (String s : csv.split(",")) {
            String t = s.trim();
            if (!t.isEmpty() && !list.contains(t)) list.add(t);
        }
        return list;
    }

    private volatile long lastConnectAttemptAt = 0L;

    private final BeaconListener.Callback beaconCallback = host -> {
        if (!sRunning || mediaProjection == null || connecting) return;
        WsClient c = wsClient;
        boolean alreadyLiveSameSession = (c != null && c.isConnected() && sHandshakeOk
                && !host.sessionId.isEmpty() && host.sessionId.equals(sConnectedSessionId));
        if (alreadyLiveSameSession) return;

        boolean newerSession = !host.sessionId.isEmpty()
                && !host.sessionId.equals(sConnectedSessionId)
                && !host.sessionId.equals(targetSessionId);
        long now = System.currentTimeMillis();
        boolean needReconnect = (c == null || !c.isConnected() || !sHandshakeOk) && (now - lastConnectAttemptAt > 6500L);
        if (newerSession || needReconnect) {
            connectToHost(host.ipsCsv, host.port, host.tunnelUrl, host.host, host.sessionId, false);
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override public void onDisplayAdded(int displayId) {}
        @Override public void onDisplayRemoved(int displayId) {}
        @Override
        public void onDisplayChanged(int displayId) {
            if (displayId != Display.DEFAULT_DISPLAY || !sRunning || mediaProjection == null) return;
            mainHandler.removeCallbacks(rotateCheckTask);
            mainHandler.postDelayed(rotateCheckTask, 220L);
        }
    };

    private final Runnable rotateCheckTask = () -> {
        if (!sRunning || mediaProjection == null) return;
        int[] wh = readRealScreenSize();
        if (wh[0] > 0 && wh[1] > 0 && (wh[0] != lastRawW || wh[1] != lastRawH)) {
            reconfigureEncoderInPlace();
            if (sHandshakeOk) {
                refreshLiveStatusLine();
            }
        }
    };

    public static boolean isRunning() { return sRunning; }
    public static boolean isHandshakeOk() { return sHandshakeOk; }
    public static int getQualityTier() { return sQualityTier; }
    public static void setQualityTier(int tier) { sQualityTier = ((tier % 3) + 3) % 3; }
    public static boolean isRemoteSharp() { return sRemoteSharp; }
    public static int getRemoteScale() { return sRemoteScale; }
    public static String getStatusLine() { return sStatusLine; }
    public static String getConnectedIp() { return sConnectedIp; }
    public static int getConnectedPort() { return sConnectedPort; }
    public static String getConnectedTunnel() { return sConnectedTunnel; }
    public static boolean isViaTunnel() { return sViaTunnel; }
    public static String getConnectedHost() { return sConnectedHost; }
    public static String getBannerMsg() { return sBannerMsg; }
    public static boolean isBannerError() { return sBannerError; }
    public static long getBannerSeq() { return sBannerSeq; }

    public static String qualityLabel() {
        if (sViaTunnel && sHandshakeOk) return "跨网流畅 1.2K";
        if (sQualityTier == QUALITY_3K) return "原生 3K";
        if (sQualityTier == QUALITY_2K) return "2K 丝滑";
        return "极速 1.6K";
    }

    public static String scaleLabel() {
        if (sRemoteScale == 1) return "零黑边铺满";
        if (sRemoteScale == 2) return "全屏拉伸";
        return "完整满屏";
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String act = intent.getAction();
        if (ACTION_STOP.equals(act)) {
            stopAllAndFinish("已手动停止本次演讲投屏");
            return START_NOT_STICKY;
        }
        if (ACTION_SWITCH_QUALITY.equals(act)) {
            if (sRunning && mediaProjection != null) {
                reconfigureEncoderInPlace();
                refreshLiveStatusLine();
            }
            return START_STICKY;
        }
        if (ACTION_REMOTE_CMD.equals(act)) {
            String cmd = intent.getStringExtra("cmd");
            sendRemoteCmd(cmd);
            return START_STICKY;
        }
        if (ACTION_CONNECT_HOST.equals(act)) {
            String ip = intent.getStringExtra("ip");
            int port = intent.getIntExtra("port", KeyIdentity.DEFAULT_SERVICE_PORT);
            String tun = intent.getStringExtra("tunnel_url");
            String host = intent.getStringExtra("host");
            String sid = intent.getStringExtra("session_id");
            boolean forceTun = intent.getBooleanExtra("force_tunnel", false);
            if (((ip != null && !ip.isEmpty()) || (tun != null && !tun.isEmpty())) && mediaProjection != null) {
                connectToHost(ip, port, tun, host, sid == null ? "" : sid, forceTun);
            }
            return START_STICKY;
        }
        if (ACTION_START.equals(act)) {
            int resultCode = intent.getIntExtra("result_code", 0);
            Intent resultData = intent.getParcelableExtra("result_data");
            String reqIp = intent.getStringExtra("ip");
            int reqPort = intent.getIntExtra("port", KeyIdentity.DEFAULT_SERVICE_PORT);
            String reqTun = intent.getStringExtra("tunnel_url");
            String reqHost = intent.getStringExtra("host");
            String reqSid = intent.getStringExtra("session_id");
            boolean forceTun = intent.getBooleanExtra("force_tunnel", false);

            startForegroundCompat("KeyWake 正在启动 60FPS 硬件投屏...");

            try {
                MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                mediaProjection = mpm.getMediaProjection(resultCode, resultData);
                if (mediaProjection == null) {
                    toastUi("录屏授权失效，请重新点击投屏");
                    stopAllAndFinish("录屏授权失败");
                    return START_NOT_STICKY;
                }
                mediaProjection.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        stopAllAndFinish("系统已终止投屏会话");
                    }
                }, mainHandler);

                displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
                if (displayManager != null) {
                    displayManager.registerDisplayListener(displayListener, mainHandler);
                }

                sRunning = true;
                sHandshakeOk = false;
                sViaTunnel = forceTun;
                reconfigureEncoderInPlace();
                BeaconListener.addListener(this, beaconCallback);
                startHeartbeatLoop();

                BeaconListener.DiscoveredHost latest = BeaconListener.getLatestHost();
                if ((reqIp != null && !reqIp.isEmpty()) || (reqTun != null && !reqTun.isEmpty())) {
                    connectToHost(reqIp, reqPort, reqTun, reqHost, reqSid == null ? "" : reqSid, forceTun);
                } else if (latest != null) {
                    connectToHost(latest.ipsCsv, latest.port, latest.tunnelUrl, latest.host, latest.sessionId, false);
                } else {
                    updateState("硬件编码就绪 · 插入 KeyWake U 盘即自动连接...", "", reqPort, "", "");
                }
            } catch (Exception e) {
                toastUi("启动硬件投屏失败：" + e.getMessage());
                stopAllAndFinish("启动失败：" + e.getMessage());
            }
        }
        return START_STICKY;
    }

    private void sendRemoteCmd(String cmd) {
        if (cmd == null || cmd.isEmpty()) return;
        WsClient c = wsClient;
        if (c == null || !c.isConnected() || !sHandshakeOk) {
            toastUi("请先连接讲台电脑后再遥控大屏");
            return;
        }
        new Thread(() -> {
            try {
                if ("sharp".equals(cmd)) {
                    boolean next = !sRemoteSharp;
                    sRemoteSharp = next;
                    c.sendText("{\"type\":\"remote_cmd\",\"cmd\":\"sharp\",\"value\":" + next + "}");
                } else if ("scale".equals(cmd)) {
                    int next = (sRemoteScale + 1) % 3;
                    sRemoteScale = next;
                    c.sendText("{\"type\":\"remote_cmd\",\"cmd\":\"scale\",\"value\":" + next + "}");
                } else {
                    c.sendText("{\"type\":\"remote_cmd\",\"cmd\":\"" + cmd + "\"}");
                }
                broadcastUiRefresh();
            } catch (Exception e) {
                toastUi("遥控指令发送失败：" + e.getMessage());
            }
        }, "KeyWake-RemoteCmd").start();
    }

    private void connectToHost(
            String ipsCsv, int port, String tunnelUrl, String hostName, String sessionId, boolean forceTunnel) {
        if (connecting) return;
        connecting = true;
        lastConnectAttemptAt = System.currentTimeMillis();
        targetIpsCsv = ipsCsv == null ? "" : ipsCsv.trim();
        List<String> ipList = parseIps(targetIpsCsv);
        targetIp = ipList.isEmpty() ? "" : ipList.get(0);
        targetPort = port;
        targetTunnel = tunnelUrl == null ? "" : tunnelUrl.trim();
        targetHost = (hostName == null || hostName.isEmpty()) ? targetIp : hostName;
        targetSessionId = sessionId == null ? "" : sessionId;

        new Thread(() -> {
            try {
                sHandshakeOk = false;
                if (wsClient != null) {
                    wsClient.close("switch session");
                    wsClient = null;
                }
                KeyIdentity id = KeyIdentity.load(this);
                String path = "/ws/ingest?token=" + Uri.encode(id.sessionToken());

                final Object handshakeLatch = new Object();
                final boolean[] gotWelcome = {false};

                WsClient.Listener wsListener = new WsClient.Listener() {
                    @Override
                    public void onTextMessage(String text) {
                        if (text == null || text.isEmpty()) return;
                        try {
                            JSONObject obj = new JSONObject(text);
                            String type = obj.optString("type", "");
                            if ("welcome".equals(type)) {
                                String sid = obj.optString("session_id", targetSessionId);
                                String hn = obj.optString("host", targetHost);
                                lastViewers = obj.optInt("viewers", 0);
                                lastPongAt = System.currentTimeMillis();
                                sHandshakeOk = true;
                                targetHost = hn;
                                targetSessionId = sid;
                                synchronized (handshakeLatch) {
                                    gotWelcome[0] = true;
                                    handshakeLatch.notifyAll();
                                }
                                refreshLiveStatusLine();
                            } else if ("pong".equals(type)) {
                                long sentTs = obj.optLong("ts", 0L);
                                lastPongAt = System.currentTimeMillis();
                                if (sentTs > 0) lastRttMs = Math.max(1L, lastPongAt - sentTs);
                                lastRxFps = obj.optLong("rx_fps", 0L);
                                lastViewers = obj.optInt("viewers", 0);
                                refreshLiveStatusLine();
                            } else if ("ack".equals(type)) {
                                long seq = obj.optLong("seq", 0L);
                                if (seq > ackedFrameSeq) ackedFrameSeq = seq;
                                lastPongAt = System.currentTimeMillis();
                            } else if ("req_keyframe".equals(type)) {
                                requestSyncFrame();
                            } else if ("display_state".equals(type)) {
                                sRemoteSharp = obj.optBoolean("sharp", sRemoteSharp);
                                sRemoteScale = obj.optInt("scale", sRemoteScale);
                                broadcastUiRefresh();
                            }
                        } catch (Exception ignored) {
                        }
                    }

                    @Override
                    public void onClosed(String reason) {
                        boolean wasOk = sHandshakeOk;
                        sHandshakeOk = false;
                        sConnectedIp = "";
                        sConnectedTunnel = "";
                        sConnectedSessionId = "";
                        if (sRunning) {
                            updateState("✕ 与 " + targetHost + " 断开（" + reason + "），等待新 U 盘接入...",
                                    "", targetPort, "", "");
                            if (wasOk) toastUi("⚠ 与演讲电脑断开连接，请检查电脑窗口");
                        }
                    }
                };

                WsClient client = null;
                boolean usedTunnel = false;

                // 阶段 1：绕开 VPN (tun0) 直走物理 Wi-Fi (wlan0)，并发竞速全部候选内网 IP（给足 1800ms 超时）
                javax.net.SocketFactory lanSf = NetworkHelper.getLanSocketFactory(this);
                if (!forceTunnel && !ipList.isEmpty()) {
                    updateState("正在绕过 VPN 直连 " + targetHost + " (" + targetIpsCsv + ")...", "", targetPort, targetHost, "");
                    if (ipList.size() == 1) {
                        try {
                            WsClient lanClient = new WsClient(ipList.get(0), targetPort, path, false, lanSf, wsListener);
                            lanClient.connect(1800);
                            client = lanClient;
                            targetIp = ipList.get(0);
                        } catch (Exception ignored) {
                        }
                    } else {
                        AtomicReference<WsClient> winClient = new AtomicReference<>(null);
                        AtomicReference<String> winIp = new AtomicReference<>("");
                        CountDownLatch winLatch = new CountDownLatch(1);
                        CountDownLatch allLatch = new CountDownLatch(ipList.size());
                        for (String candIp : ipList) {
                            new Thread(() -> {
                                WsClient c = new WsClient(candIp, targetPort, path, false, lanSf, wsListener);
                                try {
                                    c.connect(1800);
                                    if (winClient.compareAndSet(null, c)) {
                                        winIp.set(candIp);
                                        winLatch.countDown();
                                    } else {
                                        c.close("lost race");
                                    }
                                } catch (Exception ignored) {
                                } finally {
                                    allLatch.countDown();
                                }
                            }, "KeyWake-WsRace-" + candIp).start();
                        }
                        try {
                            if (!winLatch.await(1900L, TimeUnit.MILLISECONDS)) {
                                allLatch.await(150L, TimeUnit.MILLISECONDS);
                            }
                        } catch (InterruptedException ignored) {
                        }
                        if (winClient.get() != null) {
                            client = winClient.get();
                            targetIp = winIp.get();
                        }
                    }
                }

                // 阶段 2：全部内网确实被隔离后，才降级走跨网公网反代 (WSS 443)
                if (client == null && !targetTunnel.isEmpty()) {
                    String tunHost = Uri.parse(targetTunnel).getHost();
                    if (tunHost != null && !tunHost.isEmpty()) {
                        updateState("内网已隔离，正在通过跨网反代连接 " + targetHost + "...", "", 443, targetHost, "");
                        WsClient tunClient = new WsClient(tunHost, 443, path, true, wsListener);
                        tunClient.connect(6000);
                        client = tunClient;
                        usedTunnel = true;
                    }
                }

                if (client == null) {
                    updateState("✕ 无法连通 " + targetHost + "（请确认电脑端窗口仍在运行）", "", targetPort, "", "");
                    toastUi("投屏失败：无法连通 " + targetHost);
                    return;
                }

                boolean prevViaTunnel = sViaTunnel;
                sViaTunnel = usedTunnel;
                if (prevViaTunnel != usedTunnel) {
                    reconfigureEncoderInPlace();
                }

                String hello = "{\"type\":\"hello\",\"key_id\":\"" + id.keyId
                        + "\",\"w\":" + sEncW + ",\"h\":" + sEncH + "}";
                client.sendText(hello);

                synchronized (handshakeLatch) {
                    if (!gotWelcome[0]) handshakeLatch.wait(3500L);
                }
                if (!gotWelcome[0] || !client.isConnected()) {
                    client.close("handshake timeout");
                    updateState("✕ 握手超时：" + targetHost + " 未返回确认，已断开", "", targetPort, "", "");
                    toastUi("投屏握手超时：" + targetHost);
                    return;
                }

                wsClient = client;
                sentFrameSeq = 0L;
                ackedFrameSeq = 0L;
                waitingCleanKey = false;
                sConnectedIp = targetIp;
                sConnectedPort = targetPort;
                sConnectedTunnel = targetTunnel;
                sConnectedHost = targetHost;
                sConnectedSessionId = targetSessionId;
                lastPongAt = System.currentTimeMillis();

                byte[] cfg = lastConfigPacket;
                if (cfg != null) {
                    try { client.sendBinary(cfg, 0, cfg.length); } catch (Exception ignored) {}
                }
                requestSyncFrame();
                refreshLiveStatusLine();
                String routeName = usedTunnel ? "跨网反代" : ("内网直连 " + targetIp);
                startForegroundCompat("● 投屏中 [" + routeName + "] → " + targetHost);
                toastUi("● 投屏成功 [" + routeName + "] → " + targetHost);
            } catch (Exception e) {
                sHandshakeOk = false;
                updateState("✕ 连接失败 (" + targetHost + ")：" + e.getMessage(), "", targetPort, "", "");
                toastUi("连接失败：" + e.getMessage());
            } finally {
                connecting = false;
            }
        }, "KeyWake-DualRouteConnect").start();
    }

    private void startHeartbeatLoop() {
        heartbeatThread = new Thread(() -> {
            int zeroFpsStreak = 0;
            while (sRunning) {
                try { Thread.sleep(1500L); } catch (InterruptedException e) { break; }
                WsClient c = wsClient;
                if (c == null || !c.isConnected() || !sHandshakeOk) {
                    zeroFpsStreak = 0;
                    continue;
                }
                long now = System.currentTimeMillis();
                long timeoutMs = sViaTunnel ? 14000L : 5000L;
                if (lastPongAt > 0 && now - lastPongAt > timeoutMs) {
                    c.close("heartbeat timeout");
                    wsClient = null;
                    sHandshakeOk = false;
                    updateState("✕ 心跳超时（电脑已关窗或拔盘），已自动断开", "", targetPort, "", "");
                    toastUi("⚠ 电脑端无响应，已自动断开投屏");
                    continue;
                }
                try {
                    c.sendText("{\"type\":\"ping\",\"ts\":" + now + "}");
                } catch (Exception e) {
                    c.close("ping write failed");
                    wsClient = null;
                    sHandshakeOk = false;
                }
                if (!encoding) {
                    zeroFpsStreak++;
                    if (zeroFpsStreak >= 2) {
                        reconfigureEncoderInPlace();
                        zeroFpsStreak = 0;
                    }
                } else {
                    zeroFpsStreak = 0;
                }
            }
        }, "KeyWake-Heartbeat");
        heartbeatThread.start();
    }

    private void refreshLiveStatusLine() {
        if (!sHandshakeOk) return;
        String route = sViaTunnel ? "[跨网反代]" : ("[内网直连 " + targetIp + "]");
        String viewerTip = lastViewers > 0 ? ("电脑实收 " + lastRxFps + " FPS") : "等待电脑窗口";
        String rttTip = lastRttMs > 0 ? (" · " + lastRttMs + "ms") : "";
        String line = "● " + route + " → " + targetHost + " (" + sEncW + "×" + sEncH + ") · " + viewerTip + rttTip;
        updateState(line, targetIp, targetPort, targetHost, targetSessionId);
        startForegroundCompat(line);
    }

    private int[] readRealScreenSize() {
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        return new int[]{dm.widthPixels, dm.heightPixels, dm.densityDpi};
    }

    private void reconfigureEncoderInPlace() {
        synchronized (pipelineLock) {
            encoding = false;
            try { if (encodeThread != null) encodeThread.join(450); } catch (Exception ignored) {}
            encodeThread = null;
            if (virtualDisplay != null) {
                try { virtualDisplay.setSurface(null); } catch (Exception ignored) {}
            }
            try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) {}
            codec = null;
            try { if (inputSurface != null) inputSurface.release(); } catch (Exception ignored) {}
            inputSurface = null;

            int[] dm = readRealScreenSize();
            int rawW = dm[0], rawH = dm[1], dpi = dm[2];
            lastRawW = rawW;
            lastRawH = rawH;

            int maxEdge;
            int bitrate;
            int fps;
            if (sViaTunnel) {
                // 真正走跨国公网反代时，严格控制在 1.5Mbps 24FPS 稳定甜点，绝不堵死 TCP 队列导致心跳超时！
                maxEdge = 1280;
                bitrate = 1_500_000;
                fps = 24;
            } else if (sQualityTier == QUALITY_3K) {
                // 原生 3K 黄金码率（18Mbps）：保持原生像素锐利度同时大幅降低 MacBook Air 解码瞬时负载
                maxEdge = 2560;
                bitrate = 18_000_000;
                fps = 60;
            } else if (sQualityTier == QUALITY_2K) {
                maxEdge = 1920;
                bitrate = 12_000_000;
                fps = 60;
            } else {
                maxEdge = 1600;
                bitrate = 8_000_000;
                fps = 60;
            }

            float scale = Math.min(1f, (float) maxEdge / Math.max(rawW, rawH));
            int encW = align16(Math.round(rawW * scale));
            int encH = align16(Math.round(rawH * scale));
            sEncW = encW;
            sEncH = encH;

            try {
                MediaFormat fmt = buildAvcFormat(encW, encH, bitrate, fps, true);
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                try {
                    codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                } catch (Exception fallbackEx) {
                    codec.release();
                    codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                    fmt = buildAvcFormat(encW, encH, bitrate, fps, false);
                    codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                }
                inputSurface = codec.createInputSurface();
                codec.start();

                if (virtualDisplay == null) {
                    virtualDisplay = mediaProjection.createVirtualDisplay(
                            "KeyWakeCast", encW, encH, dpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                            inputSurface, null, null);
                } else {
                    virtualDisplay.resize(encW, encH, dpi);
                    virtualDisplay.setSurface(inputSurface);
                }

                encoding = true;
                encodeThread = new Thread(() -> encodeLoop(encW, encH), "KeyWake-H264Encoder");
                encodeThread.start();
            } catch (Exception e) {
                updateState("✕ 硬件编码器异常：" + e.getMessage(), "", targetPort, "", "");
                toastUi("硬件编码异常：" + e.getMessage());
            }
        }
    }

    private MediaFormat buildAvcFormat(int encW, int encH, int bitrate, int fps, boolean highProfile) {
        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
        if (Build.VERSION.SDK_INT >= 29) fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
        fmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000L);
        if (highProfile) {
            fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
            fmt.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel51);
        }
        return fmt;
    }

    private void encodeLoop(int encW, int encH) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] sendBuf = new byte[512 * 1024];

        while (encoding && codec != null) {
            int outIdx;
            try {
                outIdx = codec.dequeueOutputBuffer(info, 6_000);
            } catch (Exception e) {
                break;
            }
            if (outIdx < 0) continue;
            try {
                ByteBuffer outBuf = codec.getOutputBuffer(outIdx);
                if (outBuf != null && info.size > 0) {
                    outBuf.position(info.offset);
                    outBuf.limit(info.offset + info.size);

                    boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                    boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;

                    if (isConfig) {
                        byte[] pkt = new byte[5 + info.size];
                        pkt[0] = 0x10;
                        pkt[1] = (byte) ((encW >>> 8) & 0xFF);
                        pkt[2] = (byte) (encW & 0xFF);
                        pkt[3] = (byte) ((encH >>> 8) & 0xFF);
                        pkt[4] = (byte) (encH & 0xFF);
                        outBuf.get(pkt, 5, info.size);
                        lastConfigPacket = pkt;
                        WsClient c = wsClient;
                        if (c != null && c.isConnected() && sHandshakeOk) {
                            try { c.sendBinary(pkt, 0, pkt.length); } catch (Exception ignored) {}
                        }
                    } else {
                        int total = 10 + info.size;
                        if (sendBuf.length < total) sendBuf = new byte[total + 65536];
                        sendBuf[0] = 0x11;
                        sendBuf[1] = (byte) (isKey ? 1 : 0);
                        long pts = info.presentationTimeUs;
                        for (int i = 0; i < 8; i++) {
                            sendBuf[2 + i] = (byte) ((pts >>> (56 - i * 8)) & 0xFF);
                        }
                        outBuf.get(sendBuf, 10, info.size);
                        WsClient c = wsClient;
                        if (c != null && c.isConnected() && sHandshakeOk) {
                            // 跨网公网反代滑动窗口背压控制：在途未确认超过 3 帧立刻暂停发 delta 帧并跳至下一个干净关键帧，杜绝数十秒队列积压！
                            if (sViaTunnel) {
                                long inFlight = sentFrameSeq - ackedFrameSeq;
                                if (!isKey && (waitingCleanKey || inFlight > 3)) {
                                    if (!waitingCleanKey) {
                                        waitingCleanKey = true;
                                        requestSyncFrame();
                                    }
                                    continue;
                                }
                                if (isKey) {
                                    if (inFlight > 6) {
                                        continue;
                                    }
                                    waitingCleanKey = false;
                                }
                            }
                            try {
                                c.sendBinary(sendBuf, 0, total);
                                sentFrameSeq++;
                            } catch (Exception e) {
                                c.close("write failed");
                            }
                        }
                    }
                }
            } finally {
                try { codec.releaseOutputBuffer(outIdx, false); } catch (Exception ignored) {}
            }
        }
    }

    private void requestSyncFrame() {
        try {
            if (codec != null && encoding) {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                codec.setParameters(b);
            }
        } catch (Exception ignored) {
        }
    }

    private void stopAllAndFinish(String reason) {
        sRunning = false;
        sHandshakeOk = false;
        BeaconListener.removeListener(beaconCallback);
        if (displayManager != null) {
            try { displayManager.unregisterDisplayListener(displayListener); } catch (Exception ignored) {}
            displayManager = null;
        }
        if (heartbeatThread != null) {
            heartbeatThread.interrupt();
            heartbeatThread = null;
        }
        synchronized (pipelineLock) {
            encoding = false;
            try { if (encodeThread != null) encodeThread.join(400); } catch (Exception ignored) {}
            encodeThread = null;
            try { if (virtualDisplay != null) virtualDisplay.release(); } catch (Exception ignored) {}
            virtualDisplay = null;
            try { if (codec != null) { codec.stop(); codec.release(); } } catch (Exception ignored) {}
            codec = null;
            try { if (inputSurface != null) inputSurface.release(); } catch (Exception ignored) {}
            inputSurface = null;
        }
        if (wsClient != null) {
            wsClient.close("stopped");
            wsClient = null;
        }
        try { if (mediaProjection != null) mediaProjection.stop(); } catch (Exception ignored) {}
        mediaProjection = null;
        updateState(reason, "", targetPort, "", "");
        stopForeground(true);
        stopSelf();
    }

    private void startForegroundCompat(String text) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "KeyWake 硬件投屏服务", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 1, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification notif = new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("KeyWake v0.9 · 2K 无黑边全屏投屏")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_share)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } else {
            startForeground(NOTIF_ID, notif);
        }
    }

    private void updateState(String line, String ip, int port, String host, String sid) {
        sStatusLine = line;
        sConnectedIp = ip == null ? "" : ip;
        sConnectedPort = port;
        sConnectedHost = host == null ? "" : host;
        sConnectedSessionId = sid == null ? "" : sid;
        broadcastUiRefresh();
    }

    private void broadcastUiRefresh() {
        Intent i = new Intent(ACTION_STATE_CHANGED);
        i.setPackage(getPackageName());
        sendBroadcast(i);
    }

    /**
     * 彻底停用系统 Toast（ColorOS 16 在 VirtualDisplay 录屏合成时会把系统 Toast 浮层抹成纯黑块！），
     * 改为页面内原生 Banner 广播 + 前台通知实时更新，投屏画面 100% 干净零黑块。
     */
    private void toastUi(String msg) {
        sBannerMsg = msg == null ? "" : msg;
        sBannerError = sBannerMsg.contains("失败") || sBannerMsg.contains("断开")
                || sBannerMsg.contains("超时") || sBannerMsg.contains("异常") || sBannerMsg.contains("⚠");
        sBannerSeq++;
        broadcastUiRefresh();
    }

    private static int align16(int v) {
        return Math.max(256, (v / 16) * 16);
    }

    @Override
    public void onDestroy() {
        stopAllAndFinish("投屏已停止");
        super.onDestroy();
    }
}
