package com.mai.keywake;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * KeyWake 本地无障碍「切窗防露底」守护服务：
 * - 仅监听 TYPE_WINDOW_STATE_CHANGED（canRetrieveWindowContent=false，绝不读取屏幕文字）；
 * - 投屏期间当用户从底部上划进入系统多任务卡片视图（Recents/Overview）、退回平板桌面、
 *   或下拉系统通知/控制中心时，5ms 内自动通知电脑大屏切入 WAITING FOR SIGNAL 隐私黑屏；
 * - 点进任意目标 App 后立即解除黑屏，全程无感防露底。
 */
public class PrivacyGuardService extends AccessibilityService {

    private static final Set<String> LAUNCHER_PACKAGES = new HashSet<>(Arrays.asList(
            "com.android.launcher",
            "com.android.launcher3",
            "com.oppo.launcher",
            "com.oplus.launcher",
            "com.oneplus.launcher",
            "com.realme.launcher",
            "com.miui.home",
            "com.huawei.android.launcher",
            "com.hihonor.android.launcher",
            "com.sec.android.app.launcher",
            "com.google.android.apps.nexuslauncher",
            "com.vivo.launcher",
            "com.bbk.launcher2"
    ));

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }
        if (!ScreenCastService.isRunning()) {
            return;
        }
        CharSequence pkgCs = event.getPackageName();
        CharSequence clsCs = event.getClassName();
        String pkg = pkgCs != null ? pkgCs.toString().toLowerCase() : "";
        String cls = clsCs != null ? clsCs.toString().toLowerCase() : "";
        if (pkg.isEmpty()) return;

        // 忽略输入法、音量条、系统 Toast 等非全屏透明浮层，绝不在打字或调音量时误黑屏
        if (pkg.contains("inputmethod")
                || pkg.contains("keyboard")
                || pkg.contains("ime")
                || cls.contains("inputmethod")
                || cls.contains("volume")
                || cls.contains("toast")) {
            return;
        }

        // KeyWake 自身：MainActivity 由 onResume/onStop 管理，PresenterActivity 必须保持清晰不黑屏
        if (pkg.equals(getPackageName().toLowerCase())) {
            if (cls.contains("presenteractivity")) {
                ScreenCastService.setPrivacyGuardActive(false);
            }
            return;
        }

        // 1. 系统桌面与多任务卡片视图（OPPO ColorOS / 原生 Android / 主流国产系统）
        boolean isLauncherOrRecents = LAUNCHER_PACKAGES.contains(pkg)
                || pkg.contains("launcher")
                || cls.contains("recents")
                || cls.contains("recentapps")
                || cls.contains("recenttasks")
                || cls.contains("overview")
                || cls.contains("quickstep");

        // 2. SystemUI 下的多任务/通知栏/控制中心/任务切换器
        boolean isSystemUiOverlay = "com.android.systemui".equals(pkg)
                && (cls.contains("recents")
                || cls.contains("recent")
                || cls.contains("overview")
                || cls.contains("shade")
                || cls.contains("status")
                || cls.contains("control")
                || cls.contains("panel")
                || cls.contains("qs")
                || cls.contains("task"));

        if (isLauncherOrRecents || isSystemUiOverlay) {
            ScreenCastService.setPrivacyGuardActive(true);
            return;
        }

        // 忽略其他 SystemUI 轻量弹窗（如权限提示、截图悬浮条等），切进真实目标 App 时立即解除黑屏
        if ("com.android.systemui".equals(pkg)) {
            return;
        }

        ScreenCastService.setPrivacyGuardActive(false);
    }

    @Override
    public void onInterrupt() {
        ScreenCastService.setPrivacyGuardActive(false);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        ScreenCastService.setPrivacyGuardActive(false);
    }

    /** 检查用户是否已在系统无障碍设置中启用 KeyWake 切窗防露底服务 */
    public static boolean isEnabled(Context ctx) {
        if (ctx == null) return false;
        try {
            String enabled = Settings.Secure.getString(
                    ctx.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null || enabled.isEmpty()) return false;
            ComponentName cn = new ComponentName(ctx, PrivacyGuardService.class);
            String full = cn.flattenToString().toLowerCase();
            String shortName = cn.flattenToShortString().toLowerCase();
            String lower = enabled.toLowerCase();
            return lower.contains(full) || lower.contains(shortName);
        } catch (Exception e) {
            return false;
        }
    }
}
