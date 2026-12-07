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
 * KeyWake v0.4 主页：
 * - 订阅全局唯一 BeaconListener 信标中心，永远把最新插入 U 盘的演讲电脑置顶首位；
 * - 实时展示严格握手确认状态、电脑端实收 FPS 与真实延迟（绝不自嗨）；
 * - 拔盘 5 秒自动清空列表，真正做到「跟着 U 盘走，一次演讲一绑定」。
 */
public class MainActivity extends Activity {

    private static final int REQ_MEDIA_PROJ = 9101;
    private static final int REQ_PICK_FILE = 9102;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView keyIdText, statusText;
    private Button mainCastBtn, sendFileBtn, qualityBtn;
    private LinearLayout hostListContainer;

    private String pendingIp = "";
    private int pendingPort = KeyIdentity.DEFAULT_SERVICE_PORT;
    private String pendingTunnel = "";
    private String pendingHost = "";
    private String pendingSessionId = "";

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
        title.setText("KEYWAKE  v0.6");
        title.setTextColor(0xFFF2F2F5);
        title.setTextSize(22f);
        title.setLetterSpacing(0.14f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        topBar.addView(title);

        TextView sub = new TextView(this);
        sub.setText("零配置跨网自动反代 · 无视校园网隔离 · 100% 跟随最新 U 盘");
        sub.setTextColor(0xFF8E909A);
        sub.setTextSize(12.5f);
        sub.setPadding(0, dp(6), 0, dp(22));
        root.addView(sub);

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
        tag.setText("USB KEY IDENTITY · LIVE VERIFIED HANDSHAKE");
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

        mainCastBtn = makePillBtn("● 一键连接最新 U 盘电脑", true, v -> {
            if (ScreenCastService.isRunning()) {
                Intent stop = new Intent(this, ScreenCastService.class);
                stop.setAction(ScreenCastService.ACTION_STOP);
                startService(stop);
            } else {
                BeaconListener.DiscoveredHost latest = BeaconListener.getLatestHost();
                if (latest != null) {
                    requestCastPermission(latest.ipsCsv, latest.port, latest.tunnelUrl, latest.host, latest.sessionId);
                } else {
                    requestCastPermission("", KeyIdentity.DEFAULT_SERVICE_PORT, "", "", "");
                }
            }
        });
        LinearLayout.LayoutParams bigLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bigLp.topMargin = dp(18);
        card.addView(mainCastBtn, bigLp);

        LinearLayout subRow = new LinearLayout(this);
        subRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(10);
        card.addView(subRow, rowLp);

        sendFileBtn = makePillBtn("⬆ 甩文件打开", false, v -> openFilePickerForUpload());
        subRow.addView(sendFileBtn, weightLp(0, 4));
        qualityBtn = makePillBtn("画质：原生 3K", false, v -> {
            boolean next = !ScreenCastService.isUltraMode();
            ScreenCastService.setUltraMode(next);
            if (ScreenCastService.isRunning()) {
                Intent sw = new Intent(this, ScreenCastService.class);
                sw.setAction(ScreenCastService.ACTION_SWITCH_QUALITY);
                startService(sw);
            }
            refreshUI();
            Toast.makeText(this, next ? "已切至 原生 3K 超清 (24Mbps)" : "已切至 极速 1.6K 低延迟 (12Mbps)", Toast.LENGTH_SHORT).show();
        });
        subRow.addView(qualityBtn, weightLp(4, 4));
        subRow.addView(makePillBtn("应急输 IP", false, v -> showManualIpDialog()), weightLp(4, 4));
        subRow.addView(makePillBtn("重配钥匙", false, v -> showEditKeyDialog()), weightLp(4, 0));

        TextView listHeader = new TextView(this);
        listHeader.setText("当前在线的 U 盘演讲电脑（按最新插盘排序 · 拔盘 5 秒清空）");
        listHeader.setTextColor(0xFF8E909A);
        listHeader.setTextSize(12.5f);
        listHeader.setPadding(dp(4), dp(26), 0, dp(10));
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

    private void requestCastPermission(String ip, int port, String tunnelUrl, String hostName, String sessionId) {
        pendingIp = ip == null ? "" : ip;
        pendingPort = port;
        pendingTunnel = tunnelUrl == null ? "" : tunnelUrl;
        pendingHost = hostName == null ? "" : hostName;
        pendingSessionId = sessionId == null ? "" : sessionId;
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm != null) {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJ);
        }
    }

    private void switchCastTarget(String ip, int port, String tunnelUrl, String hostName, String sessionId) {
        Intent i = new Intent(this, ScreenCastService.class);
        i.setAction(ScreenCastService.ACTION_CONNECT_HOST);
        i.putExtra("ip", ip);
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
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                else startService(svc);
                refreshUI();
            } else {
                Toast.makeText(this, "未授予屏幕投射权限", Toast.LENGTH_SHORT).show();
            }
        } else if (requestCode == REQ_PICK_FILE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            uploadUriToComputer(data.getData());
        }
    }

    private void openFilePickerForUpload() {
        if (resolveUploadBaseUrl().isEmpty()) {
            Toast.makeText(this, "当前没有在线的 U 盘演讲电脑", Toast.LENGTH_SHORT).show();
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
            if (!latest.tunnelUrl.isEmpty()) return latest.tunnelUrl;
            if (!latest.ip.isEmpty()) return "http://" + latest.ip + ":" + latest.port;
        }
        return "";
    }

    private void uploadUriToComputer(Uri uri) {
        String baseUrl = resolveUploadBaseUrl();
        if (baseUrl.isEmpty()) return;
        String fileName = queryDisplayName(uri);
        Toast.makeText(this, "正在推送 " + fileName + " 到讲台电脑...", Toast.LENGTH_SHORT).show();

        new Thread(() -> {
            try {
                KeyIdentity id = KeyIdentity.load(this);
                String targetUrl = baseUrl + "/api/fs/upload?open=1&filename="
                        + Uri.encode(fileName) + "&token=" + Uri.encode(id.sessionToken());
                HttpURLConnection conn = (HttpURLConnection) new URL(targetUrl).openConnection();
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
                ui.post(() -> Toast.makeText(this,
                        code == 200 ? ("已传到电脑桌面并自动打开：" + fileName) : ("传输失败 HTTP " + code),
                        Toast.LENGTH_LONG).show());
            } catch (Exception e) {
                ui.post(() -> Toast.makeText(this, "文件发送失败：" + e.getMessage(), Toast.LENGTH_LONG).show());
            }
        }).start();
    }

    private String resolveActiveIp() {
        String cur = ScreenCastService.getConnectedIp();
        if (!cur.isEmpty()) return cur;
        BeaconListener.DiscoveredHost latest = BeaconListener.getLatestHost();
        return latest != null ? latest.ip : "";
    }

    private int resolveActivePort() {
        if (!ScreenCastService.getConnectedIp().isEmpty()) return ScreenCastService.getConnectedPort();
        BeaconListener.DiscoveredHost latest = BeaconListener.getLatestHost();
        return latest != null ? latest.port : KeyIdentity.DEFAULT_SERVICE_PORT;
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
        KeyIdentity id = KeyIdentity.load(this);
        keyIdText.setText(id.isValid() ? id.keyId : "未绑定钥匙");
        if (qualityBtn != null) {
            boolean ultra = ScreenCastService.isUltraMode();
            qualityBtn.setText(ultra ? "画质：原生 3K" : "画质：极速 1.6K");
            setPillColor(qualityBtn, ultra ? 0xFF332022 : 0xFF282A32);
        }
        if (ScreenCastService.isRunning()) {
            statusText.setText(ScreenCastService.getStatusLine());
            statusText.setTextColor(ScreenCastService.isHandshakeOk() ? 0xFF39D98A : 0xFFF21E18);
            mainCastBtn.setText("■ 结束本次演讲投屏");
            setPillColor(mainCastBtn, 0xFF2C2E38);
        } else {
            BeaconListener.DiscoveredHost latest = BeaconListener.getLatestHost();
            if (latest != null) {
                statusText.setTextColor(0xFF39D98A);
                statusText.setText("● 已就绪（最新 U 盘电脑）：" + latest.host + " (" + latest.ip + ":" + latest.port + ")");
                mainCastBtn.setText("● 一键连接 " + latest.host);
            } else {
                statusText.setTextColor(0xFFF21E18);
                statusText.setText("● 待命中 · 插入 KeyWake U 盘启动电脑端后自动出现");
                mainCastBtn.setText("● 开启待命投屏（插盘自动秒连）");
            }
            setPillColor(mainCastBtn, 0xFFF21E18);
        }
    }

    private void renderHostList() {
        hostListContainer.removeAllViews();
        List<BeaconListener.DiscoveredHost> list = BeaconListener.getLiveHosts();
        if (list.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("暂无在线演讲电脑。\n将 KeyWake U 盘插入任意 Win / Mac 双击启动，此处立刻出现；演讲结束关窗拔盘，5 秒自动清零。");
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
            String tunTag = !h.tunnelUrl.isEmpty() ? " · ✦ 跨网反代就绪" : " · 局域网";
            meta.setText(h.ip + ":" + h.port + tunTag);
            meta.setTextColor(0xFF8E909A);
            meta.setTextSize(11.5f);
            meta.setPadding(0, dp(3), 0, 0);
            info.addView(meta);

            item.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            Button go = makePillBtn("握手投屏", true, v -> {
                if (ScreenCastService.isRunning()) {
                    switchCastTarget(h.ipsCsv, h.port, h.tunnelUrl, h.host, h.sessionId);
                } else {
                    requestCastPermission(h.ipsCsv, h.port, h.tunnelUrl, h.host, h.sessionId);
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
        input.setHint("输入电脑 IP，如：10.151.34.16");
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
                    else requestCastPermission(ip, port, "", ip, "MANUAL-" + ip);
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
        b.setTextSize(13f);
        b.setTextColor(Color.WHITE);
        setPillColor(b, red ? 0xFFF21E18 : 0xFF282A32);
        b.setPadding(dp(14), dp(12), dp(14), dp(12));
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
