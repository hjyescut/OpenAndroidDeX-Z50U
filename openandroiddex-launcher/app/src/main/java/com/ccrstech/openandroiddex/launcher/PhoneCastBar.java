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
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Z50U v9: phone-side casting / display control menu.
 *
 * Differences from v8:
 *  - NEVER draws over SystemUI's top-left "正在投屏…" pill. With an external
 *    display attached it is a narrow vertical tab docked to the RIGHT edge,
 *    around 42% screen height; tapping it expands the panel and tapping
 *    outside / "收起" collapses it back to the tab. No external display → no
 *    tab at all.
 *  - Resolutions and DPI are dropdown lists (ratio groups, then chips) instead
 *    of a wall of buttons; custom values live inside the same dropdowns.
 *  - Keyboard / mouse focus can be explicitly handed to the phone screen or
 *    back to the external display, with the current focus shown live.
 *  - External foreground app can be pulled back to the phone screen.
 *  - Mirror-mode input bridge unchanged from v8.
 */
final class PhoneCastBar {
    private static final int BG = 0xFF1B2230;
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
    /** True while the built-in panel is dark (SCREEN 0), read by the external desktop's tile. */
    static volatile boolean panelOff;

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

    /** v20.28: the OAD phone home / QS tile is on the phone screen — never auto-shade it. */
    static volatile boolean entryForeground;

    static void setEntryForeground(boolean on) {
        entryForeground = on;
        if (on) dismissBurnShadeFromEntry();
    }

    /** v20.27: OAD phone home / QS tile — drop the idle burn-in black shade for a screen. */
    static void dismissBurnShadeFromEntry() {
        final PhoneCastBar b = inst;
        if (b == null) return;
        b.main.post(() -> {
            if (b.burnShadeOn) b.hideBurnShade(true);
        });
    }

    /** v20.27: phone-side OAD entry / QS tile — is the cast bar (CaptionService) alive? */
    static boolean isRunning() {
        return inst != null;
    }

    /** v20.27: open the full 投屏中心 panel on the phone from the OAD phone home / QS tile. */
    static boolean showPanelFromEntry() {
        final PhoneCastBar b = inst;
        if (b == null) return false;
        b.main.post(() -> {
            b.hideQuickMenu();
            b.showMenu();
        });
        return true;
    }

    /** v20.20: desktop 投屏中心 reads/toggles the phone burn-in shade through these hooks. */
    static boolean isBurnShadeOn() {
        return inst != null && inst.burnShadeOn;
    }

    static void toggleBurnShadeFromMenu() {
        final PhoneCastBar b = inst;
        if (b == null) return;
        b.main.post(() -> {
            if (b.burnShadeOn) b.hideBurnShade(true);
            else b.showBurnShade();
        });
    }

    static void cycleAutoBurnFromMenu() {
        final PhoneCastBar b = inst;
        if (b != null) b.main.post(b::cycleAutoBurn);
    }

    static int autoBurnMin() {
        return inst == null ? 0 : inst.autoBurnMin;
    }

    private void removeHandleViewsOnly() {
        if (phoneWm != null && handle != null && handleAdded) {
            try {
                phoneWm.removeView(handle);
            } catch (Throwable ignored) {
            }
        }
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final WmClient wm = new WmClient();
    private CaptionService service;
    private boolean attached;
    private Context phoneCtx;
    private WindowManager phoneWm;
    private TextView handle;
    private boolean handleAdded;
    private int screenW, screenH;
    private View menuRoot;
    // v20.7: compact quick menu opened from the edge tab; "更多设置" opens the full panel.
    private View quickRoot;
    private TextView qStateView, qTvBtn, qMirrorBtn, qFitBtn;
    private CastState state = new CastState();
    private String phonePkg;
    private String phoneLabel;
    private boolean refreshing;
    /** -2 = auto (follow external while menu is closed), 0 = pinned to phone. */
    private int focusWanted = -2;
    /** Persisted across PhoneCastBar/CaptionService restarts: true = user pinned focus to the phone. */
    private boolean pinnedPhone;
    private android.content.SharedPreferences prefs;
    private long lastPhoneAssert;
    private int lastExt = -1;
    private int castFails;

    private TextView stateView;
    private TextView modeTv;
    private TextView modeMirror;
    private TextView fitBtn;
    private TextView resBtn;
    private TextView dpiBtn;
    private TextView focusNow;
    private TextView focusPhone;
    private TextView focusExt;
    private TextView appView;
    private TextView castBtn;
    /** v20.12: the 窗口 / 最大化 / 全屏 chips shown under the cast button. */
    private LinearLayout castModeRow;
    private TextView extAppView;
    private TextView pullBtn;
    private TextView burnStateView;
    private TextView burnShadeBtn;
    private TextView burnPanelBtn;
    private TextView burnAutoBtn;
    private TextView rotAutoBtn;
    private TextView rotLockBtn;
    private LinearLayout mirrorAdaptBox;
    private TextView mirrorAdaptState;
    private TextView audioOutNow;
    private TextView touchAssistBtn;
    private TextView mirrorWinBtn;
    private final List<TextView> audioOutChips = new ArrayList<>();
    private final List<AudioOutputs.Out> audioOutList = new ArrayList<>();
    private TextView mirrorLandBtn;
    private TextView mirrorPortBtn;
    private View burnShade;
    private boolean burnShadeOn;
    private int autoBurnMin;
    private long idleSince;
    private WindowManager.LayoutParams handleLp;
    private int handleShiftStep;
    private long lastHandleShift;
    // v20.8: user-movable edge tab (left/right edge, up/down) + auto-collapsing menu.
    // v20.10: the tab is a drawer. After HANDLE_IDLE_MS without a touch it slides back
    // into its edge and only a narrow strip is left; a tap on the strip pulls the tab
    // out again. An open menu (the quick menu, and the panel "更多设置" opens from it)
    // stays for MENU_AUTO_HIDE_MS without a touch.
    private static final long MENU_AUTO_HIDE_MS = 15000L;
    private static final long HANDLE_IDLE_MS = 3000L;
    // v20.20: one-state 灵犀边栏-style slim edge handle — a semi-transparent OAD-blue capsule
    // with a chevron (‹ / ›). No separate collapsed strip vs pulled-out tab any more: a tap
    // opens the 投屏中心 panel directly, a drag moves it along the edge. This is also the
    // root fix for the "enlarged blue block after burn-in shade wakes" bug: ensureHandle()
    // used to run styleHandleForEdge() while the old handleCollapsed flag was still true,
    // painting the blue/empty collapsed style onto a freshly created 26x92dp window.
    // v20.22: restored the two-state drawer — collapsed slim strip (7x52dp, plain OAD-blue)
    // and the pulled-out tab (26x92dp, shows the "▶ 投屏"/"◀ 投屏" arrow + label); 3 s idle
    // folds it back into the strip. The v20.19/v20.20 "enlarged blue block after burn-in
    // shade wakes" bug stays fixed: ensureHandle() resets handleCollapsed BEFORE styling.
    private static final int HANDLE_W_DP = 26, HANDLE_H_DP = 92;
    private static final int STRIP_W_DP = 7, STRIP_H_DP = 52;
    private int handleEdge = 1;              // 0 = left edge, 1 = right edge
    private float handleYFrac = 0.42f;
    private boolean tabUserPlaced;
    private boolean handleDragging;
    /** v20.10: the tab is folded into its edge — only the narrow strip shows. */
    private boolean handleCollapsed;
    private android.animation.ValueAnimator handleAnim;
    private float dragDownX, dragDownY;
    private int dragStartX, dragStartY;
    private final Runnable menuAutoHide = () -> {
        hideQuickMenu();
        hideMenu();
        armHandleIdle();
    };
    /** v20.22: 3 s without a touch (and no open menu) folds the tab back into the edge strip. */
    private final Runnable handleIdle = () -> {
        if (quickRoot == null && menuRoot == null) setHandleCollapsed(true);
    };
    private LinearLayout resDrop;
    private LinearLayout dpiDrop;
    private final List<TextView> resChips = new ArrayList<>();
    private final List<int[]> resSpecs = new ArrayList<>();
    private final List<TextView> dpiChips = new ArrayList<>();
    private final List<Integer> dpiSpecs = new ArrayList<>();
    private final List<TextView> rotChips = new ArrayList<>();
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
            refreshScreenMetrics();
            refreshOnce();
            autoBurnTick();
            shiftHandleTick();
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
            prefs = service.getSharedPreferences("oad_cast_bar", Context.MODE_PRIVATE);
            pinnedPhone = prefs.getBoolean("pin_phone_focus", false);
            focusWanted = pinnedPhone ? 0 : -2;
            autoBurnMin = prefs.getInt("burn_auto_min", 0);
            if (autoBurnMin != 1 && autoBurnMin != 3 && autoBurnMin != 5) autoBurnMin = 0;
            handleEdge = "left".equals(prefs.getString("tab_edge", "right")) ? 0 : 1;
            handleYFrac = Math.max(0.02f, Math.min(0.92f, prefs.getFloat("tab_y_frac", 0.42f)));
            tabUserPlaced = prefs.contains("tab_edge") || prefs.contains("tab_y_frac");
            phoneCtx = CaptionService.overlayContext(0);
            if (phoneCtx == null) phoneCtx = service;
            phoneWm = (WindowManager) phoneCtx.getSystemService(Context.WINDOW_SERVICE);
            DisplayMetrics dm = phoneCtx.getResources().getDisplayMetrics();
            screenW = dm.widthPixels;
            screenH = dm.heightPixels;
            main.post(poller);
        } catch (Throwable t) {
            DexLog.warn("cast", "phone cast bar attach failed", t);
        }
    }

    private void stop() {
        attached = false;
        mirrorActive = false;
        main.removeCallbacksAndMessages(null);
        hideMenu();
        hideQuickMenu();
        hideBurnShade(false);
        removeHandle();
        removeMirrorOverlay();
        phoneWm = null;
        phoneCtx = null;
    }

    /**
     * v20.11: the phone's own display can rotate while the bar is attached (e.g. Douyin
     * landscape fullscreen in mirror mode, auto-rotate). screenW/screenH were read once in
     * start(); after a rotation the tab sat at the old width (right-edge x = 1116-21 = 1095,
     * i.e. mid-screen on a 2480 wide display) and drag/edge snapping were clamped to the old
     * width, so the tab could only be dragged to the left. The poller re-reads the real
     * display metrics every tick and re-docks the tab / re-anchors the menus to the new size.
     */
    private void refreshScreenMetrics() {
        if (phoneWm == null) return;
        try {
            DisplayMetrics dm = new DisplayMetrics();
            phoneWm.getDefaultDisplay().getRealMetrics(dm);
            if (dm.widthPixels > 0 && dm.heightPixels > 0
                    && (dm.widthPixels != screenW || dm.heightPixels != screenH)) {
                screenW = dm.widthPixels;
                screenH = dm.heightPixels;
                onPhoneMetricsChanged();
            }
        } catch (Throwable ignored) {
        }
    }

    /** v20.11: rotation / size change — drop the open menus (anchored to the old size) and re-dock the tab. */
    private void onPhoneMetricsChanged() {
        DexLog.step("cast", "phone display now " + screenW + "x" + screenH + " — re-dock tab");
        hideQuickMenu();
        hideMenu();
        if (handle == null || handleLp == null || phoneWm == null) return;
        if (handleAnim != null) {
            handleAnim.cancel();
            handleAnim = null;
        }
        int w = handleCollapsed ? dp(STRIP_W_DP) : dp(HANDLE_W_DP);
        int h = handleCollapsed ? dp(STRIP_H_DP) : dp(HANDLE_H_DP);
        handleLp.width = w;
        handleLp.height = h;
        handleLp.x = handleEdge == 0 ? 0 : Math.max(0, screenW - w);
        handleLp.y = Math.max(dp(12), Math.min(screenH - h - dp(12), Math.round(screenH * handleYFrac)));
        try {
            phoneWm.updateViewLayout(handle, handleLp);
        } catch (Throwable ignored) {
        }
        armHandleIdle();
    }

    // ── right-edge collapsible tab ──────────────────────────────────────────

    private void ensureHandle(boolean show) {
        if (phoneWm == null) return;
        if (!show) {
            removeHandle();
            return;
        }
        if (handleAdded && handle != null) {
            styleHandleForEdge();
            return;
        }
        try {
            handleCollapsed = false;   // v20.20: BEFORE styleHandleForEdge (old bug painted collapsed style)
            removeHandleViewsOnly();
            handle = new TextView(phoneCtx);
            handle.setTextColor(TEXT);
            handle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            handle.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
            handle.setGravity(Gravity.CENTER);
            handle.setLineSpacing(dp(1), 1f);
            handle.setPadding(0, 0, 0, 0);
            handle.setElevation(dp(6));
            handle.setAlpha(0.97f);
            styleHandleForEdge();
            handle.setOnTouchListener((v, ev) -> onHandleTouch(ev));
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    dp(HANDLE_W_DP), dp(HANDLE_H_DP),
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = handleEdgeX(dp(HANDLE_W_DP));
            lp.y = Math.max(dp(12), Math.min(screenH - dp(HANDLE_H_DP) - dp(12), Math.round(screenH * handleYFrac)));
            lp.setTitle("OAD Cast Tab");
            phoneWm.addView(handle, lp);
            handleLp = lp;
            handleShiftStep = 0;
            lastHandleShift = android.os.SystemClock.uptimeMillis();
            handleAdded = true;
            handleCollapsed = false;
            armHandleIdle();
        } catch (Throwable t) {
            handle = null;
            handleAdded = false;
            DexLog.warn("cast", "cast tab add failed", t);
        }
    }

    private void removeHandle() {
        if (phoneWm != null && handle != null && handleAdded) {
            try {
                phoneWm.removeView(handle);
            } catch (Throwable ignored) {
            }
        }
        main.removeCallbacks(handleIdle);
        if (handleAnim != null) {
            handleAnim.cancel();
            handleAnim = null;
        }
        handle = null;
        handleAdded = false;
        handleLp = null;
        handleDragging = false;
    }

    private int handleEdgeX(int w) {
        return handleEdge == 0 ? 0 : Math.max(0, screenW - w);
    }

    /**
     * v20.20: 灵犀边栏-like edge handle — a slim rounded capsule flush with the screen edge,
     * painted in OAD blue (semi-transparent, white hairline, white chevron) so it reads as
     * the cast handle and never as the system's own sidebar. The chevron and the rounded
     * side follow the docked edge (left: › rounded on the right; right: ‹ rounded on left).
     */
    private void styleHandleForEdge() {
        if (handle == null) return;
        // v20.22: restored drawer look — collapsed is a plain 7x52dp semi-transparent
        // OAD-blue strip (no text); pulled out is the 26x92dp "▶ 投屏" / "◀ 投屏" tab with
        // arrow + vertical label. OAD blue (translucent) distinguishes it from the system
        // 灵犀边栏's grey pill; its rounded side and arrow follow the docked edge.
        handle.setText(handleCollapsed ? "" : (handleEdge == 0 ? "▶\n投\n屏" : "◀\n投\n屏"));
        handle.setPadding(0, handleCollapsed ? 0 : dp(4), 0, handleCollapsed ? 0 : dp(4));
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.RECTANGLE);
        bg.setColor(handleCollapsed ? 0xCC2F6FED : 0xE62F6FED);
        bg.setStroke(dp(1), handleCollapsed ? 0x33FFFFFF : 0x80FFFFFF);
        float r = dp(handleCollapsed ? 4 : 12);
        if (handleEdge == 0) bg.setCornerRadii(new float[]{0, 0, r, r, r, r, 0, 0});
        else bg.setCornerRadii(new float[]{r, r, 0, 0, 0, 0, r, r});
        handle.setBackground(bg);
    }

    /** v20.10: an open menu (and the panel it opens) stays 15 s without a touch. */
    private void armMenuAutoHide() {
        main.removeCallbacks(menuAutoHide);
        main.postDelayed(menuAutoHide, MENU_AUTO_HIDE_MS);
        main.removeCallbacks(handleIdle);   // an open menu keeps the drawer out
    }

    /** v20.10: the tab slides into its edge HANDLE_IDLE_MS after the last touch. */
    private void armHandleIdle() {
        main.removeCallbacks(handleIdle);
        main.postDelayed(handleIdle, HANDLE_IDLE_MS);
    }

    /**
     * v20.10: fold the tab into its edge (collapsed: the narrow strip) or pull it out
     * again (the 26×92dp tab, "◀ 投屏"). A short width animation anchored to the edge,
     * so it reads as a drawer sliding out of it.
     */
    private void setHandleCollapsed(boolean collapsed) {
        if (handle == null || handleLp == null || phoneWm == null) return;
        if (handleCollapsed == collapsed && handleAnim == null) return;
        handleCollapsed = collapsed;
        styleHandleForEdge();
        int fromW = handle.getWidth() > 0 ? handle.getWidth()
                : dp(collapsed ? HANDLE_W_DP : STRIP_W_DP);
        int fromH = handle.getHeight() > 0 ? handle.getHeight()
                : dp(collapsed ? HANDLE_H_DP : STRIP_H_DP);
        final int toW = dp(collapsed ? STRIP_W_DP : HANDLE_W_DP);
        final int toH = dp(collapsed ? STRIP_H_DP : HANDLE_H_DP);
        final int centerY = handleLp.y + fromH / 2;
        if (handleAnim != null) handleAnim.cancel();
        handleAnim = android.animation.ValueAnimator.ofFloat(0f, 1f);
        handleAnim.setDuration(180L);
        handleAnim.addUpdateListener(a -> {
            if (handle == null || handleLp == null || phoneWm == null) return;
            float f = (float) a.getAnimatedValue();
            int w = Math.round(fromW + (toW - fromW) * f);
            int h = Math.round(fromH + (toH - fromH) * f);
            handleLp.width = w;
            handleLp.height = h;
            handleLp.x = handleEdge == 0 ? 0 : Math.max(0, screenW - w);
            handleLp.y = Math.max(dp(12), Math.min(screenH - h - dp(12), centerY - h / 2));
            try {
                phoneWm.updateViewLayout(handle, handleLp);
            } catch (Throwable ignored) {
            }
        });
        handleAnim.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(android.animation.Animator animation) {
                handleAnim = null;
            }
        });
        handleAnim.start();
    }

    private boolean onHandleTouch(MotionEvent ev) {
        if (handle == null || handleLp == null) return true;
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                main.removeCallbacks(handleIdle);
                dragDownX = ev.getRawX();
                dragDownY = ev.getRawY();
                dragStartX = handleLp.x;
                dragStartY = handleLp.y;
                handleDragging = false;
                return true;
            case MotionEvent.ACTION_MOVE: {
                float dx = ev.getRawX() - dragDownX, dy = ev.getRawY() - dragDownY;
                if (!handleDragging && Math.hypot(dx, dy) > dp(6)) {
                    handleDragging = true;
                    hideQuickMenu();
                    hideMenu();
                }
                if (handleDragging) {
                    int w = handle.getWidth() > 0 ? handle.getWidth()
                            : dp(handleCollapsed ? STRIP_W_DP : HANDLE_W_DP);
                    int h = handle.getHeight() > 0 ? handle.getHeight()
                            : dp(handleCollapsed ? STRIP_H_DP : HANDLE_H_DP);
                    handleLp.x = Math.max(0, Math.min(Math.max(0, screenW - w), Math.round(dragStartX + dx)));
                    handleLp.y = Math.max(dp(12), Math.min(screenH - h - dp(12), Math.round(dragStartY + dy)));
                    try {
                        phoneWm.updateViewLayout(handle, handleLp);
                    } catch (Throwable ignored) {
                    }
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
                if (handleDragging) {
                    handleDragging = false;
                    finishHandleDrag();
                } else if (menuRoot != null) {
                    hideMenu();
                } else if (quickRoot != null) {
                    hideQuickMenu();
                } else if (handleCollapsed) {
                    // v20.22: drawer — tapping the slim strip pulls out the 「▶ 投屏」 tab
                    // (arrow + label); 3 s idle folds it back into the strip, the next tap
                    // opens the 投屏中心 panel.
                    setHandleCollapsed(false);
                    armHandleIdle();
                } else {
                    showMenu();
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                if (handleDragging) {
                    handleDragging = false;
                    finishHandleDrag();
                } else {
                    armHandleIdle();
                }
                return true;
        }
        return true;
    }

    /** Snap the dragged tab to the nearer edge, clamp it vertically and remember where it is. */
    private void finishHandleDrag() {
        if (handle == null || handleLp == null || phoneWm == null) return;
        int w = handle.getWidth() > 0 ? handle.getWidth()
                : dp(handleCollapsed ? STRIP_W_DP : HANDLE_W_DP);
        int h = handle.getHeight() > 0 ? handle.getHeight()
                : dp(handleCollapsed ? STRIP_H_DP : HANDLE_H_DP);
        int newEdge = (handleLp.x + w / 2) < screenW / 2 ? 0 : 1;
        if (newEdge != handleEdge) {
            handleEdge = newEdge;
            styleHandleForEdge();
        }
        handleLp.x = handleEdgeX(w);
        handleLp.y = Math.max(dp(12), Math.min(screenH - h - dp(12), handleLp.y));
        try {
            phoneWm.updateViewLayout(handle, handleLp);
        } catch (Throwable ignored) {
        }
        handleYFrac = Math.max(0.02f, Math.min(0.92f, handleLp.y / (float) screenH));
        tabUserPlaced = true;
        if (prefs != null) {
            prefs.edit().putString("tab_edge", handleEdge == 0 ? "left" : "right")
                    .putFloat("tab_y_frac", handleYFrac).apply();
        }
        DexLog.warn("cast", "cast tab moved to " + (handleEdge == 0 ? "left" : "right")
                + " y=" + handleLp.y + " (" + Math.round(handleYFrac * 100) + "%)");
        // v20.16: releasing a drag pulls the tab out (instead of leaving the hidden narrow strip);
        // it folds back into the 7x52dp strip again after the 3s idle timeout.
        if (handleCollapsed) setHandleCollapsed(false);
        armHandleIdle();
    }

    /** Panel root: an outside tap (FLAG_WATCH_OUTSIDE_TOUCH) collapses the menu. */
    private static final class MenuPanel extends FrameLayout {
        Runnable onOutside;
        Runnable onTouch;

        MenuPanel(Context ctx) {
            super(ctx);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            if (ev.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                if (onOutside != null) onOutside.run();
                return true;
            }
            if (onTouch != null) onTouch.run();
            return super.dispatchTouchEvent(ev);
        }
    }

    /** ScrollView that wraps content up to a maximum height. */
    private static final class CapScrollView extends ScrollView {
        int maxH;

        CapScrollView(Context ctx, int maxH) {
            super(ctx);
            this.maxH = maxH;
            setVerticalScrollBarEnabled(false);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int h = MeasureSpec.makeMeasureSpec(maxH, MeasureSpec.AT_MOST);
            super.onMeasure(widthSpec, h);
        }
    }

    private void showMenu() {
        if (phoneWm == null || phoneCtx == null) return;
        hideMenu();
        try {
            final int panelW = Math.min(screenW - dp(12), dp(376));
            int maxH = Math.min(Math.round(screenH * 0.76f), dp(620));
            MenuPanel root = new MenuPanel(phoneCtx);
            root.onOutside = this::hideMenu;
            CapScrollView scroll = new CapScrollView(phoneCtx, maxH);
            scroll.setFillViewport(false);
            scroll.setBackground(roundStroke(phoneCtx, BG, 16, DIVIDER));
            scroll.setClipToOutline(true);
            LinearLayout panel = new LinearLayout(phoneCtx);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setPadding(dp(12), dp(10), dp(12), dp(12));
            buildPanel(panel);
            scroll.addView(panel, new ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(scroll, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    panelW, ViewGroup.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = handleEdge == 0 ? dp(2) : Math.max(dp(2), screenW - panelW - dp(2));
            int anchorY = handleLp != null ? handleLp.y : Math.round(screenH * 0.42f);
            int topY = Math.max(dp(54), Math.min(Math.max(dp(54), screenH - dp(260)), anchorY - dp(20)));
            // v20.19: keep the whole scroll viewport on-screen. The panel is up to 620dp
            // tall; anchored near the edge tab its bottom ran past the display edge (at
            // 480dpi the window ended 567px below the screen) so the lower rows — App
            // switch / 投到外接屏 / 竖屏全屏 — could not be scrolled into view.
            topY = Math.max(dp(54), Math.min(topY, screenH - maxH - dp(8)));
            lp.y = topY;
            lp.setTitle("OAD Cast Menu");
            root.onTouch = this::armMenuAutoHide;
            phoneWm.addView(root, lp);
            // v20.21: quick slide-in from the docked edge (灵犀边栏-style sidebar feel)
            root.setTranslationX(handleEdge == 0 ? -dp(36) : dp(36));
            root.animate().translationX(0f).setDuration(160)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator())
                    .start();
            menuRoot = root;
            armMenuAutoHide();
            idleSince = 0;
            updateMenuState();
            refreshOnce();
        } catch (Throwable t) {
            menuRoot = null;
            DexLog.warn("cast", "cast menu show failed", t);
        }
    }

    // ── v20.7: two-level cast menu (edge tab -> quick menu -> detailed panel) ──

    private void showQuickMenu() {
        if (phoneWm == null || phoneCtx == null) return;
        hideQuickMenu();
        hideMenu();
        try {
            final int panelW = Math.min(screenW - dp(12), dp(238));
            MenuPanel root = new MenuPanel(phoneCtx);
            root.onOutside = this::hideQuickMenu;
            LinearLayout panel = new LinearLayout(phoneCtx);
            panel.setOrientation(LinearLayout.VERTICAL);
            panel.setPadding(dp(10), dp(8), dp(10), dp(10));
            panel.setBackground(roundStroke(phoneCtx, BG, 14, DIVIDER));

            LinearLayout header = new LinearLayout(phoneCtx);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            TextView title = new TextView(phoneCtx);
            title.setText("投屏");
            title.setTextColor(TEXT);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            title.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
            header.addView(title, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            header.addView(chipView(phoneCtx, "收起 ▸", this::hideQuickMenu));
            panel.addView(header);

            qStateView = new TextView(phoneCtx);
            qStateView.setTextColor(DIM);
            qStateView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            qStateView.setPadding(0, dp(4), 0, dp(5));
            panel.addView(qStateView);

            LinearLayout modeRow = row();
            qTvBtn = chipView(phoneCtx, "TV 模式", () -> switchMode("tv"));
            qMirrorBtn = chipView(phoneCtx, "镜像模式", () -> switchMode("mirror"));
            modeRow.addView(qTvBtn, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            modeRow.addView(spacer(dp(5)));
            modeRow.addView(qMirrorBtn, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            panel.addView(modeRow);

            LinearLayout actRow = row();
            actRow.setPadding(0, dp(5), 0, 0);
            qFitBtn = chipView(phoneCtx, "去黑边", this::toggleFit);
            TextView more = chipView(phoneCtx, "更多设置 ▸", () -> {
                hideQuickMenu();
                showMenu();
            });
            actRow.addView(qFitBtn, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            actRow.addView(spacer(dp(5)));
            actRow.addView(more, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f));
            panel.addView(actRow);

            root.addView(panel, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    panelW, ViewGroup.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = handleEdge == 0 ? dp(2) : Math.max(dp(2), screenW - panelW - dp(2));
            int anchorY = handleLp != null ? handleLp.y : Math.round(screenH * 0.42f);
            lp.y = Math.max(dp(54), Math.min(screenH - dp(260), anchorY - dp(20)));
            lp.setTitle("OAD Cast Quick Menu");
            root.onTouch = this::armMenuAutoHide;
            phoneWm.addView(root, lp);
            quickRoot = root;
            armMenuAutoHide();
            idleSince = 0;
            updateMenuState();
            refreshOnce();
        } catch (Throwable t) {
            quickRoot = null;
            DexLog.warn("cast", "quick menu show failed", t);
        }
    }

    private void hideQuickMenu() {
        main.removeCallbacks(menuAutoHide);
        if (phoneWm != null && quickRoot != null) {
            try {
                phoneWm.removeView(quickRoot);
            } catch (Throwable ignored) {
            }
        }
        quickRoot = null;
        qStateView = qTvBtn = qMirrorBtn = qFitBtn = null;
        armHandleIdle();
    }

    private void updateQuickState() {
        if (quickRoot == null) return;
        if (qStateView != null) {
            if (state.ext <= 0) {
                qStateView.setText("未检测到外接显示器");
            } else {
                qStateView.setText(("tv".equals(state.mode) ? "TV 模式" : "镜像模式")
                        + " · " + state.extW + "×" + state.extH
                        + " · 去黑边 " + (state.fit ? "开" : "关"));
            }
        }
        styleChip(qTvBtn, "tv".equals(state.mode));
        styleChip(qMirrorBtn, "mirror".equals(state.mode));
        if (qFitBtn != null) {
            qFitBtn.setText(state.fit ? "去黑边：开" : "去黑边：关");
            styleChip(qFitBtn, state.fit);
        }
    }

    private void hideMenu() {
        main.removeCallbacks(menuAutoHide);
        if (phoneWm != null && menuRoot != null) {
            try {
                phoneWm.removeView(menuRoot);
            } catch (Throwable ignored) {
            }
        }
        menuRoot = null;
        stateView = modeTv = modeMirror = fitBtn = resBtn = dpiBtn = null;
        focusNow = focusPhone = focusExt = appView = castBtn = extAppView = pullBtn = null;
        castModeRow = null;
        burnStateView = burnShadeBtn = burnPanelBtn = burnAutoBtn = null;
        rotAutoBtn = rotLockBtn = null;
        mirrorAdaptBox = null;
        mirrorAdaptState = mirrorLandBtn = mirrorPortBtn = null;
        audioOutNow = null;
        touchAssistBtn = null;
        mirrorWinBtn = null;
        audioOutChips.clear();
        audioOutList.clear();
        resDrop = dpiDrop = null;
        resChips.clear();
        resSpecs.clear();
        dpiChips.clear();
        dpiSpecs.clear();
        rotChips.clear();
        customW = customH = customDpi = null;
        armHandleIdle();
    }

    private void buildPanel(LinearLayout panel) {
        // header
        LinearLayout header = new LinearLayout(phoneCtx);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = new TextView(phoneCtx);
        title.setText("投屏中心");
        title.setTextColor(TEXT);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
        title.setTypeface(android.graphics.Typeface.create("sans-serif-medium", 0));
        header.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView collapse = chipView(phoneCtx, "收起 ▸", this::hideMenu);
        header.addView(collapse);
        panel.addView(header);

        stateView = new TextView(phoneCtx);
        stateView.setTextColor(DIM);
        stateView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        stateView.setPadding(0, dp(5), 0, dp(4));
        panel.addView(stateView);

        // mode
        panel.addView(sectionLabel("模式"));
        LinearLayout modeRow = row();
        modeTv = chipView(phoneCtx, "TV 模式（桌面）", () -> switchMode("tv"));
        modeMirror = chipView(phoneCtx, "镜像模式（手机画面）", () -> switchMode("mirror"));
        modeRow.addView(modeTv);
        modeRow.addView(spacer(dp(6)));
        modeRow.addView(modeMirror);
        panel.addView(modeRow);

        // v20.23: whole-display rotation 0/90/180/270 (same verb as the taskbar menu).
        panel.addView(sectionLabel("外接屏旋转"));
        LinearLayout rotRow = row();
        final int[] rotDegs = {0, 90, 180, 270};
        for (int k = 0; k < rotDegs.length; k++) {
            final int deg = rotDegs[k];
            TextView rb = chipView(phoneCtx, deg + "°", () -> rotateExternalDisplay(deg));
            rotChips.add(rb);
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            if (k < rotDegs.length - 1) rlp.rightMargin = dp(5);
            rotRow.addView(rb, rlp);
        }
        panel.addView(rotRow);
        LinearLayout rotPolicyRow = row();
        rotAutoBtn = chipView(phoneCtx, "跟随手机重力：关", this::toggleRotAuto);
        rotLockBtn = chipView(phoneCtx, "旋转锁定：关", this::toggleRotLock);
        rotPolicyRow.addView(rotAutoBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        rotPolicyRow.addView(spacer(dp(5)));
        rotPolicyRow.addView(rotLockBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        panel.addView(rotPolicyRow);
        TextView rotPolicyHint = new TextView(phoneCtx);
        rotPolicyHint.setText("跟随手机重力/旋转锁定在镜像模式生效；手动点角度会退出自动跟随。");
        rotPolicyHint.setTextColor(FAINT);
        rotPolicyHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        rotPolicyHint.setPadding(0, dp(3), 0, 0);
        panel.addView(rotPolicyHint);

        // resolution + dpi dropdown buttons
        panel.addView(sectionLabel("TV 显示（外接显示器）"));
        LinearLayout ddRow = row();
        resBtn = dropButton();
        resBtn.setOnClickListener(v -> {
            if (resDrop == null) return;
            boolean show = resDrop.getVisibility() != View.VISIBLE;
            resDrop.setVisibility(show ? View.VISIBLE : View.GONE);
            if (dpiDrop != null) dpiDrop.setVisibility(View.GONE);
            updateMenuState();
        });
        dpiBtn = dropButton();
        dpiBtn.setOnClickListener(v -> {
            if (dpiDrop == null) return;
            boolean show = dpiDrop.getVisibility() != View.VISIBLE;
            dpiDrop.setVisibility(show ? View.VISIBLE : View.GONE);
            if (resDrop != null) resDrop.setVisibility(View.GONE);
            updateMenuState();
        });
        LinearLayout.LayoutParams lw = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lw.setMargins(0, 0, dp(4), 0);
        ddRow.addView(resBtn, lw);
        LinearLayout.LayoutParams lw2 = new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lw2.setMargins(dp(4), 0, 0, 0);
        ddRow.addView(dpiBtn, lw2);
        panel.addView(ddRow);

        resDrop = new LinearLayout(phoneCtx);
        resDrop.setOrientation(LinearLayout.VERTICAL);
        buildResDropdown(resDrop);
        resDrop.setVisibility(View.GONE);
        panel.addView(resDrop);

        dpiDrop = new LinearLayout(phoneCtx);
        dpiDrop.setOrientation(LinearLayout.VERTICAL);
        buildDpiDropdown(dpiDrop);
        dpiDrop.setVisibility(View.GONE);
        panel.addView(dpiDrop);

        // v20.26: audio output switch (phone speaker / external HDMI / USB / Bluetooth / wired)
        panel.addView(divider());
        panel.addView(sectionLabel("声音输出（手机扬声器 / 显示器 / 蓝牙等）"));
        audioOutNow = new TextView(phoneCtx);
        audioOutNow.setTextColor(DIM);
        audioOutNow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        audioOutNow.setPadding(0, dp(2), 0, dp(4));
        panel.addView(audioOutNow);
        HorizontalScrollView ah = new HorizontalScrollView(phoneCtx);
        ah.setHorizontalScrollBarEnabled(false);
        LinearLayout aline = row();
        audioOutList.clear();
        audioOutList.addAll(AudioOutputs.list(service != null ? service : phoneCtx));
        for (AudioOutputs.Out o : audioOutList) {
            TextView c = chipView(phoneCtx, o.label, () -> chooseAudioOut(o));
            audioOutChips.add(c);
            aline.addView(c);
            aline.addView(spacer(dp(5)));
        }
        ah.addView(aline);
        panel.addView(ah);
        TextView audioOutHint = new TextView(phoneCtx);
        audioOutHint.setText("切到手机扬声器 / 外接屏 HDMI 走系统媒体强制路由；蓝牙、有线耳机、USB 音箱/TNT go 等已连接设备走媒体路由固定。设备列表在重新打开面板时刷新。");
        audioOutHint.setTextColor(FAINT);
        audioOutHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        audioOutHint.setLineSpacing(dp(1), 1.05f);
        audioOutHint.setPadding(0, dp(3), 0, 0);
        panel.addView(audioOutHint);

        // v20.29: 触控辅助 — small controls get a ~22dp snapping halo; no dpi/res change.
        panel.addView(divider());
        panel.addView(sectionLabel("触控辅助（小图标点击容错）"));
        LinearLayout taRow = row();
        touchAssistBtn = chipView(phoneCtx, "点击容错：关", this::toggleTouchAssist);
        taRow.addView(touchAssistBtn);
        panel.addView(taRow);
        TextView taHint = new TextView(phoneCtx);
        taHint.setText("不改变分辨率/DPI：点击落在小控件附近约 22dp 内会吸附到控件中心；拖动、长按、多指不受影响。");
        taHint.setTextColor(FAINT);
        taHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        taHint.setLineSpacing(dp(1), 1.05f);
        taHint.setPadding(0, dp(3), 0, 0);
        panel.addView(taHint);

        // v20.30: floating phone-screen mirror window on the external desktop
        panel.addView(divider());
        panel.addView(sectionLabel("手机屏幕镜像窗口（外接桌面悬浮窗）"));
        LinearLayout mwRow = row();
        mirrorWinBtn = chipView(phoneCtx, "镜像窗口：关", this::toggleMirrorWindow);
        mwRow.addView(mirrorWinBtn);
        panel.addView(mwRow);
        TextView mwHint = new TextView(phoneCtx);
        mwHint.setText("把手机屏幕画面镜像成一个可拖动、可缩放的外接桌面窗口（类似小窗，仅 TV 模式显示；窗口内可直接触控操作手机，右上角 ✕ 关闭）。");
        mwHint.setTextColor(FAINT);
        mwHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        mwHint.setLineSpacing(dp(1), 1.05f);
        mwHint.setPadding(0, dp(3), 0, 0);
        panel.addView(mwHint);

        // v20.25: mirror picture adaptation (phone display logical size/dpi override)
        mirrorAdaptBox = new LinearLayout(phoneCtx);
        mirrorAdaptBox.setOrientation(LinearLayout.VERTICAL);
        mirrorAdaptBox.addView(divider());
        mirrorAdaptBox.addView(sectionLabel("镜像画面（手机分辨率 / DPI 自适应）"));
        mirrorAdaptState = new TextView(phoneCtx);
        mirrorAdaptState.setTextColor(DIM);
        mirrorAdaptState.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        mirrorAdaptState.setPadding(0, dp(2), 0, dp(4));
        mirrorAdaptBox.addView(mirrorAdaptState);
        HorizontalScrollView mh1 = new HorizontalScrollView(phoneCtx);
        mh1.setHorizontalScrollBarEnabled(false);
        LinearLayout mline1 = row();
        TextView followBtn = chipView(phoneCtx, "跟随手机（还原）", this::resetMirrorPhoneAdapt);
        mirrorLandBtn = chipView(phoneCtx, "适配横屏", () -> applyMirrorAdapt(false));
        mirrorPortBtn = chipView(phoneCtx, "适配竖屏 + 旋转90°", () -> applyMirrorAdapt(true));
        mline1.addView(followBtn);
        mline1.addView(spacer(dp(5)));
        mline1.addView(mirrorLandBtn);
        mline1.addView(spacer(dp(5)));
        mline1.addView(mirrorPortBtn);
        mh1.addView(mline1);
        mirrorAdaptBox.addView(mh1);
        HorizontalScrollView mh2 = new HorizontalScrollView(phoneCtx);
        mh2.setHorizontalScrollBarEnabled(false);
        LinearLayout mline2 = row();
        int[][] mirrorRes = {{1920, 1080}, {1080, 1920}, {2560, 1440}, {1440, 2560},
                {1280, 720}, {720, 1280}, {1600, 900}, {900, 1600}};
        for (int[] r : mirrorRes) {
            TextView c = chipView(phoneCtx, r[0] + "×" + r[1],
                    () -> applyMirrorPhoneSize(r[0], r[1]));
            mline2.addView(c);
            mline2.addView(spacer(dp(5)));
        }
        mh2.addView(mline2);
        mirrorAdaptBox.addView(mh2);
        HorizontalScrollView mh3 = new HorizontalScrollView(phoneCtx);
        mh3.setHorizontalScrollBarEnabled(false);
        LinearLayout mline3 = row();
        TextView autoDpiBtn = chipView(phoneCtx, "自动 DPI", this::applyMirrorAutoDpi);
        mline3.addView(autoDpiBtn);
        mline3.addView(spacer(dp(5)));
        int[] mirrorDpis = {160, 213, 240, 320, 480};
        for (int d : mirrorDpis) {
            TextView c = chipView(phoneCtx, String.valueOf(d), () -> applyMirrorPhoneDpi(d));
            mline3.addView(c);
            mline3.addView(spacer(dp(5)));
        }
        mh3.addView(mline3);
        mirrorAdaptBox.addView(mh3);
        TextView mirrorAdaptNote = new TextView(phoneCtx);
        mirrorAdaptNote.setText("仅镜像模式生效：临时调整手机显示逻辑分辨率/DPI（不改物理屏），镜像画面按新尺寸渲染；退出镜像、点亮手机面板或 wmd 重启自动还原。“适配竖屏”会同时把外接屏物理旋转 90°（显示器竖放时自适应 1920×1080→手机 1080×1920）。“跟随手机”恢复原分辨率与 DPI。");
        mirrorAdaptNote.setTextColor(FAINT);
        mirrorAdaptNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        mirrorAdaptNote.setLineSpacing(dp(1), 1.05f);
        mirrorAdaptNote.setPadding(0, dp(4), 0, 0);
        mirrorAdaptBox.addView(mirrorAdaptNote);
        panel.addView(mirrorAdaptBox);

        // video fit toggle
        panel.addView(divider());
        LinearLayout fitRow = row();
        TextView fitLabel = new TextView(phoneCtx);
        fitLabel.setText("视频去黑边（自动识别视频区域）");
        fitLabel.setTextColor(TEXT);
        fitLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
        fitRow.addView(fitLabel, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        fitBtn = chipView(phoneCtx, "关", this::toggleFit);
        fitRow.addView(fitBtn);
        panel.addView(fitRow);

        // Z50U v20.5.4: phone-panel burn-in protection while casting (TV mode).
        panel.addView(divider());
        panel.addView(sectionLabel("手机屏幕防烧屏（TV 模式）"));
        burnStateView = new TextView(phoneCtx);
        burnStateView.setTextColor(DIM);
        burnStateView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        burnStateView.setPadding(0, dp(2), 0, dp(5));
        panel.addView(burnStateView);
        LinearLayout burnRow = row();
        burnShadeBtn = chipView(phoneCtx, "黑幕（轻触唤醒）", this::toggleBurnShade);
        burnPanelBtn = chipView(phoneCtx, "熄灭手机面板", this::togglePanel);
        burnRow.addView(burnShadeBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        burnRow.addView(spacer(dp(6)));
        burnRow.addView(burnPanelBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        panel.addView(burnRow);
        LinearLayout burnAutoRow = row();
        burnAutoBtn = chipView(phoneCtx, "闲置自动黑幕：关", this::cycleAutoBurn);
        burnAutoRow.addView(burnAutoBtn, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        panel.addView(burnAutoRow);
        TextView burnHint = new TextView(phoneCtx);
        burnHint.setText("黑幕：手机整屏纯黑（仅 TV 模式，轻触手机即唤醒）。熄灭面板：只关内置屏，外接桌面/镜像继续显示；点亮时点外接镜像投屏条或外接桌面任务栏右端 ⚙（快捷设置）→“手机屏幕”，或拔掉 HDMI 自动恢复。镜像模式现在也可以熄灭手机面板，只保留外接显示。");
        burnHint.setTextColor(FAINT);
        burnHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        burnHint.setLineSpacing(dp(1), 1.05f);
        burnHint.setPadding(0, dp(4), 0, 0);
        panel.addView(burnHint);

        // keyboard / mouse focus
        panel.addView(divider());
        panel.addView(sectionLabel("键鼠焦点（鼠标 / 键盘跟随）"));
        focusNow = new TextView(phoneCtx);
        focusNow.setTextColor(DIM);
        focusNow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        focusNow.setPadding(0, dp(2), 0, dp(5));
        panel.addView(focusNow);
        LinearLayout focusRow = row();
        focusPhone = chipView(phoneCtx, "手机屏幕", () -> focusTo(0));
        focusExt = chipView(phoneCtx, "外接显示器", () -> focusTo(state.ext));
        focusRow.addView(focusPhone);
        focusRow.addView(spacer(dp(6)));
        focusRow.addView(focusExt);
        panel.addView(focusRow);
        TextView focusHint = new TextView(phoneCtx);
        focusHint.setText("切到手机屏后，键盘输入转向手机，物理鼠标由 OAD 接管并在手机上显示指针（不再移动外接屏的鼠标，也不会被抢回外接屏）；切回外接屏恢复系统原生鼠标。");
        focusHint.setTextColor(FAINT);
        focusHint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        focusHint.setPadding(0, dp(4), 0, 0);
        panel.addView(focusHint);

        // app switching
        panel.addView(divider());
        panel.addView(sectionLabel("App 切换（手机 ⇄ 外接屏）"));
        appView = new TextView(phoneCtx);
        appView.setTextColor(DIM);
        appView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        appView.setPadding(0, dp(2), 0, dp(4));
        panel.addView(appView);
        castBtn = chipView(phoneCtx, "把当前手机 App 投到外接屏…（窗口 / 最大化 / 全屏 / 竖屏全屏）", this::showCastModes);
        LinearLayout castRow = row();
        castRow.addView(castBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        panel.addView(castRow);
        castModeRow = new LinearLayout(phoneCtx);
        castModeRow.setOrientation(LinearLayout.HORIZONTAL);
        castModeRow.setVisibility(View.GONE);
        // v20.19: 竖屏全屏 = real system fullscreen root task on the external display:
        // WMS letterboxes the portrait-locked feed to a phone-proportioned fullscreen
        // window and Douyin then shows its 「全屏观看」 entry (freeform windows hide it).
        String[] modeLabels = {"窗口", "最大化", "全屏", "竖屏全屏"};
        String[] modeIds = {"window", "max", "full", "pfull"};
        for (int k = 0; k < modeIds.length; k++) {
            final String mode = modeIds[k];
            TextView b = chipView(phoneCtx, modeLabels[k], () -> castCurrentApp(mode));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            lp.rightMargin = dp(6);
            castModeRow.addView(b, lp);
        }
        panel.addView(castModeRow);

        extAppView = new TextView(phoneCtx);
        extAppView.setTextColor(DIM);
        extAppView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        extAppView.setPadding(0, dp(8), 0, dp(4));
        panel.addView(extAppView);
        pullBtn = chipView(phoneCtx, "把外接屏当前 App 切回手机屏", this::pullExtApp);
        LinearLayout pullRow = row();
        pullRow.addView(pullBtn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        panel.addView(pullRow);

        TextView note = new TextView(phoneCtx);
        note.setText("切换规则：手机与外接屏各自保留任务；标准应用可两边各开一份，抖音等单任务应用同一时间只运行在一边。从外接桌面新开单任务应用会接管它（手机端退出），点上方按钮则是明确把当前 App 送到外接屏。");
        note.setTextColor(FAINT);
        note.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        note.setLineSpacing(dp(1), 1.05f);
        note.setPadding(0, dp(8), 0, 0);
        panel.addView(note);
    }

    private void buildResDropdown(LinearLayout drop) {
        drop.setPadding(0, dp(2), 0, dp(2));
        // ratio → {label, w, h, dpi}
        addResGroup(drop, "16:9", new int[][]{
                {1280, 720, 0}, {1600, 900, 0}, {1920, 1080, 0},
                {2560, 1440, 0}, {3840, 2160, 0}});
        addResGroup(drop, "16:10", new int[][]{
                {1280, 800, 0}, {1440, 900, 0}, {1680, 1050, 0},
                {1920, 1200, 0}, {2560, 1600, 0}, {2880, 1800, 0}, {3840, 2400, 0}});
        addResGroup(drop, "3:2", new int[][]{
                {1440, 960, 0}, {1620, 1080, 0}, {2160, 1440, 0}, {2880, 1920, 0}});
        addResGroup(drop, "4:3", new int[][]{
                {1024, 768, 0}, {1280, 960, 0}, {1400, 1050, 0},
                {1600, 1200, 0}, {2048, 1536, 0}});
        addResGroup(drop, "21:9", new int[][]{{2560, 1080, 0}, {3440, 1440, 0}});

        // custom W x H
        LinearLayout custom = row();
        custom.setPadding(0, dp(4), 0, 0);
        customW = numField("宽", 4);
        customH = numField("高", 4);
        custom.addView(customW);
        custom.addView(spacer(dp(4)));
        custom.addView(customH);
        custom.addView(spacer(dp(4)));
        TextView apply = chipView(phoneCtx, "应用自定义分辨率", this::applyCustomSize);
        custom.addView(apply);
        drop.addView(custom);
        TextView hint = new TextView(phoneCtx);
        hint.setText("选分辨率会自动配套一个推荐 DPI（1440p / 2240×1260 推荐 213），可在旁边单独改 DPI。160 在 2K 级外接屏上会让抖音等 App 进入超大宽屏布局，出现顶栏大字/裁切。");
        hint.setTextColor(FAINT);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        hint.setPadding(0, dp(4), 0, 0);
        drop.addView(hint);
    }

    private void addResGroup(LinearLayout drop, String ratio, int[][] items) {
        TextView label = new TextView(phoneCtx);
        label.setText(ratio);
        label.setTextColor(FAINT);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        label.setPadding(dp(2), dp(6), 0, dp(2));
        drop.addView(label);
        HorizontalScrollView hs = new HorizontalScrollView(phoneCtx);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout line = new LinearLayout(phoneCtx);
        line.setOrientation(LinearLayout.HORIZONTAL);
        for (int[] it : items) {
            int w = it[0], h = it[1];
            String tag = w + "×" + h + " " + shortName(w, h);
            TextView c = chipView(phoneCtx, tag, () -> applyResolution(w, h, recommendedDpi(w, h)));
            resChips.add(c);
            resSpecs.add(new int[]{w, h});
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(5), 0);
            line.addView(c, lp);
        }
        hs.addView(line);
        drop.addView(hs);
    }

    private void buildDpiDropdown(LinearLayout drop) {
        drop.setPadding(0, dp(2), 0, dp(2));
        TextView label = new TextView(phoneCtx);
        label.setText("常用 DPI（数字越大界面越小；1440p / 2240×1260 推荐 213）");
        label.setTextColor(FAINT);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
        label.setPadding(dp(2), dp(4), 0, dp(3));
        drop.addView(label);
        HorizontalScrollView hs = new HorizontalScrollView(phoneCtx);
        hs.setHorizontalScrollBarEnabled(false);
        LinearLayout line = new LinearLayout(phoneCtx);
        line.setOrientation(LinearLayout.HORIZONTAL);
        int[] dpis = {160, 200, 213, 240, 280, 320, 400, 480}; // v20.18: 480 = phone density -> Douyin lays out like a phone (全屏观看 back)
        for (int d : dpis) {
            TextView c = chipView(phoneCtx, String.valueOf(d), () -> applyDpi(d));
            dpiChips.add(c);
            dpiSpecs.add(d);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, 0, dp(5), 0);
            line.addView(c, lp);
        }
        hs.addView(line);
        drop.addView(hs);
        LinearLayout custom = row();
        custom.setPadding(0, dp(5), 0, 0);
        customDpi = numField("自定义 DPI (72-640)", 7);
        custom.addView(customDpi);
        custom.addView(spacer(dp(4)));
        TextView apply = chipView(phoneCtx, "应用 DPI", this::applyCustomDpi);
        custom.addView(apply);
        drop.addView(custom);
        TextView reset = chipView(phoneCtx, "重置为显示器默认", () -> applyDpi(0));
        LinearLayout rr = row();
        rr.setPadding(0, dp(4), 0, 0);
        rr.addView(reset);
        drop.addView(rr);
    }

    // ── state polling + UI updates ──────────────────────────────────────────

    private void refreshOnce() {
        if (!attached || refreshing) return;
        refreshing = true;
        wm.post(() -> {
            String cast = wm.castState();
            String[] top = wm.top(0);
            main.post(() -> {
                refreshing = false;
                if (!attached) return;
                CastState s = CastState.parse(cast);
                if (s != null) {
                    castFails = 0;
                    applyState(s);
                } else {
                    // v12: wmd unreachable (stopped after HDMI removal, crashed, ...):
                    // do not leave a stale handle behind. Three missed polls (~3s)
                    // are treated as "no external display shown".
                    castFails++;
                    if (castFails >= 3 && lastExt != -1) {
                        lastExt = -1;
                        if (!pinnedPhone) focusWanted = -2;
                        hideMenu();
                        removeHandle();
                    }
                }
                updateForeground(top);
                // v20.26: in mirror mode a phone-side MIRRORTOUCH temporarily makes ATM
                // report the phone as focused; auto FOCUSANY(ext) then pressed the centre of
                // the external mirror and MirrorInputActivity turned that cancel into a
                // second tap on the phone centre. Mirror input is injected directly, so
                // never chase ATM focus back to the external display in mirror mode.
                if (s != null && s.ext > 0 && menuRoot == null && focusWanted != 0
                        && !"mirror".equals(s.mode) && s.focus != s.ext && s.tempFocus < 0) {
                    final int ext = s.ext;
                    // v20.2: hand over completely (stop the phone mouse capture, press the
                    // external window and give it the keyboard). Plain FOCUS only moved ATM
                    // bookkeeping: capture stayed active and focus remained unstable.
                    wm.post(() -> wm.focusAny(ext));
                } else if (s != null && s.ext > 0 && pinnedPhone && s.focus != 0 && s.tempFocus < 0) {
                    // Pinned to phone across service restarts / HDMI id renumbering:
                    // re-assert the phone handoff (throttled so a failing switch cannot spin).
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - lastPhoneAssert >= 5000L) {
                        lastPhoneAssert = now;
                        wm.post(() -> wm.focusAny(0));
                    }
                }
            });
        });
    }

    private void applyState(CastState s) {
        state = s;
        mirrorActive = "mirror".equals(s.mode);
        panelOff = s.panel == 0;
        if (s.ext > 0) {
            if (lastExt != s.ext) {
                lastExt = s.ext;
                if (!pinnedPhone) focusWanted = -2;
            }
            if (panelOff || burnShadeOn) {
                if (panelOff && burnShadeOn) hideBurnShade(false);
                if (panelOff) {
                    hideMenu();
                    hideQuickMenu();
                }
                removeHandle();
            } else {
                ensureHandle(true);
            }
        } else {
            lastExt = -1;
            pinnedPhone = false;
            focusWanted = -2;
            saveFocusPin();
            hideMenu();
            hideQuickMenu();
            hideBurnShade(false);
            removeHandle();
        }
        if (mirrorActive && burnShadeOn) hideBurnShade(false);
        if (s.ext <= 0 || mirrorActive || panelOff) idleSince = 0;
        updateMenuState();
        ensureMirrorOverlay(s);
    }

    // ── Z50U v20.5.4: phone-screen burn-in protection ───────────────────────

    /** Full-screen pure-black overlay on the phone; one tap wakes. */
    private void toggleBurnShade() {
        if (burnShadeOn) hideBurnShade(true);
        else showBurnShade();
    }

    private void showBurnShade() {
        if (phoneWm == null || phoneCtx == null || burnShadeOn) return;
        if (!"tv".equals(state.mode) || state.ext <= 0) {
            toast("黑幕只在 TV 模式且连接外接显示器时可用；镜像模式是手机画面镜像");
            return;
        }
        if (panelOff || state.panel == 0) {
            toast("手机面板已熄灭");
            return;
        }
        hideMenu();
        try {
            FrameLayout root = new FrameLayout(phoneCtx);
            root.setBackgroundColor(Color.BLACK);
            TextView hint = new TextView(phoneCtx);
            hint.setText("防烧屏黑幕\n轻触唤醒");
            hint.setTextColor(0x33FFFFFF);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            hint.setGravity(Gravity.CENTER);
            root.addView(hint, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            root.setOnClickListener(v -> hideBurnShade(true));
            WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                            | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
                    PixelFormat.OPAQUE);
            lp.gravity = Gravity.TOP | Gravity.START;
            lp.x = 0;
            lp.y = 0;
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
            lp.setTitle("OAD Burn-in Shade");
            phoneWm.addView(root, lp);
            burnShade = root;
            burnShadeOn = true;
            idleSince = 0;
            removeHandle();
            main.postDelayed(() -> {
                try {
                    hint.setVisibility(View.GONE);
                } catch (Throwable ignored) {
                }
            }, 2200);
            updateMenuState();
            toast("防烧屏黑幕已开启，轻触手机屏幕唤醒");
            DexLog.warn("cast", "burn-in shade on");
        } catch (Throwable t) {
            burnShade = null;
            burnShadeOn = false;
            DexLog.warn("cast", "burn-in shade failed", t);
            toast("黑幕开启失败");
        }
    }

    private void hideBurnShade(boolean tapped) {
        if (phoneWm != null && burnShade != null) {
            try {
                phoneWm.removeView(burnShade);
            } catch (Throwable ignored) {
            }
        }
        boolean was = burnShadeOn;
        burnShade = null;
        burnShadeOn = false;
        idleSince = 0;
        if (was && tapped) {
            toast("已唤醒手机屏幕");
            DexLog.warn("cast", "burn-in shade off (tap)");
        }
        hideQuickMenu();
        hideMenu();
        if (attached && state.ext > 0 && state.panel != 0 && !panelOff) ensureHandle(true);
        updateMenuState();
    }

    private void autoBurnTick() {
        if (!attached) return;
        boolean cond = autoBurnMin > 0 && !burnShadeOn && state.ext > 0
                && state.panel != 0 && !panelOff && "tv".equals(state.mode)
                && state.focus == state.ext && menuRoot == null && quickRoot == null
                && !entryForeground;
        long now = android.os.SystemClock.uptimeMillis();
        if (!cond) {
            idleSince = 0;
            return;
        }
        if (idleSince == 0) {
            idleSince = now;
            return;
        }
        if (now - idleSince >= autoBurnMin * 60000L) {
            DexLog.warn("cast", "auto burn-in shade after " + autoBurnMin + " min idle");
            showBurnShade();
        }
    }

    private void cycleAutoBurn() {
        int next = autoBurnMin == 0 ? 1 : autoBurnMin == 1 ? 3 : autoBurnMin == 3 ? 5 : 0;
        autoBurnMin = next;
        if (prefs != null) prefs.edit().putInt("burn_auto_min", next).apply();
        idleSince = 0;
        updateMenuState();
        toast("闲置自动黑幕：" + (next == 0 ? "关" : next + " 分钟（仅 TV 模式、焦点在外接屏且未展开菜单时计时）"));
    }

    /** Panel power off/on through wmd SCREEN; only the built-in panel is touched. */
    private void togglePanel() {
        if (state.ext <= 0) return;
        final boolean wasOff = panelOff || state.panel == 0;
        if (wasOff) {
            panelOff = false;
            wm.post(() -> {
                boolean ok = wm.screen(true);
                main.post(() -> {
                    if (!ok) {
                        panelOff = true;
                        toast("点亮手机面板失败，请检查 wmd");
                    } else {
                        toast("已点亮手机面板");
                    }
                    refreshOnce();
                });
            });
            return;
        }
        if (burnShadeOn) hideBurnShade(false);
        hideMenu();
        panelOff = true;
        removeHandle();
        toast("手机面板已熄灭；点亮：外接桌面任务栏右端 ⚙ 快捷设置 →“手机屏幕”");
        wm.post(() -> {
            boolean ok = wm.screen(false);
            if (!ok) {
                main.post(() -> {
                    panelOff = false;
                    toast("熄灭手机面板失败，请检查 wmd");
                    refreshOnce();
                });
            } else {
                DexLog.warn("cast", "panel off via SCREEN 0");
            }
        });
    }

    /** Move the edge tab a little every minute so the tab itself never sits on the same pixels. */
    private void shiftHandleTick() {
        if (tabUserPlaced) return;
        if (!attached || !handleAdded || handle == null || handleLp == null || phoneWm == null) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (now - lastHandleShift < 60000L) return;
        lastHandleShift = now;
        handleShiftStep = (handleShiftStep + 1) % 3;
        float frac = handleShiftStep == 1 ? 0.48f : handleShiftStep == 2 ? 0.36f : 0.42f;
        int y = Math.max(dp(54), Math.min(screenH - dp(120), Math.round(screenH * frac)));
        handleLp.y = y;
        try {
            phoneWm.updateViewLayout(handle, handleLp);
        } catch (Throwable ignored) {
        }
    }

    /** v20.23: rotate the whole external display (0/90/180/270). */
    private void rotateExternalDisplay(int deg) {
        wm.post(() -> {
            final String r = wm.tvRot(deg);
            main.post(() -> toast(r == null ? "外接屏旋转失败：wmd 未响应"
                    : "外接屏旋转 " + deg + "°"));
        });
    }

    // ── v20.25: mirror rotation policy + phone picture adaptation ───────────

    private void toggleRotAuto() {
        if (state == null || state.ext <= 0) return;
        final boolean on = state.auto == 0;
        toast(on ? "跟随手机重力：开（镜像模式）" : "跟随手机重力：关");
        wm.post(() -> wm.rotAuto(on));
        refreshSoon(400);
    }

    private void toggleRotLock() {
        if (state == null || state.ext <= 0) return;
        final boolean on = state.lock == 0;
        toast(on ? "旋转锁定：开" : "旋转锁定：关");
        wm.post(() -> wm.rotLock(on));
        refreshSoon(400);
    }

    private void refreshSoon(long ms) {
        main.postDelayed(() -> {
            if (attached) refreshOnce();
        }, ms);
    }

    private void resetMirrorPhoneAdapt() {
        toast("手机画面恢复跟随手机");
        wm.post(() -> wm.phoneReset());
        refreshSoon(800);
        refreshSoon(1600);
    }

    private void applyMirrorAdapt(boolean portrait) {
        if (state == null || state.ext <= 0) return;
        int pw = state.physW > 0 ? state.physW : state.extW;
        int ph = state.physH > 0 ? state.physH : state.extH;
        final int w = portrait ? ph : pw;
        final int h = portrait ? pw : ph;
        final int dpi = recommendedDpi(w, h);
        final int rot = portrait ? 90 : 0;
        toast("镜像适配 " + w + "×" + h + " @" + dpi + "dpi · 外接屏旋转 " + rot + "°");
        wm.post(() -> {
            wm.phoneSize(w, h);
            wm.phoneDpi(dpi);
            wm.tvRot(rot);
            main.postDelayed(() -> {
                if (attached) refreshOnce();
            }, 1200);
        });
        refreshSoon(900);
        refreshSoon(2000);
    }

    private void applyMirrorPhoneSize(int w, int h) {
        final int dpi = recommendedDpi(w, h);
        toast("手机画面 " + w + "×" + h + " @" + dpi + "dpi（镜像）");
        wm.post(() -> {
            wm.phoneSize(w, h);
            wm.phoneDpi(dpi);
        });
        refreshSoon(900);
        refreshSoon(1800);
    }

    private void applyMirrorPhoneDpi(int dpi) {
        toast("手机画面 DPI → " + dpi);
        wm.post(() -> wm.phoneDpi(dpi));
        refreshSoon(700);
    }

    private void applyMirrorAutoDpi() {
        if (state == null || state.phoneW <= 0 || state.phoneH <= 0) return;
        applyMirrorPhoneDpi(recommendedDpi(state.phoneW, state.phoneH));
    }

    // v20.26: cast-bar audio output switch (speaker / HDMI / USB / Bluetooth / wired)
    private void chooseAudioOut(AudioOutputs.Out o) {
        if (o == null) return;
        AudioOutputs.remember(service != null ? service : phoneCtx, o);
        toast("声音输出 → " + o.label);
        updateMenuState();
        wm.post(() -> {
            boolean ok = AudioOutputs.apply(wm, o);
            main.post(() -> {
                if (!ok) toast("声音输出切换失败（wmd 未响应）");
                if (menuRoot != null) updateMenuState();
            });
        });
    }

    private void updateMenuState() {
        updateQuickState();
        if (menuRoot == null) return;
        boolean extOn = state.ext > 0;
        if (stateView != null) {
            if (!extOn) {
                stateView.setText("未检测到外接显示器");
            } else {
                StringBuilder sb = new StringBuilder();
                sb.append("tv".equals(state.mode) ? "TV 模式" : "镜像模式");
                sb.append(" · ").append(state.extW).append("×").append(state.extH)
                        .append(" @").append(state.extDpi).append("dpi");
                if (state.baseW > 0 && (state.baseW != state.extW || state.baseH != state.extH)) {
                    sb.append(" · 基准 ").append(state.baseW).append("×").append(state.baseH);
                }
                if (state.physW > 0) {
                    sb.append("\n面板 ").append(state.physW).append("×").append(state.physH);
                }
                sb.append(" · 智能去黑边 ").append(state.fit ? "开" : "关");
                stateView.setText(sb.toString());
            }
        }
        styleChip(modeTv, "tv".equals(state.mode));
        styleChip(modeMirror, "mirror".equals(state.mode));
        for (int i = 0; i < rotChips.size(); i++) {
            styleChip(rotChips.get(i), state.rot == i * 90);
        }
        if (rotAutoBtn != null) {
            rotAutoBtn.setText(state.auto == 1 ? "跟随手机重力：开" : "跟随手机重力：关");
            styleChip(rotAutoBtn, state.auto == 1);
            rotAutoBtn.setAlpha(extOn ? 1f : 0.45f);
        }
        if (rotLockBtn != null) {
            rotLockBtn.setText(state.lock == 1 ? "旋转锁定：开" : "旋转锁定：关");
            styleChip(rotLockBtn, state.lock == 1);
            rotLockBtn.setAlpha(extOn ? 1f : 0.45f);
        }
        String audioSel = AudioOutputs.selectedId(service != null ? service : phoneCtx);
        if (audioOutNow != null) {
            audioOutNow.setText("当前输出：" + AudioOutputs.selectedLabel(
                    service != null ? service : phoneCtx, audioOutList));
        }
        for (int i = 0; i < audioOutChips.size() && i < audioOutList.size(); i++) {
            styleChip(audioOutChips.get(i), audioOutList.get(i).id.equals(audioSel));
        }
        if (mirrorAdaptBox != null) {
            boolean isMirror = "mirror".equals(state.mode);
            mirrorAdaptBox.setVisibility(isMirror ? View.VISIBLE : View.GONE);
            if (isMirror) {
                if (mirrorAdaptState != null) {
                    mirrorAdaptState.setText("手机画面：" + state.phoneW + "×" + state.phoneH
                            + " @" + state.phoneDpi + "dpi · "
                            + (state.phoneOverride == 1 ? "已适配（临时）" : "跟随手机"));
                }
                int pw = state.physW > 0 ? state.physW : state.extW;
                int ph = state.physH > 0 ? state.physH : state.extH;
                if (mirrorLandBtn != null) {
                    mirrorLandBtn.setText("适配横屏 " + pw + "×" + ph + "（旋转0°）");
                }
                if (mirrorPortBtn != null) {
                    mirrorPortBtn.setText("适配竖屏 " + ph + "×" + pw + " + 旋转90°");
                }
            }
        }

        if (resBtn != null) {
            resBtn.setText(String.format(Locale.ROOT, "分辨率：%d×%d %s",
                    state.baseW > 0 ? state.baseW : state.extW,
                    state.baseH > 0 ? state.baseH : state.extH,
                    resOpen() ? "▴" : "▾"));
        }
        if (dpiBtn != null) {
            dpiBtn.setText("DPI：" + state.extDpi
                    + (dpiTooLowForPanel() ? "（建议 213）" : "")
                    + (dpiOpen() ? " ▴" : " ▾"));
        }
        for (int i = 0; i < resChips.size() && i < resSpecs.size(); i++) {
            int[] r = resSpecs.get(i);
            styleChip(resChips.get(i), state.baseW == r[0] && state.baseH == r[1]);
        }
        for (int i = 0; i < dpiChips.size() && i < dpiSpecs.size(); i++) {
            styleChip(dpiChips.get(i), dpiSpecs.get(i) == state.extDpi);
        }
        if (fitBtn != null) {
            fitBtn.setText(state.fit ? "开" : "关");
            styleChip(fitBtn, state.fit);
        }
        if (touchAssistBtn != null) {
            boolean ta = TouchAssist.isEnabled(phoneCtx);
            touchAssistBtn.setText("点击容错：" + (ta ? "开" : "关"));
            styleChip(touchAssistBtn, ta);
        }
        if (mirrorWinBtn != null) {
            boolean mw = state.mirrorWin;
            mirrorWinBtn.setText("镜像窗口：" + (mw ? "开" : "关"));
            styleChip(mirrorWinBtn, mw);
        }

        boolean tvActive = extOn && "tv".equals(state.mode);
        boolean mirrorNow = extOn && "mirror".equals(state.mode);
        boolean pOff = panelOff || state.panel == 0;
        if (burnStateView != null) {
            String burn;
            if (burnShadeOn) {
                burn = "当前：防烧屏黑幕中（轻触手机屏幕唤醒）";
            } else if (pOff && mirrorNow) {
                burn = "当前：镜像模式 · 手机面板已熄灭（只显示外接屏）";
            } else if (pOff) {
                burn = "当前：手机面板已熄灭（外接桌面任务栏右端 ⚙ 快捷设置 →“手机屏幕”点亮）";
            } else if (mirrorNow) {
                burn = "当前：镜像模式 · 手机屏幕开启（可熄灭内置面板，只留外接显示）";
            } else if (autoBurnMin > 0) {
                burn = "当前：手机屏幕开启 · 闲置 " + autoBurnMin + " 分钟自动黑幕";
            } else {
                burn = "当前：手机屏幕开启";
            }
            burnStateView.setText(burn);
        }
        if (burnShadeBtn != null) {
            burnShadeBtn.setText(burnShadeOn ? "关闭黑幕" : "黑幕（轻触唤醒）");
            styleChip(burnShadeBtn, burnShadeOn);
            burnShadeBtn.setAlpha(tvActive && !pOff ? 1f : 0.45f);
        }
        if (burnPanelBtn != null) {
            burnPanelBtn.setText(pOff ? "点亮手机面板" : "熄灭手机面板");
            styleChip(burnPanelBtn, pOff);
            burnPanelBtn.setAlpha(extOn ? 1f : 0.45f);
        }
        if (burnAutoBtn != null) {
            burnAutoBtn.setText("闲置自动黑幕：" + (autoBurnMin == 0 ? "关" : autoBurnMin + " 分钟"));
            styleChip(burnAutoBtn, autoBurnMin > 0);
            burnAutoBtn.setAlpha(tvActive ? 1f : 0.45f);
        }

        boolean phoneFocus = state.focus == 0;
        boolean extFocus = extOn && state.focus == state.ext;
        if (focusNow != null) {
            String where = !extOn ? "未连接外接显示器"
                    : phoneFocus ? (state.mouse ? "当前焦点：手机屏幕（物理鼠标已接管）" : "当前焦点：手机屏幕")
                    : extFocus ? "当前焦点：外接显示器" : "当前焦点：其他（#" + state.focus + "）";
            focusNow.setText(where);
        }
        if (focusPhone != null) styleChip(focusPhone, phoneFocus);
        if (focusExt != null) styleChip(focusExt, extFocus);

        if (appView != null) {
            appView.setText(phonePkg == null
                    ? "手机前台：桌面或系统界面（请先打开要投送的 App）"
                    : "手机前台：" + (phoneLabel == null ? phonePkg : phoneLabel + "（" + phonePkg + "）"));
        }
        if (castBtn != null) {
            castBtn.setAlpha(phonePkg == null ? 0.45f : 1f);
        }
        if (extAppView != null) {
            extAppView.setText(extOn && state.extPkg != null && !state.extPkg.isEmpty()
                    ? "外接屏前台：" + labelFor(state.extPkg) + "（" + state.extPkg + "）"
                    : "外接屏前台：桌面（没有可切回的应用）");
        }
        if (pullBtn != null) {
            boolean canPull = extOn && state.extPkg != null && !state.extPkg.isEmpty();
            pullBtn.setAlpha(canPull ? 1f : 0.45f);
        }
    }

    private boolean resOpen() { return resDrop != null && resDrop.getVisibility() == View.VISIBLE; }
    private boolean dpiOpen() { return dpiDrop != null && dpiDrop.getVisibility() == View.VISIBLE; }

    private void updateForeground(String[] top) {
        if (!attached) return;
        String pkg = top != null && top.length >= 2 ? top[1] : null;
        if (pkg == null || isPhoneShell(pkg)) {
            phonePkg = null;
            phoneLabel = null;
            updateMenuState();
            return;
        }
        if (pkg.equals(phonePkg)) {
            updateMenuState();
            return;
        }
        phonePkg = pkg;
        phoneLabel = null;
        final String wanted = pkg;
        new Thread(() -> {
            String label = null;
            try {
                PackageManager pm = phoneCtx.getPackageManager();
                label = String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(wanted, 0)));
            } catch (Throwable ignored) {
            }
            final String shown = label;
            main.post(() -> {
                if (!attached || !wanted.equals(phonePkg)) return;
                phoneLabel = shown;
                updateMenuState();
            });
        }, "cast-label").start();
        updateMenuState();
    }

    private String labelFor(String pkg) {
        if (pkg == null) return "";
        try {
            PackageManager pm = phoneCtx.getPackageManager();
            return String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
        } catch (Throwable ignored) {
            return pkg;
        }
    }

    private boolean isPhoneShell(String pkg) {
        if (pkg == null) return true;
        if (phoneCtx != null && pkg.equals(phoneCtx.getPackageName())) return true;
        return pkg.equals("com.android.systemui") || pkg.equals("com.zte.mifavor.launcher")
                || pkg.equals("com.android.launcher3") || pkg.equals("com.android.settings");
    }

    // ── actions ─────────────────────────────────────────────────────────────

    private void switchMode(String mode) {
        toast("mirror".equals(mode) ? "正在切换到镜像模式…" : "正在切换到 TV 模式…");
        main.postDelayed(() -> refreshOnce(), 260);
        wm.post(() -> {
            String r = wm.castMode(mode);
            main.postDelayed(() -> {
                if (attached) {
                    if ("mirror".equals(mode) && !pinnedPhone) focusWanted = -2;
                    refreshOnce();
                }
            }, 400);
        });
    }

    private void applyResolution(int w, int h, int dpi) {
        toast("分辨率 " + w + "×" + h + " · DPI " + dpi + "（外接屏）");
        if (resDrop != null) resDrop.setVisibility(View.GONE);
        if (dpiDrop != null) dpiDrop.setVisibility(View.GONE);
        wm.post(() -> {
            wm.tvSize(w, h);
            if (dpi > 0) wm.tvDpi(dpi);
            main.postDelayed(() -> {
                if (attached) refreshOnce();
            }, 700);
            main.postDelayed(() -> {
                if (attached) refreshOnce();
            }, 1600);
        });
        main.postDelayed(() -> {
            if (attached) refreshOnce();
        }, 500);
    }

    private void applyDpi(int dpi) {
        if (dpi != 0 && (dpi < 72 || dpi > 640)) {
            toast("DPI 需在 72–640 之间");
            return;
        }
        if (dpi == 0) toast("DPI 重置为显示器默认");
        else if (dpi <= 160 && state != null && state.extW > 0 && (long) state.extW * 160L / dpi >= 1900L)
            toast("外接屏 DPI → " + dpi + "；此分辨率下 160 会让抖音等出现超大字体/裁切，建议 213");
        else toast("外接屏 DPI → " + dpi);
        if (dpiDrop != null) dpiDrop.setVisibility(View.GONE);
        wm.post(() -> {
            wm.tvDpi(dpi);
            main.postDelayed(() -> {
                if (attached) refreshOnce();
            }, 600);
        });
        main.postDelayed(() -> {
            if (attached) refreshOnce();
        }, 400);
    }

    private void applyCustomSize() {
        Integer w = parseInt(customW), h = parseInt(customH);
        if (w == null || h == null) {
            toast("请输入宽和高");
            return;
        }
        if (w < 320 || h < 240 || w > 7680 || h > 4320) {
            toast("宽 320–7680，高 240–4320");
            return;
        }
        applyResolution(w, h, recommendedDpi(w, h));
    }

    private void applyCustomDpi() {
        Integer d = parseInt(customDpi);
        if (d == null) {
            toast("请输入 DPI");
            return;
        }
        applyDpi(d);
    }

    /** v20.30: floating phone-screen mirror window toggle (wmd MIRRORWIN). */
    private void toggleMirrorWindow() {
        final boolean next = state == null || !state.mirrorWin;
        toast(next ? "手机屏幕镜像窗口：已开启（仅 TV 模式桌面显示）" : "手机屏幕镜像窗口：已关闭");
        wm.post(() -> {
            wm.mirrorWindow(next);
            main.postDelayed(() -> {
                if (attached) refreshOnce();
            }, 500);
        });
        main.postDelayed(() -> {
            if (attached) refreshOnce();
        }, 350);
    }

    /** v20.29: touch click-assist toggle (shared pref + wmd TOUCHASSIST). */
    private void toggleTouchAssist() {
        boolean next = !TouchAssist.isEnabled(phoneCtx);
        TouchAssist.setEnabled(phoneCtx, next);
        toast(next ? "触控辅助已开启：小控件点击自动吸附（不改分辨率/DPI）" : "触控辅助已关闭");
        updateMenuState();
    }

    private void toggleFit() {
        final boolean target = !state.fit;
        toast(target ? "已开启智能去黑边：自动识别视频区域并铺满" : "已关闭视频去黑边");
        wm.post(() -> {
            wm.tvFit(target);
            main.postDelayed(() -> {
                if (attached) refreshOnce();
            }, 600);
        });
        main.postDelayed(() -> {
            if (attached) refreshOnce();
        }, 350);
    }

    private void saveFocusPin() {
        try {
            if (prefs != null) prefs.edit().putBoolean("pin_phone_focus", pinnedPhone).apply();
        } catch (Throwable ignored) {
        }
    }

    private void focusTo(int display) {
        final int target = display > 0 ? display : 0;
        pinnedPhone = target == 0;
        focusWanted = target == 0 ? 0 : target;
        saveFocusPin();
        toast(target == 0 ? "键盘与物理鼠标 → 手机屏幕" : "键鼠焦点 → 外接显示器（系统原生鼠标）");
        wm.post(() -> {
            boolean ok = wm.focusAny(target);
            main.post(() -> {
                if (!attached) return;
                if (!ok) {
                    toast(target == 0 ? "切到手机屏幕失败，请再点一次" : "切回外接显示器失败，请再点一次");
                }
                refreshOnce();
            });
            main.postDelayed(() -> {
                if (attached) refreshOnce();
            }, 450);
        });
    }

    /** v20.30: 键鼠焦点 choice from the desktop 投屏中心 — persists like the phone panel's chips. */
    static boolean focusSetting(int display) {
        PhoneCastBar p = inst;
        if (p == null || !p.attached) return false;
        p.focusTo(display);
        return true;
    }

    /** v20.19: show the 窗口 / 最大化 / 全屏 / 竖屏全屏 choices for the cast button. */
    private void showCastModes() {
        if (castModeRow == null) return;
        castModeRow.setVisibility(castModeRow.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
        armMenuAutoHide();
    }

    private void castCurrentApp(String mode) {
        final String pkg = phonePkg;
        if (pkg == null) {
            toast("请先在手机上打开要投送的 App");
            return;
        }
        final String m = (mode == null || mode.isEmpty()) ? "max" : mode;
        final String label = phoneLabel == null ? pkg : phoneLabel;
        toast("正在把 " + label + (m.equals("pfull") ? " 投到外接屏并切为竖屏全屏（全屏观看）…"
                : m.equals("full") ? " 投到外接屏并全屏…"
                : m.equals("window") ? " 投到外接屏（窗口）…" : " 投到外接屏并最大化…"));
        wm.post(() -> {
            String r = wm.castApp(pkg);
            String castState = wm.castState();
            main.post(() -> {
                if (!attached) return;
                if (r != null && r.startsWith("OK ")) {
                    removeMirrorOverlay();
                    CastState s = CastState.parse(castState);
                    if (s != null) applyState(s);
                    LauncherActivity.castAppFromPhone(pkg, m);
                    hideMenu();
                } else {
                    toast("投屏失败：" + (r == null ? "wmd 未响应" : r));
                }
            });
        });
    }

    private void pullExtApp() {
        if (state.extPkg == null || state.extPkg.isEmpty()) {
            toast("外接屏当前没有可切回的应用");
            return;
        }
        final String pkg = state.extPkg;
        final String label = labelFor(pkg);
        toast("正在把 " + label + " 切回手机屏…");
        wm.post(() -> {
            String r = wm.pullExtApp();
            main.post(() -> {
                if (!attached) return;
                if (r != null) {
                    toast("已切回手机屏：" + label);
                    pinnedPhone = true;
                    focusWanted = 0;
                    saveFocusPin();
                    hideMenu();
                    main.postDelayed(() -> {
                        if (attached) refreshOnce();
                    }, 400);
                } else {
                    toast("切回失败：" + label + " 可能不允许跨屏移动，请从手机桌面打开它");
                }
            });
        });
    }

    private void toast(String text) {
        try {
            if (phoneCtx != null) Toast.makeText(phoneCtx, text, Toast.LENGTH_SHORT).show();
        } catch (Throwable ignored) {
        }
    }

    // ── mirror-mode input bridge on the external display (v8, unchanged) ────

    private boolean mirrorOverlayTried;
    private int mirrorOverlayTriedExt = -1;
    private long mirrorOverlayNextTryAt;

    private void ensureMirrorOverlay(CastState s) {
        // v20.26: mirror-mode external touches are owned by MirrorInputActivity (and its
        // MirrorCastBar hit-test), whose window receives logical display coordinates on
        // rotated displays. The accessibility overlay path (MirrorTouchView) swallowed
        // injected/real touches after rotation (window-transformed coordinates) and could
        // also intercept while the activity was temporarily missing after a launcher
        // update; keep it removed and let wmd relaunch the activity when it is absent.
        removeMirrorOverlay();
        return;
    }

    private void ensureMirrorOverlayLegacy(CastState s) {
        boolean want = "mirror".equals(s.mode) && s.ext > 0;
        if (!want) {
            removeMirrorOverlay();
            return;
        }
        if (mirrorView != null && mirrorExt == s.ext) return;
        if (mirrorOverlayTried && mirrorOverlayTriedExt == s.ext) {
            if (android.os.SystemClock.uptimeMillis() < mirrorOverlayNextTryAt) return;
            mirrorOverlayTried = false; // retry after a transient token/display failure
        }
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
        mirrorOverlayNextTryAt = android.os.SystemClock.uptimeMillis() + 8000L;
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
        mirrorOverlayNextTryAt = 0;
    }

    private static final class MirrorTouchView extends View {
        private final WmClient client;
        private boolean touching;
        /** v20.25: this touch stream is interacting with the external mirror cast bar. */
        private boolean barTouching;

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
            if (action == MotionEvent.ACTION_DOWN) {
                if (MirrorCastBar.handleExternalTouch(action, ev.getX(), ev.getY())) {
                    barTouching = true;
                    return true;
                }
                barTouching = false;
            } else if (barTouching) {
                MirrorCastBar.handleExternalTouch(action, ev.getX(), ev.getY());
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    barTouching = false;
                }
                return true;
            }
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
                    if (touching) {
                        touching = false;
                        send(0, ev.getX(), ev.getY());
                    }
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    if (touching) {
                        touching = false;
                        send(2, ev.getX(), ev.getY());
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

    // ── external-screen confirmation hint (kept for compatibility) ──────────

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
                    tv.setBackground(roundStroke(ctx, 0xFF1B2230, 14, 0x55FFFFFF));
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

    // ── small view helpers ──────────────────────────────────────────────────

    private LinearLayout row() {
        LinearLayout l = new LinearLayout(phoneCtx);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    private View spacer(int w) {
        View v = new View(phoneCtx);
        v.setLayoutParams(new LinearLayout.LayoutParams(w, 1));
        return v;
    }

    private TextView sectionLabel(String text) {
        TextView t = new TextView(phoneCtx);
        t.setText(text);
        t.setTextColor(FAINT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
        t.setPadding(0, dp(8), 0, dp(3));
        return t;
    }

    private View divider() {
        View v = new View(phoneCtx);
        v.setBackgroundColor(DIVIDER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 1);
        lp.topMargin = dp(8);
        v.setLayoutParams(lp);
        return v;
    }

    private TextView dropButton() {
        TextView t = new TextView(phoneCtx);
        t.setTextColor(TEXT);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setPadding(dp(9), dp(8), dp(9), dp(8));
        t.setSingleLine(true);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        t.setBackground(roundStroke(phoneCtx, FIELD, 10, DIVIDER));
        return t;
    }

    private TextView chipView(Context ctx, String text, Runnable onClick) {
        TextView v = new TextView(ctx);
        v.setText(text);
        v.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        v.setGravity(Gravity.CENTER);
        v.setPadding(dp(ctx, 10), dp(ctx, 7), dp(ctx, 10), dp(ctx, 7));
        v.setSingleLine(true);
        v.setBackground(roundStroke(ctx, FIELD, 10, DIVIDER));
        v.setTextColor(TEXT);
        if (onClick != null) v.setOnClickListener(x -> onClick.run());
        return v;
    }

    private void styleChip(TextView v, boolean selected) {
        if (v == null) return;
        v.setBackground(roundStroke(phoneCtx, selected ? FIELD_SEL : FIELD, 10,
                selected ? ACCENT : DIVIDER));
        v.setTextColor(selected ? Color.WHITE : TEXT);
    }

    private EditText numField(String hint, int maxLen) {
        EditText e = new EditText(phoneCtx);
        e.setHint(hint);
        e.setHintTextColor(FAINT);
        e.setTextColor(TEXT);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        e.setSingleLine(true);
        e.setInputType(InputType.TYPE_CLASS_NUMBER);
        e.setMaxEms(maxLen);
        e.setEms(Math.min(maxLen, 5));
        e.setPadding(dp(8), dp(6), dp(8), dp(6));
        e.setBackground(roundStroke(phoneCtx, FIELD, 8, DIVIDER));
        return e;
    }

    private static int recommendedDpi(int w, int h) {
        if (h <= 0) return 213;
        if (h >= 2000) return 320;
        // 2240x1260 / 1440p 级面板按 1080p 等效缩放取 213。
        // 低于 200（尤其 160）会让 App 看到 1900dp 以上的超宽画布，
        // 抖音等会进入异常的大屏字体/裁切分支（实测 160 顶栏大字被裁，213 正常）。
        if (h >= 1200) return 213;
        if (h >= 1050) return 240;
        if (h >= 860) return 240;
        return 213;
    }

    /** 当前 DPI 在 2K 级面板上是否落入会让 App 误判成超宽屏的区间。 */
    private boolean dpiTooLowForPanel() {
        if (state == null || state.extDpi <= 0 || state.extW <= 0) return false;
        long widthDp = (long) state.extW * 160L / state.extDpi;
        return state.extDpi <= 160 && widthDp >= 1900L;
    }

    private static String shortName(int w, int h) {
        int longEdge = Math.max(w, h);
        int shortEdge = Math.min(w, h);
        if (longEdge >= 3800) return "4K";
        if (longEdge >= 3200) return "QHD+";
        if (longEdge >= 2500) return shortEdge >= 1400 ? "QHD" : "UW";
        if (longEdge >= 1900) return shortEdge >= 1100 ? "WUXGA" : "FHD";
        if (longEdge >= 1600) return "HD+";
        if (longEdge >= 1400) return "SXGA";
        if (longEdge >= 1280) return shortEdge >= 800 ? "WXGA" : "HD";
        return "";
    }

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

    // ── CASTSTATE parser ────────────────────────────────────────────────────

    static final class CastState {
        String mode = "tv";
        boolean fit;
        int baseW, baseH;
        int ext = -1, extW, extH, extDpi, physW, physH, stack;
        int destL, destT, destR, destB;
        int focus = -1, extTask = -1;
        int panel = 1;
        int tempFocus = -1;
        int rot = 0;
        int auto = 0, lock = 0;
        int phoneW = 0, phoneH = 0, phoneDpi = 0, phoneRot = 0, phoneOverride = 0;
        boolean mouse;
        boolean mirrorWin;
        String extPkg = "";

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
                        case "focus": s.focus = Integer.parseInt(v); break;
                        case "extTask": s.extTask = Integer.parseInt(v); break;
                        case "extPkg": s.extPkg = "-".equals(v) ? "" : v; break;
                        case "mouse": s.mouse = "1".equals(v); break;
                        case "mirrorWin": s.mirrorWin = "1".equals(v); break;
                        case "panel": s.panel = Integer.parseInt(v); break;
                        case "tempFocus": s.tempFocus = Integer.parseInt(v); break;
                        case "rot": s.rot = Integer.parseInt(v); break;
                        case "auto": s.auto = Integer.parseInt(v); break;
                        case "lock": s.lock = Integer.parseInt(v); break;
                        case "phoneW": s.phoneW = Integer.parseInt(v); break;
                        case "phoneH": s.phoneH = Integer.parseInt(v); break;
                        case "phoneDpi": s.phoneDpi = Integer.parseInt(v); break;
                        case "phoneRot": s.phoneRot = Integer.parseInt(v); break;
                        case "phoneOverride": s.phoneOverride = Integer.parseInt(v); break;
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