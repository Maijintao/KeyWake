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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * KeyWake v0.2 OPPO Pad Mini 硬件投屏发射端主页：
 * - 一键授权骁龙 60FPS H.264 硬件编码待命，切回桌面用 PPT/Notability 全程后台投射
 * - 自动监听局域网 UDP 19730 签名认主信标，电脑插盘即 1 秒全屏亮起平板画面
 * - 支持一键把平板文件高速甩上讲台电脑桌面并自动打开展示
 */
public class MainActivity extends Activity {

    private static final int REQ_MEDIA_PROJ = 9101;
    private static final int REQ_PICK_FILE = 9102;
    private static final String PREF_HISTORY = "keywake_host_history";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, BeaconListener.DiscoveredHost> hosts = new LinkedHashMap<>();
    private BeaconListener listener;

    private TextView keyIdText, statusText;
    private Button mainCastBtn, sendFileBtn, qualityBtn;
    private LinearLayout hostListContainer;

    private String pendingIp = "";
    private int pendingPort = KeyIdentity.DEFAULT_SERVICE_PORT;
    private String pendingHost = "";
    private boolean autoBoundHost = false;

    private final BroadcastReceiver castStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshUI();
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

        // 顶部标题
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
        title.setText("KEYWAKE  v0.3");
        title.setTextColor(0xFFF2F2F5);
        title.setTextSize(22f);
        title.setLetterSpacing(0.14f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        topBar.addView(title);

        TextView sub = new TextView(this);
        sub.setText("原生 3K 60FPS 零 B 帧硬编 + GPU CAS 超清锐化大屏引擎");
        sub.setTextColor(0xFF8E909A);
        sub.setTextSize(12.5f);
        sub.setPadding(0, dp(6), 0, dp(22));
        root.addView(sub);

        // 工业雷达与主控卡片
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
        tag.setText("BOUND KEY IDENTITY · 1920P 60FPS HW H.264");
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

        // 超大主开关按钮
        mainCastBtn = makePillBtn("● 开启自动投屏（准备接管讲台大屏）", true, v -> {
            if (ScreenCastService.isRunning()) {
                Intent stop = new Intent(this, ScreenCastService.class);
                stop.setAction(ScreenCastService.ACTION_STOP);
                startService(stop);
                autoBoundHost = false;
            } else {
                // 若已经发现讲台电脑，直接投给它；否则进入待命，电脑一插 U 盘立刻秒连
                if (!hosts.isEmpty()) {
                    BeaconListener.DiscoveredHost first = hosts.values().iterator().next();
                    requestCastPermission(first.ip, first.port, first.host);
                } else {
                    requestCastPermission("", KeyIdentity.DEFAULT_SERVICE_PORT, "");
                }
            }
        });
        LinearLayout.LayoutParams bigLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        bigLp.topMargin = dp(18);
        card.addView(mainCastBtn, bigLp);

        // 第二排快捷工具：甩文件到讲台打开 / 手动 IP / 重配钥匙
        LinearLayout subRow = new LinearLayout(this);
        subRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(10);
        card.addView(subRow, rowLp);

        sendFileBtn = makePillBtn("⬆ 甩文件打开", false, v -> openFilePickerForUpload());
        subRow.addView(sendFileBtn, weightLp(0, 4));
        qualityBtn = makePillBtn("原生 3K 超清", false, v -> {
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
        subRow.addView(makePillBtn("手动 IP", false, v -> showManualIpDialog()), weightLp(4, 4));
        subRow.addView(makePillBtn("重配钥匙", false, v -> showEditKeyDialog()), weightLp(4, 0));

        TextView listHeader = new TextView(this);
        listHeader.setText("已捕获同钥匙讲台电脑（点击可切换投屏目标）");
        listHeader.setTextColor(0xFF8E909A);
        listHeader.setTextSize(12.5f);
        listHeader.setPadding(dp(4), dp(26), 0, dp(10));
        root.addView(listHeader);

        hostListContainer = new LinearLayout(this);
        hostListContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(hostListContainer);

        setContentView(scroll);
        loadRememberedHost();
        refreshUI();
        renderHostList();
    }

    private void loadRememberedHost() {
        android.content.SharedPreferences sp = getSharedPreferences(PREF_HISTORY, Context.MODE_PRIVATE);
        String ip = sp.getString("last_ip", "");
        int port = sp.getInt("last_port", KeyIdentity.DEFAULT_SERVICE_PORT);
        String name = sp.getString("last_host", "");
        String os = sp.getString("last_os", "pc");
        if (!ip.isEmpty() && !hosts.containsKey(ip + ":" + port)) {
            hosts.put(ip + ":" + port, new BeaconListener.DiscoveredHost(
                    KeyIdentity.load(this).keyId,
                    name.isEmpty() ? ip : name,
                    os + " · 历史记忆",
                    ip, port, 0L));
        }
    }

    private void saveRememberedHost(String ip, int port, String host, String os) {
        if (ip == null || ip.isEmpty()) return;
        String cleanOs = os == null ? "pc" : os.replace(" · 历史记忆", "");
        getSharedPreferences(PREF_HISTORY, Context.MODE_PRIVATE).edit()
                .putString("last_ip", ip)
                .putInt("last_port", port)
                .putString("last_host", host == null ? ip : host)
                .putString("last_os", cleanOs)
                .apply();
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
        if (listener == null) {
            listener = new BeaconListener(this, host -> ui.post(() -> onHostFound(host)));
        }
        listener.start();
        refreshUI();
    }

    @Override
    protected void onPause() {
        super.onPause();
        try { unregisterReceiver(castStateReceiver); } catch (Exception ignored) {}
        if (listener != null) listener.stop();
    }

    private void onHostFound(BeaconListener.DiscoveredHost host) {
        hosts.put(host.ip + ":" + host.port, host);
        saveRememberedHost(host.ip, host.port, host.host, host.os);
        renderHostList();

        // 若已经开启了硬件投屏待命且尚未连上电脑，1 秒内自动认主把 60fps 画面送过去！
        if (ScreenCastService.isRunning() && ScreenCastService.getConnectedIp().isEmpty() && !autoBoundHost) {
            autoBoundHost = true;
            switchCastTarget(host.ip, host.port, host.host);
        }
        refreshUI();
    }

    private void requestCastPermission(String ip, int port, String hostName) {
        pendingIp = ip == null ? "" : ip;
        pendingPort = port;
        pendingHost = hostName == null ? "" : hostName;
        if (!pendingIp.isEmpty()) {
            saveRememberedHost(pendingIp, pendingPort, pendingHost, "pc");
        }
        Toast.makeText(this, "正在请求系统屏幕投射授权...", Toast.LENGTH_SHORT).show();
        MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
        if (mpm != null) {
            startActivityForResult(mpm.createScreenCaptureIntent(), REQ_MEDIA_PROJ);
        } else {
            Toast.makeText(this, "系统不支持 MediaProjection", Toast.LENGTH_LONG).show();
        }
    }

    private void switchCastTarget(String ip, int port, String hostName) {
        Toast.makeText(this, "正在连接 " + hostName + " (" + ip + ":" + port + ")...", Toast.LENGTH_SHORT).show();
        Intent i = new Intent(this, ScreenCastService.class);
        i.setAction(ScreenCastService.ACTION_CONNECT_HOST);
        i.putExtra("ip", ip);
        i.putExtra("port", port);
        i.putExtra("host", hostName);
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
                svc.putExtra("host", pendingHost);
                if (Build.VERSION.SDK_INT >= 26) startForegroundService(svc);
                else startService(svc);
                autoBoundHost = !pendingIp.isEmpty();
                refreshUI();
                Toast.makeText(this, "已开启 60FPS 硬件投屏，现在可切回 PPT/笔记演示", Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, "未授予屏幕投射权限", Toast.LENGTH_SHORT).show();
            }
        } else if (requestCode == REQ_PICK_FILE && resultCode == RESULT_OK && data != null && data.getData() != null) {
            uploadUriToComputer(data.getData());
        }
    }

    private void openFilePickerForUpload() {
        String ip = resolveActiveIp();
        if (ip.isEmpty()) {
            Toast.makeText(this, "请先插入 U 盘启动电脑端或手动输入电脑 IP", Toast.LENGTH_SHORT).show();
            return;
        }
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_PICK_FILE);
    }

    private void uploadUriToComputer(Uri uri) {
        String ip = resolveActiveIp();
        int port = resolveActivePort();
        if (ip.isEmpty()) return;
        String fileName = queryDisplayName(uri);
        Toast.makeText(this, "正在极速推送 " + fileName + " 到电脑桌面...", Toast.LENGTH_SHORT).show();

        new Thread(() -> {
            try {
                KeyIdentity id = KeyIdentity.load(this);
                String targetUrl = "http://" + ip + ":" + port + "/api/fs/upload?open=1&filename="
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
                    while (is != null && (n = is.read(buf)) > 0) {
                        os.write(buf, 0, n);
                    }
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
        if (!hosts.isEmpty()) return hosts.values().iterator().next().ip;
        return "";
    }

    private int resolveActivePort() {
        if (!ScreenCastService.getConnectedIp().isEmpty()) return ScreenCastService.getConnectedPort();
        if (!hosts.isEmpty()) return hosts.values().iterator().next().port;
        return KeyIdentity.DEFAULT_SERVICE_PORT;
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
        boolean running = ScreenCastService.isRunning();
        if (running) {
            statusText.setText(ScreenCastService.getStatusLine());
            mainCastBtn.setText("■ 停止投屏");
            setPillColor(mainCastBtn, 0xFF2C2E38);
        } else {
            if (!hosts.isEmpty()) {
                BeaconListener.DiscoveredHost h = hosts.values().iterator().next();
                statusText.setText("● 已捕获讲台电脑：" + h.host + " (" + h.ip + ")，点下方一键 60FPS 开投");
            } else {
                statusText.setText("● 正在监听局域网 U 盘认主信标 (UDP 19730)...");
            }
            mainCastBtn.setText("● 一键开启 60FPS 硬件投屏");
            setPillColor(mainCastBtn, 0xFFF21E18);
        }
    }

    private void renderHostList() {
        hostListContainer.removeAllViews();
        if (hosts.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("将 KeyWake U 盘插入 Mac / Win 电脑并双击启动，此处 1 秒亮起；若已开启待命投屏则自动推送画面。");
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
        for (BeaconListener.DiscoveredHost h : hosts.values()) {
            LinearLayout item = new LinearLayout(this);
            item.setOrientation(LinearLayout.HORIZONTAL);
            item.setGravity(Gravity.CENTER_VERTICAL);
            item.setPadding(dp(18), dp(16), dp(18), dp(16));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xFF1D1E25);
            bg.setCornerRadius(dp(18));
            bg.setStroke(dp(1), 0x22FFFFFF);
            item.setBackground(bg);

            LinearLayout info = new LinearLayout(this);
            info.setOrientation(LinearLayout.VERTICAL);
            TextView name = new TextView(this);
            name.setText(h.host + "  [" + h.os.toUpperCase() + "]");
            name.setTextColor(0xFFF2F2F5);
            name.setTextSize(15.5f);
            name.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            info.addView(name);

            TextView meta = new TextView(this);
            meta.setText(h.ip + ":" + h.port + " · KEY " + h.keyId);
            meta.setTextColor(0xFF8E909A);
            meta.setTextSize(12f);
            meta.setPadding(0, dp(3), 0, 0);
            info.addView(meta);

            item.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
            Button go = makePillBtn("投屏到此电脑", true, v -> {
                if (ScreenCastService.isRunning()) {
                    switchCastTarget(h.ip, h.port, h.host);
                } else {
                    requestCastPermission(h.ip, h.port, h.host);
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
                .setTitle("手动指定讲台电脑 IP")
                .setView(input)
                .setPositiveButton("投屏过去", (d, w) -> {
                    String raw = input.getText().toString().trim();
                    if (raw.isEmpty()) return;
                    String ip = raw;
                    int port = KeyIdentity.load(this).port;
                    if (raw.contains(":")) {
                        String[] parts = raw.split(":");
                        ip = parts[0].trim();
                        try { port = Integer.parseInt(parts[1].trim()); } catch (Exception ignored) {}
                    }
                    if (ScreenCastService.isRunning()) switchCastTarget(ip, port, ip);
                    else requestCastPermission(ip, port, ip);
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
