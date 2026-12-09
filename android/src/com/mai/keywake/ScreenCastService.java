package com.mai.keywake;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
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
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;
import android.widget.Toast;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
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
    public static final String ACTION_STOP_AND_SHUTDOWN = "com.mai.keywake.CAST_STOP_SHUTDOWN";
    public static final String ACTION_SWITCH_PROJECTION = "com.mai.keywake.SWITCH_PROJECTION";
    public static final String ACTION_CONNECT_HOST = "com.mai.keywake.CONNECT_HOST";
    public static final String ACTION_SWITCH_QUALITY = "com.mai.keywake.SWITCH_QUALITY";
    public static final String ACTION_REMOTE_CMD = "com.mai.keywake.REMOTE_CMD";
    public static final String ACTION_STATE_CHANGED = "com.mai.keywake.CAST_STATE";

    /** 独立副屏就绪/变更回调，供演讲者模式绑定 16:9 满血 Presentation 画面 */
    public interface StageDisplayListener {
        void onStageDisplayChanged(Display display, int width, int height);
    }

    public interface UsbVideoListener {
        void onVideoList(String dir, JSONArray videos);
        void onVideoState(JSONObject state);
    }

    private static volatile UsbVideoListener sUsbVideoListener = null;
    private static volatile JSONObject sLastVideoState = null;

    public static void setUsbVideoListener(UsbVideoListener listener) {
        sUsbVideoListener = listener;
        JSONObject cached = sLastVideoState;
        if (listener != null && cached != null) {
            new Handler(Looper.getMainLooper()).post(() -> {
                if (sUsbVideoListener == listener) listener.onVideoState(cached);
            });
        }
    }

    /** 通过现有 WS 通道向电脑请求 U 盘 videos/ 目录视频列表（穿透防火墙 100% 可用） */
    public static void requestUsbVideoList() {
        ScreenCastService svc = sInstance;
        if (svc == null) return;
        WsClient c = svc.wsClient;
        if (c == null || !c.isConnected() || !sHandshakeOk) return;
        new Thread(() -> {
            try {
                c.sendText("{\"type\":\"usb_video_list\"}");
            } catch (Exception ignored) {}
        }).start();
    }

    /** 通过现有 WS 通道向电脑大屏下发 U 盘视频播放/暂停/跳转/静音/倍速/关闭指令 */
    public static void sendUsbVideoCmd(String cmd, JSONObject extras) {
        ScreenCastService svc = sInstance;
        if (svc == null) return;
        WsClient c = svc.wsClient;
        if (c == null || !c.isConnected() || !sHandshakeOk) return;
        new Thread(() -> {
            try {
                JSONObject obj = extras != null ? new JSONObject(extras.toString()) : new JSONObject();
                obj.put("type", "remote_cmd");
                obj.put("cmd", cmd);
                c.sendText(obj.toString());
            } catch (Exception ignored) {}
        }).start();
    }

    private static volatile ScreenCastService sInstance = null;
    private static volatile boolean sStageMode = false;
    private static volatile StageDisplayListener sStageListener = null;
    private static volatile boolean sRemoteCrop = false;
    private static volatile boolean sMainUiVisible = false;
    private static volatile boolean sManualPrivacyMask = false;

    // 边缘极细隐私遮屏呼吸条（仅在切入第三方 App 投屏且已授权悬浮窗时自动浮现）
    private WindowManager overlayWm;
    private FrameLayout overlayRoot;
    private View overlayHandleLine;
    private TextView overlayPillText;
    private WindowManager.LayoutParams overlayLp;

    public static final int QUALITY_3K = 0;   // 原生 3K (2520x1680 / 18Mbps / 60fps)
    public static final int QUALITY_2K = 1;   // 2K 丝滑 (1920x1280 / 12Mbps / 60fps)
    public static final int QUALITY_FAST = 2; // 极速 1.6K (1600x1066 / 8Mbps / 60fps)

    private static final String CHANNEL_ID = "keywake_cast_channel";
    private static final int NOTIF_ID = 19731;

    public static final int ROUTE_AUTO = 0;
    public static final int ROUTE_LAN = 1;
    public static final int ROUTE_REVERSE_LAN = 2;
    public static final int ROUTE_TUNNEL = 3;

    public static final class RouteProbeResult {
        public boolean ok;
        public int routeMode = ROUTE_AUTO;
        public boolean viaTunnel;
        public boolean viaReverseLan;
        public String bestIp = "";
        public int port = KeyIdentity.DEFAULT_SERVICE_PORT;
        public String tunnelUrl = "";
        public String host = "";
        public String sessionId = "";
        public long rttMs = 0L;
        public String error = "";
    }

    private static volatile boolean sRunning = false;
    private static volatile int sQualityTier = QUALITY_3K; // 默认最高原生 3K (2560px / 18Mbps / 60FPS)
    private static volatile boolean sHandshakeOk = false;
    private static volatile boolean sViaTunnel = false;
    private static volatile boolean sViaReverseLan = false;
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
    private VirtualDisplay stageVirtualDisplay;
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
     * 三阶前置真实连通性预检（100% 免改 Windows 公用网络防火墙！）：
     * 1. 阶 1：绕 VPN 并发探测电脑所有内网 IP（1500ms）；
     * 2. 阶 2：若电脑入站被 Windows 公用防火墙拦截，立刻发起「反向出站内网预检」让电脑主动出站连平板（3500ms）；
     * 3. 阶 3：前两阶均不通（真跨外网/5G），才降级探测公网反代域名。
     */
    public static RouteProbeResult probeBestRoute(
            Context ctx, String ipsCsv, int port, String tunnelUrl, String targetSessionId) {
        RouteProbeResult res = new RouteProbeResult();
        res.port = port;
        res.tunnelUrl = tunnelUrl == null ? "" : tunnelUrl.trim();
        KeyIdentity id = KeyIdentity.load(ctx);
        String token = id.sessionToken();

        // 阶 1：正向并发内网直连（1500ms）
        List<String> lanIps = parseIps(ipsCsv);
        if (!lanIps.isEmpty()) {
            AtomicReference<RouteProbeResult> winner = new AtomicReference<>(null);
            CountDownLatch doneAny = new CountDownLatch(1);
            CountDownLatch doneAll = new CountDownLatch(lanIps.size());

            for (String ip : lanIps) {
                new Thread(() -> {
                    try {
                        RouteProbeResult r = probeOneHttp(ctx, "http://" + ip + ":" + port, ip, port, "", false, token, 1500);
                        if (r.ok) {
                            r.routeMode = ROUTE_LAN;
                            if (winner.compareAndSet(null, r)) {
                                doneAny.countDown();
                            }
                        }
                    } finally {
                        doneAll.countDown();
                    }
                }, "KeyWake-LanProbe-" + ip).start();
            }
            try {
                if (!doneAny.await(1600L, TimeUnit.MILLISECONDS)) {
                    doneAll.await(150L, TimeUnit.MILLISECONDS);
                }
            } catch (InterruptedException ignored) {
            }
            RouteProbeResult win = winner.get();
            if (win != null && win.ok) {
                return win;
            }
        }

        // 阶 2：反向出站内网直连（Windows 主动出站连平板，100% 穿透 Windows 公用网络防火墙！）
        RouteProbeResult rev = probeReverseLan(ctx, lanIps, targetSessionId, port, res.tunnelUrl, token);
        if (rev.ok) {
            return rev;
        }

        // 阶 3：真物理跨网段兜底公网反代
        if (!res.tunnelUrl.isEmpty()) {
            RouteProbeResult tun = probeOneHttp(ctx, res.tunnelUrl, "", 443, res.tunnelUrl, true, token, 5500);
            if (tun.ok) {
                tun.routeMode = ROUTE_TUNNEL;
                return tun;
            }
            res.error = tun.error;
        } else {
            res.error = "内网与反向直连均未通，且跨网反代尚未就绪（请稍候 3 秒再试）";
        }
        return res;
    }

    private static RouteProbeResult probeReverseLan(
            Context ctx, List<String> pcLanIps, String targetSessionId, int pcPort, String tunnelUrl, String token) {
        RouteProbeResult r = new RouteProbeResult();
        r.port = pcPort;
        r.tunnelUrl = tunnelUrl == null ? "" : tunnelUrl;
        List<String> padIps = NetworkHelper.getLocalWifiIpv4List(ctx);
        if (padIps.isEmpty()) return r;

        ServerSocket srv = null;
        try {
            srv = new ServerSocket(0);
            int padPort = srv.getLocalPort();
            srv.setSoTimeout(3600);
            long t0 = System.currentTimeMillis();
            if (!pushReverseDialSignal(ctx, pcLanIps, targetSessionId, "probe", padIps, padPort)) {
                return r;
            }
            long deadline = System.currentTimeMillis() + 3600L;
            while (System.currentTimeMillis() < deadline) {
                int rem = (int) Math.max(200L, deadline - System.currentTimeMillis());
                srv.setSoTimeout(rem);
                Socket s = srv.accept();
                try {
                    s.setSoTimeout(1500);
                    BufferedReader br = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.US_ASCII));
                    String reqLine = br.readLine();
                    OutputStream os = s.getOutputStream();
                    if (reqLine != null && reqLine.contains("token=" + token)) {
                        os.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nOK".getBytes(StandardCharsets.US_ASCII));
                        os.flush();
                        r.ok = true;
                        r.routeMode = ROUTE_REVERSE_LAN;
                        r.viaReverseLan = true;
                        r.viaTunnel = false;
                        r.bestIp = s.getInetAddress() != null ? s.getInetAddress().getHostAddress() : "";
                        r.rttMs = Math.max(1L, System.currentTimeMillis() - t0);
                        r.sessionId = extractQueryParam(reqLine, "session_id");
                        r.host = extractQueryParam(reqLine, "host");
                        Log.i("KeyWake", "Reverse LAN probe OK from PC " + r.bestIp + " in " + r.rttMs + "ms");
                        s.close();
                        return r;
                    }
                    os.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    os.flush();
                } catch (Exception ignored) {
                } finally {
                    try { s.close(); } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {
        } finally {
            try { if (srv != null) srv.close(); } catch (Exception ignored) {}
        }
        return r;
    }

    private static boolean pushReverseDialSignal(
            Context ctx, List<String> pcLanIps, String targetSessionId, String purpose, List<String> padIps, int padPort) {
        try {
            KeyIdentity id = KeyIdentity.load(ctx);
            if (!id.isValid()) return false;
            long ts = System.currentTimeMillis() / 1000L;
            String sid = targetSessionId == null ? "" : targetSessionId;
            JSONObject obj = new JSONObject();
            obj.put("type", "reverse_dial");
            obj.put("key_id", id.keyId);
            obj.put("target_session", sid);
            obj.put("purpose", purpose);
            JSONArray arr = new JSONArray();
            for (String ip : padIps) arr.put(ip);
            obj.put("pad_ips", arr);
            obj.put("pad_port", padPort);
            obj.put("nonce", Long.toHexString(System.nanoTime()));
            obj.put("ts", ts);
            obj.put("sig", id.signReverseDial(sid, padPort, ts));

            String cipherB64 = id.encryptSignal(obj.toString());
            if (cipherB64 == null || cipherB64.isEmpty()) return false;
            final byte[] rawBytes = cipherB64.getBytes(StandardCharsets.UTF_8);

            // 通道 A：纯局域网 UDP 19733 直发候选电脑 IP 与广播地址（Windows 裸网不依赖 ntfy.sh，5ms 秒触发！）
            try (java.net.DatagramSocket ds = new java.net.DatagramSocket()) {
                ds.setBroadcast(true);
                if (pcLanIps != null) {
                    for (String pcIp : pcLanIps) {
                        try {
                            ds.send(new java.net.DatagramPacket(rawBytes, rawBytes.length,
                                    java.net.InetAddress.getByName(pcIp), 19733));
                        } catch (Exception ignored) {}
                    }
                }
                try {
                    ds.send(new java.net.DatagramPacket(rawBytes, rawBytes.length,
                            java.net.InetAddress.getByName("255.255.255.255"), 19733));
                } catch (Exception ignored) {}
            } catch (Exception ignored) {}

            // 通道 B：并发推送至多节点隐形加密云端信令（免疫 ntfy.sh 429 限流，跨子网 / 严格防火墙兜底）
            final String topic = id.cloudTopic();
            final String[] relays = new String[]{
                    "https://ntfy.adminforge.de",
                    "https://ntfy.envs.net",
                    "https://ntfy.sh"
            };
            for (String relayBase : relays) {
                new Thread(() -> {
                    HttpURLConnection conn = null;
                    try {
                        URL url = new URL(relayBase + "/" + topic);
                        conn = (HttpURLConnection) url.openConnection();
                        conn.setRequestMethod("POST");
                        conn.setConnectTimeout(2600);
                        conn.setReadTimeout(2600);
                        conn.setDoOutput(true);
                        conn.setRequestProperty("Title", "kw-rev");
                        try (OutputStream os = conn.getOutputStream()) {
                            os.write(rawBytes);
                            os.flush();
                        }
                        conn.getResponseCode();
                    } catch (Exception ignored) {
                    } finally {
                        if (conn != null) conn.disconnect();
                    }
                }, "KeyWake-RevCloudPush").start();
            }

            return true;
        } catch (Exception e) {
            Log.w("KeyWake", "pushReverseDialSignal err: " + e.getMessage());
            return false;
        }
    }

    private static String extractQueryParam(String reqLine, String key) {
        try {
            int q = reqLine.indexOf('?');
            if (q < 0) return "";
            int sp = reqLine.indexOf(' ', q);
            String qs = sp > q ? reqLine.substring(q + 1, sp) : reqLine.substring(q + 1);
            for (String pair : qs.split("&")) {
                int eq = pair.indexOf('=');
                if (eq > 0 && pair.substring(0, eq).equals(key)) {
                    return Uri.decode(pair.substring(eq + 1));
                }
            }
        } catch (Exception ignored) {
        }
        return "";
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
            connectToHost(host.ipsCsv, host.port, host.tunnelUrl, host.host, host.sessionId, ROUTE_AUTO);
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
        if (!sRunning || mediaProjection == null || sStageMode) return;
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
    public static boolean isRemoteCrop() { return sRemoteCrop; }
    public static boolean isStageMode() { return sStageMode; }

    /**
     * 控制台隐私遮罩联动：
     * - 当平板停留在 KeyWake 主控页时（visible=true 且未在副屏演讲者模式），通知电脑大屏切为黑底白字 WAITING FOR SIGNAL 遮挡主控界面；
     * - 当用户退出主页（切回桌面 / 打开其他 App / 进入演讲者模式）时立即解除遮罩！
     */
    public static void setMainUiVisible(boolean visible) {
        sMainUiVisible = visible;
        if (visible) {
            // 回到 KeyWake 主控页时自动复位手动遮屏，下次点「打开应用」直接恢复展示
            sManualPrivacyMask = false;
        }
        ScreenCastService svc = sInstance;
        if (svc == null || !sRunning) return;
        if (sHandshakeOk) {
            boolean shouldMask = !sStageMode && (sMainUiVisible || sManualPrivacyMask);
            svc.sendStandbyCmdInternal(shouldMask);
        }
        svc.mainHandler.post(svc::syncPrivacyOverlayState);
    }

    private void syncPrivacyOverlayState() {
        boolean shouldShow = sRunning && sHandshakeOk && !sStageMode && !sMainUiVisible
                && Build.VERSION.SDK_INT >= 23 && Settings.canDrawOverlays(this);
        if (!shouldShow) {
            removePrivacyOverlay();
            return;
        }
        if (overlayRoot == null) {
            createPrivacyOverlay();
        }
        updatePrivacyOverlayAppearance();
    }

    private void createPrivacyOverlay() {
        try {
            overlayWm = (WindowManager) getSystemService(WINDOW_SERVICE);
            if (overlayWm == null) return;
            float d = getResources().getDisplayMetrics().density;
            int screenH = getResources().getDisplayMetrics().heightPixels;

            overlayRoot = new FrameLayout(this);
            overlayHandleLine = new View(this);
            GradientDrawable lineBg = new GradientDrawable();
            // 深灰黑底 + 浅白细边：无论在白色网页/文档还是深色代码/黑底 App 上都清晰可见且克制不突兀
            lineBg.setColor(0xB818181B);
            lineBg.setStroke(Math.max(1, Math.round(1f * d)), 0x99FAFAFA);
            lineBg.setCornerRadius(Math.round(4 * d));
            overlayHandleLine.setBackground(lineBg);
            FrameLayout.LayoutParams lineLp = new FrameLayout.LayoutParams(
                    Math.round(6f * d), Math.round(52 * d), Gravity.END | Gravity.CENTER_VERTICAL);
            lineLp.rightMargin = Math.round(3 * d);
            overlayRoot.addView(overlayHandleLine, lineLp);

            overlayPillText = new TextView(this);
            overlayPillText.setText("已遮屏 · 点此恢复");
            overlayPillText.setTextColor(0xFF09090B);
            overlayPillText.setTextSize(12f);
            overlayPillText.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            overlayPillText.setPadding(Math.round(14 * d), Math.round(9 * d), Math.round(14 * d), Math.round(9 * d));
            GradientDrawable pillBg = new GradientDrawable();
            pillBg.setColor(0xFFFAFAFA);
            pillBg.setCornerRadius(Math.round(18 * d));
            overlayPillText.setBackground(pillBg);
            overlayPillText.setVisibility(View.GONE);
            FrameLayout.LayoutParams pillLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.END | Gravity.CENTER_VERTICAL);
            pillLp.rightMargin = Math.round(10 * d);
            overlayRoot.addView(overlayPillText, pillLp);

            int type = Build.VERSION.SDK_INT >= 26
                    ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                    : WindowManager.LayoutParams.TYPE_PHONE;
            overlayLp = new WindowManager.LayoutParams(
                    Math.round(22 * d),
                    Math.round(68 * d),
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT);
            overlayLp.gravity = Gravity.TOP | Gravity.END;
            overlayLp.x = 0;
            overlayLp.y = Math.round(screenH * 0.42f);

            final float touchSlop = 8f * d;
            final float[] downRawY = {0f};
            final int[] startY = {0};
            final boolean[] dragged = {false};
            overlayRoot.setOnTouchListener((v, ev) -> {
                if (overlayLp == null || overlayWm == null) return false;
                switch (ev.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downRawY[0] = ev.getRawY();
                        startY[0] = overlayLp.y;
                        dragged[0] = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dy = ev.getRawY() - downRawY[0];
                        if (Math.abs(dy) > touchSlop) dragged[0] = true;
                        if (dragged[0]) {
                            int maxH = Math.max(200, getResources().getDisplayMetrics().heightPixels - Math.round(80 * d));
                            overlayLp.y = Math.max(Math.round(40 * d), Math.min(maxH, startY[0] + Math.round(dy)));
                            try { overlayWm.updateViewLayout(overlayRoot, overlayLp); } catch (Exception ignored) {}
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                        if (!dragged[0]) {
                            sManualPrivacyMask = !sManualPrivacyMask;
                            boolean shouldMask = !sStageMode && (sMainUiVisible || sManualPrivacyMask);
                            sendStandbyCmdInternal(shouldMask);
                            updatePrivacyOverlayAppearance();
                        }
                        return true;
                    default:
                        return false;
                }
            });

            overlayWm.addView(overlayRoot, overlayLp);
        } catch (Exception e) {
            overlayRoot = null;
        }
    }

    private void updatePrivacyOverlayAppearance() {
        if (overlayRoot == null || overlayLp == null || overlayWm == null) return;
        float d = getResources().getDisplayMetrics().density;
        if (sManualPrivacyMask) {
            overlayHandleLine.setVisibility(View.GONE);
            overlayPillText.setVisibility(View.VISIBLE);
            overlayLp.width = WindowManager.LayoutParams.WRAP_CONTENT;
            overlayLp.height = WindowManager.LayoutParams.WRAP_CONTENT;
        } else {
            overlayPillText.setVisibility(View.GONE);
            overlayHandleLine.setVisibility(View.VISIBLE);
            overlayLp.width = Math.round(22 * d);
            overlayLp.height = Math.round(68 * d);
        }
        try { overlayWm.updateViewLayout(overlayRoot, overlayLp); } catch (Exception ignored) {}
    }

    private void removePrivacyOverlay() {
        if (overlayWm != null && overlayRoot != null) {
            try { overlayWm.removeView(overlayRoot); } catch (Exception ignored) {}
        }
        overlayRoot = null;
        overlayHandleLine = null;
        overlayPillText = null;
        overlayLp = null;
    }

    private void sendStandbyCmdInternal(boolean active) {
        WsClient c = wsClient;
        if (c == null || !c.isConnected() || !sHandshakeOk) return;
        new Thread(() -> {
            try {
                c.sendText("{\"type\":\"remote_cmd\",\"cmd\":\"standby\",\"active\":" + active + "}");
            } catch (Exception ignored) {}
        }, "KeyWake-StandbyCmd").start();
    }

    /**
     * 切换编码器输入源：
     * - enabled=true：启用独立 16:9 满血虚拟副屏（Presentation），平板可自由展示演讲稿而大屏只显示纯 16:9 2K/3K 幻灯片；
     * - enabled=false：无缝切回系统 MediaProjection 镜像，用于外部 App（如 Notion / WPS）分屏协同投屏。
     */
    public static void setStageMode(boolean enabled, StageDisplayListener listener) {
        sStageListener = enabled ? listener : null;
        ScreenCastService svc = sInstance;
        if (svc == null || !sRunning) {
            sStageMode = false;
            return;
        }
        if (sStageMode == enabled) {
            if (enabled && listener != null && svc.stageVirtualDisplay != null) {
                Display d = svc.stageVirtualDisplay.getDisplay();
                int w = sEncW, h = sEncH;
                svc.mainHandler.post(() -> listener.onStageDisplayChanged(d, w, h));
            }
            return;
        }
        sStageMode = enabled;
        svc.mainHandler.post(svc::syncPrivacyOverlayState);
        new Thread(() -> {
            svc.reconfigureEncoderInPlace();
            if (enabled) {
                svc.sendStandbyCmdInternal(false);
                svc.sendCropCmdInternal(false, 0f, 0f, 1f, 1f, "");
            } else if (sMainUiVisible) {
                svc.sendStandbyCmdInternal(true);
            }
            if (sHandshakeOk) {
                svc.refreshLiveStatusLine();
            }
        }, "KeyWake-StageSwitch").start();
    }

    /** 通知电脑大屏开启/关闭 GPU 级 ROI 区域裁剪（用于左半屏外部 App + 右半屏提词） */
    public static void sendCropCmd(boolean enabled, float x, float y, float w, float h, String label) {
        ScreenCastService svc = sInstance;
        if (svc != null && sRunning) {
            svc.sendCropCmdInternal(enabled, x, y, w, h, label);
        }
    }

    /**
     * 将原生 HTML 课件源码通过已打通的 WebSocket 通道直推电脑端内存（全穿透防火墙与跨段），
     * 由电脑本地 Chrome/Edge 120Hz 原生矢量渲染 GSAP 动画，0 编码压缩、0 掉帧卡顿！
     */
    public static boolean pushHtmlDeckToPc(String htmlContent) {
        ScreenCastService svc = sInstance;
        if (svc == null || !sRunning || !sHandshakeOk || htmlContent == null || htmlContent.isEmpty()) {
            return false;
        }
        WsClient c = svc.wsClient;
        if (c == null || !c.isConnected()) return false;
        new Thread(() -> {
            try {
                JSONObject obj = new JSONObject();
                obj.put("type", "presenter_html_push");
                obj.put("html", htmlContent);
                c.sendText(obj.toString());
            } catch (Exception e) {
                svc.toastUi("推送 HTML 到电脑失败：" + e.getMessage());
            }
        }, "KeyWake-PushHtml").start();
        return true;
    }

    /** 通知电脑端原生 HTML 层翻页（~5ms 触发电脑本地 GSAP 动画） */
    public static void sendHtmlStepCmd(boolean next) {
        ScreenCastService svc = sInstance;
        if (svc == null || !sRunning || !sHandshakeOk) return;
        WsClient c = svc.wsClient;
        if (c == null || !c.isConnected()) return;
        new Thread(() -> {
            try {
                c.sendText("{\"type\":\"remote_cmd\",\"cmd\":\"html_step\",\"dir\":" + (next ? 1 : -1) + "}");
            } catch (Exception ignored) {}
        }, "KeyWake-HtmlStep").start();
    }

    /** 关闭电脑端原生 HTML 层，切回 60FPS H.264 视频流 */
    public static void sendHtmlCloseCmd() {
        ScreenCastService svc = sInstance;
        if (svc == null || !sRunning || !sHandshakeOk) return;
        WsClient c = svc.wsClient;
        if (c == null || !c.isConnected()) return;
        new Thread(() -> {
            try {
                c.sendText("{\"type\":\"remote_cmd\",\"cmd\":\"html_close\"}");
            } catch (Exception ignored) {}
        }, "KeyWake-HtmlClose").start();
    }

    /** 将平板归一化激光笔坐标同步到电脑大屏（HTML 原生直渲模式专用） */
    public static void sendLaserCmd(float nx, float ny) {
        ScreenCastService svc = sInstance;
        if (svc == null || !sRunning || !sHandshakeOk) return;
        WsClient c = svc.wsClient;
        if (c == null || !c.isConnected()) return;
        final String payload = String.format(java.util.Locale.US,
                "{\"type\":\"remote_cmd\",\"cmd\":\"laser\",\"x\":%.4f,\"y\":%.4f}", nx, ny);
        new Thread(() -> {
            try {
                c.sendText(payload);
            } catch (Exception ignored) {}
        }, "KeyWake-Laser").start();
    }

    private static final java.util.concurrent.ExecutorService sDrawExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    /** 有序发送红色手写笔标注点（phase: start / move / end / clear），确保大屏笔迹连线顺序 100% 准确 */
    public static void sendDrawCmd(String phase, float nx, float ny) {
        ScreenCastService svc = sInstance;
        if (svc == null || !sRunning || !sHandshakeOk) return;
        WsClient c = svc.wsClient;
        if (c == null || !c.isConnected()) return;
        final String payload = String.format(java.util.Locale.US,
                "{\"type\":\"remote_cmd\",\"cmd\":\"draw\",\"phase\":\"%s\",\"x\":%.4f,\"y\":%.4f}",
                phase, nx, ny);
        sDrawExecutor.execute(() -> {
            try {
                c.sendText(payload);
            } catch (Exception ignored) {}
        });
    }

    /** 直接设置大屏铺满比例（0=完整满屏不裁切, 1=零黑边cover, 2=全屏拉伸） */
    public static void setRemoteScaleDirect(int scaleMode) {
        ScreenCastService svc = sInstance;
        if (svc == null || !sRunning || !sHandshakeOk) return;
        WsClient c = svc.wsClient;
        if (c == null || !c.isConnected()) return;
        int safe = ((scaleMode % 3) + 3) % 3;
        new Thread(() -> {
            try {
                sRemoteScale = safe;
                c.sendText("{\"type\":\"remote_cmd\",\"cmd\":\"scale\",\"value\":" + safe + "}");
                svc.broadcastUiRefresh();
            } catch (Exception ignored) {}
        }, "KeyWake-ScaleDirect").start();
    }

    /** 直接设置大屏 CAS 超清锐化开关 */
    public static void setRemoteSharpDirect(boolean enabled) {
        ScreenCastService svc = sInstance;
        if (svc == null || !sRunning || !sHandshakeOk) return;
        WsClient c = svc.wsClient;
        if (c == null || !c.isConnected()) return;
        new Thread(() -> {
            try {
                sRemoteSharp = enabled;
                c.sendText("{\"type\":\"remote_cmd\",\"cmd\":\"sharp\",\"value\":" + enabled + "}");
                svc.broadcastUiRefresh();
            } catch (Exception ignored) {}
        }, "KeyWake-SharpDirect").start();
    }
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
        if (ACTION_STOP_AND_SHUTDOWN.equals(act)) {
            WsClient c = wsClient;
            if (c != null && c.isConnected() && sHandshakeOk) {
                new Thread(() -> {
                    try {
                        c.sendText("{\"type\":\"remote_cmd\",\"cmd\":\"shutdown_pc\"}");
                        Thread.sleep(180);
                    } catch (Exception ignored) {
                    }
                    mainHandler.post(() -> stopAllAndFinish("已结束投屏并关闭电脑端"));
                }, "KeyWake-ShutdownPc").start();
            } else {
                stopAllAndFinish("已手动停止本次演讲投屏");
            }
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
            int routeMode = intent.getIntExtra("route_mode", ROUTE_AUTO);
            if (((ip != null && !ip.isEmpty()) || (tun != null && !tun.isEmpty()) || routeMode == ROUTE_REVERSE_LAN)
                    && mediaProjection != null) {
                connectToHost(ip, port, tun, host, sid == null ? "" : sid, routeMode);
            }
            return START_STICKY;
        }
        if (ACTION_SWITCH_PROJECTION.equals(act)) {
            int resultCode = intent.getIntExtra("result_code", 0);
            Intent resultData = intent.getParcelableExtra("result_data");
            if (!sRunning || resultData == null) return START_STICKY;
            try {
                MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                MediaProjection newProj = mpm != null ? mpm.getMediaProjection(resultCode, resultData) : null;
                if (newProj == null) {
                    toastUi("切换投屏授权失败，请重试");
                    return START_STICKY;
                }
                MediaProjection oldProj;
                synchronized (pipelineLock) {
                    if (virtualDisplay != null) {
                        try { virtualDisplay.release(); } catch (Exception ignored) {}
                        virtualDisplay = null;
                    }
                    oldProj = mediaProjection;
                    mediaProjection = newProj;
                }
                final MediaProjection boundProj = newProj;
                newProj.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        if (mediaProjection == boundProj) {
                            stopAllAndFinish("系统已终止投屏会话");
                        }
                    }
                }, mainHandler);
                reconfigureEncoderInPlace();
                try { if (oldProj != null) oldProj.stop(); } catch (Exception ignored) {}
                refreshLiveStatusLine();
                broadcastUiRefresh();
            } catch (Exception e) {
                toastUi("切换投屏源失败：" + e.getMessage());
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
            int routeMode = intent.getIntExtra("route_mode", ROUTE_AUTO);

            startForegroundCompat("KeyWake 正在启动 60FPS 硬件投屏...");

            try {
                MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                mediaProjection = mpm.getMediaProjection(resultCode, resultData);
                if (mediaProjection == null) {
                    toastUi("录屏授权失效，请重新点击投屏");
                    stopAllAndFinish("录屏授权失败");
                    return START_NOT_STICKY;
                }
                final MediaProjection boundProj = mediaProjection;
                boundProj.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        if (mediaProjection == boundProj) {
                            stopAllAndFinish("系统已终止投屏会话");
                        }
                    }
                }, mainHandler);

                displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
                if (displayManager != null) {
                    displayManager.registerDisplayListener(displayListener, mainHandler);
                }

                sInstance = this;
                sRunning = true;
                sHandshakeOk = false;
                sStageMode = false;
                sRemoteCrop = false;
                sViaTunnel = (routeMode == ROUTE_TUNNEL);
                sViaReverseLan = (routeMode == ROUTE_REVERSE_LAN);
                reconfigureEncoderInPlace();
                BeaconListener.addListener(this, beaconCallback);
                startHeartbeatLoop();

                BeaconListener.DiscoveredHost latest = BeaconListener.getLatestHost();
                if ((reqIp != null && !reqIp.isEmpty()) || (reqTun != null && !reqTun.isEmpty()) || routeMode == ROUTE_REVERSE_LAN) {
                    connectToHost(reqIp, reqPort, reqTun, reqHost, reqSid == null ? "" : reqSid, routeMode);
                } else if (latest != null) {
                    connectToHost(latest.ipsCsv, latest.port, latest.tunnelUrl, latest.host, latest.sessionId, ROUTE_AUTO);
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

    private void sendCropCmdInternal(boolean enabled, float x, float y, float w, float h, String label) {
        WsClient c = wsClient;
        sRemoteCrop = enabled;
        if (c == null || !c.isConnected() || !sHandshakeOk) {
            broadcastUiRefresh();
            return;
        }
        new Thread(() -> {
            try {
                JSONObject obj = new JSONObject();
                obj.put("type", "remote_cmd");
                obj.put("cmd", "crop");
                obj.put("enabled", enabled);
                obj.put("x", x);
                obj.put("y", y);
                obj.put("w", w);
                obj.put("h", h);
                obj.put("label", label == null ? "" : label);
                c.sendText(obj.toString());
                broadcastUiRefresh();
            } catch (Exception ignored) {
            }
        }, "KeyWake-CropCmd").start();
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
            String ipsCsv, int port, String tunnelUrl, String hostName, String sessionId, int routeMode) {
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
                                mainHandler.post(ScreenCastService.this::syncPrivacyOverlayState);
                            } else if ("pong".equals(type)) {
                                long sentTs = obj.optLong("ts", 0L);
                                lastPongAt = System.currentTimeMillis();
                                if (sentTs > 0) lastRttMs = Math.max(1L, lastPongAt - sentTs);
                                lastRxFps = obj.optLong("rx_fps", 0L);
                                lastViewers = obj.optInt("viewers", 0);
                                refreshLiveStatusLine();
                                mainHandler.post(ScreenCastService.this::syncPrivacyOverlayState);
                            } else if ("ack".equals(type)) {
                                long seq = obj.optLong("seq", 0L);
                                if (seq > ackedFrameSeq) ackedFrameSeq = seq;
                                lastPongAt = System.currentTimeMillis();
                            } else if ("req_keyframe".equals(type)) {
                                requestSyncFrame();
                            } else if ("display_state".equals(type)) {
                                sRemoteSharp = obj.optBoolean("sharp", sRemoteSharp);
                                sRemoteScale = obj.optInt("scale", sRemoteScale);
                                sRemoteCrop = obj.optBoolean("crop", sRemoteCrop);
                                broadcastUiRefresh();
                            } else if ("usb_video_list".equals(type)) {
                                String dir = obj.optString("dir", "");
                                JSONArray arr = obj.optJSONArray("videos");
                                JSONArray safeArr = arr != null ? arr : new JSONArray();
                                UsbVideoListener l = sUsbVideoListener;
                                if (l != null) {
                                    mainHandler.post(() -> l.onVideoList(dir, safeArr));
                                }
                            } else if ("usb_video_state".equals(type)) {
                                sLastVideoState = obj;
                                UsbVideoListener l = sUsbVideoListener;
                                if (l != null) {
                                    mainHandler.post(() -> l.onVideoState(obj));
                                }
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
                boolean usedReverseLan = false;

                // 阶 1：绕开 VPN (tun0) 直走物理 Wi-Fi (wlan0)，并发竞速全部候选内网 IP
                javax.net.SocketFactory lanSf = NetworkHelper.getLanSocketFactory(this);
                if (routeMode != ROUTE_TUNNEL && routeMode != ROUTE_REVERSE_LAN && !ipList.isEmpty()) {
                    updateState("正在绕过 VPN 直连 " + targetHost + " (" + targetIpsCsv + ")...", "", targetPort, targetHost, "");
                    if (ipList.size() == 1) {
                        try {
                            WsClient lanClient = new WsClient(ipList.get(0), targetPort, path, false, lanSf, wsListener);
                            lanClient.connect(1500);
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
                                    c.connect(1500);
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
                            if (!winLatch.await(1600L, TimeUnit.MILLISECONDS)) {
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

                // 阶 2：反向出站内网直连（Windows 主动出站连平板，100% 穿透 Windows 公用网络入站防火墙，跑满 2K/3K 60FPS！）
                if (client == null && routeMode != ROUTE_TUNNEL) {
                    List<String> padIps = NetworkHelper.getLocalWifiIpv4List(this);
                    if (!padIps.isEmpty()) {
                        updateState("正在穿透防火墙（反向内网直连 " + targetHost + "）...", "", targetPort, targetHost, "");
                        ServerSocket revSrv = null;
                        try {
                            revSrv = new ServerSocket(0);
                            int padPort = revSrv.getLocalPort();
                            final String sidForRev = targetSessionId;
                            final List<String> pcIpsForRev = ipList;
                            new Thread(() -> pushReverseDialSignal(this, pcIpsForRev, sidForRev, "cast", padIps, padPort),
                                    "KeyWake-RevSignalPush").start();
                            client = WsClient.acceptReverse(revSrv, id.sessionToken(), 4200, wsListener);
                            usedReverseLan = true;
                        } catch (Exception revErr) {
                            Log.w("KeyWake", "Reverse LAN cast failed: " + revErr.getMessage());
                        } finally {
                            try { if (revSrv != null) revSrv.close(); } catch (Exception ignored) {}
                        }
                    }
                }

                // 阶 3：真物理跨网段/5G 隔离时，降级走跨网公网反代 (WSS 443)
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
                sViaReverseLan = usedReverseLan;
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
                // 握手完成瞬间同步控制台隐私遮罩态：若平板还停在 KeyWake 主控页，立即遮挡为 WAITING FOR SIGNAL（0 秒露控！）
                if (sMainUiVisible && !sStageMode) {
                    try { client.sendText("{\"type\":\"remote_cmd\",\"cmd\":\"standby\",\"active\":true}"); } catch (Exception ignored) {}
                }
                requestSyncFrame();
                refreshLiveStatusLine();
                String routeName = usedTunnel ? "跨网反代" : (usedReverseLan ? "反向内网穿透" : ("内网直连 " + targetIp));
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
        String route = sViaTunnel ? "[跨网反代]" : (sViaReverseLan ? "[反向内网穿透]" : ("[内网直连 " + targetIp + "]"));
        String modeTag = sStageMode ? " · 演讲副屏" : (sRemoteCrop ? " · 区域裁剪" : "");
        String viewerTip = lastViewers > 0 ? ("电脑实收 " + lastRxFps + " FPS") : "等待电脑窗口";
        String rttTip = lastRttMs > 0 ? (" · " + lastRttMs + "ms") : "";
        String line = "● " + route + modeTag + " → " + targetHost + " (" + sEncW + "×" + sEncH + ") · " + viewerTip + rttTip;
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
            if (stageVirtualDisplay != null) {
                try { stageVirtualDisplay.setSurface(null); } catch (Exception ignored) {}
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

            int encW;
            int encH;
            if (sStageMode) {
                // 独立演讲副屏模式：始终输出标准 16:9 满血高清画幅，绝不因分屏或平板比例缩水！
                encW = align16(maxEdge);
                encH = align16(Math.round(maxEdge * 9f / 16f));
            } else {
                float scale = Math.min(1f, (float) maxEdge / Math.max(rawW, rawH));
                encW = align16(Math.round(rawW * scale));
                encH = align16(Math.round(rawH * scale));
            }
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

                if (sStageMode) {
                    // 关键：副屏 DPI 按标准桌面 1x 比例配置（1920x1080 -> 160dpi, 2560x1440 -> 213dpi），
                    // 让 HTML 幻灯片在副屏 WebView 中始终拿到标准桌面 1920x1080 CSS 视口，彻底杜绝放大裁边！
                    int stageDpi = encW >= 2400 ? 213 : 160;
                    if (stageVirtualDisplay == null && displayManager != null) {
                        stageVirtualDisplay = displayManager.createVirtualDisplay(
                                "KeyWakeStage", encW, encH, stageDpi,
                                inputSurface,
                                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION);
                    } else if (stageVirtualDisplay != null) {
                        stageVirtualDisplay.resize(encW, encH, stageDpi);
                        stageVirtualDisplay.setSurface(inputSurface);
                    }
                    final Display stageDisp = stageVirtualDisplay != null ? stageVirtualDisplay.getDisplay() : null;
                    final StageDisplayListener cb = sStageListener;
                    if (cb != null && stageDisp != null) {
                        final int fw = encW, fh = encH;
                        mainHandler.post(() -> cb.onStageDisplayChanged(stageDisp, fw, fh));
                    }
                } else {
                    if (stageVirtualDisplay != null) {
                        try { stageVirtualDisplay.release(); } catch (Exception ignored) {}
                        stageVirtualDisplay = null;
                    }
                    if (virtualDisplay == null) {
                        virtualDisplay = mediaProjection.createVirtualDisplay(
                                "KeyWakeCast", encW, encH, dpi,
                                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                                inputSurface, null, null);
                    } else {
                        virtualDisplay.resize(encW, encH, dpi);
                        virtualDisplay.setSurface(inputSurface);
                    }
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
            // 使用 ConstrainedBaseline（兼容回退 Baseline）：H.264 规范强制 0 重排帧，
            // 彻底消除 Windows Chrome/Edge (MediaFoundation/D3D11) 对 High Profile 强行缓存 4~8 帧 (+150ms) 的固有延迟！
            if (Build.VERSION.SDK_INT >= 27) {
                fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline);
            } else {
                fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
            }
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
        sStageMode = false;
        sRemoteCrop = false;
        sManualPrivacyMask = false;
        sStageListener = null;
        mainHandler.post(this::removePrivacyOverlay);
        if (sInstance == this) sInstance = null;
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
            try { if (stageVirtualDisplay != null) stageVirtualDisplay.release(); } catch (Exception ignored) {}
            stageVirtualDisplay = null;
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
                .setContentTitle("KeyWake v1.0 · 穿透防火墙 2K 全屏投屏")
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
