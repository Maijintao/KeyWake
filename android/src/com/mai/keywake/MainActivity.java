package com.mai.keywake;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;

/**
 * KeyWake v0.7 主页：
 * 1. 前置连通握手预检：点连接先确认能真实握手电脑（并发测全部内网 IP，绝不误进反代），验证成功再弹系统录屏框，
 *    彻底杜绝选“单个应用”时还没连上就切进 App 的盲区；
 * 2. 讲台大屏全遥控面板：全屏、铺满比例、GPU 超清锐化、三档画质、刷新画面全部直接在 Pad 一键遥控，绝不用跑回讲台！
 */
public class MainActivity extends Activity {

    private static final int REQ_MEDIA_PROJ = 9101;
    private static final int REQ_PICK_FILE = 9102;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView keyIdText, statusText, inlineBanner;
    private Button mainCastBtn, sendFileBtn, qualityBtn;
    private Button remoteFsBtn, remoteScaleBtn, remoteSharpBtn, remoteSyncBtn;
    private LinearLayout remotePanel, hostListContainer;
    private long lastSeenBannerSeq = 0L;
    private final Runnable hideBannerTask = () -> {
        if (inlineBanner != null) inlineBanner.setVisibility(View.GONE);
    };

    private volatile boolean probing = false;
    private String pendingIp = "";
    private int pendingPort = KeyIdentity.DEFAULT_SERVICE_PORT;
    private String pendingTunnel = "";
    private String pendingHost = "";
    private String pendingSessionId = "";
    private int pendingRouteMode = ScreenCastService.ROUTE_AUTO;

    private final BeaconListener.Callback hostCallback = host -> ui.post(() -> {
        renderHostList();
        refreshUI();
    });

    private final BroadcastReceiver castStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshUI();
        }
    };

    private final Runnable refreshTicker = new Runnable() {
        @Override
        public void run() {
            renderHostList();
            refreshUI();
            ui.postDelayed(this, 1500L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF0E0F12);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(24);
        root.setPadding(pad, dp(42), pad, dp(36));
        scroll.addView(root);

        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(topBar);

        View redDot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(0xFFF21E18);
        redDot.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(11), dp(11));
        dotLp.rightMargin = dp(10);
        topBar.addView(redDot, dotLp);

        TextView title = new TextView(this);
        title.setText("KEYWAKE  v1.0");
        title.setTextColor(0xFFF2F2F5);
        title.setTextSize(22f);
        title.setLetterSpacing(0.14f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        topBar.addView(title);

        TextView sub = new TextView(this);
        sub.setText("穿透 Win 公用防火墙 · 默认 2K 无黑边自动全屏 · 绕 VPN 直连");
        sub.setTextColor(0xFF8E909A);
        sub.setTextSize(12.5f);
        sub.setPadding(0, dp(6), 0, dp(16));
        root.addView(sub);

        // 原生页面内嵌 Nothing 胶囊提示条（彻底取代会被 ColorOS 投屏渲染成纯黑块的系统 Toast）
        inlineBanner = new TextView(this);
        inlineBanner.setTextColor(Color.WHITE);
        inlineBanner.setTextSize(13f);
        inlineBanner.setPadding(dp(16), dp(11), dp(16), dp(11));
        inlineBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams banLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        banLp.bottomMargin = dp(14);
        root.addView(inlineBanner, banLp);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(20), dp(22), dp(20), dp(22));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xFF18191E);
        cardBg.setCornerRadius(dp(22));
        cardBg.setStroke(dp(1), 0x1AFFFFFF);
        card.setBackground(cardBg);
        root.addView(card);

        TextView tag = new TextView(this);
        tag.setText("USB KEY IDENTITY · PRE-VERIFIED HANDSHAKE");
        tag.setTextColor(0xFF8E909A);
        tag.setTextSize(11f);
        tag.setLetterSpacing(0.12f);
        card.addView(tag);

        keyIdText = new TextView(this);
        keyIdText.setTextColor(0xFFF2F2F5);
        keyIdText.setTextSize(26f);
        keyIdText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        keyIdText.setPadding(0, dp(6), 0, dp(8));
        card.addView(keyIdText);

        statusText = new TextView(this);
        statusText.setTextColor(0xFFF21E18);
        statusText.setTextSize(13.5f);
        card.addView(statusText);

        mainCastBtn = makePillBtn("● 一键握手投屏", true, v -> {
            if (ScreenCastService.isRunning()) {
                Intent stop = new Intent(this, ScreenCastService.class);
                stop.setAction(ScreenCastService.ACTION_STOP);
                startService(stop);
            } else {
                BeaconListener.DiscoveredHost latest = BeaconListener.getLatestHost();
                if (latest != null) {
                    preVerifyThenRequestCast(latest.ipsCsv, latest.port, latest.tunnelUrl, latest.host, latest.sessionId);
                } else {
                    showInlineBanner("未发现 U 盘电脑，请先插入 U 盘启动电脑端或点「应急输 IP」", true);
                }
            }
        });
        LinearLayout.LayoutParams bigLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bigLp.topMargin = dp(16);
        card.addView(mainCastBtn, bigLp);

        // ---- 讲台大屏远程遥控面板（全屏 / 比例 / 锐化 / 刷帧，不用跑回讲台！） ----
        remotePanel = new LinearLayout(this);
        remotePanel.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams rpLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rpLp.topMargin = dp(14);
        card.addView(remotePanel, rpLp);

        TextView remoteLabel = new TextView(this);
        remoteLabel.setText("讲台大屏远程遥控（在平板上直接控制电脑屏幕）");
        remoteLabel.setTextColor(0xFF8E909A);
        remoteLabel.setTextSize(11.5f);
        remoteLabel.setPadding(dp(2), 0, 0, dp(8));
        remotePanel.addView(remoteLabel);

        LinearLayout remoteRow = new LinearLayout(this);
        remoteRow.setOrientation(LinearLayout.HORIZONTAL);
        remotePanel.addView(remoteRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        remoteFsBtn = makePillBtn("⛶ 电脑全屏", false, v -> sendRemoteCmd("fullscreen", "已发送：切换电脑全屏"));
        remoteScaleBtn = makePillBtn("比例：完整满屏", false, v -> sendRemoteCmd("scale", "已切换电脑大屏铺满比例"));
        remoteSharpBtn = makePillBtn("✦ 锐化：关", false, v -> sendRemoteCmd("sharp", "已切换电脑超清锐化"));
        remoteSyncBtn = makePillBtn("↻ 刷帧", false, v -> sendRemoteCmd("sync", "已刷新画面关键帧"));
        remoteRow.addView(remoteFsBtn, weightLp(0, 4));
        remoteRow.addView(remoteScaleBtn, weightLp(4, 4));
        remoteRow.addView(remoteSharpBtn, weightLp(4, 4));
        remoteRow.addView(remoteSyncBtn, weightLp(4, 0));

        // ---- 常用工具栏（甩文件 / 三档画质 / 应急输 IP / 钥匙） ----
        LinearLayout subRow = new LinearLayout(this);
        subRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(10);
        card.addView(subRow, rowLp);

        sendFileBtn = makePillBtn("⬆ 甩文件打开", false, v -> openFilePickerForUpload());
        subRow.addView(sendFileBtn, weightLp(0, 4));
        qualityBtn = makePillBtn("画质：2K 丝滑", false, v -> {
            int next = (ScreenCastService.getQualityTier() + 1) % 3;
            ScreenCastService.setQualityTier(next);
            if (ScreenCastService.isRunning()) {
                Intent sw = new Intent(this, ScreenCastService.class);
                sw.setAction(ScreenCastService.ACTION_SWITCH_QUALITY);
                startService(sw);
            }
            refreshUI();
            String tip = next == ScreenCastService.QUALITY_3K ? "原生 3K (18Mbps · 60FPS)"
                    : (next == ScreenCastService.QUALITY_2K ? "2K 丝滑 (12Mbps · 60FPS)" : "极速 1.6K (8Mbps · 60FPS)");
            showInlineBanner("已切至 " + tip, false);
        });
        subRow.addView(qualityBtn, weightLp(4, 4));
        subRow.addView(makePillBtn("应急输 IP", false, v -> showManualIpDialog()), weightLp(4, 4));
        subRow.addView(makePillBtn("重配钥匙", false, v -> showEditKeyDialog()), weightLp(4, 0));

        TextView listHeader = new TextView(this);
        listHeader.setText("当前在线的 U 盘演讲电脑（点击先验握手，确认畅通再投屏）");
        listHeader.setTextColor(0xFF8E909A);
        listHeader.setTextSize(12.5f);
        listHeader.setPadding(dp(4), dp(24), 0, dp(10));
        root.addView(listHeader);

        hostListContainer = new LinearLayout(this);
        hostListContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(hostListContainer);

        setContentView(scroll);
        refreshUI();
        renderHostList();
    }

    @Override
    protected void onResume() {
        super.onResume();
        IntentFilter f = new IntentFilter(ScreenCastService.ACTION_STATE_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(castStateReceiver, f, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(castStateReceiver, f);
        }
        BeaconListener.addListener(this, hostCallback);
        ui.removeCallbacks(refreshTicker);
        ui.postDelayed(refreshTicker, 1500L);
        renderHostList();
        refreshUI();
    }

    @Override
    protected void onPause() {
        super.onPause();
        try { unregisterReceiver(castStateReceiver); } catch (Exception ignored) {}
        BeaconListener.removeListener(hostCallback);
        ui.removeCallbacks(refreshTicker);
    }

    private void showInlineBanner(String msg, boolean isError) {
        if (inlineBanner == null || msg == null || msg.isEmpty()) return;
        inlineBanner.setText((isError ? "✕ " : "● ") + msg);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(isError ? 0xFF3B181A : 0xFF173326);
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), isError ? 0x88F21E18 : 0x8839D98A);
        inlineBanner.setBackground(bg);
        inlineBanner.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideBannerTask);
        ui.postDelayed(hideBannerTask, 3200L);
    }

    private void sendRemoteCmd(String cmd, String tip) {
        if (!ScreenCastService.isRunning() || !ScreenCastService.isHandshakeOk()) {
            showInlineBanner("请先连接讲台电脑后再使用大屏遥控", true);
            return;
        }
        Intent i = new Intent(this, ScreenCastService.class);
        i.setAction(ScreenCastService.ACTION_REMOTE_CMD);
        i.putExtra("cmd", cmd);
        startService(i);
        showInlineBanner(tip, false);
    }

    /**
     * 核心防盲区设计：先真实并发探测内网直连/跨网反代并拿到电脑 200 OK 握手确认，
     * 100% 确认连通后再弹出系统录屏框！若连不上直接报错，绝不会在单应用投屏时莫名跳进 App！
     */
    private void preVerifyThenRequestCast(String ipsCsv, int port, String tunnelUrl, String hostName, String sessionId) {
        if (probing) return;
        probing = true;
        statusText.setTextColor(0xFFFFB020);
        statusText.setText("● 正在预检握手（优先并发直连内网，确认连通后再投屏）...");
        mainCastBtn.setText("正在验证连接...");

        new Thread(() -> {
            ScreenCastService.RouteProbeResult pr =
                    ScreenCastService.probeBestRoute(this, ipsCsv, port, tunnelUrl, sessionId);
            ui.post(() -> {
                probing = false;
                if (!pr.ok) {
                    statusText.setTextColor(0xFFF21E18);
                    statusText.setText("✕ 预检握手失败：" + pr.error);
                    refreshUI();
                    showInlineBanner("无法连通电脑：" + pr.error, true);
                    return;
                }
                String resolvedHost = !pr.host.isEmpty() ? pr.host : hostName;
                String resolvedSid = !pr.sessionId.isEmpty() ? pr.sessionId : sessionId;
                String routeTip = pr.viaTunnel
                        ? ("跨网反代 · " + pr.rttMs + "ms")
                        : (pr.viaReverseLan
                                ? ("反向内网穿透(免改防火墙) · " + pr.rttMs + "ms")
                                : ("内网直连 " + pr.bestIp + " · " + pr.rttMs + "ms"));
                statusText.setTextColor(0xFF39D98A);
                statusText.setText("● 握手已确认 [" + routeTip + "]，请在弹窗中选择投屏内容");
                showInlineBanner("已连通 " + resolvedHost + " [" + routeTip + "]，确认即可开投", false);

                pendingIp = pr.viaTunnel ? "" : pr.bestIp;
                pendingPort = pr.port;
                pendingTunnel = pr.tunnelUrl;
                pendingHost = resolvedHost;
                pendingSessionId = resolvedSid;
                pendingRouteMode = pr.routeMode;

                MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
                if (mpm != null) {
                    startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJ);
                }
            });
        }, "KeyWake-PreVerify").start();
    }

    private void switchCastTarget(String ipsCsv, int port, String tunnelUrl, String hostName, String sessionId) {
        Intent i = new Intent(this, ScreenCastService.class);
        i.setAction(ScreenCastService.ACTION_CONNECT_HOST);
        i.putExtra("ip", ipsCsv);
        i.putExtra("port", port);
        i.putExtra("tunnel_url", tunnelUrl);
        i.putExtra("host", hostName);
        i.putExtra("session_id", sessionId);
        startService(i);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_MEDIA_PROJ) {
            if (resultCode == RESULT_OK && data != null) {
                Intent svc = new Intent(this, ScreenCastService.class);
                svc.setAction(ScreenCastService.ACTION_START);
                svc.putExtra("result_code", resultCode);
                svc.putExtra("result_data", data);
                svc.putExtra("ip", pendingIp);
                svc.putExtra("port", pendingPort);
                svc.putExtra("tunnel_url", pendingTunnel);
                svc.putExtra("host", pendingHost);
                svc.putExtra("session_id", pendingSessionId);
                svc.putExtra("route_mode", pendingRouteMode);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                else startService(svc);
                refreshUI();
            } else {
                refreshUI();
                showInlineBanner("已取消屏幕投射授权", true);
            }
        } else if (requestCode == REQ_PICK_FILE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            uploadUriToComputer(data.getData());
        }
    }

    private void openFilePickerForUpload() {
        if (resolveUploadBaseUrl().isEmpty()) {
            showInlineBanner("当前没有在线的 U 盘演讲电脑", true);
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_PICK_FILE);
    }

    private String resolveUploadBaseUrl() {
        if (ScreenCastService.isHandshakeOk()) {
            if (ScreenCastService.isViaTunnel() && !ScreenCastService.getConnectedTunnel().isEmpty()) {
                return ScreenCastService.getConnectedTunnel();
            }
            if (!ScreenCastService.getConnectedIp().isEmpty()) {
                return "http://" + ScreenCastService.getConnectedIp() + ":" + ScreenCastService.getConnectedPort();
            }
        }
        BeaconListener.DiscoveredHost latest = BeaconListener.getLatestHost();
        if (latest != null) {
            if (!latest.ip.isEmpty()) return "http://" + latest.ip + ":" + latest.port;
            if (!latest.tunnelUrl.isEmpty()) return latest.tunnelUrl;
        }
        return "";
    }

    private void uploadUriToComputer(Uri uri) {
        String baseUrl = resolveUploadBaseUrl();
        if (baseUrl.isEmpty()) return;
        String fileName = queryDisplayName(uri);
        showInlineBanner("正在推送 " + fileName + " 到讲台电脑...", false);

        new Thread(() -> {
            try {
                KeyIdentity id = KeyIdentity.load(this);
                String targetUrl = baseUrl + "/api/fs/upload?open=1&filename="
                        + Uri.encode(fileName) + "&token=" + Uri.encode(id.sessionToken());
                HttpURLConnection conn = targetUrl.startsWith("https://")
                        ? (HttpURLConnection) new URL(targetUrl).openConnection()
                        : NetworkHelper.openLanHttp(this, targetUrl);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setChunkedStreamingMode(65536);
                conn.setRequestProperty("Content-Type", "application/octet-stream");
                conn.setRequestProperty("X-KeyWake-Token", id.sessionToken());

                try (InputStream is = getContentResolver().openInputStream(uri);
                     OutputStream os = conn.getOutputStream()) {
                    byte[] buf = new byte[65536];
                    int n;
                    while (is != null && (n = is.read(buf)) > 0) os.write(buf, 0, n);
                    os.flush();
                }
                int code = conn.getResponseCode();
                conn.disconnect();
                ui.post(() -> showInlineBanner(
                        code == 200 ? ("已传到电脑桌面并自动打开：" + fileName) : ("传输失败 HTTP " + code),
                        code != 200));
            } catch (Exception e) {
                ui.post(() -> showInlineBanner("文件发送失败：" + e.getMessage(), true));
            }
        }).start();
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    String n = c.getString(idx);
                    if (n != null && !n.isEmpty()) return n;
                }
            }
        } catch (Exception ignored) {
        }
        return "keywake_share.bin";
    }

    private void refreshUI() {
        long bseq = ScreenCastService.getBannerSeq();
        if (bseq > lastSeenBannerSeq) {
            lastSeenBannerSeq = bseq;
            showInlineBanner(ScreenCastService.getBannerMsg(), ScreenCastService.isBannerError());
        }
        KeyIdentity id = KeyIdentity.load(this);
        keyIdText.setText(id.isValid() ? id.keyId : "未绑定钥匙");

        boolean live = ScreenCastService.isRunning() && ScreenCastService.isHandshakeOk();
        if (qualityBtn != null) {
            qualityBtn.setText("画质：" + ScreenCastService.qualityLabel());
            int tier = ScreenCastService.getQualityTier();
            setPillColor(qualityBtn, tier == ScreenCastService.QUALITY_3K ? 0xFF332022 : 0xFF282A32);
        }
        if (remoteScaleBtn != null) {
            remoteScaleBtn.setText("比例：" + ScreenCastService.scaleLabel());
            setPillColor(remoteScaleBtn, live ? 0xFF282A32 : 0xFF1E2028);
        }
        if (remoteSharpBtn != null) {
            boolean sh = ScreenCastService.isRemoteSharp();
            remoteSharpBtn.setText(sh ? "✦ 锐化：开" : "✦ 锐化：关");
            setPillColor(remoteSharpBtn, (live && sh) ? 0xFFF21E18 : (live ? 0xFF282A32 : 0xFF1E2028));
        }
        if (remoteFsBtn != null) {
            setPillColor(remoteFsBtn, live ? 0xFF3A1D20 : 0xFF1E2028);
        }
        if (remoteSyncBtn != null) {
            setPillColor(remoteSyncBtn, live ? 0xFF282A32 : 0xFF1E2028);
        }
        if (remotePanel != null) {
            remotePanel.setAlpha(live ? 1.0f : 0.45f);
        }

        if (probing) return;

        if (ScreenCastService.isRunning()) {
            statusText.setText(ScreenCastService.getStatusLine());
            statusText.setTextColor(live ? 0xFF39D98A : 0xFFF21E18);
            mainCastBtn.setText("■ 结束本次演讲投屏");
            setPillColor(mainCastBtn, 0xFF2C2E38);
        } else {
            BeaconListener.DiscoveredHost latest = BeaconListener.getLatestHost();
            if (latest != null) {
                statusText.setTextColor(0xFF39D98A);
                statusText.setText("● 已就绪（最新 U 盘电脑）：" + latest.host + " (" + latest.ipsCsv + ")");
                mainCastBtn.setText("● 一键握手并投屏到 " + latest.host);
            } else {
                statusText.setTextColor(0xFFF21E18);
                statusText.setText("● 待命中 · 插入 KeyWake U 盘启动电脑端后自动出现");
                mainCastBtn.setText("● 等待 U 盘电脑上线...");
            }
            setPillColor(mainCastBtn, 0xFFF21E18);
        }
    }

    private void renderHostList() {
        hostListContainer.removeAllViews();
        List<BeaconListener.DiscoveredHost> list = BeaconListener.getLiveHosts();
        if (list.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无在线演讲电脑。\n将 KeyWake U 盘插入任意 Win / Mac 双击启动，此处立刻出现；演讲结束关窗拔盘，自动清零。");
            empty.setTextColor(0xFF6B6D78);
            empty.setTextSize(13f);
            empty.setPadding(dp(16), dp(20), dp(16), dp(20));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF15161B);
            bg.setCornerRadius(dp(16));
            bg.setStroke(dp(1), 0x12FFFFFF);
            empty.setBackground(bg);
            hostListContainer.addView(empty);
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            BeaconListener.DiscoveredHost h = list.get(i);
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(18), dp(16), dp(18), dp(16));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF1D1E25);
            bg.setCornerRadius(dp(18));
            bg.setStroke(dp(1), i == 0 ? 0x5539D98A : 0x22FFFFFF);
            item.setBackground(bg);

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(this);
            String badge = (i == 0 ? "最新 " : "") + h.os.toUpperCase();
            name.setText("● " + h.host + "  [" + badge + "]");
            name.setTextColor(0xFFF2F2F5);
            name.setTextSize(15.5f);
            name.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            info.addView(name);

            TextView meta = new TextView(this);
            String tunTag = !h.tunnelUrl.isEmpty() ? " · ✦ 跨网备用就绪" : " · 局域网";
            meta.setText(h.ipsCsv + ":" + h.port + tunTag);
            meta.setTextColor(0xFF8E909A);
            meta.setTextSize(11.5f);
            meta.setPadding(0, dp(3), 0, 0);
            info.addView(meta);

            item.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            Button go = makePillBtn("握手投屏", true, v -> {
                if (ScreenCastService.isRunning()) {
                    switchCastTarget(h.ipsCsv, h.port, h.tunnelUrl, h.host, h.sessionId);
                } else {
                    preVerifyThenRequestCast(h.ipsCsv, h.port, h.tunnelUrl, h.host, h.sessionId);
                }
            });
            item.addView(go);

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(10);
            hostListContainer.addView(item, lp);
        }
    }

    private void showManualIpDialog() {
        EditText input = new EditText(this);
        input.setHint("输入电脑 IP，如：10.151.12.123");
        input.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("应急直连演讲电脑 IP")
                .setView(input)
                .setPositiveButton("握手投屏", (d, w) -> {
                    String raw = input.getText().toString().trim();
                    if (raw.isEmpty()) return;
                    String ip = raw;
                    int port = KeyIdentity.load(this).port;
                    if (raw.contains(":")) {
                        String[] parts = raw.split(":");
                        ip = parts[0].trim();
                        try { port = Integer.parseInt(parts[1].trim()); } catch (Exception ignored) {}
                    }
                    if (ScreenCastService.isRunning()) switchCastTarget(ip, port, "", ip, "MANUAL-" + ip);
                    else preVerifyThenRequestCast(ip, port, "", ip, "MANUAL-" + ip);
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void showEditKeyDialog() {
        KeyIdentity cur = KeyIdentity.load(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(4));

        EditText idInput = new EditText(this);
        idInput.setHint("Key ID");
        idInput.setText(cur.keyId);
        box.addView(idInput);

        EditText secInput = new EditText(this);
        secInput.setHint("Secret");
        secInput.setText(cur.secret);
        box.addView(secInput);

        new AlertDialog.Builder(this)
                .setTitle("配对 U 盘身份钥匙")
                .setView(box)
                .setPositiveButton("保存", (d, w) -> {
                    KeyIdentity.save(this, idInput.getText().toString(), secInput.getText().toString(), cur.port);
                    refreshUI();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void setPillColor(Button b, int color) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color);
        bg.setCornerRadius(dp(99));
        b.setBackground(bg);
    }

    private Button makePillBtn(String text, boolean red, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12.5f);
        b.setTextColor(Color.WHITE);
        setPillColor(b, red ? 0xFFF21E18 : 0xFF282A32);
        b.setPadding(dp(10), dp(11), dp(10), dp(11));
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout.LayoutParams weightLp(int l, int r) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(l);
        lp.rightMargin = dp(r);
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
