package com.mai.keywake;

import android.app.Activity;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * KeyWake v0.7 主页：
 * 1. 前置连通握手预检：点连接先确认能真实握手电脑（并发测全部内网 IP，绝不误进反代），验证成功再弹系统录屏框，
 *    彻底杜绝选“单个应用”时还没连上就切进 App 的盲区；
 * 2. 讲台大屏全遥控面板：全屏、铺满比例、GPU 超清锐化、三档画质、刷新画面全部直接在 Pad 一键遥控，绝不用跑回讲台！
 */
public class MainActivity extends Activity {

    private static final int REQ_MEDIA_PROJ = 9101;
    private static final int REQ_PICK_FILE = 9102;
    private static final int REQ_IMPORT_KEY = 9103;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView keyIdText, statusText, inlineBanner;
    private Button mainCastBtn, openAppBtn, presenterBtn, overlayBtn, unbindBtn, sendFileBtn, qualityBtn;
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
        if (getWindow() != null) {
            getWindow().setStatusBarColor(0xFF000000);
            getWindow().setNavigationBarColor(0xFF000000);
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xFF000000);
        scroll.setFillViewport(true);

        // 平板横屏居中容器（限制最大宽 680dp，保持剧场级留白与精致比例）
        LinearLayout outerCenter = new LinearLayout(this);
        outerCenter.setOrientation(LinearLayout.VERTICAL);
        outerCenter.setGravity(Gravity.CENTER_HORIZONTAL);
        outerCenter.setPadding(dp(24), dp(36), dp(24), dp(36));
        scroll.addView(outerCenter, new ScrollView.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        int screenW = getResources().getDisplayMetrics().widthPixels;
        int contentW = Math.min(screenW - dp(48), dp(680));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        outerCenter.addView(root, new LinearLayout.LayoutParams(contentW, LinearLayout.LayoutParams.WRAP_CONTENT));

        // 顶部极简标题栏（纯黑白，无红点）
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(2), 0, dp(2), dp(20));
        root.addView(topBar);

        TextView title = new TextView(this);
        title.setText("KEYWAKE");
        title.setTextColor(0xFFFAFAFA);
        title.setTextSize(20f);
        title.setLetterSpacing(0.28f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        topBar.addView(title, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView verTag = new TextView(this);
        verTag.setText("v1.1 · PRESENTER");
        verTag.setTextColor(0xFF71717A);
        verTag.setTextSize(11f);
        verTag.setLetterSpacing(0.14f);
        verTag.setTypeface(Typeface.MONOSPACE);
        topBar.addView(verTag);

        // 原生页面内嵌极简提示条（黑底细边，杜绝系统 Toast 投屏黑块）
        inlineBanner = new TextView(this);
        inlineBanner.setTextColor(0xFFFAFAFA);
        inlineBanner.setTextSize(12.5f);
        inlineBanner.setPadding(dp(14), dp(10), dp(14), dp(10));
        inlineBanner.setVisibility(View.GONE);
        LinearLayout.LayoutParams banLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        banLp.bottomMargin = dp(14);
        root.addView(inlineBanner, banLp);

        // 主控制台卡片（极致克制黑底 + 1px 细灰边）
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(24), dp(24), dp(24), dp(22));
        card.setBackground(makeSurface(0xFF0C0C0F, 0xFF222227, 16));
        root.addView(card);

        LinearLayout keyHeadRow = new LinearLayout(this);
        keyHeadRow.setOrientation(LinearLayout.HORIZONTAL);
        keyHeadRow.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(keyHeadRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView tag = new TextView(this);
        tag.setText("KEY IDENTITY");
        tag.setTextColor(0xFF71717A);
        tag.setTextSize(10.5f);
        tag.setLetterSpacing(0.18f);
        tag.setTypeface(Typeface.MONOSPACE);
        keyHeadRow.addView(tag, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        overlayBtn = new Button(this);
        overlayBtn.setText("遮屏条 · 关");
        overlayBtn.setAllCaps(false);
        overlayBtn.setTextSize(11f);
        overlayBtn.setTextColor(0xFFA1A1AA);
        overlayBtn.setBackground(makeSurface(0xFF141418, 0xFF27272E, 8));
        overlayBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        overlayBtn.setMinHeight(0);
        overlayBtn.setMinimumHeight(0);
        overlayBtn.setMinWidth(0);
        overlayBtn.setMinimumWidth(0);
        overlayBtn.setOnClickListener(v -> showOverlayPermissionDialog(false));
        LinearLayout.LayoutParams ovLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ovLp.rightMargin = dp(8);
        keyHeadRow.addView(overlayBtn, ovLp);

        unbindBtn = new Button(this);
        unbindBtn.setText("删除配对");
        unbindBtn.setAllCaps(false);
        unbindBtn.setTextSize(11f);
        unbindBtn.setTextColor(0xFFA1A1AA);
        unbindBtn.setBackground(makeSurface(0xFF141418, 0xFF27272E, 8));
        unbindBtn.setPadding(dp(10), dp(5), dp(10), dp(5));
        unbindBtn.setMinHeight(0);
        unbindBtn.setMinimumHeight(0);
        unbindBtn.setMinWidth(0);
        unbindBtn.setMinimumWidth(0);
        unbindBtn.setOnClickListener(v -> showUnbindConfirmDialog());
        keyHeadRow.addView(unbindBtn);

        keyIdText = new TextView(this);
        keyIdText.setTextColor(0xFFFAFAFA);
        keyIdText.setTextSize(28f);
        keyIdText.setLetterSpacing(0.08f);
        keyIdText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        keyIdText.setPadding(0, dp(6), 0, dp(8));
        card.addView(keyIdText);

        statusText = new TextView(this);
        statusText.setTextColor(0xFFA1A1AA);
        statusText.setTextSize(13f);
        statusText.setLineSpacing(dp(3), 1f);
        card.addView(statusText);

        // 核心三操作行：全屏投屏/结束投屏（纯白黑字） + 打开应用（自绘黑底白字选择器） + 演讲者模式（黑底白边）
        LinearLayout heroRow = new LinearLayout(this);
        heroRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams heroLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        heroLp.topMargin = dp(20);
        card.addView(heroRow, heroLp);

        mainCastBtn = makeHeroBtn("开始投屏", true, v -> {
            if (ScreenCastService.isRunning()) {
                Intent stop = new Intent(this, ScreenCastService.class);
                stop.setAction(ScreenCastService.ACTION_STOP_AND_SHUTDOWN);
                startService(stop);
            } else {
                BeaconListener.DiscoveredHost latest = BeaconListener.getLatestHost();
                if (latest != null) {
                    preVerifyThenRequestCast(latest.ipsCsv, latest.port, latest.tunnelUrl, latest.host, latest.sessionId);
                } else {
                    showInlineBanner("未发现 U 盘电脑，请插入 U 盘启动或点「直连 IP」", true);
                }
            }
        });
        heroRow.addView(mainCastBtn, weightLp(0, 4));

        openAppBtn = makeHeroBtn("打开应用", false, v -> showAppLauncherDialog());
        heroRow.addView(openAppBtn, weightLp(4, 4));

        presenterBtn = makeHeroBtn("演讲者模式", false, v -> {
            startActivity(new Intent(this, PresenterActivity.class));
        });
        heroRow.addView(presenterBtn, weightLp(4, 0));

        // 极细分割线
        View divider = new View(this);
        divider.setBackgroundColor(0xFF1D1D22);
        LinearLayout.LayoutParams divLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(1));
        divLp.topMargin = dp(20);
        divLp.bottomMargin = dp(16);
        card.addView(divider, divLp);

        // ---- 讲台大屏远程遥控 ----
        remotePanel = new LinearLayout(this);
        remotePanel.setOrientation(LinearLayout.VERTICAL);
        card.addView(remotePanel, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView remoteLabel = new TextView(this);
        remoteLabel.setText("STAGE DISPLAY CONTROL");
        remoteLabel.setTextColor(0xFF71717A);
        remoteLabel.setTextSize(10.5f);
        remoteLabel.setLetterSpacing(0.16f);
        remoteLabel.setTypeface(Typeface.MONOSPACE);
        remoteLabel.setPadding(dp(2), 0, 0, dp(10));
        remotePanel.addView(remoteLabel);

        LinearLayout remoteRow = new LinearLayout(this);
        remoteRow.setOrientation(LinearLayout.HORIZONTAL);
        remotePanel.addView(remoteRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        remoteFsBtn = makeGridBtn("电脑全屏", v -> sendRemoteCmd("fullscreen", "已发送：切换电脑全屏"));
        remoteScaleBtn = makeGridBtn("比例 · 铺满", v -> sendRemoteCmd("scale", "已切换大屏显示比例"));
        remoteSharpBtn = makeGridBtn("锐化 · 关", v -> sendRemoteCmd("sharp", "已切换超清锐化"));
        remoteSyncBtn = makeGridBtn("刷新画面", v -> sendRemoteCmd("sync", "已请求刷新关键帧"));
        remoteRow.addView(remoteFsBtn, weightLp(0, 4));
        remoteRow.addView(remoteScaleBtn, weightLp(4, 4));
        remoteRow.addView(remoteSharpBtn, weightLp(4, 4));
        remoteRow.addView(remoteSyncBtn, weightLp(4, 0));

        // ---- 常用工具行 ----
        LinearLayout subRow = new LinearLayout(this);
        subRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(8);
        card.addView(subRow, rowLp);

        subRow.addView(makeGridBtn("U 盘视频", v -> UsbVideoDialog.show(this)), weightLp(0, 4));
        sendFileBtn = makeGridBtn("甩文件", v -> openFilePickerForUpload());
        subRow.addView(sendFileBtn, weightLp(4, 4));
        qualityBtn = makeGridBtn("画质 · 2K", v -> {
            int next = (ScreenCastService.getQualityTier() + 1) % 3;
            ScreenCastService.setQualityTier(next);
            if (ScreenCastService.isRunning()) {
                Intent sw = new Intent(this, ScreenCastService.class);
                sw.setAction(ScreenCastService.ACTION_SWITCH_QUALITY);
                startService(sw);
            }
            refreshUI();
            String tip = next == ScreenCastService.QUALITY_3K ? "已切至原生 3K (18Mbps · 60FPS)"
                    : (next == ScreenCastService.QUALITY_2K ? "已切至 2K 丝滑 (12Mbps · 60FPS)" : "已切至极速 1.6K (8Mbps · 60FPS)");
            showInlineBanner(tip, false);
        });
        subRow.addView(qualityBtn, weightLp(4, 4));
        subRow.addView(makeGridBtn("直连 IP", v -> showManualIpDialog()), weightLp(4, 4));
        subRow.addView(makeGridBtn("新建连接", v -> showNewPairCodeDialog()), weightLp(4, 0));

        TextView listHeader = new TextView(this);
        listHeader.setText("ONLINE STAGE COMPUTERS");
        listHeader.setTextColor(0xFF71717A);
        listHeader.setTextSize(10.5f);
        listHeader.setLetterSpacing(0.16f);
        listHeader.setTypeface(Typeface.MONOSPACE);
        listHeader.setPadding(dp(4), dp(26), 0, dp(10));
        root.addView(listHeader);

        hostListContainer = new LinearLayout(this);
        hostListContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(hostListContainer);

        setContentView(scroll);
        handlePairIntentIfPresent(getIntent());
        refreshUI();
        renderHostList();
        maybePromptOverlayOnFirstLaunch();
    }

    private void maybePromptOverlayOnFirstLaunch() {
        if (Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(this)) return;
        SharedPreferences sp = getSharedPreferences("keywake_prefs", MODE_PRIVATE);
        if (sp.getBoolean("overlay_prompted_once", false)) return;
        sp.edit().putBoolean("overlay_prompted_once", true).apply();
        ui.postDelayed(() -> {
            if (!isFinishing() && !android.provider.Settings.canDrawOverlays(this)) {
                showOverlayPermissionDialog(true);
            }
        }, 400L);
    }

    /** 自绘剧场风「边缘隐形遮屏条」悬浮窗权限引导浮层 */
    private void showOverlayPermissionDialog(boolean isFirstLaunch) {
        boolean granted = Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView kicker = new TextView(this);
        kicker.setText("EDGE PRIVACY HANDLE");
        kicker.setTextColor(0xFF71717A);
        kicker.setTextSize(10.5f);
        kicker.setLetterSpacing(0.2f);
        kicker.setTypeface(Typeface.MONOSPACE);
        box.addView(kicker);

        TextView title = new TextView(this);
        title.setText(granted ? "边缘隐形遮屏条已就绪" : "开启切窗一键遮屏");
        title.setTextColor(0xFFFAFAFA);
        title.setTextSize(19f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setPadding(0, dp(6), 0, dp(8));
        box.addView(title);

        TextView desc = new TextView(this);
        desc.setText(granted
                ? "切入第三方应用投屏时，屏幕最右边缘会出现一条 3.5dp 极细半透明微线（可上下拖动）。\n上划切多任务前点一下它，大屏 0ms 切入隐私黑屏并展开恢复按钮；切回主控页或结束投屏自动隐藏。"
                : "授权「显示在其他应用上层」后，切去第三方应用演示时屏幕最右边缘会出现一条几乎隐形的极细微线。\n准备上划切多任务前轻点一下，大屏 0ms 先进入隐私黑屏，1 帧不露多任务界面。");
        desc.setTextColor(0xFF8E8E93);
        desc.setTextSize(12.5f);
        desc.setLineSpacing(dp(4), 1f);
        box.addView(desc);

        Dialog dlg = createCustomDarkDialog(box);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rLp.topMargin = dp(20);
        box.addView(btnRow, rLp);

        btnRow.addView(makeHeroBtn(isFirstLaunch ? "暂不开启" : "关闭", false, v -> dlg.dismiss()), weightLp(0, 5));
        btnRow.addView(makeHeroBtn(granted ? "管理权限" : "前往开启", true, v -> {
            dlg.dismiss();
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                showInlineBanner("无法打开悬浮窗设置，请前往系统设置授予权限", true);
            }
        }), weightLp(5, 0));

        dlg.show();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handlePairIntentIfPresent(intent);
    }

    private void handlePairIntentIfPresent(Intent intent) {
        if (intent == null) return;
        Uri data = intent.getData();
        if (data == null || !"keywake".equalsIgnoreCase(data.getScheme()) || !"pair".equalsIgnoreCase(data.getHost())) {
            return;
        }
        applyPairUri(data);
        intent.setData(null);
    }

    private boolean applyPairUri(Uri data) {
        if (data == null) return false;
        String id = data.getQueryParameter("id");
        String sec = data.getQueryParameter("sec");
        String portStr = data.getQueryParameter("port");
        String ips = data.getQueryParameter("ips");
        String host = data.getQueryParameter("host");
        String tun = data.getQueryParameter("tun");
        int port = KeyIdentity.DEFAULT_SERVICE_PORT;
        if (portStr != null) {
            try { port = Integer.parseInt(portStr.trim()); } catch (Exception ignored) {}
        }
        if (id == null || id.trim().isEmpty() || sec == null || sec.trim().length() < 32) {
            showInlineBanner("配对链接格式无效，请重新扫码", true);
            return false;
        }
        if (ScreenCastService.isRunning()) {
            Intent stop = new Intent(this, ScreenCastService.class);
            stop.setAction(ScreenCastService.ACTION_STOP);
            startService(stop);
        }
        KeyIdentity.save(this, id.trim(), sec.trim(), port);
        BeaconListener.resetForNewKey(this);
        BeaconListener.injectPairedHost(id.trim(), host, ips, port, tun);
        renderHostList();
        refreshUI();
        showInlineBanner("已绑定新 U 盘钥匙：" + id.trim() + "（已就绪，可直接投屏）", false);
        return true;
    }

    @Override
    protected void onResume() {
        super.onResume();
        ScreenCastService.setMainUiVisible(true);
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

    @Override
    protected void onStop() {
        super.onStop();
        // 离开 KeyWake 主控页（返回桌面 / 打开其他 App / 进入演讲者模式）时，自动解除电脑大屏遮罩！
        ScreenCastService.setMainUiVisible(false);
    }

    private void showInlineBanner(String msg, boolean isError) {
        if (inlineBanner == null || msg == null || msg.isEmpty()) return;
        inlineBanner.setText(msg);
        inlineBanner.setTextColor(isError ? 0xFFFCA5A5 : 0xFFFAFAFA);
        inlineBanner.setBackground(makeSurface(0xFF111115, isError ? 0xFFE52521 : 0xFF3F3F46, 10));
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
     * 100% 确认连通后再请求默认全屏授权，整场答辩只需确认一次。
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
                statusText.setText("● 握手已确认 [" + routeTip + "]，确认即可全屏投屏");
                showInlineBanner("已连通 " + resolvedHost + " [" + routeTip + "]，确认即可全屏开投", false);

                pendingIp = pr.viaTunnel ? "" : pr.bestIp;
                pendingPort = pr.port;
                pendingTunnel = pr.tunnelUrl;
                pendingHost = resolvedHost;
                pendingSessionId = resolvedSid;
                pendingRouteMode = pr.routeMode;

                launchDefaultDisplayProjection();
            });
        }, "KeyWake-PreVerify").start();
    }

    /** Android 14+ 直接锁定默认全屏授权，跳过「单个应用/整个屏幕」系统下拉选择 */
    private void launchDefaultDisplayProjection() {
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm == null) return;
        Intent captureIntent;
        if (Build.VERSION.SDK_INT >= 34) {
            captureIntent = mpm.createScreenCaptureIntent(
                    MediaProjectionConfig.createConfigForDefaultDisplay());
        } else {
            captureIntent = mpm.createScreenCaptureIntent();
        }
        startActivityForResult(captureIntent, REQ_MEDIA_PROJ);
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
        } else if (requestCode == REQ_IMPORT_KEY && resultCode == RESULT_OK && data != null && data.getData() != null) {
            importKeyJsonFromUri(data.getData());
        }
    }

    private void importKeyJsonFromUri(Uri uri) {
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            if (is == null) return;
            java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            String raw = baos.toString("UTF-8");
            KeyIdentity imported = KeyIdentity.importFromJson(this, raw);
            if (imported == null) {
                showInlineBanner("所选文件不是有效的 KeyWake key.json", true);
                return;
            }
            if (ScreenCastService.isRunning()) {
                Intent stop = new Intent(this, ScreenCastService.class);
                stop.setAction(ScreenCastService.ACTION_STOP);
                startService(stop);
            }
            BeaconListener.resetForNewKey(this);
            renderHostList();
            refreshUI();
            showInlineBanner("已导入并重新绑定 U 盘钥匙：" + imported.keyId, false);
        } catch (Exception e) {
            showInlineBanner("导入 key.json 失败：" + e.getMessage(), true);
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
        if (unbindBtn != null) {
            unbindBtn.setVisibility(id.isValid() ? View.VISIBLE : View.GONE);
        }
        if (overlayBtn != null) {
            boolean ovOn = Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(this);
            overlayBtn.setText(ovOn ? "遮屏条 · 开" : "遮屏条 · 关");
            overlayBtn.setTextColor(ovOn ? 0xFF09090B : 0xFFA1A1AA);
            overlayBtn.setBackground(makeSurface(
                    ovOn ? 0xFFFAFAFA : 0xFF141418,
                    ovOn ? 0xFFFAFAFA : 0xFF27272E,
                    8));
        }

        boolean live = ScreenCastService.isRunning() && ScreenCastService.isHandshakeOk();
        if (qualityBtn != null) {
            qualityBtn.setText("画质 · " + ScreenCastService.qualityLabel());
            int tier = ScreenCastService.getQualityTier();
            styleGridBtn(qualityBtn, tier == ScreenCastService.QUALITY_3K);
        }
        if (remoteScaleBtn != null) {
            remoteScaleBtn.setText("比例 · " + ScreenCastService.scaleLabel());
            styleGridBtn(remoteScaleBtn, false);
        }
        if (remoteSharpBtn != null) {
            boolean sh = ScreenCastService.isRemoteSharp();
            remoteSharpBtn.setText(sh ? "锐化 · 开" : "锐化 · 关");
            styleGridBtn(remoteSharpBtn, live && sh);
        }
        if (remoteFsBtn != null) {
            styleGridBtn(remoteFsBtn, false);
        }
        if (remoteSyncBtn != null) {
            styleGridBtn(remoteSyncBtn, false);
        }
        if (openAppBtn != null) {
            openAppBtn.setText("打开应用");
            styleHeroBtn(openAppBtn, false, live);
        }
        if (presenterBtn != null) {
            presenterBtn.setText(live ? "进入演讲者模式" : "演讲者模式");
            styleHeroBtn(presenterBtn, false, live);
        }
        if (remotePanel != null) {
            remotePanel.setAlpha(live ? 1.0f : 0.38f);
        }

        if (probing) return;

        if (ScreenCastService.isRunning()) {
            statusText.setText(ScreenCastService.getStatusLine());
            statusText.setTextColor(live ? 0xFFFAFAFA : 0xFFE52521);
            mainCastBtn.setText("结束投屏");
            styleDangerBtn(mainCastBtn);
        } else {
            BeaconListener.DiscoveredHost latest = BeaconListener.getLatestHost();
            if (latest != null) {
                statusText.setTextColor(0xFFD4D4D8);
                statusText.setText("已就绪 · " + latest.host + " (" + latest.ipsCsv + ")");
                mainCastBtn.setText("投屏至 " + latest.host);
                styleHeroBtn(mainCastBtn, true, true);
            } else {
                statusText.setTextColor(0xFF71717A);
                statusText.setText("等待讲台电脑上线 · 插入 U 盘启动后自动发现");
                mainCastBtn.setText("等待电脑上线");
                styleHeroBtn(mainCastBtn, false, false);
            }
        }
    }

    private void renderHostList() {
        hostListContainer.removeAllViews();
        List<BeaconListener.DiscoveredHost> list = BeaconListener.getLiveHosts();
        if (list.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无在线讲台电脑\n将 KeyWake U 盘插入任意 Win / Mac 双击启动，此处自动出现。");
            empty.setTextColor(0xFF52525B);
            empty.setTextSize(12.5f);
            empty.setLineSpacing(dp(4), 1f);
            empty.setPadding(dp(18), dp(20), dp(18), dp(20));
            empty.setBackground(makeSurface(0xFF0A0A0D, 0xFF1C1C21, 14));
            hostListContainer.addView(empty);
            return;
        }
        for (int i = 0; i < list.size(); i++) {
            BeaconListener.DiscoveredHost h = list.get(i);
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(18), dp(15), dp(16), dp(15));
            item.setBackground(makeSurface(0xFF0C0C0F, i == 0 ? 0xFF3F3F46 : 0xFF1F1F25, 14));

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(this);
            String badge = (i == 0 ? "LATEST · " : "") + h.os.toUpperCase();
            name.setText(h.host + "   " + badge);
            name.setTextColor(0xFFFAFAFA);
            name.setTextSize(14.5f);
            name.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            info.addView(name);

            TextView meta = new TextView(this);
            String tunTag = !h.tunnelUrl.isEmpty() ? "  ·  跨网通道就绪" : "  ·  局域网";
            meta.setText(h.ipsCsv + ":" + h.port + tunTag);
            meta.setTextColor(0xFF71717A);
            meta.setTextSize(11.5f);
            meta.setTypeface(Typeface.MONOSPACE);
            meta.setPadding(0, dp(4), 0, 0);
            info.addView(meta);

            item.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            Button go = makeCompactPrimaryBtn("连接", v -> {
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

    /** 构建统一的剧场级黑底白字自绘弹窗，彻底替代丑陋的安卓原生 AlertDialog */
    private Dialog createCustomDarkDialog(LinearLayout body) {
        Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        body.setBackground(makeSurface(0xFF0A0A0D, 0xFF27272E, 16));
        body.setPadding(dp(24), dp(24), dp(24), dp(22));
        dlg.setContentView(body);
        Window win = dlg.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.setDimAmount(0.76f);
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int w = Math.min(screenW - dp(48), dp(420));
            win.setLayout(w, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        return dlg;
    }

    private EditText makeDarkInput(String hint, boolean centerBigNumber) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(0xFF52525B);
        et.setTextColor(0xFFFAFAFA);
        et.setSingleLine(true);
        et.setBackground(makeSurface(0xFF040406, 0xFF34343D, 11));
        if (centerBigNumber) {
            et.setInputType(android.text.InputType.TYPE_CLASS_NUMBER);
            et.setTextSize(26f);
            et.setLetterSpacing(0.28f);
            et.setGravity(Gravity.CENTER);
            et.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
            et.setPadding(dp(14), dp(14), dp(14), dp(14));
        } else {
            et.setTextSize(13.5f);
            et.setTypeface(Typeface.MONOSPACE);
            et.setPadding(dp(14), dp(12), dp(14), dp(12));
        }
        return et;
    }

    private void showManualIpDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView kicker = new TextView(this);
        kicker.setText("DIRECT CONNECT");
        kicker.setTextColor(0xFF71717A);
        kicker.setTextSize(10.5f);
        kicker.setLetterSpacing(0.18f);
        kicker.setTypeface(Typeface.MONOSPACE);
        box.addView(kicker);

        TextView title = new TextView(this);
        title.setText("直连讲台电脑 IP");
        title.setTextColor(0xFFFAFAFA);
        title.setTextSize(18f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setPadding(0, dp(6), 0, dp(14));
        box.addView(title);

        EditText input = makeDarkInput("例如 10.151.22.50", false);
        box.addView(input, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        Dialog dlg = createCustomDarkDialog(box);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rLp.topMargin = dp(18);
        box.addView(btnRow, rLp);

        btnRow.addView(makeHeroBtn("取消", false, v -> dlg.dismiss()), weightLp(0, 5));
        btnRow.addView(makeHeroBtn("连接投屏", true, v -> {
            String raw = input.getText().toString().trim();
            if (raw.isEmpty()) return;
            dlg.dismiss();
            String ip = raw;
            int port = KeyIdentity.load(this).port;
            if (raw.contains(":")) {
                String[] parts = raw.split(":");
                ip = parts[0].trim();
                try { port = Integer.parseInt(parts[1].trim()); } catch (Exception ignored) {}
            }
            if (ScreenCastService.isRunning()) switchCastTarget(ip, port, "", ip, "MANUAL-" + ip);
            else preVerifyThenRequestCast(ip, port, "", ip, "MANUAL-" + ip);
        }), weightLp(5, 0));

        dlg.show();
    }

    /** 自绘剧场风「新建连接」浮层：输入电脑大屏 6 位数字配对码完成永久绑定 */
    private void showNewPairCodeDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView kicker = new TextView(this);
        kicker.setText("NEW CONNECTION");
        kicker.setTextColor(0xFF71717A);
        kicker.setTextSize(10.5f);
        kicker.setLetterSpacing(0.2f);
        kicker.setTypeface(Typeface.MONOSPACE);
        box.addView(kicker);

        TextView title = new TextView(this);
        title.setText("输入 6 位配对码");
        title.setTextColor(0xFFFAFAFA);
        title.setTextSize(20f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setPadding(0, dp(6), 0, dp(6));
        box.addView(title);

        TextView tip = new TextView(this);
        tip.setText("在电脑大屏点击「绑定 / 重新绑定平板」，输入显示的 6 位数字即可绑定附近设备");
        tip.setTextColor(0xFF8E8E93);
        tip.setTextSize(12.5f);
        tip.setLineSpacing(dp(3), 1f);
        tip.setPadding(0, 0, 0, dp(16));
        box.addView(tip);

        EditText codeInput = makeDarkInput("000000", true);
        box.addView(codeInput, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        Dialog dlg = createCustomDarkDialog(box);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rLp.topMargin = dp(18);
        box.addView(btnRow, rLp);

        btnRow.addView(makeHeroBtn("取消", false, v -> dlg.dismiss()), weightLp(0, 5));
        btnRow.addView(makeHeroBtn("立即绑定", true, v -> {
            String code = codeInput.getText().toString().replaceAll("\\D", "");
            if (code.length() != 6) {
                showInlineBanner("请输入完整的 6 位数字配对码", true);
                return;
            }
            dlg.dismiss();
            executePairBy6DigitCode(code);
        }), weightLp(5, 0));

        // 底部弱提示备用方式（导入 key.json / 手动输密钥）
        LinearLayout altRow = new LinearLayout(this);
        altRow.setOrientation(LinearLayout.HORIZONTAL);
        altRow.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams aLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        aLp.topMargin = dp(14);
        box.addView(altRow, aLp);

        TextView importLink = new TextView(this);
        importLink.setText("导入 key.json");
        importLink.setTextColor(0xFF71717A);
        importLink.setTextSize(12f);
        importLink.setPadding(dp(10), dp(4), dp(10), dp(4));
        importLink.setOnClickListener(v -> {
            dlg.dismiss();
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_IMPORT_KEY);
        });
        altRow.addView(importLink);

        TextView sep = new TextView(this);
        sep.setText("·");
        sep.setTextColor(0xFF3F3F46);
        altRow.addView(sep);

        TextView manualLink = new TextView(this);
        manualLink.setText("手动输密钥");
        manualLink.setTextColor(0xFF71717A);
        manualLink.setTextSize(12f);
        manualLink.setPadding(dp(10), dp(4), dp(10), dp(4));
        manualLink.setOnClickListener(v -> {
            dlg.dismiss();
            showEditKeyDialog();
        });
        altRow.addView(manualLink);

        dlg.show();
    }

    /** 自绘剧场风「删除 U 盘配对」确认浮层 */
    private void showUnbindConfirmDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView kicker = new TextView(this);
        kicker.setText("REMOVE PAIRING");
        kicker.setTextColor(0xFF71717A);
        kicker.setTextSize(10.5f);
        kicker.setLetterSpacing(0.2f);
        kicker.setTypeface(Typeface.MONOSPACE);
        box.addView(kicker);

        TextView title = new TextView(this);
        title.setText("删除当前 U 盘配对？");
        title.setTextColor(0xFFFAFAFA);
        title.setTextSize(18.5f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setPadding(0, dp(6), 0, dp(8));
        box.addView(title);

        TextView desc = new TextView(this);
        desc.setText("删除后本机将清空当前钥匙记录并断开在线列表；随时可点「新建连接」输入 6 位配对码重新绑定。");
        desc.setTextColor(0xFF8E8E93);
        desc.setTextSize(12.5f);
        desc.setLineSpacing(dp(4), 1f);
        box.addView(desc);

        Dialog dlg = createCustomDarkDialog(box);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rLp.topMargin = dp(20);
        box.addView(btnRow, rLp);

        btnRow.addView(makeHeroBtn("取消", false, v -> dlg.dismiss()), weightLp(0, 5));
        Button delBtn = makeHeroBtn("确认删除", false, v -> {
            dlg.dismiss();
            if (ScreenCastService.isRunning()) {
                Intent stop = new Intent(this, ScreenCastService.class);
                stop.setAction(ScreenCastService.ACTION_STOP);
                startService(stop);
            }
            KeyIdentity.clear(this);
            BeaconListener.resetForNewKey(this);
            renderHostList();
            refreshUI();
            showInlineBanner("已删除当前 U 盘配对，点「新建连接」输入 6 位配对码可绑定新设备", false);
        });
        styleDangerBtn(delBtn);
        btnRow.addView(delBtn, weightLp(5, 0));

        dlg.show();
    }

    private static final class LaunchableApp {
        final String packageName;
        final String label;
        final Drawable icon;
        final int recentRank;

        LaunchableApp(String packageName, String label, Drawable icon, int recentRank) {
            this.packageName = packageName;
            this.label = label;
            this.icon = icon;
            this.recentRank = recentRank;
        }
    }

    private List<String> loadRecentAppPackages() {
        SharedPreferences sp = getSharedPreferences("keywake_recent_apps", MODE_PRIVATE);
        String raw = sp.getString("pkgs", "");
        List<String> out = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String p : raw.split(",")) {
            String t = p.trim();
            if (!t.isEmpty() && !out.contains(t)) out.add(t);
        }
        return out;
    }

    private void recordRecentAppPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        List<String> list = loadRecentAppPackages();
        list.remove(pkg);
        list.add(0, pkg);
        if (list.size() > 12) list = list.subList(0, 12);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(list.get(i));
        }
        getSharedPreferences("keywake_recent_apps", MODE_PRIVATE)
                .edit().putString("pkgs", sb.toString()).apply();
    }

    /** 自绘剧场风纯黑底白字「打开应用」选择器：零系统弹窗，切入即解除隐私黑屏，切回即自动遮罩 */
    private void showAppLauncherDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        // 顶部标题栏
        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        box.addView(headRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        headRow.addView(titleCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView kicker = new TextView(this);
        kicker.setText("APP LAUNCHER");
        kicker.setTextColor(0xFF71717A);
        kicker.setTextSize(10.5f);
        kicker.setLetterSpacing(0.2f);
        kicker.setTypeface(Typeface.MONOSPACE);
        titleCol.addView(kicker);

        TextView title = new TextView(this);
        title.setText("选择要展示的应用");
        title.setTextColor(0xFFFAFAFA);
        title.setTextSize(19f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setPadding(0, dp(4), 0, 0);
        titleCol.addView(title);

        Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        Button closeBtn = new Button(this);
        closeBtn.setText("关闭");
        closeBtn.setAllCaps(false);
        closeBtn.setTextSize(12f);
        closeBtn.setTextColor(0xFFD4D4D8);
        closeBtn.setBackground(makeSurface(0xFF141418, 0xFF27272E, 9));
        closeBtn.setPadding(dp(14), dp(7), dp(14), dp(7));
        closeBtn.setMinHeight(0);
        closeBtn.setMinimumHeight(0);
        closeBtn.setMinWidth(0);
        closeBtn.setMinimumWidth(0);
        closeBtn.setOnClickListener(v -> dlg.dismiss());
        headRow.addView(closeBtn);

        TextView tip = new TextView(this);
        boolean live = ScreenCastService.isRunning() && ScreenCastService.isHandshakeOk();
        tip.setText(live
                ? "切入应用后大屏自动解除隐私遮罩，滑回 KeyWake 瞬间恢复黑屏"
                : "提示：当前尚未连接电脑，建议先点「投屏至电脑」后再切入展示");
        tip.setTextColor(live ? 0xFF8E8E93 : 0xFFFCA5A5);
        tip.setTextSize(12f);
        tip.setPadding(0, dp(8), 0, dp(14));
        box.addView(tip);

        EditText searchInput = makeDarkInput("搜索应用名称...", false);
        searchInput.setTypeface(Typeface.DEFAULT);
        LinearLayout.LayoutParams searchLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        searchLp.bottomMargin = dp(14);
        box.addView(searchInput, searchLp);

        // 应用网格滚动容器
        int screenW = getResources().getDisplayMetrics().widthPixels;
        int screenH = getResources().getDisplayMetrics().heightPixels;
        int dlgW = Math.min(screenW - dp(40), dp(560));
        int cols = dlgW >= dp(440) ? 4 : 3;
        int listMaxH = Math.min(dp(380), (int) (screenH * 0.54f));

        ScrollView gridScroll = new ScrollView(this);
        gridScroll.setVerticalScrollBarEnabled(false);
        LinearLayout gridHost = new LinearLayout(this);
        gridHost.setOrientation(LinearLayout.VERTICAL);
        gridScroll.addView(gridHost, new ScrollView.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        box.addView(gridScroll, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, listMaxH));

        TextView loadingTv = new TextView(this);
        loadingTv.setText("正在读取已安装应用...");
        loadingTv.setTextColor(0xFF71717A);
        loadingTv.setTextSize(13f);
        loadingTv.setGravity(Gravity.CENTER);
        loadingTv.setPadding(0, dp(48), 0, dp(48));
        gridHost.addView(loadingTv, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        box.setBackground(makeSurface(0xFF0A0A0D, 0xFF27272E, 18));
        box.setPadding(dp(22), dp(22), dp(22), dp(20));
        dlg.setContentView(box);
        Window win = dlg.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.setDimAmount(0.78f);
            win.setLayout(dlgW, WindowManager.LayoutParams.WRAP_CONTENT);
        }

        final List<LaunchableApp> allApps = new ArrayList<>();
        final Runnable renderGrid = () -> {
            gridHost.removeAllViews();
            String q = searchInput.getText().toString().trim().toLowerCase();
            List<LaunchableApp> filtered = new ArrayList<>();
            for (LaunchableApp app : allApps) {
                if (q.isEmpty()
                        || app.label.toLowerCase().contains(q)
                        || app.packageName.toLowerCase().contains(q)) {
                    filtered.add(app);
                }
            }
            if (filtered.isEmpty()) {
                TextView emptyTv = new TextView(this);
                emptyTv.setText(allApps.isEmpty() ? "未找到可启动的应用" : "没有匹配的应用");
                emptyTv.setTextColor(0xFF52525B);
                emptyTv.setTextSize(13f);
                emptyTv.setGravity(Gravity.CENTER);
                emptyTv.setPadding(0, dp(48), 0, dp(48));
                gridHost.addView(emptyTv, new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
                return;
            }
            for (int i = 0; i < filtered.size(); i += cols) {
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                rowLp.bottomMargin = dp(8);
                gridHost.addView(row, rowLp);

                for (int c = 0; c < cols; c++) {
                    int idx = i + c;
                    if (idx < filtered.size()) {
                        LaunchableApp app = filtered.get(idx);
                        LinearLayout cell = new LinearLayout(this);
                        cell.setOrientation(LinearLayout.VERTICAL);
                        cell.setGravity(Gravity.CENTER_HORIZONTAL);
                        cell.setPadding(dp(8), dp(12), dp(8), dp(10));
                        cell.setBackground(makeSurface(
                                0xFF121216,
                                app.recentRank < 1000 ? 0xFF3F3F46 : 0xFF202026,
                                12));
                        cell.setClickable(true);
                        cell.setFocusable(true);
                        cell.setOnClickListener(v -> {
                            Intent launch = getPackageManager().getLaunchIntentForPackage(app.packageName);
                            if (launch == null) {
                                showInlineBanner("无法启动 " + app.label, true);
                                return;
                            }
                            recordRecentAppPackage(app.packageName);
                            dlg.dismiss();
                            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                            try {
                                startActivity(launch);
                            } catch (Exception e) {
                                showInlineBanner("打开应用失败：" + e.getMessage(), true);
                            }
                        });

                        ImageView iv = new ImageView(this);
                        iv.setImageDrawable(app.icon);
                        iv.setScaleType(ImageView.ScaleType.FIT_CENTER);
                        cell.addView(iv, new LinearLayout.LayoutParams(dp(42), dp(42)));

                        TextView nameTv = new TextView(this);
                        nameTv.setText(app.label);
                        nameTv.setTextColor(0xFFE4E4E7);
                        nameTv.setTextSize(11.5f);
                        nameTv.setGravity(Gravity.CENTER);
                        nameTv.setSingleLine(true);
                        nameTv.setEllipsize(TextUtils.TruncateAt.END);
                        nameTv.setPadding(0, dp(8), 0, 0);
                        cell.addView(nameTv, new LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

                        row.addView(cell, weightLp(c == 0 ? 0 : 4, c == cols - 1 ? 0 : 4));
                    } else {
                        View spacer = new View(this);
                        row.addView(spacer, weightLp(c == 0 ? 0 : 4, c == cols - 1 ? 0 : 4));
                    }
                }
            }
        };

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                renderGrid.run();
            }
            @Override public void afterTextChanged(Editable s) {}
        });

        dlg.show();

        // 后台异步加载应用列表与图标，保持弹窗秒开流畅
        new Thread(() -> {
            PackageManager pm = getPackageManager();
            Intent query = new Intent(Intent.ACTION_MAIN, null);
            query.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> infos = pm.queryIntentActivities(query, 0);
            List<String> recent = loadRecentAppPackages();
            Map<String, LaunchableApp> dedup = new HashMap<>();
            String myPkg = getPackageName();
            for (ResolveInfo ri : infos) {
                if (ri.activityInfo == null) continue;
                String pkg = ri.activityInfo.packageName;
                if (pkg == null || pkg.equals(myPkg) || dedup.containsKey(pkg)) continue;
                CharSequence cs = ri.loadLabel(pm);
                String label = cs != null && cs.length() > 0 ? cs.toString().trim() : pkg;
                Drawable icon = ri.loadIcon(pm);
                int rank = recent.indexOf(pkg);
                dedup.put(pkg, new LaunchableApp(pkg, label, icon, rank >= 0 ? rank : 10000));
            }
            List<LaunchableApp> sorted = new ArrayList<>(dedup.values());
            Collections.sort(sorted, (a, b) -> {
                if (a.recentRank != b.recentRank) return Integer.compare(a.recentRank, b.recentRank);
                return a.label.compareToIgnoreCase(b.label);
            });
            ui.post(() -> {
                if (!dlg.isShowing()) return;
                allApps.clear();
                allApps.addAll(sorted);
                renderGrid.run();
            });
        }, "KeyWake-LoadApps").start();
    }

    private void executePairBy6DigitCode(String code) {
        showInlineBanner("正在通过 6 位配对码 " + code + " 发现并绑定附近设备...", false);
        new Thread(() -> {
            String cipherB64 = fetchPairCipherDualChannel(code);
            if (cipherB64 == null || cipherB64.isEmpty()) {
                ui.post(() -> showInlineBanner("未找到配对码 " + code + " 对应的设备，请确认电脑大屏配对码仍在 5 分钟有效期内", true));
                return;
            }
            String plainJson = decryptPairCipher(code, cipherB64);
            if (plainJson == null || plainJson.isEmpty()) {
                ui.post(() -> showInlineBanner("配对码解密校验失败，请刷新电脑配对码重试", true));
                return;
            }
            try {
                org.json.JSONObject obj = new org.json.JSONObject(plainJson);
                String keyId = obj.optString("key_id", "").trim();
                String secret = obj.optString("secret", "").trim();
                int port = obj.optInt("port", KeyIdentity.DEFAULT_SERVICE_PORT);
                String host = obj.optString("host", "").trim();
                String ips = obj.optString("ips", "").trim();
                String tun = obj.optString("tunnel_url", "").trim();
                if (keyId.isEmpty() || secret.length() < 32) {
                    ui.post(() -> showInlineBanner("收到的钥匙数据无效", true));
                    return;
                }
                ui.post(() -> {
                    if (ScreenCastService.isRunning()) {
                        Intent stop = new Intent(this, ScreenCastService.class);
                        stop.setAction(ScreenCastService.ACTION_STOP);
                        startService(stop);
                    }
                    KeyIdentity.save(this, keyId, secret, port);
                    BeaconListener.resetForNewKey(this);
                    BeaconListener.injectPairedHost(keyId, host, ips, port, tun);
                    renderHostList();
                    refreshUI();
                    showInlineBanner("绑定成功：" + (host.isEmpty() ? keyId : host) + " (" + keyId + ")，现在可直接投屏！", false);
                    // 异步通知电脑大屏自动关闭 6 位配对码浮层并切入 WAITING FOR SIGNAL（覆盖跨网配对场景）
                    notifyComputerPairAckAsync(ips, port, tun);
                });
            } catch (Exception e) {
                ui.post(() -> showInlineBanner("解析配对结果失败：" + e.getMessage(), true));
            }
        }, "KeyWake-PairByCode").start();
    }

    private void notifyComputerPairAckAsync(String ipsCsv, int port, String tunnelUrl) {
        new Thread(() -> {
            try {
                KeyIdentity id = KeyIdentity.load(this);
                if (!id.isValid()) return;
                String tok = Uri.encode(id.sessionToken());
                List<String> targets = new ArrayList<>();
                if (ipsCsv != null && !ipsCsv.isEmpty()) {
                    for (String p : ipsCsv.split(",")) {
                        String ip = p.trim();
                        if (!ip.isEmpty()) targets.add("http://" + ip + ":" + port + "/api/pair/ack?token=" + tok);
                    }
                }
                if (tunnelUrl != null && !tunnelUrl.isEmpty()) {
                    targets.add(tunnelUrl + "/api/pair/ack?token=" + tok);
                }
                for (String u : targets) {
                    try {
                        HttpURLConnection conn = u.startsWith("https://")
                                ? (HttpURLConnection) new URL(u).openConnection()
                                : NetworkHelper.openLanHttp(this, u);
                        conn.setConnectTimeout(1800);
                        conn.setReadTimeout(1800);
                        conn.setRequestMethod("GET");
                        int code = conn.getResponseCode();
                        conn.disconnect();
                        if (code == 200) return;
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
        }, "KeyWake-PairAck").start();
    }

    /** 并发双通道拉取 6 位配对码加密包：通道 A 纯局域网 UDP 19734（5ms），通道 B 跨网加密云信令（ntfy.sh） */
    private String fetchPairCipherDualChannel(String code) {
        final java.util.concurrent.atomic.AtomicReference<String> hit = new java.util.concurrent.atomic.AtomicReference<>(null);
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);

        // 通道 A：局域网 UDP 19734 广播请求
        new Thread(() -> {
            try (java.net.DatagramSocket ds = new java.net.DatagramSocket()) {
                ds.setBroadcast(true);
                ds.setSoTimeout(2200);
                String reqHash = sha256Hex("kw-pair-req|" + code).substring(0, 24);
                byte[] reqBytes = ("PAIR_REQ|" + reqHash).getBytes("UTF-8");
                ds.send(new java.net.DatagramPacket(reqBytes, reqBytes.length,
                        java.net.InetAddress.getByName("255.255.255.255"), 19734));
                byte[] buf = new byte[4096];
                java.net.DatagramPacket resp = new java.net.DatagramPacket(buf, buf.length);
                ds.receive(resp);
                String s = new String(resp.getData(), 0, resp.getLength(), "UTF-8").trim();
                if (s.startsWith("PAIR_RESP|")) {
                    if (hit.compareAndSet(null, s.substring("PAIR_RESP|".length()).trim())) {
                        latch.countDown();
                    }
                }
            } catch (Exception ignored) {}
        }, "KeyWake-PairUdp").start();

        // 通道 B：并发查询 3 个跨网加密中继节点（彻底免疫 ntfy.sh 429 配额限流，兼容整点跨小时边界）
        final String[] relays = new String[]{
                "https://ntfy.adminforge.de",
                "https://ntfy.envs.net",
                "https://ntfy.sh"
        };
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyyMMddHH", java.util.Locale.US);
        sdf.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
        long nowMs = System.currentTimeMillis();
        final String[] hourTags = new String[]{
                sdf.format(new java.util.Date(nowMs)),
                sdf.format(new java.util.Date(nowMs - 3600_000L))
        };
        for (String relayBase : relays) {
            new Thread(() -> {
                for (String hTag : hourTags) {
                    if (hit.get() != null) return;
                    HttpURLConnection conn = null;
                    try {
                        String topic = "kwp-" + sha256Hex("kw-pair-topic|" + code + "|" + hTag).substring(0, 24);
                        conn = (HttpURLConnection) new URL(relayBase + "/" + topic + "/json?since=6m&poll=1").openConnection();
                        conn.setConnectTimeout(3500);
                        conn.setReadTimeout(3500);
                        if (conn.getResponseCode() == 200) {
                            try (java.io.BufferedReader br = new java.io.BufferedReader(
                                    new java.io.InputStreamReader(conn.getInputStream(), "UTF-8"))) {
                                String line;
                                String lastMsg = null;
                                while ((line = br.readLine()) != null) {
                                    if (line.trim().isEmpty()) continue;
                                    try {
                                        org.json.JSONObject ev = new org.json.JSONObject(line);
                                        if ("message".equals(ev.optString("event", "")) && !ev.optString("message", "").isEmpty()) {
                                            lastMsg = ev.optString("message", "").trim();
                                        }
                                    } catch (Exception ignored) {}
                                }
                                if (lastMsg != null && hit.compareAndSet(null, lastMsg)) {
                                    latch.countDown();
                                    return;
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (conn != null) conn.disconnect();
                    }
                }
            }, "KeyWake-PairCloud-" + relayBase).start();
        }

        try {
            latch.await(4500L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignored) {}
        return hit.get();
    }

    private static String decryptPairCipher(String code, String b64) {
        try {
            byte[] raw = android.util.Base64.decode(b64.trim(), android.util.Base64.DEFAULT);
            if (raw.length < 28) return null;
            byte[] keyBytes = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(("kw-pair-key|" + code).getBytes("UTF-8"));
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            javax.crypto.spec.GCMParameterSpec spec = new javax.crypto.spec.GCMParameterSpec(128, raw, 0, 12);
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, new javax.crypto.spec.SecretKeySpec(keyBytes, "AES"), spec);
            byte[] plain = cipher.doFinal(raw, 12, raw.length - 12);
            return new String(plain, "UTF-8");
        } catch (Exception e) {
            return null;
        }
    }

    private static String sha256Hex(String text) throws Exception {
        byte[] hash = java.security.MessageDigest.getInstance("SHA-256").digest(text.getBytes("UTF-8"));
        StringBuilder sb = new StringBuilder(hash.length * 2);
        for (byte b : hash) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private void showEditKeyDialog() {
        KeyIdentity cur = KeyIdentity.load(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView kicker = new TextView(this);
        kicker.setText("MANUAL KEY");
        kicker.setTextColor(0xFF71717A);
        kicker.setTextSize(10.5f);
        kicker.setLetterSpacing(0.2f);
        kicker.setTypeface(Typeface.MONOSPACE);
        box.addView(kicker);

        TextView title = new TextView(this);
        title.setText("手动配置身份钥匙");
        title.setTextColor(0xFFFAFAFA);
        title.setTextSize(18f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setPadding(0, dp(6), 0, dp(14));
        box.addView(title);

        EditText idInput = makeDarkInput("Key ID (例如 KW-XXXX-XXXX)", false);
        idInput.setText(cur.isValid() ? cur.keyId : "");
        box.addView(idInput, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        EditText secInput = makeDarkInput("Secret (64 位密钥)", false);
        secInput.setText(cur.isValid() ? cur.secret : "");
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sLp.topMargin = dp(10);
        box.addView(secInput, sLp);

        Dialog dlg = createCustomDarkDialog(box);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rLp.topMargin = dp(18);
        box.addView(btnRow, rLp);

        btnRow.addView(makeHeroBtn("取消", false, v -> dlg.dismiss()), weightLp(0, 5));
        btnRow.addView(makeHeroBtn("保存绑定", true, v -> {
            dlg.dismiss();
            KeyIdentity.save(this, idInput.getText().toString(), secInput.getText().toString(), cur.port);
            BeaconListener.resetForNewKey(this);
            renderHostList();
            refreshUI();
            showInlineBanner("已更新并重新绑定钥匙", false);
        }), weightLp(5, 0));

        dlg.show();
    }

    private GradientDrawable makeSurface(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fillColor);
        bg.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            bg.setStroke(dp(1), strokeColor);
        }
        return bg;
    }

    private void styleHeroBtn(Button b, boolean solidWhite, boolean highlightBorder) {
        if (solidWhite) {
            b.setBackground(makeSurface(0xFFFAFAFA, 0, 12));
            b.setTextColor(0xFF09090B);
        } else {
            b.setBackground(makeSurface(0xFF141418, highlightBorder ? 0xFFFAFAFA : 0xFF2B2B33, 12));
            b.setTextColor(0xFFFAFAFA);
        }
    }

    private void styleDangerBtn(Button b) {
        b.setBackground(makeSurface(0xFF180E0F, 0xFFE52521, 12));
        b.setTextColor(0xFFFCA5A5);
    }

    private void styleGridBtn(Button b, boolean active) {
        if (active) {
            b.setBackground(makeSurface(0xFFFAFAFA, 0, 10));
            b.setTextColor(0xFF09090B);
        } else {
            b.setBackground(makeSurface(0xFF141418, 0xFF24242B, 10));
            b.setTextColor(0xFFD4D4D8);
        }
    }

    private Button makeHeroBtn(String text, boolean solidWhite, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(14f);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setPadding(dp(16), dp(14), dp(16), dp(14));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        styleHeroBtn(b, solidWhite, false);
        b.setOnClickListener(l);
        return b;
    }

    private Button makeGridBtn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setPadding(dp(8), dp(11), dp(8), dp(11));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        styleGridBtn(b, false);
        b.setOnClickListener(l);
        return b;
    }

    private Button makeCompactPrimaryBtn(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12.5f);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setTextColor(0xFF09090B);
        b.setBackground(makeSurface(0xFFFAFAFA, 0, 10));
        b.setPadding(dp(16), dp(9), dp(16), dp(9));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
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
