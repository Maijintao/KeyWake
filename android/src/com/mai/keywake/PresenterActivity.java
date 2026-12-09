package com.mai.keywake;

import android.app.Activity;
import android.app.Dialog;
import android.app.Presentation;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.pdf.PdfRenderer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.OpenableColumns;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;

/**
 * KeyWake v1.1 纯净演讲者控制台（专注 PPTX / PDF / HTML 答辩演示）：
 * - 左半屏预览当前页 + 下一页缩略图 + 触控激光笔；右半屏大字号逐页演讲稿 + 计时器；
 * - 电脑大屏通过独立 16:9 满血虚拟副屏 Presentation（标准桌面 1920x1080 CSS 视口，2K/3K 60FPS）直出，
 *   并自动切为「完整满屏不裁切」比例，一字不裁、绝不显示右侧演讲稿！
 */
public class PresenterActivity extends Activity {

    private static final int REQ_PICK_DECK = 9201;
    private static final int REQ_PICK_NOTES = 9202;
    private static final int REQ_EXPORT_HTML = 9203;

    private static final int DECK_NONE = 0;
    private static final int DECK_PDF = 1;
    private static final int DECK_HTML = 2;
    private static final int DECK_PPTX = 3;

    private final Handler ui = new Handler(Looper.getMainLooper());

    private int deckType = DECK_NONE;
    private String deckName = "";
    private Uri currentDeckUri = null;
    private String currentDeckKey = "";
    private String htmlContent = "";
    private final List<String> pptxHtmlPages = new ArrayList<>();

    private ParcelFileDescriptor pdfFd;
    private PdfRenderer pdfRenderer;
    private int pdfPageCount = 0;
    private int currentPage = 0;
    private Bitmap currentSlideBitmap;
    private Bitmap nextSlideBitmap;

    private final List<String> notes = new ArrayList<>();
    private String fullScript = "";
    private boolean fullScriptMode = false;
    private boolean deckRestoredSavedNotes = false;
    private String notesSourceName = "";
    private float notesFontSize = 20f;
    private int prevRemoteScale = 1;

    // 演讲倒计时 / 正计时（跟随课件文件独立保存，支持预警震动与边缘轻闪）
    private int timerTotalSec = 0;       // 0 表示正计时；>0 表示答辩倒计时总秒数
    private int timerWarnSec = 60;       // 剩余秒数预警阈值（默认 60 秒，0 表示不预警）
    private boolean warnTriggered = false;
    private boolean overtimeTriggered = false;
    private boolean timerRunning = false;
    private long timerBaseMs = 0L;
    private long timerElapsedMs = 0L;
    private View edgeFlashOverlay;
    private final Runnable timerTick = new Runnable() {
        @Override
        public void run() {
            if (!timerRunning) return;
            updateTimerDisplayAndAlerts();
            ui.postDelayed(this, 250L);
        }
    };

    // 独立 16:9 满血副屏 Presentation
    private StagePresentation stagePresentation;
    private int stageWidth = 1920;
    private int stageHeight = 1080;

    // 激光笔与红色手写笔状态（互斥）
    private boolean laserEnabled = false;
    private boolean drawEnabled = false;
    private long lastLaserSendMs = 0L;
    private long lastDrawSendMs = 0L;

    // UI 控件
    private LinearLayout leftPane, rightPane;
    private boolean stageExpanded = false;
    private ExpandIconButton expandStageBtn;
    private Button timerBtn, laserBtn, drawBtn, clearDrawBtn, sharpQuickBtn, notesModeBtn;
    private TextView modeStatusPill, inlineTipBar;
    private FrameLayout previewStageBox;
    private ImageView pdfPreviewView, nextPreviewView;
    private WebView htmlPreviewWebView;
    private TextView previewPlaceholder, pageIndicatorText, nextPreviewLabel;
    private LaserOverlayView previewLaserView;
    private TextView notesHeaderText, notesBodyText;
    private ScrollView notesScrollView;

    private final Runnable hideTipTask = () -> {
        if (inlineTipBar != null) inlineTipBar.setVisibility(View.GONE);
    };

    private final BroadcastReceiver castStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshCastPill();
        }
    };

    private final ScreenCastService.StageDisplayListener stageListener = (display, width, height) -> {
        if (isFinishing() || isDestroyed()) return;
        stageWidth = width > 0 ? width : 1920;
        stageHeight = height > 0 ? height : 1080;
        attachStagePresentation(display);
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (getWindow() != null) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            getWindow().setStatusBarColor(0xFF000000);
            getWindow().setNavigationBarColor(0xFF000000);
        }

        prevRemoteScale = ScreenCastService.getRemoteScale();
        notesFontSize = PresenterNotesParser.loadFontSize(this);
        PresenterNotesParser.NotesBundle savedBundle = PresenterNotesParser.loadBundleForDeck(this, "");
        if (savedBundle.found) {
            notes.addAll(savedBundle.pages);
            fullScript = savedBundle.fullScript;
            fullScriptMode = savedBundle.fullMode;
            timerTotalSec = savedBundle.timerTotalSec;
            timerWarnSec = savedBundle.timerWarnSec;
            notesSourceName = savedBundle.sourceName;
        } else {
            notes.add("欢迎使用 KeyWake 演讲者模式！\n\n"
                    + "• 点左上角「打开课件」加载 PPTX / PDF / HTML，平时离线即可彩排并自动按课件记住讲稿。\n"
                    + "• 打开 .pptx 会自动提取 PPT 演讲者备注；PDF / HTML 可点右上角「导入讲稿」直接粘贴整篇演讲稿，支持「通篇提词」或「逐页同步」。");
        }

        buildUi();
        renderNotesForCurrentPage();
        refreshCastPill();

        if (ScreenCastService.isRunning()) {
            // 进入演讲者模式立刻解除主控页隐私遮罩，并将电脑大屏切为 0=完整满屏（contain）
            ScreenCastService.setMainUiVisible(false);
            ScreenCastService.setRemoteScaleDirect(0);
            ScreenCastService.sendCropCmd(false, 0f, 0f, 1f, 1f, "");
            ScreenCastService.setStageMode(true, stageListener);
        }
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
        if (ScreenCastService.isRunning()) {
            ScreenCastService.setStageMode(true, stageListener);
        }
        refreshCastPill();
    }

    @Override
    protected void onPause() {
        super.onPause();
        try { unregisterReceiver(castStateReceiver); } catch (Exception ignored) {}
    }

    @Override
    protected void onDestroy() {
        timerRunning = false;
        ui.removeCallbacks(timerTick);
        ui.removeCallbacks(hideTipTask);
        dismissStagePresentation();
        if (ScreenCastService.isRunning()) {
            ScreenCastService.sendDrawCmd("clear", 0f, 0f);
            ScreenCastService.sendHtmlCloseCmd();
            ScreenCastService.setStageMode(false, null);
            ScreenCastService.setRemoteScaleDirect(prevRemoteScale);
        }
        closePdfResources();
        if (htmlPreviewWebView != null) {
            try { htmlPreviewWebView.destroy(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    // ==================== UI 构建 ====================

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF000000);
        root.setPadding(dp(16), dp(22), dp(16), dp(14));

        // 1. 顶部极简剧场状态栏
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(dp(2), 0, dp(2), dp(12));
        root.addView(topBar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        topBar.addView(makeSmallBtn("← 返回", false, v -> finish()), marginLp(0, 0, 12, 0));

        TextView brand = new TextView(this);
        brand.setText("KEYWAKE  PRESENTER");
        brand.setTextColor(0xFFFAFAFA);
        brand.setTextSize(13.5f);
        brand.setLetterSpacing(0.18f);
        brand.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        topBar.addView(brand, marginLp(0, 0, 8, 0));

        View spacer = new View(this);
        topBar.addView(spacer, new LinearLayout.LayoutParams(0, 1, 1f));

        modeStatusPill = new TextView(this);
        modeStatusPill.setTextColor(0xFFD4D4D8);
        modeStatusPill.setTextSize(11.5f);
        modeStatusPill.setTypeface(Typeface.MONOSPACE);
        modeStatusPill.setPadding(dp(12), dp(6), dp(12), dp(6));
        modeStatusPill.setBackground(surfaceBg(0xFF0E0E12, 0xFF27272E, 10));
        topBar.addView(modeStatusPill, marginLp(0, 0, 8, 0));

        topBar.addView(makeSmallBtn("U 盘视频", false, v -> UsbVideoDialog.show(this)), marginLp(0, 0, 8, 0));

        timerBtn = makeSmallBtn("00:00", false, v -> toggleTimer());
        timerBtn.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        timerBtn.setOnLongClickListener(v -> {
            showTimerConfigDialog();
            return true;
        });
        topBar.addView(timerBtn, marginLp(0, 0, 0, 0));

        // 顶部内嵌极简提示条（黑底细边，杜绝系统 Toast 黑块）
        inlineTipBar = new TextView(this);
        inlineTipBar.setTextColor(0xFFFAFAFA);
        inlineTipBar.setTextSize(12f);
        inlineTipBar.setPadding(dp(14), dp(8), dp(14), dp(8));
        inlineTipBar.setVisibility(View.GONE);
        root.addView(inlineTipBar, marginLp(0, 0, 0, 10));

        // 2. 主体双栏（左 50% 演示舞台 + 右 50% 演讲稿）
        LinearLayout splitRow = new LinearLayout(this);
        splitRow.setOrientation(LinearLayout.HORIZONTAL);
        root.addView(splitRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        leftPane = new LinearLayout(this);
        leftPane.setOrientation(LinearLayout.VERTICAL);
        leftPane.setPadding(dp(14), dp(14), dp(14), dp(14));
        leftPane.setBackground(surfaceBg(0xFF0B0B0E, 0xFF202026, 14));
        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        leftLp.rightMargin = dp(10);
        splitRow.addView(leftPane, leftLp);

        buildLeftStagePane(leftPane);

        rightPane = new LinearLayout(this);
        rightPane.setOrientation(LinearLayout.VERTICAL);
        rightPane.setPadding(dp(16), dp(14), dp(16), dp(14));
        rightPane.setBackground(surfaceBg(0xFF0B0B0E, 0xFF202026, 14));
        LinearLayout.LayoutParams rightLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f);
        splitRow.addView(rightPane, rightLp);

        buildNotesRightPane(rightPane);

        // 最外层叠加透明边缘红闪提示层（仅平板本地可见，预警/到点时四周柔和轻闪，不拦截触摸）
        FrameLayout outerHost = new FrameLayout(this);
        outerHost.addView(root, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        edgeFlashOverlay = new View(this);
        GradientDrawable flashFrame = new GradientDrawable();
        flashFrame.setColor(Color.TRANSPARENT);
        flashFrame.setStroke(dp(5), 0xFFE52521);
        edgeFlashOverlay.setBackground(flashFrame);
        edgeFlashOverlay.setAlpha(0f);
        edgeFlashOverlay.setVisibility(View.GONE);
        outerHost.addView(edgeFlashOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        setContentView(outerHost);
        updateTimerDisplayAndAlerts();
    }

    private void buildLeftStagePane(LinearLayout leftPane) {
        LinearLayout deckTools = new LinearLayout(this);
        deckTools.setOrientation(LinearLayout.HORIZONTAL);
        deckTools.setGravity(Gravity.CENTER_VERTICAL);
        leftPane.addView(deckTools, marginLp(0, 0, 0, 10));

        deckTools.addView(makeSmallBtn("打开课件", true, v -> pickDeckFile()), marginLp(0, 0, 6, 0));
        laserBtn = makeSmallBtn("激光笔 · 关", false, v -> {
            laserEnabled = !laserEnabled;
            if (laserEnabled && drawEnabled) {
                drawEnabled = false;
                updateDrawToolButtons();
            }
            updateDrawToolButtons();
            if (!laserEnabled) updateLaserNormalized(-1f, -1f);
            showTip(laserEnabled ? "激光笔已开启：在左侧画面按住拖动同步到大屏" : "已关闭激光笔", false);
        });
        deckTools.addView(laserBtn, marginLp(0, 0, 6, 0));

        drawBtn = makeSmallBtn("画笔 · 关", false, v -> {
            drawEnabled = !drawEnabled;
            if (drawEnabled && laserEnabled) {
                laserEnabled = false;
                updateLaserNormalized(-1f, -1f);
            }
            updateDrawToolButtons();
            showTip(drawEnabled ? "红色手写笔已开启：直接在左侧画面圈画重点（翻页自动清屏）" : "已关闭红色手写笔", false);
        });
        deckTools.addView(drawBtn, marginLp(0, 0, 6, 0));

        clearDrawBtn = makeSmallBtn("清屏", false, v -> {
            clearAllDrawings();
            showTip("已清除当前页红色标注", false);
        });
        deckTools.addView(clearDrawBtn, marginLp(0, 0, 0, 0));

        // 左侧 16:9 居中预览容器（纯黑画框 + 极细边线）
        FrameLayout previewOuter = new FrameLayout(this);
        previewOuter.setBackground(surfaceBg(0xFF000000, 0xFF1E1E24, 10));
        LinearLayout.LayoutParams stageLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        stageLp.bottomMargin = dp(10);
        leftPane.addView(previewOuter, stageLp);

        previewStageBox = new FrameLayout(this);
        previewStageBox.setBackgroundColor(Color.BLACK);
        FrameLayout.LayoutParams innerLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER);
        previewOuter.addView(previewStageBox, innerLp);

        // 动态约束 previewStageBox 为严格 16:9，并同步更新左侧预览 WebView 的缩放比例
        previewOuter.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or_, ob) -> {
            int pw = r - l;
            int ph = b - t;
            if (pw <= 0 || ph <= 0) return;
            int targetW = pw;
            int targetH = Math.round(pw * 9f / 16f);
            if (targetH > ph) {
                targetH = ph;
                targetW = Math.round(ph * 16f / 9f);
            }
            ViewGroup.LayoutParams lp = previewStageBox.getLayoutParams();
            if (lp.width != targetW || lp.height != targetH) {
                lp.width = targetW;
                lp.height = targetH;
                previewStageBox.setLayoutParams(lp);
                applyPreviewWebScale(targetW);
            }
        });

        pdfPreviewView = new ImageView(this);
        pdfPreviewView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        pdfPreviewView.setVisibility(View.GONE);
        previewStageBox.addView(pdfPreviewView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        htmlPreviewWebView = createConfiguredWebView(this, true);
        htmlPreviewWebView.setVisibility(View.GONE);
        previewStageBox.addView(htmlPreviewWebView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        previewPlaceholder = new TextView(this);
        previewPlaceholder.setText("KEYWAKE STAGE\n\n点击「打开课件」选择 PPTX / PDF / HTML\n大屏将以标准 16:9 满血输出，右侧讲稿仅你可见");
        previewPlaceholder.setTextColor(0xFF71717A);
        previewPlaceholder.setTextSize(13f);
        previewPlaceholder.setLineSpacing(dp(5), 1f);
        previewPlaceholder.setGravity(Gravity.CENTER);
        previewPlaceholder.setPadding(dp(20), dp(20), dp(20), dp(20));
        previewStageBox.addView(previewPlaceholder, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        previewLaserView = new LaserOverlayView(this);
        previewLaserView.setOnTouchListener((v, ev) -> {
            if (!laserEnabled && !drawEnabled) return false;
            int w = v.getWidth(), h = v.getHeight();
            if (w <= 0 || h <= 0) return false;
            int action = ev.getActionMasked();
            float nx = Math.max(0f, Math.min(1f, ev.getX() / w));
            float ny = Math.max(0f, Math.min(1f, ev.getY() / h));
            if (drawEnabled) {
                if (action == MotionEvent.ACTION_DOWN) {
                    handleDrawNormalized("start", nx, ny);
                    return true;
                } else if (action == MotionEvent.ACTION_MOVE) {
                    handleDrawNormalized("move", nx, ny);
                    return true;
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    handleDrawNormalized("end", nx, ny);
                    return true;
                }
                return false;
            }
            if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
                updateLaserNormalized(nx, ny);
                return true;
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                updateLaserNormalized(-1f, -1f);
                return true;
            }
            return false;
        });
        previewStageBox.addView(previewLaserView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // 课件预览区右下角：极简展开/收起按钮（纯本地放大课件隐藏讲稿，忘词时再点一下立刻看稿，大屏完全不受影响）
        expandStageBtn = new ExpandIconButton(this);
        expandStageBtn.setOnClickListener(v -> toggleStageExpanded());
        FrameLayout.LayoutParams expLp = new FrameLayout.LayoutParams(dp(34), dp(34), Gravity.BOTTOM | Gravity.END);
        expLp.rightMargin = dp(10);
        expLp.bottomMargin = dp(10);
        previewOuter.addView(expandStageBtn, expLp);

        // 底部区域：下一页缩略预览 + 翻页大按钮
        LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        bottomRow.setGravity(Gravity.CENTER_VERTICAL);
        leftPane.addView(bottomRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(88)));

        LinearLayout nextBox = new LinearLayout(this);
        nextBox.setOrientation(LinearLayout.VERTICAL);
        nextBox.setBackground(surfaceBg(0xFF060608, 0xFF202026, 10));
        nextBox.setPadding(dp(6), dp(4), dp(6), dp(4));
        LinearLayout.LayoutParams nextLp = new LinearLayout.LayoutParams(dp(128), ViewGroup.LayoutParams.MATCH_PARENT);
        nextLp.rightMargin = dp(10);
        bottomRow.addView(nextBox, nextLp);

        nextPreviewLabel = new TextView(this);
        nextPreviewLabel.setText("NEXT SLIDE");
        nextPreviewLabel.setTextColor(0xFF71717A);
        nextPreviewLabel.setTextSize(9.5f);
        nextPreviewLabel.setLetterSpacing(0.1f);
        nextPreviewLabel.setTypeface(Typeface.MONOSPACE);
        nextBox.addView(nextPreviewLabel);

        nextPreviewView = new ImageView(this);
        nextPreviewView.setScaleType(ImageView.ScaleType.FIT_CENTER);
        nextBox.addView(nextPreviewView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        LinearLayout navCol = new LinearLayout(this);
        navCol.setOrientation(LinearLayout.VERTICAL);
        navCol.setGravity(Gravity.CENTER);
        bottomRow.addView(navCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

        pageIndicatorText = new TextView(this);
        pageIndicatorText.setText("第 1 页 · 未加载课件");
        pageIndicatorText.setTextColor(0xFFA1A1AA);
        pageIndicatorText.setTextSize(12f);
        pageIndicatorText.setGravity(Gravity.CENTER);
        navCol.addView(pageIndicatorText, marginLp(0, 0, 0, 8));

        LinearLayout navBtns = new LinearLayout(this);
        navBtns.setOrientation(LinearLayout.HORIZONTAL);
        navCol.addView(navBtns, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Button prevBtn = makeActionBtn("上一页", false, v -> stepPage(-1));
        Button nextBtn = makeActionBtn("下一页", true, v -> stepPage(1));
        LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        pLp.rightMargin = dp(8);
        navBtns.addView(prevBtn, pLp);
        navBtns.addView(nextBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
    }

    private void buildNotesRightPane(LinearLayout rightPane) {
        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        rightPane.addView(headRow, marginLp(0, 0, 0, 10));

        notesHeaderText = new TextView(this);
        notesHeaderText.setText("第 1 页演讲稿");
        notesHeaderText.setTextColor(0xFFFAFAFA);
        notesHeaderText.setTextSize(14.5f);
        notesHeaderText.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        headRow.addView(notesHeaderText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        notesModeBtn = makeSmallBtn(fullScriptMode ? "通篇" : "逐页", false, v -> {
            fullScriptMode = !fullScriptMode;
            persistCurrentDeckNotes();
            renderNotesForCurrentPage();
            showTip(fullScriptMode ? "已切至通篇提词模式（自由滚动，翻页不跳动）" : "已切至逐页同步模式（随课件翻页自动切换）", false);
        });
        headRow.addView(notesModeBtn, marginLp(4, 0, 5, 0));
        headRow.addView(makeSmallBtn("导入讲稿", false, v -> showImportNotesDialog()), marginLp(0, 0, 5, 0));
        headRow.addView(makeSmallBtn("编辑", false, v -> showEditNoteDialog()), marginLp(0, 0, 5, 0));
        headRow.addView(makeSmallBtn("A-", false, v -> adjustFontSize(-2f)), marginLp(0, 0, 5, 0));
        headRow.addView(makeSmallBtn("A+", false, v -> adjustFontSize(2f)), marginLp(0, 0, 0, 0));

        LinearLayout quickRow = new LinearLayout(this);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        quickRow.setGravity(Gravity.CENTER_VERTICAL);
        rightPane.addView(quickRow, marginLp(0, 0, 0, 10));

        sharpQuickBtn = makeSmallBtn("锐化 · 关", false, v -> {
            boolean next = !ScreenCastService.isRemoteSharp();
            ScreenCastService.setRemoteSharpDirect(next);
            showTip(next ? "已开启大屏 CAS 超清锐化" : "已关闭大屏锐化", false);
        });
        quickRow.addView(sharpQuickBtn, marginLp(0, 0, 6, 0));

        quickRow.addView(makeSmallBtn("电脑全屏", false, v -> {
            Intent i = new Intent(this, ScreenCastService.class);
            i.setAction(ScreenCastService.ACTION_REMOTE_CMD);
            i.putExtra("cmd", "fullscreen");
            startService(i);
            showTip("已发送：切换讲台电脑全屏", false);
        }), marginLp(0, 0, 6, 0));

        quickRow.addView(makeSmallBtn("显示比例", false, v -> {
            Intent i = new Intent(this, ScreenCastService.class);
            i.setAction(ScreenCastService.ACTION_REMOTE_CMD);
            i.putExtra("cmd", "scale");
            startService(i);
            showTip("已切换大屏铺满比例", false);
        }), marginLp(0, 0, 0, 0));

        notesScrollView = new ScrollView(this);
        notesScrollView.setBackground(surfaceBg(0xFF050507, 0xFF1C1C22, 12));
        notesScrollView.setPadding(dp(18), dp(16), dp(18), dp(16));
        LinearLayout.LayoutParams nsLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        rightPane.addView(notesScrollView, nsLp);

        notesBodyText = new TextView(this);
        notesBodyText.setTextColor(0xFFFAFAFA);
        notesBodyText.setTextSize(notesFontSize);
        notesBodyText.setLineSpacing(dp(9), 1.18f);
        notesBodyText.setTextIsSelectable(true);
        notesScrollView.addView(notesBodyText, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    /**
     * 让左侧 16:9 预览小窗内的 WebView 以 1920px 桌面逻辑宽度等比缩放到当前小窗宽度，
     * 保证平板左侧小窗看到的排版与电脑大屏（1920x1080 16:9 副屏）100% 一致、不挤爆、不切字！
     */
    private void applyPreviewWebScale(int previewPixelWidth) {
        if (htmlPreviewWebView == null || previewPixelWidth <= 0) return;
        int scalePct = Math.max(15, Math.min(100, Math.round(previewPixelWidth * 100f / 1920f)));
        htmlPreviewWebView.setInitialScale(scalePct);
    }

    /**
     * 为本地 HTML 注入标准桌面 1920x1080 viewport meta，避免手机/平板默认窄视口把桌面幻灯片撑爆裁边。
     */
    private static String normalizeDesktopSlideHtml(String rawHtml, boolean forPreview) {
        if (rawHtml == null || rawHtml.isEmpty()) return "";
        String vpTag = "<meta name=\"viewport\" content=\"width=1920,initial-scale=1.0,user-scalable=no\"/>";
        // 移除原有移动端 width=device-width viewport，统一使用标准桌面 1920 宽画幅
        String cleaned = rawHtml.replaceAll("(?i)<meta\\s+[^>]*name\\s*=\\s*[\"']viewport[\"'][^>]*>", "");
        int headIdx = cleaned.toLowerCase().indexOf("<head>");
        if (headIdx >= 0) {
            return cleaned.substring(0, headIdx + 6) + vpTag + cleaned.substring(headIdx + 6);
        }
        return vpTag + cleaned;
    }

    private void refreshCastPill() {
        boolean live = ScreenCastService.isRunning() && ScreenCastService.isHandshakeOk();
        if (modeStatusPill != null) {
            if (!live) {
                modeStatusPill.setText("OFFLINE · 排练");
                modeStatusPill.setTextColor(0xFF71717A);
            } else if (deckType == DECK_HTML) {
                modeStatusPill.setText("LIVE · 120Hz 原生直渲");
                modeStatusPill.setTextColor(0xFFFAFAFA);
            } else {
                modeStatusPill.setText("LIVE · 16:9 满血副屏");
                modeStatusPill.setTextColor(0xFFFAFAFA);
            }
        }
        if (sharpQuickBtn != null) {
            boolean sh = ScreenCastService.isRemoteSharp();
            sharpQuickBtn.setText(sh ? "锐化 · 开" : "锐化 · 关");
            styleSmallBtn(sharpQuickBtn, sh);
        }
    }

    // ==================== 独立 16:9 满血副屏 Presentation ====================

    private void attachStagePresentation(Display display) {
        if (display == null) return;
        dismissStagePresentation();
        try {
            stagePresentation = new StagePresentation(this, display);
            stagePresentation.show();
            syncContentToStage();
        } catch (Exception e) {
            showTip("独立副屏初始化失败：" + e.getMessage(), true);
        }
    }

    private void dismissStagePresentation() {
        if (stagePresentation != null) {
            try { stagePresentation.dismiss(); } catch (Exception ignored) {}
            stagePresentation = null;
        }
    }

    private void syncContentToStage() {
        if (stagePresentation == null) return;
        if (deckType == DECK_PDF && currentSlideBitmap != null) {
            stagePresentation.showBitmap(currentSlideBitmap);
        } else if (deckType == DECK_PPTX && currentPage >= 0 && currentPage < pptxHtmlPages.size()) {
            stagePresentation.showHtmlContent(pptxHtmlPages.get(currentPage));
        } else if (deckType == DECK_HTML && !htmlContent.isEmpty()) {
            // HTML 课件由电脑端本地 Chrome 120Hz 原生直渲（平板不再跑第二个副屏 WebView，彻底零卡顿！）
            stagePresentation.showIdleCover("KEYWAKE 演讲者模式");
        } else {
            stagePresentation.showIdleCover("KEYWAKE 演讲者模式");
        }
    }

    private void updateDrawToolButtons() {
        if (laserBtn != null) {
            laserBtn.setText(laserEnabled ? "激光笔 · 开" : "激光笔 · 关");
            if (laserEnabled) {
                laserBtn.setBackground(surfaceBg(0xFF1A0D0E, 0xFFE52521, 9));
                laserBtn.setTextColor(0xFFFCA5A5);
            } else {
                styleSmallBtn(laserBtn, false);
            }
        }
        if (drawBtn != null) {
            drawBtn.setText(drawEnabled ? "画笔 · 开" : "画笔 · 关");
            if (drawEnabled) {
                drawBtn.setBackground(surfaceBg(0xFF1A0D0E, 0xFFE52521, 9));
                drawBtn.setTextColor(0xFFFCA5A5);
            } else {
                styleSmallBtn(drawBtn, false);
            }
        }
    }

    private void handleDrawNormalized(String phase, float nx, float ny) {
        if ("start".equals(phase)) {
            if (previewLaserView != null) previewLaserView.startStroke(nx, ny);
            if (deckType == DECK_HTML) {
                ScreenCastService.sendDrawCmd("start", nx, ny);
            } else if (stagePresentation != null) {
                stagePresentation.startStroke(nx, ny);
            }
            lastDrawSendMs = System.currentTimeMillis();
        } else if ("move".equals(phase)) {
            if (previewLaserView != null) previewLaserView.appendStroke(nx, ny);
            if (deckType == DECK_HTML) {
                long now = System.currentTimeMillis();
                if (now - lastDrawSendMs >= 14L) {
                    lastDrawSendMs = now;
                    ScreenCastService.sendDrawCmd("move", nx, ny);
                }
            } else if (stagePresentation != null) {
                stagePresentation.appendStroke(nx, ny);
            }
        } else if ("end".equals(phase)) {
            if (deckType == DECK_HTML) {
                ScreenCastService.sendDrawCmd("end", nx, ny);
            }
        }
    }

    private void clearAllDrawings() {
        if (previewLaserView != null) previewLaserView.clearStrokes();
        if (stagePresentation != null) stagePresentation.clearStrokes();
        ScreenCastService.sendDrawCmd("clear", 0f, 0f);
    }

    private void updateLaserNormalized(float nx, float ny) {
        if (previewLaserView != null) {
            previewLaserView.setLaserPoint(nx, ny);
        }
        if (deckType == DECK_HTML) {
            long now = System.currentTimeMillis();
            if (nx < 0f || ny < 0f || now - lastLaserSendMs >= 16L) {
                lastLaserSendMs = now;
                ScreenCastService.sendLaserCmd(nx, ny);
            }
            return;
        }
        if (stagePresentation != null) {
            stagePresentation.setLaserPoint(nx, ny);
        }
    }

    // ==================== 文件导入与渲染（PPTX / PDF / HTML / MD） ====================

    private void pickDeckFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                "application/vnd.openxmlformats-officedocument.presentationml.presentation",
                "application/vnd.ms-powerpoint",
                "application/pdf",
                "text/html",
                "application/xhtml+xml",
                "*/*"
        });
        startActivityForResult(i, REQ_PICK_DECK);
    }

    private void exportHtmlWithNotes() {
        if (deckType != DECK_HTML || htmlContent == null || htmlContent.isEmpty()) {
            showTip("请先打开一个 HTML 课件", true);
            return;
        }
        String base = deckName.isEmpty() ? "presentation.html" : deckName;
        String suggested = base.toLowerCase().endsWith(".html")
                ? (base.substring(0, base.length() - 5) + "_含讲稿.html")
                : (base + "_含讲稿.html");
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("text/html");
        i.putExtra(Intent.EXTRA_TITLE, suggested);
        startActivityForResult(i, REQ_EXPORT_HTML);
    }

    private void pickNotesFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_PICK_NOTES);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        String name = queryDisplayName(uri);

        if (requestCode == REQ_PICK_DECK) {
            currentDeckUri = uri;
            currentDeckKey = buildDeckKey(uri, name);
            String lower = name.toLowerCase();
            if (lower.endsWith(".pptx")) {
                loadPptxDeck(uri, name);
            } else if (lower.endsWith(".ppt")) {
                showTip("旧版二进制 .ppt 请另存为 .pptx 或导出 .pdf 再打开", true);
            } else if (lower.endsWith(".pdf")) {
                loadPdfDeck(uri, name);
            } else if (lower.endsWith(".html") || lower.endsWith(".htm")) {
                loadHtmlFileDeck(uri, name);
            } else {
                showTip("支持打开 .pptx / .pdf / .html 演示文件", true);
            }
        } else if (requestCode == REQ_PICK_NOTES) {
            importNotesFromUri(uri, name);
        } else if (requestCode == REQ_EXPORT_HTML) {
            String embedded = PresenterNotesParser.embedNotesIntoHtml(
                    htmlContent, notes, fullScript, fullScriptMode, notesSourceName, timerTotalSec, timerWarnSec);
            if (embedded != null && PresenterNotesParser.writeTextToUri(this, uri, embedded)) {
                htmlContent = embedded;
                currentDeckUri = uri;
                showTip("已导出含讲稿的 HTML：" + name + "（拷到任意设备打开自动带稿）", false);
            } else {
                showTip("导出含讲稿 HTML 失败，请重试", true);
            }
        }
    }

    private void loadPptxDeck(Uri uri, String name) {
        showTip("正在解析 PPTX 幻灯片与演讲者备注：" + name + "...", false);
        new Thread(() -> {
            try {
                PptxSlideParser.DeckData parsed = PptxSlideParser.parse(this, uri);
                ui.post(() -> {
                    if (parsed.slideCount <= 0) {
                        showTip("未能从 " + name + " 解析出幻灯片页面", true);
                        return;
                    }
                    closePdfResources();
                    ScreenCastService.sendHtmlCloseCmd();
                    pptxHtmlPages.clear();
                    pptxHtmlPages.addAll(parsed.slideHtmlPages);
                    deckType = DECK_PPTX;
                    deckName = name;
                    currentPage = 0;

                    boolean restored = restoreSavedNotesForDeck(currentDeckKey);
                    if (!restored && !parsed.notes.isEmpty()) {
                        boolean hasAnyNote = false;
                        for (String n : parsed.notes) {
                            if (n != null && !n.trim().isEmpty()) {
                                hasAnyNote = true;
                                break;
                            }
                        }
                        if (hasAnyNote) {
                            notes.clear();
                            notes.addAll(parsed.notes);
                            fullScript = joinNotesList(parsed.notes);
                            fullScriptMode = false;
                            notesSourceName = name + " (PPTX备注)";
                            persistCurrentDeckNotes();
                        }
                    }

                    previewPlaceholder.setVisibility(View.GONE);
                    pdfPreviewView.setVisibility(View.GONE);
                    htmlPreviewWebView.setVisibility(View.VISIBLE);
                    applyPreviewWebScale(previewStageBox.getWidth());
                    nextPreviewView.setImageBitmap(null);

                    renderPptxPage(0);
                    renderNotesForCurrentPage();
                    refreshCastPill();
                    showTip("已加载 PPTX：" + name + "（共 " + parsed.slideCount + " 页，16:9 副屏满血直出）", false);
                });
            } catch (Exception e) {
                ui.post(() -> showTip("解析 PPTX 失败：" + e.getMessage(), true));
            }
        }, "KeyWake-PptxParse").start();
    }

    private void renderPptxPage(int index) {
        if (pptxHtmlPages.isEmpty()) return;
        int safeIdx = Math.max(0, Math.min(pptxHtmlPages.size() - 1, index));
        currentPage = safeIdx;
        String html = pptxHtmlPages.get(safeIdx);
        htmlPreviewWebView.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "UTF-8", null);
        if (stagePresentation != null) {
            stagePresentation.showHtmlContent(html);
        }
        nextPreviewLabel.setText(safeIdx + 1 < pptxHtmlPages.size()
                ? ("PPTX · 下一页第 " + (safeIdx + 2) + " 页") : "PPTX · 已是最后一页");
        pageIndicatorText.setText("第 " + (safeIdx + 1) + " / " + pptxHtmlPages.size() + " 页 · " + deckName);
    }

    private void loadPdfDeck(Uri uri, String name) {
        closePdfResources();
        ScreenCastService.sendHtmlCloseCmd();
        pptxHtmlPages.clear();
        try {
            pdfFd = getContentResolver().openFileDescriptor(uri, "r");
            if (pdfFd == null) {
                showTip("无法读取 PDF 文件", true);
                return;
            }
            pdfRenderer = new PdfRenderer(pdfFd);
            pdfPageCount = pdfRenderer.getPageCount();
            if (pdfPageCount <= 0) {
                showTip("PDF 页数为 0", true);
                closePdfResources();
                return;
            }
            deckType = DECK_PDF;
            deckName = name;
            currentPage = 0;
            boolean restored = restoreSavedNotesForDeck(currentDeckKey);

            previewPlaceholder.setVisibility(View.GONE);
            htmlPreviewWebView.setVisibility(View.GONE);
            pdfPreviewView.setVisibility(View.VISIBLE);

            renderPdfPage(0);
            renderNotesForCurrentPage();
            refreshCastPill();
            showTip("已加载 PDF：" + name + "（共 " + pdfPageCount + " 页"
                    + (restored ? " · 已恢复上次讲稿" : "") + "）", false);
        } catch (Exception e) {
            showTip("打开 PDF 失败：" + e.getMessage(), true);
            closePdfResources();
        }
    }

    private void renderPdfPage(int index) {
        if (pdfRenderer == null || pdfPageCount <= 0) return;
        int safeIdx = Math.max(0, Math.min(pdfPageCount - 1, index));
        currentPage = safeIdx;

        int targetW = Math.max(1920, Math.min(2560, stageWidth));
        Bitmap cur = renderSinglePdfBitmap(safeIdx, targetW);
        if (cur != null) {
            Bitmap old = currentSlideBitmap;
            currentSlideBitmap = cur;
            pdfPreviewView.setImageBitmap(cur);
            if (stagePresentation != null) {
                stagePresentation.showBitmap(cur);
            }
            if (old != null && old != cur && !old.isRecycled()) {
                old.recycle();
            }
        }

        if (safeIdx + 1 < pdfPageCount) {
            Bitmap nxt = renderSinglePdfBitmap(safeIdx + 1, 480);
            Bitmap oldNxt = nextSlideBitmap;
            nextSlideBitmap = nxt;
            nextPreviewView.setImageBitmap(nxt);
            nextPreviewLabel.setText("下一页 · 第 " + (safeIdx + 2) + " 页");
            if (oldNxt != null && oldNxt != nxt && !oldNxt.isRecycled()) {
                oldNxt.recycle();
            }
        } else {
            nextPreviewView.setImageBitmap(null);
            nextPreviewLabel.setText("已是最后一页");
        }

        pageIndicatorText.setText("第 " + (safeIdx + 1) + " / " + pdfPageCount + " 页 · " + deckName);
    }

    private Bitmap renderSinglePdfBitmap(int pageIdx, int targetW) {
        PdfRenderer.Page page = null;
        try {
            page = pdfRenderer.openPage(pageIdx);
            int pw = Math.max(1, page.getWidth());
            int ph = Math.max(1, page.getHeight());
            int outW = targetW;
            int outH = Math.max(1, Math.round((float) targetW * ph / pw));
            Bitmap bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888);
            bmp.eraseColor(Color.WHITE);
            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY);
            return bmp;
        } catch (Exception e) {
            return null;
        } finally {
            if (page != null) {
                try { page.close(); } catch (Exception ignored) {}
            }
        }
    }

    private void loadHtmlFileDeck(Uri uri, String name) {
        closePdfResources();
        pptxHtmlPages.clear();
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                byte[] buf = new byte[16384];
                int n;
                while (is != null && (n = is.read(buf)) > 0) baos.write(buf, 0, n);
            }
            htmlContent = baos.toString(StandardCharsets.UTF_8.name());
            deckType = DECK_HTML;
            deckName = name;
            currentPage = 0;

            previewPlaceholder.setVisibility(View.GONE);
            pdfPreviewView.setVisibility(View.GONE);
            htmlPreviewWebView.setVisibility(View.VISIBLE);
            applyPreviewWebScale(previewStageBox.getWidth());
            nextPreviewView.setImageBitmap(null);
            nextPreviewLabel.setText("HTML 16:9 模式");

            String normalizedPreview = normalizeDesktopSlideHtml(htmlContent, true);
            htmlPreviewWebView.loadDataWithBaseURL("file:///android_asset/", normalizedPreview, "text/html", "UTF-8", null);
            if (stagePresentation != null) {
                stagePresentation.showIdleCover("KEYWAKE 演讲者模式");
            }
            // 1. 优先从 HTML 文件本身读取 KeyWake 内嵌讲稿（真正跟随文件走）；否则按文件唯一键恢复本地独立存档
            boolean restored = false;
            PresenterNotesParser.NotesBundle embedded = PresenterNotesParser.extractEmbeddedHtmlNotes(htmlContent);
            if (embedded.found) {
                notes.clear();
                notes.addAll(embedded.pages);
                fullScript = embedded.fullScript;
                fullScriptMode = embedded.fullMode;
                timerTotalSec = embedded.timerTotalSec;
                timerWarnSec = embedded.timerWarnSec;
                resetTimer();
                notesSourceName = embedded.sourceName.isEmpty() ? (name + " (文件内嵌)") : embedded.sourceName;
                deckRestoredSavedNotes = true;
                restored = true;
            } else {
                restored = restoreSavedNotesForDeck(currentDeckKey);
            }
            boolean pushed = ScreenCastService.pushHtmlDeckToPc(htmlContent);
            pageIndicatorText.setText("HTML 原生直渲 · 第 1 页 · " + name);
            renderNotesForCurrentPage();
            refreshCastPill();
            String noteBadge = embedded.found ? "（已读取文件内嵌讲稿）" : (restored ? "（已恢复该文件专属讲稿）" : "");
            showTip(pushed
                    ? ("已直推 HTML 120Hz 渲染：" + name + noteBadge)
                    : ("已加载本地 HTML 预览：" + name + (noteBadge.isEmpty() ? "（离线彩排模式）" : noteBadge)), false);
        } catch (Exception e) {
            showTip("打开 HTML 失败：" + e.getMessage(), true);
        }
    }

    private void importNotesFromUri(Uri uri, String name) {
        new Thread(() -> {
            try {
                String lower = name == null ? "" : name.toLowerCase();
                if (lower.endsWith(".pptx")) {
                    List<String> parsed = PresenterNotesParser.parsePptxNotes(this, uri);
                    ui.post(() -> {
                        if (parsed.isEmpty()) {
                            showTip("未在 " + name + " 中检测到 PPTX 演讲者备注", true);
                            return;
                        }
                        notes.clear();
                        notes.addAll(parsed);
                        fullScript = joinNotesList(parsed);
                        fullScriptMode = false;
                        notesSourceName = name;
                        persistCurrentDeckNotes();
                        renderNotesForCurrentPage();
                        showTip("已提取 PPTX 备注：" + name + "（共 " + parsed.size() + " 页，已自动对齐保存）", false);
                    });
                    return;
                }
                String rawText = PresenterNotesParser.readPlainTextFromUri(this, uri);
                List<String> parsed = PresenterNotesParser.splitSmartPages(rawText);
                ui.post(() -> {
                    if (rawText == null || rawText.trim().isEmpty()) {
                        showTip("文件内容为空：" + name, true);
                        return;
                    }
                    notes.clear();
                    notes.addAll(parsed);
                    fullScript = rawText.trim();
                    // 若原文没有显式分页符（只切出 1 段）则自动切入通篇提词模式；否则进入逐页同步
                    fullScriptMode = (parsed.size() <= 1);
                    notesSourceName = name;
                    persistCurrentDeckNotes();
                    renderNotesForCurrentPage();
                    showTip(fullScriptMode
                            ? ("已作为通篇提词导入：" + name)
                            : ("已导入并自动分页：" + name + "（共 " + parsed.size() + " 页，可随时切「通篇」阅读）"), false);
                });
            } catch (Exception e) {
                ui.post(() -> showTip("解析讲稿失败：" + e.getMessage(), true));
            }
        }, "KeyWake-NotesImport").start();
    }

    /** 按文件唯一指纹（文件名 + 字节大小）隔离每份课件讲稿与倒计时；切换新课件时务必先清空上一份内存状态，绝不串稿！ */
    private boolean restoreSavedNotesForDeck(String targetDeckKey) {
        notes.clear();
        fullScript = "";
        fullScriptMode = false;
        timerTotalSec = 0;
        timerWarnSec = 60;
        notesSourceName = "";
        deckRestoredSavedNotes = false;

        if (targetDeckKey == null || targetDeckKey.trim().isEmpty()) {
            resetTimer();
            return false;
        }
        PresenterNotesParser.NotesBundle b = PresenterNotesParser.loadBundleForDeck(this, targetDeckKey);
        if (b.found) {
            notes.addAll(b.pages);
            fullScript = b.fullScript;
            fullScriptMode = b.fullMode;
            timerTotalSec = b.timerTotalSec;
            timerWarnSec = b.timerWarnSec;
            notesSourceName = b.sourceName;
            deckRestoredSavedNotes = true;
            resetTimer();
            return true;
        }
        resetTimer();
        return false;
    }

    /** 保存讲稿与倒计时配置：所有格式按当前文件唯一指纹独立持久化；HTML 额外自动零侵入安全写回原 .html 文件本身 */
    private boolean persistCurrentDeckNotes() {
        String key = !currentDeckKey.isEmpty() ? currentDeckKey : deckName;
        PresenterNotesParser.saveBundleForDeck(
                this, key, notes, fullScript, fullScriptMode, notesSourceName, timerTotalSec, timerWarnSec);
        if (deckType == DECK_HTML && htmlContent != null && !htmlContent.isEmpty()) {
            String embedded = PresenterNotesParser.embedNotesIntoHtml(
                    htmlContent, notes, fullScript, fullScriptMode, notesSourceName, timerTotalSec, timerWarnSec);
            if (embedded != null) {
                htmlContent = embedded;
                if (currentDeckUri != null && PresenterNotesParser.writeTextToUri(this, currentDeckUri, embedded)) {
                    // 写回成功后文件大小会变化，顺手刷新当前文件指纹并同步保存，确保下次读取 100% 命中
                    currentDeckKey = buildDeckKey(currentDeckUri, deckName);
                    PresenterNotesParser.saveBundleForDeck(
                            this, currentDeckKey, notes, fullScript, fullScriptMode, notesSourceName, timerTotalSec, timerWarnSec);
                    return true;
                }
            }
        }
        return false;
    }

    private String buildDeckKey(Uri uri, String displayName) {
        long size = -1L;
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.SIZE}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.SIZE);
                if (idx >= 0 && !c.isNull(idx)) size = c.getLong(idx);
            }
        } catch (Exception ignored) {
        }
        String safeName = displayName == null ? "" : displayName.trim();
        return size > 0 ? (safeName + "#" + size) : safeName;
    }

    private static String joinNotesList(List<String> list) {
        if (list == null || list.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            String t = list.get(i);
            if (t == null || t.trim().isEmpty()) continue;
            if (sb.length() > 0) sb.append("\n\n");
            sb.append(t.trim());
        }
        return sb.toString();
    }

    // ==================== 翻页与演讲稿联动 ====================

    private void stepPage(int delta) {
        clearAllDrawings();
        if (deckType == DECK_PPTX && !pptxHtmlPages.isEmpty()) {
            int next = Math.max(0, Math.min(pptxHtmlPages.size() - 1, currentPage + delta));
            if (next != currentPage) {
                renderPptxPage(next);
                renderNotesForCurrentPage();
            }
            return;
        }
        if (deckType == DECK_PDF && pdfPageCount > 0) {
            int next = Math.max(0, Math.min(pdfPageCount - 1, currentPage + delta));
            if (next != currentPage) {
                renderPdfPage(next);
                renderNotesForCurrentPage();
            }
            return;
        }
        if (deckType == DECK_HTML) {
            currentPage = Math.max(0, currentPage + delta);
            dispatchHtmlSlideStep(htmlPreviewWebView, delta > 0);
            ScreenCastService.sendHtmlStepCmd(delta > 0);
            pageIndicatorText.setText("HTML 原生直渲 · 第 " + (currentPage + 1) + " 页 · " + deckName);
            renderNotesForCurrentPage();
            return;
        }
        int maxIdx = Math.max(0, notes.size() - 1);
        currentPage = Math.max(0, Math.min(maxIdx, currentPage + delta));
        renderNotesForCurrentPage();
    }

    private static void dispatchHtmlSlideStep(WebView wv, boolean next) {
        if (wv == null) return;
        String key = next ? "ArrowRight" : "ArrowLeft";
        int keyCode = next ? 39 : 37;
        String revealFn = next ? "next" : "prev";
        String js = "(function(){"
                + "if(window.Reveal&&typeof window.Reveal." + revealFn + "==='function'){window.Reveal." + revealFn + "();return;}"
                + "if(window.impress&&typeof window.impress==='function'){var imp=window.impress();if(imp&&imp." + revealFn + "){imp." + revealFn + "();return;}}"
                + "var ev=new KeyboardEvent('keydown',{key:'" + key + "',code:'" + key + "',keyCode:" + keyCode + ",which:" + keyCode + ",bubbles:true,cancelable:true});"
                + "document.dispatchEvent(ev);window.dispatchEvent(ev);"
                + "})();";
        wv.evaluateJavascript(js, null);
    }

    private void tryExtractHtmlNotes(WebView wv) {
        if (wv == null || deckType != DECK_HTML || deckRestoredSavedNotes) return;
        String js = "(function(){"
                + "if(Array.isArray(window.KEYWAKE_NOTES)&&window.KEYWAKE_NOTES.length){return JSON.stringify(window.KEYWAKE_NOTES);}"
                + "var out=[];"
                + "var secs=document.querySelectorAll('section, .slide, [data-notes]');"
                + "secs.forEach(function(el){"
                + "  var dn=el.getAttribute('data-notes');"
                + "  var aside=el.querySelector('aside.notes, .speaker-notes');"
                + "  var t=(dn||'')+(aside?('\\n'+aside.innerText):'');"
                + "  t=t.trim();"
                + "  if(t) out.push(t);"
                + "});"
                + "return out.length?JSON.stringify(out):'';"
                + "})();";
        wv.evaluateJavascript(js, val -> {
            if (val == null || val.length() < 4 || "null".equals(val) || "\"\"".equals(val)) return;
            try {
                String unquoted = new org.json.JSONTokener(val).nextValue().toString();
                if (unquoted.startsWith("[")) {
                    JSONArray arr = new JSONArray(unquoted);
                    if (arr.length() > 0) {
                        notes.clear();
                        for (int i = 0; i < arr.length(); i++) notes.add(arr.optString(i, ""));
                        fullScript = joinNotesList(notes);
                        fullScriptMode = false;
                        notesSourceName = deckName + " (内嵌备注)";
                        persistCurrentDeckNotes();
                        renderNotesForCurrentPage();
                        showTip("已自动提取 HTML 内嵌讲稿（共 " + arr.length() + " 页）", false);
                    }
                }
            } catch (Exception ignored) {
            }
        });
    }

    private void renderNotesForCurrentPage() {
        if (notesHeaderText == null || notesBodyText == null) return;
        if (notesModeBtn != null) {
            notesModeBtn.setText(fullScriptMode ? "通篇" : "逐页");
            styleSmallBtn(notesModeBtn, fullScriptMode);
        }
        String srcSuffix = notesSourceName.isEmpty() ? "" : (" · " + notesSourceName);

        if (fullScriptMode) {
            notesHeaderText.setText("通篇提词稿" + srcSuffix);
            String text = (fullScript != null && !fullScript.trim().isEmpty())
                    ? fullScript : joinNotesList(notes);
            if (text.trim().isEmpty()) {
                notesBodyText.setTextColor(0xFF707582);
                notesBodyText.setText("（暂无通篇提词稿，点右上角「导入讲稿」直接粘贴整篇演讲稿，无需任何分页符号）");
            } else {
                notesBodyText.setTextColor(0xFFF2F3F7);
                notesBodyText.setText(text);
            }
            notesBodyText.setTextSize(notesFontSize);
            return;
        }

        int deckTotal = deckType == DECK_PPTX ? pptxHtmlPages.size() : pdfPageCount;
        int totalPages = Math.max(notes.size(), Math.max(deckTotal, currentPage + 1));
        notesHeaderText.setText("第 " + (currentPage + 1) + " / " + totalPages + " 页讲稿" + srcSuffix);

        String body = (currentPage >= 0 && currentPage < notes.size()) ? notes.get(currentPage) : "";
        if (body == null || body.trim().isEmpty()) {
            notesBodyText.setTextColor(0xFF707582);
            notesBodyText.setText("（本页暂无演讲稿，点右上角「编辑」补充本页，或点「导入讲稿」粘贴全文 / 切至「通篇」模式）");
        } else {
            notesBodyText.setTextColor(0xFFF2F3F7);
            notesBodyText.setText(body);
        }
        notesBodyText.setTextSize(notesFontSize);
        if (notesScrollView != null) notesScrollView.scrollTo(0, 0);
    }

    private Dialog createDarkDialog(LinearLayout body, int maxWidthDp) {
        Dialog dlg = new Dialog(this);
        dlg.requestWindowFeature(Window.FEATURE_NO_TITLE);
        body.setBackground(surfaceBg(0xFF0A0A0D, 0xFF27272E, 18));
        body.setPadding(dp(22), dp(20), dp(22), dp(20));
        dlg.setContentView(body);
        Window win = dlg.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            win.setDimAmount(0.78f);
            int screenW = getResources().getDisplayMetrics().widthPixels;
            int w = Math.min(screenW - dp(40), dp(maxWidthDp));
            win.setLayout(w, WindowManager.LayoutParams.WRAP_CONTENT);
        }
        return dlg;
    }

    /** KeyWake 自绘剧场风纯黑「导入 / 粘贴讲稿」弹窗：0 语法，支持通篇提词、按段分页与文件导入 */
    private void showImportNotesDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        LinearLayout headRow = new LinearLayout(this);
        headRow.setOrientation(LinearLayout.HORIZONTAL);
        headRow.setGravity(Gravity.CENTER_VERTICAL);
        box.addView(headRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout titleCol = new LinearLayout(this);
        titleCol.setOrientation(LinearLayout.VERTICAL);
        headRow.addView(titleCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView kicker = new TextView(this);
        kicker.setText("IMPORT SCRIPT");
        kicker.setTextColor(0xFF71717A);
        kicker.setTextSize(10.5f);
        kicker.setLetterSpacing(0.2f);
        kicker.setTypeface(Typeface.MONOSPACE);
        titleCol.addView(kicker);

        TextView title = new TextView(this);
        title.setText("导入或粘贴演讲稿");
        title.setTextColor(0xFFFAFAFA);
        title.setTextSize(19f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setPadding(0, dp(3), 0, 0);
        titleCol.addView(title);

        Dialog dlg = createDarkDialog(box, 580);

        Button fileBtn = makeSmallBtn("选文件", false, v -> {
            dlg.dismiss();
            pickNotesFile();
        });
        headRow.addView(fileBtn, marginLp(8, 0, 6, 0));
        if (deckType == DECK_HTML) {
            Button exportBtn = makeSmallBtn("另存含讲稿HTML", false, v -> {
                dlg.dismiss();
                exportHtmlWithNotes();
            });
            headRow.addView(exportBtn, marginLp(0, 0, 6, 0));
        }
        headRow.addView(makeSmallBtn("关闭", false, v -> dlg.dismiss()));

        TextView tip = new TextView(this);
        String deckHint = deckName.isEmpty() ? "当前会话" : ("「" + deckName + "」");
        tip.setText("直接粘贴微信/备忘录里的完整稿子即可，保存后自动绑定到 " + deckHint + "，下次打开自动恢复");
        tip.setTextColor(0xFF8E8E93);
        tip.setTextSize(12f);
        tip.setPadding(0, dp(8), 0, dp(12));
        box.addView(tip);

        EditText et = new EditText(this);
        et.setHint("在此粘贴整篇演讲稿（不用写任何标记符号）...");
        et.setHintTextColor(0xFF52525B);
        et.setTextColor(0xFFFAFAFA);
        et.setTextSize(14f);
        et.setLineSpacing(dp(4), 1.15f);
        et.setGravity(Gravity.TOP | Gravity.START);
        et.setMinLines(8);
        et.setMaxLines(12);
        et.setPadding(dp(14), dp(12), dp(14), dp(12));
        et.setBackground(surfaceBg(0xFF040406, 0xFF34343D, 12));
        String existing = (fullScript != null && !fullScript.trim().isEmpty()) ? fullScript : joinNotesList(notes);
        if (!existing.startsWith("欢迎使用 KeyWake")) {
            et.setText(existing);
        }
        box.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = dp(16);
        box.addView(btnRow, bLp);

        btnRow.addView(makeActionBtn("按段落分配到各页", false, v -> {
            String raw = et.getText().toString().trim();
            if (raw.isEmpty()) {
                showTip("请先粘贴演讲稿内容", true);
                return;
            }
            List<String> split = PresenterNotesParser.splitSmartPages(raw);
            notes.clear();
            notes.addAll(split);
            fullScript = raw;
            fullScriptMode = false;
            notesSourceName = "已粘贴讲稿";
            boolean wroteHtml = persistCurrentDeckNotes();
            renderNotesForCurrentPage();
            dlg.dismiss();
            showTip("已按段落分配到 " + split.size() + " 页"
                    + (wroteHtml ? "并安全写入原 HTML 文件" : "并绑定保存到当前文件"), false);
        }), weightLp(0, 5));

        btnRow.addView(makeActionBtn("作为通篇提词保存", true, v -> {
            String raw = et.getText().toString().trim();
            if (raw.isEmpty()) {
                showTip("请先粘贴演讲稿内容", true);
                return;
            }
            fullScript = raw;
            fullScriptMode = true;
            notesSourceName = "通篇提词";
            boolean wroteHtml = persistCurrentDeckNotes();
            renderNotesForCurrentPage();
            dlg.dismiss();
            showTip("已保存通篇提词稿" + (wroteHtml ? "并安全写入原 HTML 文件" : "（已绑定当前文件）"), false);
        }), weightLp(5, 0));

        dlg.show();
    }

    /** KeyWake 自绘剧场风纯黑「编辑讲稿」弹窗（零系统原生 AlertDialog） */
    private void showEditNoteDialog() {
        while (notes.size() <= currentPage) notes.add("");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView kicker = new TextView(this);
        kicker.setText(fullScriptMode ? "EDIT FULL SCRIPT" : ("EDIT SLIDE " + (currentPage + 1)));
        kicker.setTextColor(0xFF71717A);
        kicker.setTextSize(10.5f);
        kicker.setLetterSpacing(0.2f);
        kicker.setTypeface(Typeface.MONOSPACE);
        box.addView(kicker);

        TextView title = new TextView(this);
        title.setText(fullScriptMode ? "编辑通篇演讲稿" : ("编辑第 " + (currentPage + 1) + " 页演讲稿"));
        title.setTextColor(0xFFFAFAFA);
        title.setTextSize(19f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setPadding(0, dp(4), 0, dp(14));
        box.addView(title);

        EditText et = new EditText(this);
        et.setText(fullScriptMode
                ? ((fullScript != null && !fullScript.isEmpty()) ? fullScript : joinNotesList(notes))
                : notes.get(currentPage));
        et.setHint("输入或粘贴演讲稿内容...");
        et.setHintTextColor(0xFF52525B);
        et.setTextColor(0xFFFAFAFA);
        et.setTextSize(14.5f);
        et.setLineSpacing(dp(4), 1.15f);
        et.setMinLines(8);
        et.setMaxLines(14);
        et.setGravity(Gravity.TOP | Gravity.START);
        et.setPadding(dp(14), dp(12), dp(14), dp(12));
        et.setBackground(surfaceBg(0xFF040406, 0xFF34343D, 12));
        box.addView(et, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Dialog dlg = createDarkDialog(box, 560);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        bLp.topMargin = dp(16);
        box.addView(btnRow, bLp);

        btnRow.addView(makeActionBtn("取消", false, v -> dlg.dismiss()), weightLp(0, 5));
        btnRow.addView(makeActionBtn("保存讲稿", true, v -> {
            String txt = et.getText().toString().trim();
            if (fullScriptMode) {
                fullScript = txt;
            } else {
                notes.set(currentPage, txt);
            }
            boolean wroteHtml = persistCurrentDeckNotes();
            renderNotesForCurrentPage();
            dlg.dismiss();
            showTip((fullScriptMode ? "已保存通篇演讲稿" : ("已保存第 " + (currentPage + 1) + " 页演讲稿"))
                    + (wroteHtml ? "（已安全写入原 HTML）" : ""), false);
        }), weightLp(5, 0));

        dlg.show();
    }

    private void adjustFontSize(float delta) {
        notesFontSize = Math.max(14f, Math.min(34f, notesFontSize + delta));
        PresenterNotesParser.saveFontSize(this, notesFontSize);
        if (notesBodyText != null) notesBodyText.setTextSize(notesFontSize);
    }

    // ==================== 计时器与工具方法 ====================

    private void toggleTimer() {
        if (timerRunning) {
            timerElapsedMs += System.currentTimeMillis() - timerBaseMs;
            timerRunning = false;
            ui.removeCallbacks(timerTick);
            updateTimerDisplayAndAlerts();
        } else {
            timerBaseMs = System.currentTimeMillis();
            timerRunning = true;
            updateTimerDisplayAndAlerts();
            ui.post(timerTick);
        }
    }

    private void resetTimer() {
        timerRunning = false;
        timerElapsedMs = 0L;
        warnTriggered = false;
        overtimeTriggered = false;
        ui.removeCallbacks(timerTick);
        updateTimerDisplayAndAlerts();
    }

    private void updateTimerDisplayAndAlerts() {
        if (timerBtn == null) return;
        long elapsedMs = timerElapsedMs + (timerRunning ? (System.currentTimeMillis() - timerBaseMs) : 0L);
        long elapsedSec = Math.max(0L, elapsedMs / 1000L);

        if (timerTotalSec <= 0) {
            timerBtn.setText(String.format("%02d:%02d", elapsedSec / 60, elapsedSec % 60));
            styleSmallBtn(timerBtn, timerRunning);
            return;
        }

        long remSec = timerTotalSec - elapsedSec;
        if (remSec > 0) {
            timerBtn.setText(String.format("%02d:%02d", remSec / 60, remSec % 60));
            boolean inWarn = timerWarnSec > 0 && remSec <= timerWarnSec;
            if (inWarn && timerRunning && !warnTriggered) {
                warnTriggered = true;
                triggerHapticAndEdgeFlash(false);
            }
            if (inWarn) {
                timerBtn.setBackground(surfaceBg(0xFF23180A, 0xFFF59E0B, 9));
                timerBtn.setTextColor(0xFFFCD34D);
            } else {
                styleSmallBtn(timerBtn, timerRunning);
            }
        } else {
            long overSec = -remSec;
            timerBtn.setText(overSec == 0 ? "00:00" : String.format("+%02d:%02d", overSec / 60, overSec % 60));
            if (timerRunning && !overtimeTriggered) {
                overtimeTriggered = true;
                triggerHapticAndEdgeFlash(true);
            }
            timerBtn.setBackground(surfaceBg(0xFF280D0F, 0xFFE52521, 9));
            timerBtn.setTextColor(0xFFFCA5A5);
        }
    }

    /** 到达预警阈值或倒计时归零时：轻微节奏震动 + 平板屏幕边缘柔和红闪（仅平板本地可见） */
    private void triggerHapticAndEdgeFlash(boolean isOvertime) {
        try {
            long[] pattern = isOvertime
                    ? new long[]{0, 140, 100, 140, 100, 220}
                    : new long[]{0, 100, 110, 100};
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (vm != null) {
                    vm.getDefaultVibrator().vibrate(VibrationEffect.createWaveform(pattern, -1));
                }
            } else {
                Vibrator v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
                if (v != null && v.hasVibrator()) {
                    if (Build.VERSION.SDK_INT >= 26) {
                        v.vibrate(VibrationEffect.createWaveform(pattern, -1));
                    } else {
                        v.vibrate(pattern, -1);
                    }
                }
            }
        } catch (Exception ignored) {
        }

        if (edgeFlashOverlay == null) return;
        int pulses = isOvertime ? 3 : 2;
        int borderColor = isOvertime ? 0xFFE52521 : 0xFFF59E0B;
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(Color.TRANSPARENT);
        gd.setStroke(dp(5), borderColor);
        edgeFlashOverlay.setBackground(gd);
        edgeFlashOverlay.setVisibility(View.VISIBLE);
        runEdgeFlashPulse(pulses);
    }

    private void runEdgeFlashPulse(int remaining) {
        if (edgeFlashOverlay == null || remaining <= 0) {
            if (edgeFlashOverlay != null) {
                edgeFlashOverlay.setAlpha(0f);
                edgeFlashOverlay.setVisibility(View.GONE);
            }
            return;
        }
        edgeFlashOverlay.animate().cancel();
        edgeFlashOverlay.setAlpha(0f);
        edgeFlashOverlay.animate()
                .alpha(0.92f)
                .setDuration(180L)
                .withEndAction(() -> edgeFlashOverlay.animate()
                        .alpha(0f)
                        .setDuration(260L)
                        .withEndAction(() -> runEdgeFlashPulse(remaining - 1))
                        .start())
                .start();
    }

    /** KeyWake 自绘剧场风纯黑「答辩倒计时设置」弹窗（长按右上角 xx:xx 打开，配置跟随当前课件文件） */
    private void showTimerConfigDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        TextView kicker = new TextView(this);
        kicker.setText("DEFENSE TIMER");
        kicker.setTextColor(0xFF71717A);
        kicker.setTextSize(10.5f);
        kicker.setLetterSpacing(0.2f);
        kicker.setTypeface(Typeface.MONOSPACE);
        box.addView(kicker);

        TextView title = new TextView(this);
        title.setText("答辩倒计时与节奏提醒");
        title.setTextColor(0xFFFAFAFA);
        title.setTextSize(19f);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        title.setPadding(0, dp(4), 0, dp(6));
        box.addView(title);

        TextView sub = new TextView(this);
        String deckHint = deckName.isEmpty() ? "当前会话" : ("「" + deckName + "」");
        sub.setText("设置自动跟随 " + deckHint + " 保存；短按右上角启停，长按随时修改");
        sub.setTextColor(0xFF8E8E93);
        sub.setTextSize(12f);
        sub.setPadding(0, 0, 0, dp(14));
        box.addView(sub);

        final int[] pickedTotal = {timerTotalSec};
        final int[] pickedWarn = {timerWarnSec};

        TextView durLabel = new TextView(this);
        durLabel.setText("答辩总时长");
        durLabel.setTextColor(0xFFA1A1AA);
        durLabel.setTextSize(12f);
        durLabel.setPadding(0, 0, 0, dp(8));
        box.addView(durLabel);

        int[] presetTotals = {0, 180, 300, 480, 600, 900};
        String[] presetLabels = {"正计时", "3 分钟", "5 分钟", "8 分钟", "10 分钟", "15 分钟"};
        Button[] totalBtns = new Button[presetTotals.length];

        LinearLayout totalRow1 = new LinearLayout(this);
        totalRow1.setOrientation(LinearLayout.HORIZONTAL);
        box.addView(totalRow1, marginLp(0, 0, 0, 6));
        LinearLayout totalRow2 = new LinearLayout(this);
        totalRow2.setOrientation(LinearLayout.HORIZONTAL);
        box.addView(totalRow2, marginLp(0, 0, 0, 14));

        Runnable refreshPickers = () -> {};
        final Runnable[] refreshRef = {refreshPickers};

        for (int i = 0; i < presetTotals.length; i++) {
            final int secVal = presetTotals[i];
            Button b = makeSmallBtn(presetLabels[i], false, v -> {
                pickedTotal[0] = secVal;
                refreshRef[0].run();
            });
            totalBtns[i] = b;
            LinearLayout targetRow = i < 3 ? totalRow1 : totalRow2;
            int col = i % 3;
            targetRow.addView(b, weightLp(col == 0 ? 0 : 4, col == 2 ? 0 : 4));
        }

        TextView warnLabel = new TextView(this);
        warnLabel.setText("震动 / 边缘闪红预警阈值");
        warnLabel.setTextColor(0xFFA1A1AA);
        warnLabel.setTextSize(12f);
        warnLabel.setPadding(0, 0, 0, dp(8));
        box.addView(warnLabel);

        int[] presetWarns = {30, 60, 120, 0};
        String[] warnLabels = {"剩 30 秒", "剩 1 分钟", "剩 2 分钟", "不预警"};
        Button[] warnBtns = new Button[presetWarns.length];
        LinearLayout warnRow = new LinearLayout(this);
        warnRow.setOrientation(LinearLayout.HORIZONTAL);
        box.addView(warnRow, marginLp(0, 0, 0, 18));

        for (int i = 0; i < presetWarns.length; i++) {
            final int wVal = presetWarns[i];
            Button b = makeSmallBtn(warnLabels[i], false, v -> {
                pickedWarn[0] = wVal;
                refreshRef[0].run();
            });
            warnBtns[i] = b;
            warnRow.addView(b, weightLp(i == 0 ? 0 : 4, i == presetWarns.length - 1 ? 0 : 4));
        }

        refreshRef[0] = () -> {
            for (int i = 0; i < presetTotals.length; i++) {
                styleSmallBtn(totalBtns[i], pickedTotal[0] == presetTotals[i]);
            }
            for (int i = 0; i < presetWarns.length; i++) {
                styleSmallBtn(warnBtns[i], pickedWarn[0] == presetWarns[i]);
            }
            warnRow.setAlpha(pickedTotal[0] > 0 ? 1.0f : 0.35f);
        };
        refreshRef[0].run();

        Dialog dlg = createDarkDialog(box, 480);

        LinearLayout btnRow = new LinearLayout(this);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        box.addView(btnRow, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        btnRow.addView(makeActionBtn("重置计时", false, v -> {
            resetTimer();
            dlg.dismiss();
            showTip("计时器已重置", false);
        }), weightLp(0, 5));

        btnRow.addView(makeActionBtn("保存设置", true, v -> {
            timerTotalSec = pickedTotal[0];
            timerWarnSec = pickedWarn[0];
            resetTimer();
            boolean wroteHtml = persistCurrentDeckNotes();
            dlg.dismiss();
            String msg = timerTotalSec <= 0
                    ? "已切换为正计时"
                    : ("已设倒计时 " + (timerTotalSec / 60) + " 分钟"
                            + (timerWarnSec > 0 ? ("（剩 " + (timerWarnSec >= 60 ? (timerWarnSec / 60 + " 分钟") : (timerWarnSec + " 秒")) + " 震动提醒）") : ""));
            showTip(msg + (wroteHtml ? " · 已写入 HTML" : ""), false);
        }), weightLp(5, 0));

        dlg.show();
    }

    private void closePdfResources() {
        if (pdfRenderer != null) {
            try { pdfRenderer.close(); } catch (Exception ignored) {}
            pdfRenderer = null;
        }
        if (pdfFd != null) {
            try { pdfFd.close(); } catch (Exception ignored) {}
            pdfFd = null;
        }
        pdfPageCount = 0;
    }

    private WebView createConfiguredWebView(Context ctx, boolean isPreview) {
        WebView wv = new WebView(ctx);
        wv.setBackgroundColor(Color.BLACK);
        WebSettings s = wv.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setTextZoom(100);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false);
        wv.setWebChromeClient(new WebChromeClient());
        wv.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                if (isPreview) {
                    applyPreviewWebScale(previewStageBox.getWidth());
                    tryExtractHtmlNotes(view);
                }
            }
        });
        return wv;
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
        } catch (Exception ignored) {}
        return "slide";
    }

    private void showTip(String msg, boolean isError) {
        if (inlineTipBar == null || msg == null || msg.isEmpty()) return;
        inlineTipBar.setText(msg);
        inlineTipBar.setTextColor(isError ? 0xFFFCA5A5 : 0xFFFAFAFA);
        inlineTipBar.setBackground(surfaceBg(0xFF101014, isError ? 0xFFE52521 : 0xFF3F3F46, 10));
        inlineTipBar.setVisibility(View.VISIBLE);
        ui.removeCallbacks(hideTipTask);
        ui.postDelayed(hideTipTask, 3200L);
    }

    private GradientDrawable surfaceBg(int fillColor, int strokeColor, int radiusDp) {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(fillColor);
        bg.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) {
            bg.setStroke(dp(1), strokeColor);
        }
        return bg;
    }

    private void styleSmallBtn(Button b, boolean solidWhite) {
        if (b == null) return;
        if (solidWhite) {
            b.setBackground(surfaceBg(0xFFFAFAFA, 0, 9));
            b.setTextColor(0xFF09090B);
        } else {
            b.setBackground(surfaceBg(0xFF141418, 0xFF27272E, 9));
            b.setTextColor(0xFFE4E4E7);
        }
    }

    private Button makeSmallBtn(String text, boolean solidWhite, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(11.8f);
        b.setTypeface(Typeface.create("sans-serif-medium", solidWhite ? Typeface.BOLD : Typeface.NORMAL));
        b.setPadding(dp(11), dp(7), dp(11), dp(7));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        styleSmallBtn(b, solidWhite);
        b.setOnClickListener(l);
        return b;
    }

    private Button makeActionBtn(String text, boolean solidWhite, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13.5f);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        b.setPadding(dp(14), dp(12), dp(14), dp(12));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        if (solidWhite) {
            b.setBackground(surfaceBg(0xFFFAFAFA, 0, 10));
            b.setTextColor(0xFF09090B);
        } else {
            b.setBackground(surfaceBg(0xFF141418, 0xFF2A2A32, 10));
            b.setTextColor(0xFFFAFAFA);
        }
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout.LayoutParams marginLp(int l, int t, int r, int b) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(l), dp(t), dp(r), dp(b));
        return lp;
    }

    private LinearLayout.LayoutParams weightLp(int leftDp, int rightDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(leftDp);
        lp.rightMargin = dp(rightDp);
        return lp;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toggleStageExpanded() {
        stageExpanded = !stageExpanded;
        if (rightPane != null) {
            rightPane.setVisibility(stageExpanded ? View.GONE : View.VISIBLE);
        }
        if (leftPane != null && leftPane.getLayoutParams() instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) leftPane.getLayoutParams();
            lp.rightMargin = stageExpanded ? 0 : dp(10);
            leftPane.setLayoutParams(lp);
        }
        if (expandStageBtn != null) {
            expandStageBtn.setExpanded(stageExpanded);
        }
    }

    /** 自绘剧场风右下角展开/收起圆形小按钮（对角双三角全屏图标） */
    private static final class ExpandIconButton extends View {
        private boolean expanded = false;
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint borderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint iconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path path = new android.graphics.Path();

        ExpandIconButton(Context ctx) {
            super(ctx);
            setClickable(true);
            setFocusable(true);
            bgPaint.setColor(0xCC18181B);
            borderPaint.setColor(0x66FAFAFA);
            borderPaint.setStyle(Paint.Style.STROKE);
            borderPaint.setStrokeWidth(ctx.getResources().getDisplayMetrics().density);
            iconPaint.setColor(0xFFFAFAFA);
            iconPaint.setStyle(Paint.Style.FILL);
        }

        void setExpanded(boolean exp) {
            this.expanded = exp;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            float r = Math.min(w, h) * 0.5f - borderPaint.getStrokeWidth();
            canvas.drawCircle(w * 0.5f, h * 0.5f, r, bgPaint);
            canvas.drawCircle(w * 0.5f, h * 0.5f, r, borderPaint);

            float pad = w * 0.30f;
            float left = pad, top = pad, right = w - pad, bottom = h - pad;
            float tri = (right - left) * 0.58f;
            if (!expanded) {
                // 向外展开（左上角 + 右下角实心对角双三角）
                path.reset();
                path.moveTo(left, top);
                path.lineTo(left + tri, top);
                path.lineTo(left, top + tri);
                path.close();
                canvas.drawPath(path, iconPaint);

                path.reset();
                path.moveTo(right, bottom);
                path.lineTo(right - tri, bottom);
                path.lineTo(right, bottom - tri);
                path.close();
                canvas.drawPath(path, iconPaint);
            } else {
                // 向内收起（指向中心的对角双三角）
                float cx = w * 0.5f, cy = h * 0.5f;
                float gap = w * 0.04f;
                path.reset();
                path.moveTo(cx - gap, cy - gap);
                path.lineTo(cx - gap - tri * 0.85f, cy - gap);
                path.lineTo(cx - gap, cy - gap - tri * 0.85f);
                path.close();
                canvas.drawPath(path, iconPaint);

                path.reset();
                path.moveTo(cx + gap, cy + gap);
                path.lineTo(cx + gap + tri * 0.85f, cy + gap);
                path.lineTo(cx + gap, cy + gap + tri * 0.85f);
                path.close();
                canvas.drawPath(path, iconPaint);
            }
        }
    }

    // ==================== 内部类：激光笔 + 红色手写笔标注浮层 View ====================

    private static final class LaserOverlayView extends View {
        private float normX = -1f, normY = -1f;
        private final Paint outerPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokeGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final List<List<float[]>> strokes = new ArrayList<>();
        private final android.graphics.Path reusePath = new android.graphics.Path();

        LaserOverlayView(Context ctx) {
            super(ctx);
            outerPaint.setColor(0x55FF1E18);
            corePaint.setColor(0xFFFF2B24);

            strokeGlowPaint.setColor(0x44FF2B24);
            strokeGlowPaint.setStyle(Paint.Style.STROKE);
            strokeGlowPaint.setStrokeCap(Paint.Cap.ROUND);
            strokeGlowPaint.setStrokeJoin(Paint.Join.ROUND);

            strokePaint.setColor(0xFFFF2B24);
            strokePaint.setStyle(Paint.Style.STROKE);
            strokePaint.setStrokeCap(Paint.Cap.ROUND);
            strokePaint.setStrokeJoin(Paint.Join.ROUND);
        }

        void setLaserPoint(float nx, float ny) {
            normX = nx;
            normY = ny;
            invalidate();
        }

        void startStroke(float nx, float ny) {
            List<float[]> s = new ArrayList<>();
            s.add(new float[]{nx, ny});
            strokes.add(s);
            invalidate();
        }

        void appendStroke(float nx, float ny) {
            if (strokes.isEmpty()) {
                startStroke(nx, ny);
                return;
            }
            strokes.get(strokes.size() - 1).add(new float[]{nx, ny});
            invalidate();
        }

        void clearStrokes() {
            if (strokes.isEmpty()) return;
            strokes.clear();
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            if (!strokes.isEmpty()) {
                float baseStroke = Math.max(3.5f, Math.min(w, h) * 0.0055f);
                strokeGlowPaint.setStrokeWidth(baseStroke * 2.2f);
                strokePaint.setStrokeWidth(baseStroke);
                for (List<float[]> pts : strokes) {
                    if (pts.isEmpty()) continue;
                    if (pts.size() == 1) {
                        float x = pts.get(0)[0] * w;
                        float y = pts.get(0)[1] * h;
                        canvas.drawCircle(x, y, baseStroke * 0.6f, corePaint);
                        continue;
                    }
                    reusePath.reset();
                    reusePath.moveTo(pts.get(0)[0] * w, pts.get(0)[1] * h);
                    for (int i = 1; i < pts.size(); i++) {
                        reusePath.lineTo(pts.get(i)[0] * w, pts.get(i)[1] * h);
                    }
                    canvas.drawPath(reusePath, strokeGlowPaint);
                    canvas.drawPath(reusePath, strokePaint);
                }
            }

            if (normX >= 0f && normY >= 0f) {
                float cx = normX * w;
                float cy = normY * h;
                float baseR = Math.max(8f, Math.min(w, h) * 0.015f);
                canvas.drawCircle(cx, cy, baseR * 2.1f, outerPaint);
                canvas.drawCircle(cx, cy, baseR, corePaint);
            }
        }
    }

    // ==================== 内部类：独立 16:9 满血副屏 Presentation ====================

    private final class StagePresentation extends Presentation {
        private ImageView stageImage;
        private WebView stageWeb;
        private TextView stageCover;
        private LaserOverlayView stageLaser;

        StagePresentation(Context outerContext, Display display) {
            super(outerContext, display);
        }

        @Override
        protected void onCreate(Bundle savedInstanceState) {
            super.onCreate(savedInstanceState);
            FrameLayout root = new FrameLayout(getContext());
            root.setBackgroundColor(Color.BLACK);

            stageImage = new ImageView(getContext());
            stageImage.setScaleType(ImageView.ScaleType.FIT_CENTER);
            stageImage.setVisibility(View.GONE);
            root.addView(stageImage, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            stageWeb = createConfiguredWebView(getContext(), false);
            stageWeb.setVisibility(View.GONE);
            root.addView(stageWeb, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            stageCover = new TextView(getContext());
            stageCover.setTextColor(0xFFFAFAFA);
            stageCover.setTextSize(32f);
            stageCover.setLetterSpacing(0.12f);
            stageCover.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            stageCover.setGravity(Gravity.CENTER);
            stageCover.setPadding(64, 64, 64, 64);
            root.addView(stageCover, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            stageLaser = new LaserOverlayView(getContext());
            root.addView(stageLaser, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

            setContentView(root);
        }

        void showBitmap(Bitmap bmp) {
            if (stageImage == null) return;
            stageCover.setVisibility(View.GONE);
            stageWeb.setVisibility(View.GONE);
            stageImage.setVisibility(View.VISIBLE);
            stageImage.setImageBitmap(bmp);
        }

        void showHtmlContent(String html) {
            if (stageWeb == null) return;
            stageCover.setVisibility(View.GONE);
            stageImage.setVisibility(View.GONE);
            stageWeb.setVisibility(View.VISIBLE);
            stageWeb.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "UTF-8", null);
        }

        void showIdleCover(String title) {
            if (stageCover == null) return;
            stageImage.setVisibility(View.GONE);
            stageWeb.setVisibility(View.GONE);
            stageCover.setVisibility(View.VISIBLE);
            stageCover.setText(title);
        }

        void stepHtmlSlide(boolean next) {
            dispatchHtmlSlideStep(stageWeb, next);
        }

        void setLaserPoint(float nx, float ny) {
            if (stageLaser != null) stageLaser.setLaserPoint(nx, ny);
        }

        void startStroke(float nx, float ny) {
            if (stageLaser != null) stageLaser.startStroke(nx, ny);
        }

        void appendStroke(float nx, float ny) {
            if (stageLaser != null) stageLaser.appendStroke(nx, ny);
        }

        void clearStrokes() {
            if (stageLaser != null) stageLaser.clearStrokes();
        }
    }
}
