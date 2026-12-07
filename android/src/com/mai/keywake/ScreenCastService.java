package com.mai.keywake;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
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
import android.view.Surface;
import android.view.WindowManager;
import java.nio.ByteBuffer;

/**
 * KeyWake v0.2 骁龙硬件 H.264 60fps 零拷贝屏幕投射后台服务：
 * - MediaProjection -> VirtualDisplay -> Surface -> MediaCodec (video/avc)
 * - 实时监听屏幕旋转并自动平滑重建分辨率，横竖屏无缝切换
 * - 响应电脑大屏的 req_keyframe 指令，新窗口 0.05 秒瞬时出画面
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
    private static volatile boolean sUltraMode = true; // true=原生 3K 超清(24Mbps High), false=极速 1.6K(12Mbps)
    private static volatile String sStatusLine = "未启动投屏";
    private static volatile String sConnectedIp = "";
    private static volatile int sConnectedPort = KeyIdentity.DEFAULT_SERVICE_PORT;
    private static volatile String sConnectedHost = "";
    private static volatile int sEncW = 0, sEncH = 0;

    private MediaProjection mediaProjection;
    private VirtualDisplay virtualDisplay;
    private MediaCodec codec;
    private Surface inputSurface;
    private WsClient wsClient;
    private Thread encodeThread;
    private volatile boolean encoding;
    private int lastOrientation = Configuration.ORIENTATION_UNDEFINED;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private String targetIp = "";
    private int targetPort = KeyIdentity.DEFAULT_SERVICE_PORT;
    private String targetHost = "";
    private byte[] lastConfigPacket = null;

    public static boolean isRunning() { return sRunning; }
    public static boolean isUltraMode() { return sUltraMode; }
    public static void setUltraMode(boolean ultra) { sUltraMode = ultra; }
    public static String getStatusLine() { return sStatusLine; }
    public static String getConnectedIp() { return sConnectedIp; }
    public static int getConnectedPort() { return sConnectedPort; }
    public static String getConnectedHost() { return sConnectedHost; }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) return START_NOT_STICKY;
        String act = intent.getAction();
        if (ACTION_STOP.equals(act)) {
            stopAllAndFinish();
            return START_NOT_STICKY;
        }
        if (ACTION_SWITCH_QUALITY.equals(act)) {
            if (sRunning && mediaProjection != null) {
                stopEncoderPipeline();
                startEncoderPipeline();
                if (!targetIp.isEmpty()) {
                    updateState("● 正在 60FPS " + (sUltraMode ? "原生 3K 超清" : "极速 1.6K")
                            + " → " + targetHost + " (" + sEncW + "×" + sEncH + ")",
                            targetIp, targetPort, targetHost);
                }
            }
            return START_STICKY;
        }
        if (ACTION_CONNECT_HOST.equals(act)) {
            String ip = intent.getStringExtra("ip");
            int port = intent.getIntExtra("port", KeyIdentity.DEFAULT_SERVICE_PORT);
            String host = intent.getStringExtra("host");
            if (ip != null && !ip.isEmpty() && mediaProjection != null) {
                connectToHost(ip, port, host);
            }
            return START_STICKY;
        }
        if (ACTION_START.equals(act)) {
            int resultCode = intent.getIntExtra("result_code", 0);
            Intent resultData = intent.getParcelableExtra("result_data");
            targetIp = intent.getStringExtra("ip");
            targetPort = intent.getIntExtra("port", KeyIdentity.DEFAULT_SERVICE_PORT);
            targetHost = intent.getStringExtra("host");
            if (targetIp == null) targetIp = "";
            if (targetHost == null) targetHost = targetIp;

            // Android 14/15/16 必须先启动 mediaProjection 前台服务，再获取 MediaProjection！
            startForegroundCompat("KeyWake 60FPS 硬件投屏待命中...");

            try {
                MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                mediaProjection = mpm.getMediaProjection(resultCode, resultData);
                if (mediaProjection == null) {
                    updateState("录屏授权失败", "", targetPort, "");
                    stopSelf();
                    return START_NOT_STICKY;
                }
                mediaProjection.registerCallback(new MediaProjection.Callback() {
                    @Override
                    public void onStop() {
                        stopAllAndFinish();
                    }
                }, mainHandler);

                sRunning = true;
                lastOrientation = getResources().getConfiguration().orientation;
                startEncoderPipeline();
                if (!targetIp.isEmpty()) {
                    connectToHost(targetIp, targetPort, targetHost);
                } else {
                    updateState("硬件编码就绪 · 等待电脑插入 KeyWake U 盘...", "", targetPort, "");
                }
            } catch (Exception e) {
                updateState("启动失败：" + e.getMessage(), "", targetPort, "");
                stopAllAndFinish();
            }
        }
        return START_STICKY;
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        if (!sRunning || mediaProjection == null) return;
        if (newConfig.orientation != lastOrientation) {
            lastOrientation = newConfig.orientation;
            // 横竖屏切换后延迟 220ms 重建 VirtualDisplay 与编码器，无缝同步电脑大屏比例
            mainHandler.postDelayed(() -> {
                if (!sRunning || mediaProjection == null) return;
                stopEncoderPipeline();
                startEncoderPipeline();
            }, 220L);
        }
    }

    private void connectToHost(String ip, int port, String hostName) {
        targetIp = ip;
        targetPort = port;
        targetHost = (hostName == null || hostName.isEmpty()) ? ip : hostName;
        new Thread(() -> {
            if (wsClient != null) {
                wsClient.close("switch host");
                wsClient = null;
            }
            KeyIdentity id = KeyIdentity.load(this);
            String path = "/ws/ingest?token=" + Uri.encode(id.sessionToken());
            updateState("正在高速直连 " + targetHost + " (" + targetIp + ")...", targetIp, targetPort, targetHost);
            WsClient client = new WsClient(targetIp, targetPort, path, new WsClient.Listener() {
                @Override
                public void onTextMessage(String text) {
                    if (text != null && text.contains("req_keyframe")) {
                        requestSyncFrame();
                    }
                }

                @Override
                public void onClosed(String reason) {
                    if (sRunning) {
                        updateState("电脑已断开 · 继续待命监听 U 盘...", "", targetPort, "");
                    }
                }
            });
            try {
                client.connect();
                wsClient = client;
                updateState("● 正在 60FPS 硬件投屏 → " + targetHost + " (" + sEncW + "×" + sEncH + ")",
                        targetIp, targetPort, targetHost);
                startForegroundCompat("正在 60FPS 投屏 → " + targetHost);
                // 立即补发配置帧与强制关键帧，电脑大屏 0.05 秒出图
                byte[] cfg = lastConfigPacket;
                if (cfg != null) {
                    try { client.sendBinary(cfg, 0, cfg.length); } catch (Exception ignored) {}
                }
                requestSyncFrame();
            } catch (Exception e) {
                updateState("连接 " + targetIp + ":" + targetPort + " 失败：" + e.getMessage(), "", targetPort, "");
            }
        }, "KeyWake-ConnectHost").start();
    }

    private void startEncoderPipeline() {
        WindowManager wm = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        DisplayMetrics dm = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(dm);
        int rawW = dm.widthPixels;
        int rawH = dm.heightPixels;
        int dpi = dm.densityDpi;

        // 原生 3K 超清档保留 1:1 原生分辨率（OPPO Pad Mini 2520x1680，零缩放糊边！），极速档 1680px
        int maxEdge = sUltraMode ? 2560 : 1680;
        int bitrate = sUltraMode ? 24_000_000 : 12_000_000;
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
                // 极少数机型不支持 High Profile 5.1 时自动优雅降级标准配置
                codec.release();
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
                fmt = buildAvcFormat(encW, encH, bitrate, false);
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }
            inputSurface = codec.createInputSurface();
            codec.start();

            virtualDisplay = mediaProjection.createVirtualDisplay(
                    "KeyWakeCast", encW, encH, dpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    inputSurface, null, null);

            encoding = true;
            encodeThread = new Thread(() -> encodeLoop(encW, encH), "KeyWake-H264Encoder");
            encodeThread.start();
        } catch (Exception e) {
            updateState("硬件编码初始化失败：" + e.getMessage(), "", targetPort, "");
        }
    }

    private MediaFormat buildAvcFormat(int encW, int encH, int bitrate, boolean highProfile) {
        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encW, encH);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 60);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
        if (Build.VERSION.SDK_INT >= 29) {
            // 强制零 B 帧：消灭 33~50ms 编码重排延迟，画面滑动极致跟手！
            fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, 60);
        fmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 1_000_000L);
        if (highProfile) {
            // High Profile 开启 CABAC 与 8x8 DCT，文字/PPT 公式边缘锐利度大幅提升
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
                        if (c != null && c.isConnected()) {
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
                        if (c != null && c.isConnected()) {
                            try {
                                c.sendBinary(sendBuf, 0, total);
                            } catch (Exception e) {
                                c.close("send error");
                            }
                        }
                    }
                }
            } finally {
                try {
                    codec.releaseOutputBuffer(outIdx, false);
                } catch (Exception ignored) {
                }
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

    private void stopEncoderPipeline() {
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

    private void stopAllAndFinish() {
        sRunning = false;
        stopEncoderPipeline();
        if (wsClient != null) {
            wsClient.close("stopped");
            wsClient = null;
        }
        try { if (mediaProjection != null) mediaProjection.stop(); } catch (Exception ignored) {}
        mediaProjection = null;
        updateState("投屏已停止", "", targetPort, "");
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
                .setContentTitle("KeyWake · 60FPS 硬件投屏")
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

    private void updateState(String line, String ip, int port, String host) {
        sStatusLine = line;
        sConnectedIp = ip == null ? "" : ip;
        sConnectedPort = port;
        sConnectedHost = host == null ? "" : host;
        Intent i = new Intent(ACTION_STATE_CHANGED);
        i.setPackage(getPackageName());
        sendBroadcast(i);
    }

    private static int align16(int v) {
        return Math.max(256, (v / 16) * 16);
    }

    @Override
    public void onDestroy() {
        stopAllAndFinish();
        super.onDestroy();
    }
}
