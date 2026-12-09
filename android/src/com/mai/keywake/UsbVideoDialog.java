package com.mai.keywake;

import android.app.Activity;
import android.app.Dialog;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * KeyWake 剧场级纯黑底白字「U 盘视频原生直播遥控器」自绘弹窗（零系统原生 AlertDialog）。
 * 主控页与演讲者模式共用：
 * 1. 自动通过现有 WebSocket 通道扫描电脑端与启动脚本同级的 videos/ 文件夹；
 * 2. 点击即在电脑大屏以 4K 60FPS 原画有声全屏开播；
 * 3. 支持播放/暂停、进度条拖动、-5s/+5s、静音、倍速及一键关闭大屏视频。
 */
public final class UsbVideoDialog {

    private static final double[] RATES = {1.0, 1.25, 1.5, 2.0};

    private static final class VideoItem {
        final String name;
        final long size;
        VideoItem(String name, long size) {
            this.name = name;
            this.size = size;
        }
    }

    private UsbVideoDialog() {}

    public static void show(Activity activity) {
        if (activity == null || activity.isFinishing()) return;

        float density = activity.getResources().getDisplayMetrics().density;
        int screenW = activity.getResources().getDisplayMetrics().widthPixels;
        int screenH = activity.getResources().getDisplayMetrics().heightPixels;
        int dlgW = Math.min(screenW - dp(density, 40), dp(density, 560));

        Dialog dlg = new Dialog(activity);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(makeSurface(density, 0xFF0A0A0D, 0xFF27272E, 18));
        box.setPadding(dp(density, 22), dp(density, 20), dp(density, 22), dp(density, 20));

        // 1. 顶部标题栏
        LinearLayout headRow = new LinearLayout(activity);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        box.addView(headRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout titleCol = new LinearLayout(activity);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        headRow.addView(titleCol, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView kicker = new TextView(activity);
        kicker.setText("USB VIDEO STAGE");
        kicker.setTextColor(0xFF71717A);
        kicker.setTextSize(10.5f);
        kicker.setLetterSpacing(0.2f);
        kicker.setTypeface(Typeface.MONOSPACE);
        titleCol.addView(kicker);

        TextView title = new TextView(activity);
        title.setText("U 盘演示视频");
        title.setTextColor(0xFFFAFAFA);
        title.setTextSize(19f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setPadding(0, dp(density, 3), 0, 0);
        titleCol.addView(title);

        Button refreshBtn = makeCompactBtn(activity, density, "刷新", 0xFF141418, 0xFF27272E, 0xFFD4D4D8);
        LinearLayout.LayoutParams rfLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        rfLp.rightMargin = dp(density, 8);
        headRow.addView(refreshBtn, rfLp);

        Button closeBtn = makeCompactBtn(activity, density, "关闭", 0xFF141418, 0xFF27272E, 0xFFD4D4D8);
        closeBtn.setOnClickListener(v -> dlg.dismiss());
        headRow.addView(closeBtn);

        TextView tipTv = new TextView(activity);
        boolean live = ScreenCastService.isRunning() && ScreenCastService.isHandshakeOk();
        tipTv.setText(live
                ? "电脑本地原生解码有声直出 · 将视频放入 U 盘 videos/ 文件夹即可"
                : "请先在主控页连接讲台电脑，连接后即可读取并遥控 U 盘 videos/ 视频");
        tipTv.setTextColor(live ? 0xFF8E8E93 : 0xFFFCA5A5);
        tipTv.setTextSize(12f);
        tipTv.setPadding(0, dp(density, 8), 0, dp(density, 12));
        box.addView(tipTv);

        // 2. 视频列表区（可滚动）
        int listMaxH = Math.min(dp(density, 210), (int) (screenH * 0.30f));
        ScrollView listScroll = new ScrollView(activity);
        listScroll.setVerticalScrollBarEnabled(false);
        LinearLayout listHost = new LinearLayout(activity);
        listHost.setOrientation(LinearLayout.VERTICAL);
        listScroll.addView(listHost, new ScrollView.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams listLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, listMaxH);
        listLp.bottomMargin = dp(density, 14);
        box.addView(listScroll, listLp);

        // 3. 无线遥控面板（黑底细边卡片）
        LinearLayout ctrlCard = new LinearLayout(activity);
        ctrlCard.setOrientation(LinearLayout.VERTICAL);
        ctrlCard.setBackground(makeSurface(density, 0xFF111115, 0xFF24242B, 14));
        ctrlCard.setPadding(dp(density, 16), dp(density, 14), dp(density, 16), dp(density, 14));
        box.addView(ctrlCard, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        LinearLayout nowRow = new LinearLayout(activity);
        nowRow.setOrientation(LinearLayout.HORIZONTAL);
        nowRow.setGravity(Gravity.CENTER_VERTICAL);
        ctrlCard.addView(nowRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        TextView nowPlayingTv = new TextView(activity);
        nowPlayingTv.setText("未在播放视频");
        nowPlayingTv.setTextColor(0xFFFAFAFA);
        nowPlayingTv.setTextSize(13.5f);
        nowPlayingTv.setSingleLine(true);
        nowPlayingTv.setEllipsize(TextUtils.TruncateAt.END);
        nowPlayingTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        nowRow.addView(nowPlayingTv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        TextView timeTv = new TextView(activity);
        timeTv.setText("00:00 / 00:00");
        timeTv.setTextColor(0xFFA1A1AA);
        timeTv.setTextSize(12f);
        timeTv.setTypeface(Typeface.MONOSPACE);
        timeTv.setPadding(dp(density, 10), 0, 0, 0);
        nowRow.addView(timeTv);

        SeekBar seekBar = new SeekBar(activity);
        seekBar.setMax(1000);
        seekBar.setProgress(0);
        seekBar.setProgressTintList(ColorStateList.valueOf(0xFFFAFAFA));
        seekBar.setProgressBackgroundTintList(ColorStateList.valueOf(0xFF2E2E36));
        seekBar.setThumbTintList(ColorStateList.valueOf(0xFFFAFAFA));
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sbLp.topMargin = dp(density, 10);
        sbLp.bottomMargin = dp(density, 12);
        ctrlCard.addView(seekBar, sbLp);

        // 主控行：-5s | 播放/暂停 | +5s
        LinearLayout mainCtrlRow = new LinearLayout(activity);
        mainCtrlRow.setOrientation(LinearLayout.HORIZONTAL);
        ctrlCard.addView(mainCtrlRow, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        Button back5Btn = makeActionBtn(activity, density, "- 5s", false);
        Button playPauseBtn = makeActionBtn(activity, density, "播放 / 暂停", true);
        Button fwd5Btn = makeActionBtn(activity, density, "+ 5s", false);
        mainCtrlRow.addView(back5Btn, weightLp(density, 1f, 0, 5));
        mainCtrlRow.addView(playPauseBtn, weightLp(density, 1.8f, 5, 5));
        mainCtrlRow.addView(fwd5Btn, weightLp(density, 1f, 5, 0));

        // 辅助行：静音 | 倍速 | 关闭大屏视频
        LinearLayout subCtrlRow = new LinearLayout(activity);
        subCtrlRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams subLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        subLp.topMargin = dp(density, 8);
        ctrlCard.addView(subCtrlRow, subLp);

        Button muteBtn = makeActionBtn(activity, density, "声音 · 开", false);
        Button rateBtn = makeActionBtn(activity, density, "倍速 · 1.0x", false);
        Button stopVideoBtn = makeActionBtn(activity, density, "关闭视频", false);
        stopVideoBtn.setBackground(makeSurface(density, 0xFF3F1114, 0xFF7F1D1D, 10));
        stopVideoBtn.setTextColor(0xFFFCA5A5);
        subCtrlRow.addView(muteBtn, weightLp(density, 1f, 0, 4));
        subCtrlRow.addView(rateBtn, weightLp(density, 1f, 4, 4));
        subCtrlRow.addView(stopVideoBtn, weightLp(density, 1f, 4, 0));

        // 状态变量
        final List<VideoItem> videoItems = new ArrayList<>();
        final String[] activeName = {""};
        final boolean[] isActive = {false};
        final boolean[] isPlaying = {false};
        final boolean[] isMuted = {false};
        final double[] durationSec = {0.0};
        final double[] currentRate = {1.0};
        final boolean[] userSeeking = {false};

        final Runnable renderList = () -> {
            listHost.removeAllViews();
            if (!ScreenCastService.isRunning() || !ScreenCastService.isHandshakeOk()) {
                listHost.addView(makeEmptyView(activity, density, "尚未连接讲台电脑"));
                return;
            }
            if (videoItems.isEmpty()) {
                listHost.addView(makeEmptyView(activity, density,
                        "U 盘 videos/ 文件夹暂无视频\n将 .mp4 / .mov / .webm 放入与启动脚本同级的 videos/ 目录后点右上角「刷新」"));
                return;
            }
            for (VideoItem item : videoItems) {
                boolean current = isActive[0] && item.name.equals(activeName[0]);
                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(density, 14), dp(density, 12), dp(density, 14), dp(density, 12));
                row.setBackground(makeSurface(density,
                        current ? 0xFF18181D : 0xFF111115,
                        current ? 0xFFFAFAFA : 0xFF222228,
                        11));
                row.setClickable(true);
                row.setFocusable(true);
                row.setOnClickListener(v -> {
                    try {
                        JSONObject ex = new JSONObject();
                        ex.put("name", item.name);
                        ScreenCastService.sendUsbVideoCmd("video_open", ex);
                    } catch (Exception ignored) {}
                });

                LinearLayout info = new LinearLayout(activity);
                info.setOrientation(LinearLayout.VERTICAL);
                TextView nameTv = new TextView(activity);
                nameTv.setText(item.name);
                nameTv.setTextColor(0xFFFAFAFA);
                nameTv.setTextSize(13.5f);
                nameTv.setSingleLine(true);
                nameTv.setEllipsize(TextUtils.TruncateAt.END);
                nameTv.setTypeface(Typeface.create("sans-serif-medium", current ? Typeface.BOLD : Typeface.NORMAL));
                info.addView(nameTv);

                TextView metaTv = new TextView(activity);
                metaTv.setText(formatSize(item.size));
                metaTv.setTextColor(0xFF71717A);
                metaTv.setTextSize(11f);
                metaTv.setTypeface(Typeface.MONOSPACE);
                metaTv.setPadding(0, dp(density, 2), 0, 0);
                info.addView(metaTv);

                row.addView(info, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

                TextView badge = new TextView(activity);
                badge.setText(current ? (isPlaying[0] ? "播放中" : "已暂停") : "播放");
                badge.setTextColor(current ? 0xFF09090B : 0xFFD4D4D8);
                badge.setTextSize(11.5f);
                badge.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                badge.setPadding(dp(density, 10), dp(density, 5), dp(density, 10), dp(density, 5));
                badge.setBackground(makeSurface(density,
                        current ? 0xFFFAFAFA : 0xFF1A1A20,
                        current ? 0xFFFAFAFA : 0xFF32323A,
                        8));
                LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                bLp.leftMargin = dp(density, 10);
                row.addView(badge, bLp);

                LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
                rLp.bottomMargin = dp(density, 8);
                listHost.addView(row, rLp);
            }
        };

        final Runnable updateControls = () -> {
            ctrlCard.setAlpha(isActive[0] ? 1.0f : 0.45f);
            nowPlayingTv.setText(isActive[0] && !activeName[0].isEmpty() ? activeName[0] : "点击上方视频在电脑大屏原画开播");
            playPauseBtn.setText(isActive[0] ? (isPlaying[0] ? "暂停" : "继续播放") : "播放 / 暂停");
            muteBtn.setText(isMuted[0] ? "声音 · 静音" : "声音 · 开");
            rateBtn.setText(String.format(Locale.US, "倍速 · %.2gx", currentRate[0]));
        };

        // 绑定按键事件
        refreshBtn.setOnClickListener(v -> {
            if (ScreenCastService.isRunning() && ScreenCastService.isHandshakeOk()) {
                ScreenCastService.requestUsbVideoList();
                ScreenCastService.sendUsbVideoCmd("video_status", null);
            }
        });

        playPauseBtn.setOnClickListener(v -> ScreenCastService.sendUsbVideoCmd("video_toggle", null));
        back5Btn.setOnClickListener(v -> {
            try {
                JSONObject ex = new JSONObject();
                ex.put("delta", -5.0);
                ScreenCastService.sendUsbVideoCmd("video_seek_rel", ex);
            } catch (Exception ignored) {}
        });
        fwd5Btn.setOnClickListener(v -> {
            try {
                JSONObject ex = new JSONObject();
                ex.put("delta", 5.0);
                ScreenCastService.sendUsbVideoCmd("video_seek_rel", ex);
            } catch (Exception ignored) {}
        });
        muteBtn.setOnClickListener(v -> ScreenCastService.sendUsbVideoCmd("video_mute", null));
        rateBtn.setOnClickListener(v -> {
            int idx = 0;
            for (int i = 0; i < RATES.length; i++) {
                if (Math.abs(RATES[i] - currentRate[0]) < 0.05) {
                    idx = (i + 1) % RATES.length;
                    break;
                }
            }
            try {
                JSONObject ex = new JSONObject();
                ex.put("rate", RATES[idx]);
                ScreenCastService.sendUsbVideoCmd("video_rate", ex);
            } catch (Exception ignored) {}
        });
        stopVideoBtn.setOnClickListener(v -> ScreenCastService.sendUsbVideoCmd("video_close", null));

        seekBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int progress, boolean fromUser) {
                if (fromUser && durationSec[0] > 0) {
                    double target = durationSec[0] * (progress / 1000.0);
                    timeTv.setText(formatTime(target) + " / " + formatTime(durationSec[0]));
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { userSeeking[0] = true; }
            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                userSeeking[0] = false;
                if (durationSec[0] > 0) {
                    double target = durationSec[0] * (sb.getProgress() / 1000.0);
                    try {
                        JSONObject ex = new JSONObject();
                        ex.put("time", target);
                        ScreenCastService.sendUsbVideoCmd("video_seek", ex);
                    } catch (Exception ignored) {}
                }
            }
        });

        ScreenCastService.UsbVideoListener listener = new ScreenCastService.UsbVideoListener() {
            @Override
            public void onVideoList(String dir, JSONArray videos) {
                if (!dlg.isShowing()) return;
                videoItems.clear();
                for (int i = 0; i < videos.length(); i++) {
                    JSONObject o = videos.optJSONObject(i);
                    if (o == null) continue;
                    String n = o.optString("name", "");
                    long sz = o.optLong("size", 0L);
                    if (!n.isEmpty()) videoItems.add(new VideoItem(n, sz));
                }
                renderList.run();
            }

            @Override
            public void onVideoState(JSONObject state) {
                if (!dlg.isShowing() || state == null) return;
                boolean prevActive = isActive[0];
                String prevName = activeName[0];
                boolean prevPlay = isPlaying[0];

                isActive[0] = state.optBoolean("active", false);
                activeName[0] = state.optString("name", "");
                isPlaying[0] = state.optBoolean("playing", false);
                isMuted[0] = state.optBoolean("muted", false);
                currentRate[0] = state.optDouble("rate", 1.0);
                double cur = state.optDouble("currentTime", 0.0);
                double dur = state.optDouble("duration", 0.0);
                durationSec[0] = dur;

                if (!userSeeking[0]) {
                    timeTv.setText(formatTime(cur) + " / " + formatTime(dur));
                    seekBar.setProgress(dur > 0 ? (int) Math.round(Math.min(1.0, cur / dur) * 1000.0) : 0);
                }
                updateControls.run();
                if (prevActive != isActive[0] || prevPlay != isPlaying[0] || !prevName.equals(activeName[0])) {
                    renderList.run();
                }
            }
        };

        dlg.setOnDismissListener(d -> ScreenCastService.setUsbVideoListener(null));
        dlg.setContentView(box);
        Window win = dlg.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.setDimAmount(0.78f);
            win.setLayout(dlgW, WindowManager.LayoutParams.WRAP_CONTENT);
        }

        if (live) {
            listHost.addView(makeEmptyView(activity, density, "正在扫描 U 盘 videos/ 文件夹..."));
        } else {
            listHost.addView(makeEmptyView(activity, density, "请先连接讲台电脑"));
        }
        updateControls.run();
        dlg.show();

        ScreenCastService.setUsbVideoListener(listener);
        if (live) {
            ScreenCastService.requestUsbVideoList();
            ScreenCastService.sendUsbVideoCmd("video_status", null);
        }
    }

    private static TextView makeEmptyView(Activity act, float d, String text) {
        TextView tv = new TextView(act);
        tv.setText(text);
        tv.setTextColor(0xFF71717A);
        tv.setTextSize(12.5f);
        tv.setLineSpacing(dp(d, 4), 1f);
        tv.setGravity(Gravity.CENTER);
        tv.setPadding(dp(d, 16), dp(d, 38), dp(d, 16), dp(d, 38));
        tv.setBackground(makeSurface(d, 0xFF0E0E12, 0xFF1F1F25, 12));
        return tv;
    }

    private static Button makeCompactBtn(Activity act, float d, String text, int fill, int stroke, int textColor) {
        Button b = new Button(act);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12f);
        b.setTextColor(textColor);
        b.setBackground(makeSurface(d, fill, stroke, 9));
        b.setPadding(dp(d, 13), dp(d, 7), dp(d, 13), dp(d, 7));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        return b;
    }

    private static Button makeActionBtn(Activity act, float d, String text, boolean primary) {
        Button b = new Button(act);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13f);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setTextColor(primary ? 0xFF09090B : 0xFFE4E4E7);
        b.setBackground(makeSurface(d, primary ? 0xFFFAFAFA : 0xFF19191F, primary ? 0xFFFAFAFA : 0xFF2D2D35, 10));
        b.setPadding(dp(d, 8), dp(d, 11), dp(d, 8), dp(d, 11));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        return b;
    }

    private static LinearLayout.LayoutParams weightLp(float d, float weight, int leftDp, int rightDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, weight);
        lp.leftMargin = dp(d, leftDp);
        lp.rightMargin = dp(d, rightDp);
        return lp;
    }

    private static GradientDrawable makeSurface(float d, int fill, int stroke, int radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setStroke(dp(d, 1), stroke);
        g.setCornerRadius(dp(d, radiusDp));
        return g;
    }

    private static String formatTime(double sec) {
        if (Double.isNaN(sec) || Double.isInfinite(sec) || sec < 0) sec = 0;
        int total = (int) Math.floor(sec);
        int m = total / 60;
        int s = total % 60;
        return String.format(Locale.US, "%02d:%02d", m, s);
    }

    private static String formatSize(long bytes) {
        if (bytes < 1024L * 1024L) {
            return String.format(Locale.US, "%.1f KB", bytes / 1024.0);
        }
        return String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    private static int dp(float density, int v) {
        return Math.round(v * density);
    }
}
