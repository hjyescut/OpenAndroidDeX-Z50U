package com.ccrstech.openandroiddex.launcher;

import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Z50U: phone-side casting UI.
 *
 * The stock "正在投屏…" pill belongs to SystemUI and cannot be tapped by a normal app, so
 * CaptionService hosts a small accessibility-overlay pill in the same spot on display 0.
 * Tapping it opens a compact panel that drives wmd's Z50U cast verbs:
 *   - TV / mirror mode switch
 *   - TV logical resolution + DPI (presets + custom values)
 *   - video overscan ("去黑边")
 *   - send the current phone foreground app to the TV desktop, maximized
 * In mirror mode a transparent, focusable overlay on the external display captures
 * touch / mouse / keyboard and feeds them back to the phone display.
 */
final class PhoneCastBar {
    private static final int BG = 0xF21B2230;
    private static final int FIELD = 0xFF283345;
    private static final int FIELD_SEL = 0xFF2F6FED;
    private static final int ACCENT = 0xFF4F9DFF;
    private static final int TEXT = 0xFFF2F5FA;
    private static final int DIM = 0xFFAAB4C3;
    private static final int FAINT = 0xFF7C8798;
    private static final int DIVIDER = 0xFF39475C;

    private static PhoneCastBar inst;
    private static View lastExtHint;
    private static WindowManager lastExtHintWm;
    /** True while wmd reports mirror mode; LauncherActivity routes ext-display input to the phone. */
    static volatile boolean mirrorActive;

    static void attach(CaptionService service) {
        if (inst != null) inst.stop();
        inst = new PhoneCastBar();
        inst.start(service);
    }

    static void detach() {
        if (inst != null) {
            inst.stop();
            inst = null;
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final WmClient wm = new WmClient();
    private CaptionService service;
    private boolean attached;
    private Context phoneCtx;
    private WindowManager phoneWm;
    private TextView chip;
    private ScrollView menuRoot;
    private CastState state = new CastState();
    private String phonePkg;
    private String phoneLabel;
    private boolean refreshing;

    private TextView stateView;
    private TextView modeTv;
    private TextView modeMirror;
    private TextView fitBtn;
    private TextView appView;
    private TextView castBtn;
    private final List<TextView> resViews = new ArrayList<>();
    private final List<int[]> resSpecs = new ArrayList<>();
    private final List<TextView> dpiViews = new ArrayList<>();
    private final List<Integer> dpiSpecs = new ArrayList<>();
    private EditText customW;
    private EditText customH;
    private EditText customDpi;

    private int mirrorExt = -1;
    private WindowManager mirrorWm;
    private MirrorTouchView mirrorView;

    private final Runnable poller = new Runnable() {
        @Override
        public void run() {
            if (!attached) return;
            refreshOnce();
            main.postDelayed(this, 1200);
        }
    };

    private PhoneCastBar() {
    }

    // ── lifecycle ───────────────────────────────────────────────────────────

    private void start(CaptionService service) {
        attached = true;
        this.service = service;
        try {
            phoneCtx = CaptionService.overlayContext(0);
            if (phoneCtx == null) phoneCtx = service;
            phoneWm = (WindowManager) phoneCtx.getSystemService(Context.WINDOW_SERVICE);
            addChip();
            main.post(poller);
        } catch (Throwable t) {
            DexLog.warn("cast", "phone cast bar attach failed", t);
        }
    }

    private void stop() {
        attached = false;
        mirrorActive = false;
        main.removeCallbacksAndMessages(null);
        removeMenu();
        removeMirrorOverlay();
        try {
            if (phoneWm != null && chip != null) phoneWm.removeView(chip);
        } catch (Throwable ignored) {
        }
        chip = null;
        phoneWm = null;
        phoneCtx = null;
    }

    private void addChip() {
        if (phoneWm == null) return;
        chip = new TextView(phoneCtx);
        chip.setText("正在投屏… ▾");
        chip.setTextColor(TEXT);
        chip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        chip.setSingleLine(true);
        chip.setGravity(Gravity.CENTER_VERTICAL);
        chip.setPadding(dp(11), dp(5), dp(10), dp(5));
        chip.setBackground(roundStroke(phoneCtx, 0xD91E2735, 16, 0x55FFFFFF));
        chip.setOnClickListener(v -> {
            if (menuRoot != null) removeMenu();
            else showMenu();
        });
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.x = dp(6);
        lp.y = dp(8);
        lp.setTitle("OAD Cast Pill");
        phoneWm.addView(chip, lp);
    }

    // ── phone-side menu ─────────────────────────────────────────────────────

    private void showMenu() {
        try {
            Context ctx = phoneCtx;
            WindowManager win = phoneWm;
            if (ctx == null || win == null) return;
            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            int width = Math.max(dp(280), dm.widthPixels - dp(20));
            int height = Math.min((int) (dm.heightPixels * 0.72f), dp(620));

            ScrollView scroll = new ScrollView(ctx);
            scroll.setBackground(roundStroke(ctx, BG, 18, 0x33FFFFFF));
            scroll.setVerticalScrollBarEnabled(false);
            scroll.setOnTouchListener((v, ev) -> {
                if (ev.getAction() == MotionEvent.ACTION_OUTSIDE) {
                    removeMenu();
                    return true;
                }
                return false;
            });

            LinearLayout panel = new LinearLayout(ctx);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setPadding(dp(12), dp(11), dp(12), dp(13));
            scroll.addView(panel, new ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            panel.addView(buildHeader(ctx));
            stateView = new TextView(ctx);
            stateView.setTextColor(DIM);
            stateView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            stateView.setPadding(dp(2), dp(2), dp(2), dp(8));
            panel.addView(stateView);

            panel.addView(sectionLabel(ctx, "投屏模式"));
            LinearLayout modeRow = new LinearLayout(ctx);
            modeRow.setOrientation(LinearLayout.HORIZONTAL);
            modeTv = chipView(ctx, "TV 模式（PC 桌面）", () -> switchMode("tv"));
            modeMirror = chipView(ctx, "镜像模式（手机画面）", () -> switchMode("mirror"));
            modeRow.addView(modeTv, weightLp(1f, dp(6)));
            modeRow.addView(modeMirror, weightLp(1f, 0));
            panel.addView(modeRow);

            panel.addView(sectionLabel(ctx, "TV 分辨率"));
            int[][] res = {{2560, 1440, 213}, {1920, 1080, 240}, {1600, 900, 240}, {1280, 720, 213}};
            for (int i = 0; i < res.length; i += 2) {
                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                for (int j = 0; j < 2; j++) {
                    int idx = i + j;
                    if (idx >= res.length) break;
                    final int rw = res[idx][0];
                    final int rh = res[idx][1];
                    final int rd = res[idx][2];
                    TextView c = chipView(ctx, rw + " × " + rh + "  @" + rd + "dpi",
                            () -> applyResolution(rw, rh, rd));
                    resViews.add(c);
                    resSpecs.add(new int[]{rw, rh, rd});
                    row.addView(c, weightLp(1f, j == 0 ? dp(6) : 0));
                }
                panel.addView(row);
            }
            LinearLayout customSizeRow = new LinearLayout(ctx);
            customSizeRow.setOrientation(LinearLayout.HORIZONTAL);
            customSizeRow.setGravity(Gravity.CENTER_VERTICAL);
            customW = numField(ctx, "宽");
            customH = numField(ctx, "高");
            customSizeRow.addView(customW, weightLp(1f, dp(6)));
            TextView x = new TextView(ctx);
            x.setText("×");
            x.setTextColor(DIM);
            x.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            x.setGravity(Gravity.CENTER);
            customSizeRow.addView(x, new LinearLayout.LayoutParams(dp(20), ViewGroup.LayoutParams.WRAP_CONTENT));
            customSizeRow.addView(customH, weightLp(1f, dp(8)));
            TextView applySize = chipView(ctx, "应用自定义分辨率", this::applyCustomSize);
            customSizeRow.addView(applySize, new LinearLayout.LayoutParams(dp(132), ViewGroup.LayoutParams.WRAP_CONTENT));
            panel.addView(customSizeRow);

            panel.addView(sectionLabel(ctx, "TV DPI"));
            int[] dpis = {160, 213, 240, 280, 320, 0};
            String[] dpiNames = {"160 大屏", "213 宽松", "240 均衡", "280 精细", "320 小屏", "重置"};
            for (int i = 0; i < dpis.length; i += 3) {
                LinearLayout row = new LinearLayout(ctx);
                row.setOrientation(LinearLayout.HORIZONTAL);
                for (int j = 0; j < 3 && i + j < dpis.length; j++) {
                    final int dpi = dpis[i + j];
                    final String name = dpiNames[i + j];
                    TextView c = chipView(ctx, dpi == 0 ? name : name + " dpi",
                            () -> applyDpi(dpi));
                    dpiViews.add(c);
                    dpiSpecs.add(dpi);
                    row.addView(c, weightLp(1f, j == 0 ? dp(6) : 0));
                }
                panel.addView(row);
            }
            LinearLayout customDpiRow = new LinearLayout(ctx);
            customDpiRow.setOrientation(LinearLayout.HORIZONTAL);
            customDpiRow.setGravity(Gravity.CENTER_VERTICAL);
            customDpi = numField(ctx, "自定义 DPI (72-640)");
            customDpiRow.addView(customDpi, weightLp(1f, dp(6)));
            TextView applyDpi = chipView(ctx, "应用 DPI", this::applyCustomDpi);
            customDpiRow.addView(applyDpi, new LinearLayout.LayoutParams(dp(108), ViewGroup.LayoutParams.WRAP_CONTENT));
            panel.addView(customDpiRow);

            LinearLayout fitRow = new LinearLayout(ctx);
            fitRow.setOrientation(LinearLayout.HORIZONTAL);
            fitRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView fitLabel = new TextView(ctx);
            fitLabel.setText("视频去黑边（放大裁边，约 12.5%）");
            fitLabel.setTextColor(TEXT);
            fitLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            fitLabel.setPadding(dp(2), 0, dp(6), 0);
            fitRow.addView(fitLabel, weightLp(1f, 0));
            fitBtn = chipView(ctx, "开启", () -> toggleFit());
            fitRow.addView(fitBtn, new LinearLayout.LayoutParams(dp(138), ViewGroup.LayoutParams.WRAP_CONTENT));
            panel.addView(fitRow, topMargin(dp(9)));

            panel.addView(sectionLabel(ctx, "当前 App 投到外接屏"));
            appView = new TextView(ctx);
            appView.setTextColor(DIM);
            appView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            appView.setPadding(dp(2), 0, dp(2), dp(6));
            appView.setText("读取手机前台应用…");
            panel.addView(appView);
            castBtn = chipView(ctx, "将当前 App 最大化投到外接屏（TV 模式）", this::castCurrentApp);
            castBtn.setBackground(roundFill(ctx, FIELD_SEL, 10));
            castBtn.setTextColor(Color.WHITE);
            panel.addView(castBtn, topMargin(0));

            TextView tip = new TextView(ctx);
            tip.setText("提示：镜像模式下，外接屏可直接触摸/鼠标操作手机画面；TV 模式下可选择电视分辨率与 DPI。");
            tip.setTextColor(FAINT);
            tip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            tip.setPadding(dp(2), dp(9), dp(2), 0);
            panel.addView(tip);

            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    width, height,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                            | WindowManager.LayoutParams.FLAG_DIM_BEHIND,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = dp(10);
            lp.y = dp(44);
            lp.dimAmount = 0.20f;
            lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED;
            lp.setTitle("OAD Cast Menu");
            win.addView(scroll, lp);
            menuRoot = scroll;
            updateMenuState();
            refreshOnce();
        } catch (Throwable t) {
            DexLog.warn("cast", "cannot open cast menu", t);
            Toast.makeText(phoneCtx, "无法打开投屏菜单", Toast.LENGTH_SHORT).show();
        }
    }

    private View buildHeader(Context ctx) {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(2), 0, 0, 0);
        TextView title = new TextView(ctx);
        title.setText("投屏与显示");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        row.addView(title, weightLp(1f, 0));
        TextView close = new TextView(ctx);
        close.setText("✕");
        close.setTextColor(DIM);
        close.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f);
        close.setGravity(Gravity.CENTER);
        close.setPadding(dp(10), dp(2), dp(6), dp(4));
        close.setOnClickListener(v -> removeMenu());
        row.addView(close);
        return row;
    }

    private TextView sectionLabel(Context ctx, String text) {
        TextView t = new TextView(ctx);
        t.setText(text);
        t.setTextColor(FAINT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        t.setPadding(dp(2), dp(9), dp(2), dp(4));
        return t;
    }

    private EditText numField(Context ctx, String hint) {
        EditText e = new EditText(ctx);
        e.setHint(hint);
        e.setHintTextColor(FAINT);
        e.setTextColor(TEXT);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setGravity(Gravity.CENTER);
        e.setPadding(dp(6), dp(7), dp(6), dp(7));
        e.setBackground(roundStroke(ctx, FIELD, 9, 0x33FFFFFF));
        return e;
    }

    private TextView chipView(Context ctx, String text, Runnable onClick) {
        TextView v = new TextView(ctx);
        v.setText(text);
        v.setTextColor(TEXT);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        v.setGravity(Gravity.CENTER);
        v.setSingleLine(true);
        v.setEllipsize(android.text.TextUtils.TruncateAt.END);
        v.setPadding(dp(5), dp(8), dp(5), dp(8));
        v.setBackground(roundFill(ctx, FIELD, 10));
        v.setOnClickListener(x -> onClick.run());
        return v;
    }

    private void styleChip(TextView v, boolean selected) {
        if (v == null) return;
        v.setBackground(roundFill(phoneCtx, selected ? FIELD_SEL : FIELD, 10));
        v.setTextColor(selected ? Color.WHITE : TEXT);
    }

    private LinearLayout.LayoutParams weightLp(float w, int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, w);
        if (leftMargin > 0) {
            lp.leftMargin = leftMargin;
            lp.rightMargin = leftMargin;
        }
        lp.topMargin = dp(3);
        lp.bottomMargin = dp(3);
        return lp;
    }

    private LinearLayout.LayoutParams topMargin(int top) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = top;
        return lp;
    }

    private void removeMenu() {
        if (menuRoot != null) {
            try {
                if (menuRoot.getContext() != null) {
                    WindowManager w = (WindowManager) menuRoot.getContext()
                            .getSystemService(Context.WINDOW_SERVICE);
                    if (w != null) w.removeView(menuRoot);
                }
            } catch (Throwable ignored) {
            }
            menuRoot = null;
        }
        stateView = null;
        modeTv = modeMirror = fitBtn = appView = castBtn = null;
        resViews.clear();
        resSpecs.clear();
        dpiViews.clear();
        dpiSpecs.clear();
        customW = customH = customDpi = null;
    }

    private void updateMenuState() {
        if (menuRoot == null) return;
        StringBuilder sb = new StringBuilder();
        if (state.ext <= 0) {
            sb.append("未检测到外接显示器");
        } else {
            sb.append("tv".equals(state.mode) ? "当前：TV 模式" : "当前：镜像模式");
            sb.append(" · 逻辑 ").append(state.extW).append("×").append(state.extH)
                    .append(" @").append(state.extDpi).append("dpi");
            if ("tv".equals(state.mode)) {
                sb.append(" · 去黑边").append(state.fit ? "开" : "关");
            }
            sb.append(" · 外接屏 #").append(state.ext);
        }
        if (stateView != null) stateView.setText(sb.toString());
        styleChip(modeTv, "tv".equals(state.mode));
        styleChip(modeMirror, "mirror".equals(state.mode));
        for (int i = 0; i < resViews.size() && i < resSpecs.size(); i++) {
            int[] r = resSpecs.get(i);
            styleChip(resViews.get(i), state.baseW == r[0] && state.baseH == r[1]);
        }
        for (int i = 0; i < dpiViews.size() && i < dpiSpecs.size(); i++) {
            int d = dpiSpecs.get(i);
            styleChip(dpiViews.get(i), d == 0 ? false : state.extDpi == d);
        }
        if (fitBtn != null) fitBtn.setText(state.fit ? "已开启（点击关闭）" : "已关闭（点击开启）");
        styleChip(fitBtn, state.fit);
        if (castBtn != null) castBtn.setAlpha(phonePkg == null ? 0.45f : 1f);
    }

    private void refreshOnce() {
        if (refreshing) return;
        refreshing = true;
        wm.post(() -> {
            String cast = wm.castState();
            String[] top = wm.top(0);
            main.post(() -> {
                refreshing = false;
                if (!attached) return;
                CastState s = CastState.parse(cast);
                if (s != null) applyState(s);
                updateForeground(top);
                // Z50U / Android 13: touching the phone display moves the single
                // focused display back to display 0, after which physical keys and the
                // mouse pointer go to the phone instead of the TV. While our phone-side
                // menu is closed, keep the external desktop as the focused display.
                if (s != null && s.ext > 0 && menuRoot == null) {
                    final int ext = s.ext;
                    wm.post(() -> wm.focus(ext));
                }
            });
        });
    }

    private void applyState(CastState s) {
        state = s;
        mirrorActive = "mirror".equals(s.mode);
        updateMenuState();
        ensureMirrorOverlay(s);
    }

    private void applyStateReply(String reply) {
        CastState s = CastState.parse(reply);
        if (s != null) applyState(s);
    }

    private void switchMode(String mode) {
        toast("正在切换到" + ("mirror".equals(mode) ? "镜像模式…" : "TV 模式…"));
        wm.post(() -> {
            String r = wm.castMode(mode);
            main.post(() -> {
                if (!attached) return;
                if (r != null && r.startsWith("OK ")) {
                    applyStateReply(r);
                    if ("mirror".equals(mode)) toast("镜像模式已开启：外接屏可直接触摸操作手机");
                    else {
                        removeMirrorOverlay();
                        toast("已切换到 TV 模式");
                    }
                } else {
                    toast("切换失败：" + (r == null ? "wmd 未响应" : r));
                }
            });
        });
    }

    private void applyResolution(int w, int h, int dpi) {
        wm.post(() -> {
            String r = wm.tvSize(w, h);
            if (dpi > 0) r = wm.tvDpi(dpi);
            String finalReply = r;
            main.post(() -> {
                if (!attached) return;
                if (finalReply != null && finalReply.startsWith("OK ")) {
                    applyStateReply(finalReply);
                    toast("已设置 TV 分辨率 " + w + "×" + h + (dpi > 0 ? "，DPI " + dpi : ""));
                } else {
                    toast("设置分辨率失败：" + (finalReply == null ? "wmd 未响应" : finalReply));
                }
            });
        });
    }

    private void applyCustomSize() {
        Integer w = parseInt(customW);
        Integer h = parseInt(customH);
        if (w == null || h == null || w < 640 || h < 360 || w > 7680 || h > 4320) {
            toast("请输入有效分辨率（宽 640-7680，高 360-4320）");
            return;
        }
        applyResolution(w, h, 0);
    }

    private void applyDpi(int dpi) {
        wm.post(() -> {
            String r = wm.tvDpi(dpi);
            main.post(() -> {
                if (!attached) return;
                if (r != null && r.startsWith("OK ")) {
                    applyStateReply(r);
                    toast(dpi == 0 ? "DPI 已重置为默认" : "已设置 TV DPI " + dpi);
                } else {
                    toast("设置 DPI 失败：" + (r == null ? "wmd 未响应" : r));
                }
            });
        });
    }

    private void applyCustomDpi() {
        Integer d = parseInt(customDpi);
        if (d == null || d < 72 || d > 640) {
            toast("请输入有效 DPI（72-640）");
            return;
        }
        applyDpi(d);
    }

    private void toggleFit() {
        final boolean want = !state.fit;
        wm.post(() -> {
            String r = wm.tvFit(want);
            main.post(() -> {
                if (!attached) return;
                if (r != null && r.startsWith("OK ")) {
                    applyStateReply(r);
                    toast(want ? "视频去黑边已开启（画面放大裁边）" : "视频去黑边已关闭");
                } else {
                    toast("切换失败：" + (r == null ? "wmd 未响应" : r));
                }
            });
        });
    }

    private void updateForeground(String[] top) {
        if (!attached) return;
        String pkg = top != null && top.length >= 2 ? top[1] : null;
        if (pkg == null || isPhoneShell(pkg)) {
            phonePkg = null;
            phoneLabel = null;
            if (appView != null) {
                appView.setText(pkg == null ? "无法读取手机前台应用" : "当前在手机桌面或系统界面，请先打开要投屏的 App");
            }
            updateMenuState();
            return;
        }
        if (pkg.equals(phonePkg)) {
            // A freshly opened menu builds a new appView with the placeholder text;
            // the foreground package may not have changed, so refresh that label too.
            if (appView != null) {
                appView.setText(phoneLabel != null
                        ? "当前 App：" + phoneLabel + "（" + phonePkg + "）"
                        : "当前 App：" + phonePkg);
            }
            updateMenuState();
            return;
        }
        phonePkg = pkg;
        wm.post(() -> {
            String label = null;
            try {
                PackageManager pm = phoneCtx.getPackageManager();
                label = String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
            } catch (Throwable ignored) {
            }
            final String shown = label == null ? pkg : label;
            main.post(() -> {
                if (!attached || !pkg.equals(phonePkg)) return;
                phoneLabel = shown;
                if (appView != null) {
                    appView.setText("当前 App：" + shown + "（" + pkg + "）");
                }
                updateMenuState();
            });
        });
        if (appView != null) appView.setText("当前 App：" + pkg);
        updateMenuState();
    }

    private static boolean isPhoneShell(String pkg) {
        return pkg == null || pkg.isEmpty()
                || "com.ccrstech.openandroiddex.launcher".equals(pkg)
                || "com.zte.mifavor.launcher".equals(pkg)
                || "com.android.systemui".equals(pkg)
                || "android".equals(pkg);
    }

    private void castCurrentApp() {
        final String pkg = phonePkg;
        if (pkg == null) {
            toast("请先在手机上打开要投屏的 App");
            return;
        }
        final String label = phoneLabel == null ? pkg : phoneLabel;
        toast("正在将 " + label + " 投到外接屏并最大化…");
        wm.post(() -> {
            String r = wm.castApp(pkg);
            String castState = wm.castState();
            main.post(() -> {
                if (!attached) return;
                if (r != null && r.startsWith("OK ")) {
                    removeMirrorOverlay();
                    CastState s = CastState.parse(castState);
                    if (s != null) applyState(s);
                    LauncherActivity.castAppFromPhone(pkg);
                    removeMenu();
                } else {
                    toast("投屏失败：" + (r == null ? "wmd 未响应" : r));
                }
            });
        });
    }

    private void toast(String text) {
        try {
            Context c = phoneCtx != null ? phoneCtx : null;
            if (c != null) Toast.makeText(c, text, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    private static Integer parseInt(EditText e) {
        if (e == null) return null;
        try {
            String s = e.getText().toString().trim();
            if (s.isEmpty()) return null;
            return Integer.parseInt(s);
        } catch (Throwable t) {
            return null;
        }
    }

    // ── mirror-mode input bridge on the external display ───────────────────

    private boolean mirrorOverlayTried;
    private int mirrorOverlayTriedExt = -1;

    private void ensureMirrorOverlay(CastState s) {
        boolean want = "mirror".equals(s.mode) && s.ext > 0;
        if (!want) {
            removeMirrorOverlay();
            return;
        }
        if (mirrorView != null && mirrorExt == s.ext) return;
        if (mirrorOverlayTried && mirrorOverlayTriedExt == s.ext) return;
        removeMirrorOverlay();
        for (int pass = 0; pass < 2; pass++) {
            Context ctx = overlayCtx(service, s.ext, pass);
            if (ctx == null) continue;
            try {
                WindowManager win = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                MirrorTouchView v = new MirrorTouchView(ctx, wm);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT);
                lp.gravity = Gravity.TOP | Gravity.START;
                lp.setTitle("OAD Mirror Input");
                win.addView(v, lp);
                v.setFocusable(true);
                v.setFocusableInTouchMode(true);
                v.requestFocus();
                mirrorView = v;
                mirrorWm = win;
                mirrorExt = s.ext;
                mirrorOverlayTried = true;
                mirrorOverlayTriedExt = s.ext;
                DexLog.step("cast", "mirror input overlay added on display " + s.ext
                        + " (pass " + pass + ")");
                return;
            } catch (Throwable t) {
                DexLog.warn("cast", "mirror input overlay pass " + pass + " failed", t);
            }
        }
        mirrorOverlayTried = true;
        mirrorOverlayTriedExt = s.ext;
        DexLog.step("cast", "mirror overlay unavailable on display " + s.ext
                + " — LauncherActivity dispatch fallback handles input");
    }

    /** Overlay context on a display: window context first, direct display context as fallback. */
    private static Context overlayCtx(CaptionService s, int displayId, int pass) {
        if (pass == 0) return CaptionService.overlayContext(displayId);
        if (s == null) s = CaptionService.live();
        if (s == null) return null;
        try {
            DisplayManager dm = (DisplayManager) s.getSystemService(Context.DISPLAY_SERVICE);
            Display d = dm == null ? null : dm.getDisplay(displayId);
            return d == null ? null : s.createDisplayContext(d);
        } catch (Throwable t) {
            return null;
        }
    }

    private void removeMirrorOverlay() {
        if (mirrorView != null) {
            try {
                if (mirrorWm != null) mirrorWm.removeView(mirrorView);
            } catch (Throwable ignored) {
            }
        }
        mirrorView = null;
        mirrorWm = null;
        mirrorExt = -1;
        mirrorOverlayTried = false;
        mirrorOverlayTriedExt = -1;
    }

    private static final class MirrorTouchView extends View {
        private final WmClient client;
        private boolean touching;

        MirrorTouchView(Context ctx, WmClient client) {
            super(ctx);
            this.client = client;
            setBackgroundColor(Color.TRANSPARENT);
            setFocusable(true);
            setFocusableInTouchMode(true);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN: {
                    int buttons = ev.getButtonState();
                    if ((buttons & MotionEvent.BUTTON_SECONDARY) != 0) {
                        postKey(KeyEvent.KEYCODE_BACK);
                        return true;
                    }
                    if ((buttons & MotionEvent.BUTTON_TERTIARY) != 0) {
                        postKey(KeyEvent.KEYCODE_HOME);
                        return true;
                    }
                    touching = true;
                    send(1, ev.getX(), ev.getY());
                    return true;
                }
                case MotionEvent.ACTION_MOVE:
                    if (touching) send(1, ev.getX(), ev.getY());
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (touching) {
                        touching = false;
                        send(0, ev.getX(), ev.getY());
                    }
                    return true;
                default:
                    return true;
            }
        }

        private void send(int want, float x, float y) {
            final int px = Math.round(x);
            final int py = Math.round(y);
            final int w = want;
            client.post(() -> client.mirrorTouch(w, px, py));
        }

        private void postKey(int code) {
            client.post(() -> {
                client.mirrorKey(true, code, 0);
                client.mirrorKey(false, code, 0);
            });
        }

        @Override
        public boolean dispatchKeyEvent(KeyEvent event) {
            int action = event.getAction();
            if (action == KeyEvent.ACTION_DOWN || action == KeyEvent.ACTION_UP) {
                final boolean down = action == KeyEvent.ACTION_DOWN;
                final int code = event.getKeyCode();
                final int meta = event.getMetaState();
                client.post(() -> client.mirrorKey(down, code, meta));
            }
            return true;
        }
    }

    // ── external-screen confirmation hint ───────────────────────────────────

    static void showExternalHint(Context sender, String text) {
        if (sender == null || text == null) return;
        try {
            DisplayManager dm = (DisplayManager) sender.getSystemService(Context.DISPLAY_SERVICE);
            if (dm == null) return;
            Display ext = null;
            for (Display d : dm.getDisplays()) {
                if (d.getDisplayId() == 0) continue;
                if ((d.getFlags() & Display.FLAG_PRESENTATION) == 0) continue;
                ext = d;
                if (d.getState() == Display.STATE_ON) break;
            }
            if (ext == null) return;
            if (lastExtHint != null) {
                try {
                    if (lastExtHintWm != null) lastExtHintWm.removeView(lastExtHint);
                } catch (Throwable ignored) {
                }
                lastExtHint = null;
                lastExtHintWm = null;
            }
            CaptionService svc = CaptionService.live();
            for (int pass = 0; pass < 2; pass++) {
                final Context ctx = overlayCtx(svc, ext.getDisplayId(), pass);
                if (ctx == null) continue;
                try {
                    final WindowManager win =
                            (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                    TextView tv = new TextView(ctx);
                    tv.setText(text);
                    tv.setTextColor(Color.WHITE);
                    tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                    tv.setGravity(Gravity.CENTER);
                    tv.setPadding(dp(ctx, 18), dp(ctx, 10), dp(ctx, 18), dp(ctx, 10));
                    tv.setBackground(roundStroke(ctx, 0xE61B2230, 14, 0x55FFFFFF));
                    WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                            PixelFormat.TRANSLUCENT);
                    lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                    lp.y = dp(ctx, 22);
                    lp.setTitle("OAD Cast Hint");
                    win.addView(tv, lp);
                    lastExtHint = tv;
                    lastExtHintWm = win;
                    new Handler(Looper.getMainLooper()).postDelayed(() -> {
                        try {
                            win.removeView(tv);
                        } catch (Throwable ignored) {
                        }
                        if (lastExtHint == tv) {
                            lastExtHint = null;
                            lastExtHintWm = null;
                        }
                    }, 4000);
                    return;
                } catch (Throwable t) {
                    DexLog.warn("cast", "external hint pass " + pass + " failed", t);
                }
            }
        } catch (Throwable t) {
            DexLog.warn("cast", "external hint failed", t);
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private int dp(float v) {
        return dp(phoneCtx, v);
    }

    private static int dp(Context ctx, float v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }

    private static GradientDrawable roundFill(Context ctx, int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(color);
        g.setCornerRadius(dp(ctx, radiusDp));
        return g;
    }

    private static GradientDrawable roundStroke(Context ctx, int color, float radiusDp, int stroke) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setColor(color);
        g.setCornerRadius(dp(ctx, radiusDp));
        g.setStroke(1, stroke);
        return g;
    }

    // ── CASTSTATE parser ────────────────────────────────────────────────────

    static final class CastState {
        String mode = "tv";
        boolean fit;
        int baseW, baseH;
        int ext = -1, extW, extH, extDpi, physW, physH, stack;
        int destL, destT, destR, destB;

        static CastState parse(String reply) {
            if (reply == null || !reply.startsWith("OK ")) return null;
            CastState s = new CastState();
            String[] parts = reply.substring(3).trim().split("\\s+");
            for (String p : parts) {
                int eq = p.indexOf('=');
                if (eq <= 0) continue;
                String k = p.substring(0, eq);
                String v = p.substring(eq + 1);
                try {
                    switch (k) {
                        case "mode": s.mode = v; break;
                        case "fit": s.fit = "1".equals(v); break;
                        case "baseW": s.baseW = Integer.parseInt(v); break;
                        case "baseH": s.baseH = Integer.parseInt(v); break;
                        case "ext": s.ext = Integer.parseInt(v); break;
                        case "extW": s.extW = Integer.parseInt(v); break;
                        case "extH": s.extH = Integer.parseInt(v); break;
                        case "extDpi": s.extDpi = Integer.parseInt(v); break;
                        case "physW": s.physW = Integer.parseInt(v); break;
                        case "physH": s.physH = Integer.parseInt(v); break;
                        case "stack": s.stack = Integer.parseInt(v); break;
                        case "dest": {
                            String[] d = v.split(",");
                            if (d.length == 4) {
                                s.destL = Integer.parseInt(d[0]);
                                s.destT = Integer.parseInt(d[1]);
                                s.destR = Integer.parseInt(d[2]);
                                s.destB = Integer.parseInt(d[3]);
                            }
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            return s;
        }
    }
}