package com.mai.keywake;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * KeyWake 极简黑红雷达待命主页：
 * - 自动监听局域网 UDP 19730 签名认主信标
 * - 检测到绑定了同一把 U 盘钥匙的电脑上线后，自动 1 秒全屏接管（零扫码）
 */
public class MainActivity extends Activity {

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, BeaconListener.DiscoveredHost> hosts = new LinkedHashMap<>();
    private BeaconListener listener;

    private TextView keyIdText, statusText, autoWakeBtnText;
    private LinearLayout hostListContainer;
    private boolean autoConnectedOnce = false;
    private long lastDisconnectAt = 0L;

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

        // 顶部标题栏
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
        title.setText("KEYWAKE");
        title.setTextColor(0xFFF2F2F5);
        title.setTextSize(22f);
        title.setLetterSpacing(0.16f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        topBar.addView(title);

        TextView sub = new TextView(this);
        sub.setText("U 盘数字钥匙零扫码自动接管 · 答辩操控与极速文件传输");
        sub.setTextColor(0xFF8E909A);
        sub.setTextSize(12.5f);
        sub.setPadding(0, dp(6), 0, dp(22));
        root.addView(sub);

        // 雷达状态卡
        LinearLayout radarCard = new LinearLayout(this);
        radarCard.setOrientation(LinearLayout.VERTICAL);
        radarCard.setPadding(dp(20), dp(22), dp(20), dp(22));
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(0xFF18191E);
        cardBg.setCornerRadius(dp(22));
        cardBg.setStroke(dp(1), 0x1AFFFFFF);
        radarCard.setBackground(cardBg);
        root.addView(radarCard);

        TextView radarTag = new TextView(this);
        radarTag.setText("BOUND KEY IDENTITY");
        radarTag.setTextColor(0xFF8E909A);
        radarTag.setTextSize(11f);
        radarTag.setLetterSpacing(0.14f);
        radarCard.addView(radarTag);

        keyIdText = new TextView(this);
        keyIdText.setTextColor(0xFFF2F2F5);
        keyIdText.setTextSize(26f);
        keyIdText.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        keyIdText.setPadding(0, dp(6), 0, dp(8));
        radarCard.addView(keyIdText);

        statusText = new TextView(this);
        statusText.setTextColor(0xFFF21E18);
        statusText.setTextSize(13f);
        statusText.setText("● 正在监听局域网 U 盘认主信标 (UDP 19730)...");
        radarCard.addView(statusText);

        // 控制按钮行
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(18);
        radarCard.addView(actionRow, rowLp);

        Button btnAuto = makePillBtn("自动接管：开", true, v -> {
            boolean next = !KeyIdentity.isAutoWake(this);
            KeyIdentity.setAutoWake(this, next);
            autoConnectedOnce = false;
            refreshIdentityUI();
            Toast.makeText(this, next ? "已开启插盘自动秒连" : "已切为手动点击连接", Toast.LENGTH_SHORT).show();
        });
        autoWakeBtnText = btnAuto;
        actionRow.addView(btnAuto, weightLp(0, 6));

        actionRow.addView(makePillBtn("手动输入 IP", false, v -> showManualConnectDialog()), weightLp(6, 6));
        actionRow.addView(makePillBtn("重配钥匙", false, v -> showEditKeyDialog()), weightLp(6, 0));

        // 已发现电脑列表标题
        TextView listHeader = new TextView(this);
        listHeader.setText("已认证在线主机");
        listHeader.setTextColor(0xFF8E909A);
        listHeader.setTextSize(12.5f);
        listHeader.setLetterSpacing(0.08f);
        listHeader.setPadding(dp(4), dp(26), 0, dp(10));
        root.addView(listHeader);

        hostListContainer = new LinearLayout(this);
        hostListContainer.setOrientation(LinearLayout.VERTICAL);
        root.addView(hostListContainer);

        setContentView(scroll);
        refreshIdentityUI();
        renderHostList();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refreshIdentityUI();
        startRadar();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (listener != null) listener.stop();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 7001) {
            // 用户手动退出接管后，暂停 8 秒自动拉起，方便留在雷达页操作
            lastDisconnectAt = System.currentTimeMillis();
            autoConnectedOnce = true;
        }
    }

    private void startRadar() {
        if (listener == null) {
            listener = new BeaconListener(this, host -> ui.post(() -> onHostDiscovered(host)));
        }
        listener.start();
    }

    private void onHostDiscovered(BeaconListener.DiscoveredHost host) {
        hosts.put(host.ip + ":" + host.port, host);
        statusText.setText("● 已捕获专属钥匙主机：" + host.host + " (" + host.ip + ")");
        renderHostList();

        long sinceDisconnect = System.currentTimeMillis() - lastDisconnectAt;
        if (KeyIdentity.isAutoWake(this) && !autoConnectedOnce && sinceDisconnect > 8000L) {
            autoConnectedOnce = true;
            openControl(host.ip, host.port, host.host);
        }
    }

    private void openControl(String ip, int port, String hostName) {
        KeyIdentity id = KeyIdentity.load(this);
        Intent i = new Intent(this, ControlActivity.class);
        i.putExtra("ip", ip);
        i.putExtra("port", port);
        i.putExtra("host", hostName);
        i.putExtra("token", id.sessionToken());
        startActivityForResult(i, 7001);
    }

    private void refreshIdentityUI() {
        KeyIdentity id = KeyIdentity.load(this);
        keyIdText.setText(id.isValid() ? id.keyId : "未绑定钥匙");
        if (autoWakeBtnText != null) {
            boolean on = KeyIdentity.isAutoWake(this);
            autoWakeBtnText.setText(on ? "自动接管：开" : "自动接管：关");
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(on ? 0xFFF21E18 : 0xFF282A32);
            bg.setCornerRadius(dp(99));
            autoWakeBtnText.setBackground(bg);
        }
    }

    private void renderHostList() {
        hostListContainer.removeAllViews();
        if (hosts.isEmpty()) {
            TextView empty = new TextView(this);
            empty.setText("将 KeyWake U 盘插入电脑并双击启动脚本，此处会自动亮起并 1 秒接管。");
            empty.setTextColor(0xFF6B6D78);
            empty.setTextSize(13f);
            empty.setPadding(dp(16), dp(22), dp(16), dp(22));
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
            Button go = makePillBtn("立即接管", true, v -> openControl(h.ip, h.port, h.host));
            item.addView(go);
            item.setOnClickListener(v -> openControl(h.ip, h.port, h.host));

            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.bottomMargin = dp(10);
            hostListContainer.addView(item, lp);
        }
    }

    private void showManualConnectDialog() {
        EditText input = new EditText(this);
        input.setHint("例如：192.168.1.25 或 192.168.1.25:19731");
        input.setSingleLine(true);
        new AlertDialog.Builder(this)
                .setTitle("手动直连电脑 IP")
                .setView(input)
                .setPositiveButton("连接", (d, w) -> {
                    String raw = input.getText().toString().trim();
                    if (raw.isEmpty()) return;
                    String ip = raw;
                    int port = KeyIdentity.load(this).port;
                    if (raw.contains(":")) {
                        String[] parts = raw.split(":");
                        ip = parts[0].trim();
                        try { port = Integer.parseInt(parts[1].trim()); } catch (Exception ignored) {}
                    }
                    openControl(ip, port, ip);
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
        idInput.setHint("Key ID (如 KW-XXXX-XXXX)");
        idInput.setText(cur.keyId);
        box.addView(idInput);

        EditText secInput = new EditText(this);
        secInput.setHint("64 位 Secret 密钥");
        secInput.setText(cur.secret);
        box.addView(secInput);

        new AlertDialog.Builder(this)
                .setTitle("配对 U 盘身份钥匙")
                .setView(box)
                .setPositiveButton("保存", (d, w) -> {
                    KeyIdentity.save(this, idInput.getText().toString(), secInput.getText().toString(), cur.port);
                    autoConnectedOnce = false;
                    refreshIdentityUI();
                    Toast.makeText(this, "钥匙身份已更新", Toast.LENGTH_SHORT).show();
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private Button makePillBtn(String text, boolean red, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12.5f);
        b.setTextColor(Color.WHITE);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(red ? 0xFFF21E18 : 0xFF282A32);
        bg.setCornerRadius(dp(99));
        b.setBackground(bg);
        b.setPadding(dp(14), dp(10), dp(14), dp(10));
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
