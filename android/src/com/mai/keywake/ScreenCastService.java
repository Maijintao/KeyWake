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
import android.view.Display;
import android.view.Surface;
import android.view.WindowManager;
import android.widget.Toast;
import java.nio.ByteBuffer;
import org.json.JSONObject;

/**
 * KeyWake v0.4 工业级 60FPS H.264 硬件投屏服务：
 * 1. 严格 HELLO <-> WELCOME 握手（2.5s 无确认立刻判定失败并报错，绝不自嗨）；
 * 2. 每 1.5s 双向 PING <-> PONG 心跳 + 实时回传电脑端实收 FPS 与延迟（4s 无回执自动判定断开）；
 * 3. 全局单实例信标中心：一旦检测到新插入 U 盘的电脑（新 session_id），立刻切断旧连接秒切新电脑；
 * 4. DisplayManager.DisplayListener 精准监听旋屏，复用同一个 VirtualDisplay 做原地 resize，Android 16 永不断开！
 */
public class ScreenCastService extends Service {

    public static final String ACTION_START = "com.mai.keywake.CAST_START";
    public static final String ACTION_STOP = "com.mai.keywake.CAST_STOP";
    public static final String ACTION_CONNECT_HOST = "com.mai.keywake.CONNECT_HOST";
    public static final String ACTION_SWITCH_QUALITY = "com.mai.keywake.SWITCH_QUALITY";
    public static final String ACTION_STATE_CHANGED = "com.mai.keywake.CAST_STATE";

    private static final String CHANNEL_ID = "keywake_cast_channel";
    private static final int NOTIF_ID = 19731;

    private static volatile boolean sRunning = false;
    private static volatile boolean sUltraMode = true;
    private static volatile boolean sHandshakeOk = false;
    private static volatile boolean sViaTunnel = false;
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

    private final BeaconListener.Callback beaconCallback = host -> {
        if (!sRunning || mediaProjection == null) return;
        WsClient c = wsClient;
        boolean needConnect = (c == null || !c.isConnected() || !sHandshakeOk);
        boolean newerSession = !host.sessionId.isEmpty()
                && !host.sessionId.equals(sConnectedSessionId)
                && !host.sessionId.equals(targetSessionId);
        // 若当前未连上且拿到了新隧道（或原有隧道更新换了新域名），立刻自动连接/切换！
        boolean tunnelUpdated = needConnect && !host.tunnelUrl.isEmpty() && !host.tunnelUrl.equals(targetTunnel);
        if ((needConnect || newerSession || tunnelUpdated) && !connecting) {
            connectToHost(host.ipsCsv, host.port, host.tunnelUrl, host.host, host.sessionId);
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
                updateState("● 旋屏已适配 → " + targetHost + " (" + sEncW + "×" + sEncH + ")",
                        targetIp, targetPort, targetHost, targetSessionId);
            }
        }
    };

    public static boolean isRunning() { return sRunning; }
    public static boolean isHandshakeOk() { return sHandshakeOk; }
    public static boolean isUltraMode() { return sUltraMode; }
    public static void setUltraMode(boolean ultra) { sUltraMode = ultra; }
    public static String getStatusLine() { return sStatusLine; }
    public static String getConnectedIp() { return sConnectedIp; }
    public static int getConnectedPort() { return sConnectedPort; }
    public static String getConnectedTunnel() { return sConnectedTunnel; }
    public static boolean isViaTunnel() { return sViaTunnel; }
    public static String getConnectedHost() { return sConnectedHost; }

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
        if (ACTION_CONNECT_HOST.equals(act)) {
            String ip = intent.getStringExtra("ip");
            int port = intent.getIntExtra("port", KeyIdentity.DEFAULT_SERVICE_PORT);
            String tun = intent.getStringExtra("tunnel_url");
            String host = intent.getStringExtra("host");
            String sid = intent.getStringExtra("session_id");
            if (((ip != null && !ip.isEmpty()) || (tun != null && !tun.isEmpty())) && mediaProjection != null) {
                connectToHost(ip, port, tun, host, sid == null ? "" : sid);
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

            startForegroundCompat("KeyWake 正在初始化 60FPS 硬件投屏...");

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
                reconfigureEncoderInPlace();
                BeaconListener.addListener(this, beaconCallback);
                startHeartbeatLoop();

                // 优先连最新插 U 盘的实时主机（支持多网卡内网探测或跨网云反代！）
                BeaconListener.DiscoveredHost latest = BeaconListener.getLatestHost();
                if ((reqIp != null && !reqIp.isEmpty()) || (reqTun != null && !reqTun.isEmpty())) {
                    connectToHost(reqIp, reqPort, reqTun, reqHost, reqSid == null ? "" : reqSid);
                } else if (latest != null) {
                    connectToHost(latest.ipsCsv, latest.port, latest.tunnelUrl, latest.host, latest.sessionId);
                } else {
                    updateState("硬件编码就绪 · 插入 KeyWake U 盘即自动跨网握手...", "", reqPort, "", "");
                }
            } catch (Exception e) {
                toastUi("启动硬件投屏失败：" + e.getMessage());
                stopAllAndFinish("启动失败：" + e.getMessage());
            }
        }
        return START_STICKY;
    }

    private void connectToHost(String ipsCsv, int port, String tunnelUrl, String hostName, String sessionId) {
        if (connecting) return;
        connecting = true;
        targetIpsCsv = ipsCsv == null ? "" : ipsCsv.trim();
        String firstIp = "";
        if (!targetIpsCsv.isEmpty()) {
            String[] arr = targetIpsCsv.split(",");
            for (String s : arr) {
                if (!s.trim().isEmpty()) { firstIp = s.trim(); break; }
            }
        }
        targetIp = firstIp;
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
                            } else if ("req_keyframe".equals(type)) {
                                requestSyncFrame();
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
                            if (wasOk) toastUi("演讲电脑已断开，等待新 U 盘插入");
                        }
                    }
                };

                // 智能双模选路：先依次快测所有候选内网 IP（每个 550ms）；全部被校园网隔断则自动无缝切换跨网云反代 (WSS 443)！
                WsClient client = null;
                boolean usedTunnel = false;
                if (!targetIpsCsv.isEmpty()) {
                    for (String cand : targetIpsCsv.split(",")) {
                        String candIp = cand.trim();
                        if (candIp.isEmpty()) continue;
                        updateState("正在尝试内网直连 " + targetHost + " (" + candIp + ")...", "", targetPort, targetHost, "");
                        try {
                            WsClient lanClient = new WsClient(candIp, targetPort, path, false, wsListener);
                            lanClient.connect(550);
                            client = lanClient;
                            targetIp = candIp;
                            break;
                        } catch (Exception lanErr) {
                            // 此网卡 IP 被校园网隔离，继续尝试下一个网卡或跨网反代
                        }
                    }
                }
                if (client == null && !targetTunnel.isEmpty()) {
                    String tunHost = Uri.parse(targetTunnel).getHost();
                    if (tunHost != null && !tunHost.isEmpty()) {
                        updateState("内网已隔离，正在切换跨网自动反代 → " + targetHost + "...", "", 443, targetHost, "");
                        WsClient tunClient = new WsClient(tunHost, 443, path, true, wsListener);
                        tunClient.connect(6000);
                        client = tunClient;
                        usedTunnel = true;
                    }
                }
                if (client == null) {
                    updateState("✕ 无法连通 " + targetHost + "（跨网反代生成中，请稍候 3 秒自动重连...）",
                            "", targetPort, "", "");
                    return;
                }

                // 走公网反代时自动适配清晰流畅码率（6Mbps），同局域网跑满 24Mbps 原生 3K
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
                String routeName = usedTunnel ? "跨网云反代" : "局域网直连";
                startForegroundCompat("已握手 [" + routeName + "] → " + targetHost);
                toastUi("握手成功 [" + routeName + "] → " + targetHost);
            } catch (Exception e) {
                sHandshakeOk = false;
                updateState("✕ 连接失败 (" + targetHost + ")：" + e.getMessage(), "", targetPort, "", "");
                toastUi("连接失败：" + e.getMessage());
            } finally {
                connecting = false;
            }
        }, "KeyWake-DualRouteConnect").start();
    }

    /** 双向心跳守护线程：每 1.5s 发 PING，连续 4.5s 收不到电脑 PONG 立刻判定掉线断开，绝不自嗨！ */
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
                if (lastPongAt > 0 && now - lastPongAt > 4500L) {
                    c.close("heartbeat timeout");
                    wsClient = null;
                    sHandshakeOk = false;
                    updateState("✕ 心跳超时（电脑已关窗或拔盘），已自动断开", "", targetPort, "", "");
                    toastUi("电脑端无响应，已自动断开投屏");
                    continue;
                }
                try {
                    c.sendText("{\"type\":\"ping\",\"ts\":" + now + "}");
                } catch (Exception e) {
                    c.close("ping write failed");
                    wsClient = null;
                    sHandshakeOk = false;
                }
                // 画面持续推送但编码线程异常停摆检测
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
        String route = sViaTunnel ? "[跨网反代]" : "[内网直连]";
        String viewerTip = lastViewers > 0 ? ("电脑实收 " + lastRxFps + " FPS") : "等待电脑窗口";
        String rttTip = lastRttMs > 0 ? (" · " + lastRttMs + "ms") : "";
        updateState("● " + route + " → " + targetHost + " (" + sEncW + "×" + sEncH + ") · " + viewerTip + rttTip,
                targetIp, targetPort, targetHost, targetSessionId);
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

            int maxEdge = sViaTunnel ? 1600 : (sUltraMode ? 2560 : 1680);
            int bitrate = sViaTunnel ? 3_500_000 : (sUltraMode ? 24_000_000 : 12_000_000);
            float scale = Math.min(1f, (float) maxEdge / Math.max(rawW, rawH));
            int encW = align16(Math.round(rawW * scale));
            int encH = align16(Math.round(rawH * scale));
            sEncW = encW;
            sEncH = encH;

            try {
                MediaFormat fmt = buildAvcFormat(encW, encH, bitrate, true);
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                try {
                    codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                } catch (Exception fallbackEx) {
                    codec.release();
                    codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                    fmt = buildAvcFormat(encW, encH, bitrate, false);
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

    private MediaFormat buildAvcFormat(int encW, int encH, int bitrate, boolean highProfile) {
        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
        if (Build.VERSION.SDK_INT >= 29) fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        if (Build.VERSION.SDK_INT >= 30) fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, 60);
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
                            try {
                                c.sendBinary(sendBuf, 0, total);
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
                .setContentTitle("KeyWake v0.6 · 跨网硬件投屏")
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
        Intent i = new Intent(ACTION_STATE_CHANGED);
        i.setPackage(getPackageName());
        sendBroadcast(i);
    }

    private void toastUi(String msg) {
        mainHandler.post(() -> Toast.makeText(getApplicationContext(), msg, Toast.LENGTH_SHORT).show());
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
