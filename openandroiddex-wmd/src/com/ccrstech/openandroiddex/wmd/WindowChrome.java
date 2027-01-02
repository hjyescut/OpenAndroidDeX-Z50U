package com.ccrstech.openandroiddex.wmd;

import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.util.SparseArray;
import android.util.Log;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Z50U / MyOS 13 (Android 13) window chrome.
 *
 * <p>Android 14 added {@code AccessibilityService.attachAccessibilityOverlayToWindow}, which is
 * what OpenAndroidDeX's normal CaptionService needs in order to attach its title bars to app
 * windows. Android 13 has no such API, so the upstream code deliberately sets
 * {@code captionsOff = true}: freeform windows open on the external display with no usable
 * title bar, resize edge, maximize or minimize control (MyOS paints two tiny decorative glyphs
 * into its own DecorCaptionView, but they do not take touch).
 *
 * <p>This class is the Z50U fallback. It runs inside the shell-uid (2000) window daemon, which
 * holds {@code INTERNAL_SYSTEM_WINDOW} and {@code STATUS_BAR_SERVICE}. It draws its own title
 * bar and resize edges with {@code TYPE_STATUS_BAR_PANEL} (2024) overlay windows — a system
 * window type that MyOS composes above the app layer on the secondary display, unlike
 * {@code TYPE_ACCESSIBILITY_OVERLAY} / {@code TYPE_APPLICATION_OVERLAY}, which MyOS buries
 * under the desktop Activity. The daemon reserves the same caption strip via
 * {@code Wm.setAppBounds} (the STRIP mechanism), tracks freeform tasks every ~150 ms, and
 * drives window geometry through WindowManager transactions.
 *
 * <p>Minimize is deliberately NOT done directly here: the launcher's CaptionService owns the
 * minimised-task map that keeps the taskbar icon alive and makes a later click restore the
 * same task. Pressing minimize queues a {@code MIN <taskId>} event; the launcher drains it
 * over the existing wmd socket and calls {@code CaptionService.minimiseTask()}. Everything
 * else (move, resize, maximize/restore, close) is self-contained in this daemon.
 *
 * <p>This class draws shapes only, never text: an app_process without the launcher's resources
 * aborts in Typeface when Canvas.drawText() is first called (verified on Z50U). All glyphs are
 * lines / rectangles / arcs.
 *
 * <p>Main-thread only for view work; the socket threads only post enable/stop and read the
 * event queue.
 */
final class WindowChrome {

    private static final String TAG = "OADChrome";
    private static final String LAUNCHER_PKG = "com.ccrstech.openandroiddex.launcher";
    private static final String LAUNCHER_ACTIVITY =
            "com.ccrstech.openandroiddex.launcher.LauncherActivity";
    /** v20.5.2: launcher's own transparent popup task (taskbar right-click menu above
     *  app windows on Z50U). Never gets window chrome, never counts as an app window. */
    private static final String TASKBAR_MENU_ACTIVITY =
            "com.ccrstech.openandroiddex.launcher.TaskbarMenuActivity";

    /** Must be one of the public/final system bar window types accessible to shell. */
    static final int TYPE_STATUS_BAR_PANEL = 2024;

    private static final int CAPTION_DP = 44;
    /** v9: live caption-bar height, adjustable from the launcher's Settings (28..64 dp). */
    private static volatile float captionDp = CAPTION_DP;
    /** v20.6 (TNT-inspired): draw the title bar below the content as a larger touch strip. */
    private static volatile boolean barAtBottom;
    private static final float BOTTOM_BAR_MIN_DP = 56f;
    private static final String BAR_BOTTOM_FILE = "/data/local/tmp/oadx-bar-bottom";
    private static final int TASKBAR_DP = 52;      // LauncherActivity.TASKBAR_DP
    // v10: where the launcher docked its desktop taskbar
    private static final int EDGE_BOTTOM = 0;
    private static final int EDGE_TOP = 1;
    private static final int EDGE_LEFT = 2;
    private static final int EDGE_RIGHT = 3;
    /** v20.20: taskbar tucked away (drawer collapsed) — work area is the whole display and a
     *  semi-transparent OAD-blue "›" handle floats on the left edge (TaskbarRevealView). */
    private static final int EDGE_NONE = 4;
    private static volatile int taskbarEdge = EDGE_BOTTOM;
    /** v20.24: where the taskbar was docked before it was tucked away; the reveal handle
     *  follows this edge: bottom/top -> left bottom/top corner, left/right -> that edge. */
    private static volatile int taskbarDockEdge = EDGE_BOTTOM;
    private static final int EDGE_DP = 36;         // v18: wider resize grip (outer-weighted)
    private static final int EDGE_INNER_DP = 10;   // v18: part of the grip inside the window
    private static final int TOP_EDGE_DP = 12;     // top-edge resize zone inside the title bar
    private static final int CORNER_DP = 30;
    // v20.20: the top-centre exit-fullscreen control is restyled after Douyin's
    // 「全屏观看」 button — a translucent dark capsule with a rotate-device glyph, instead of
    // bare corner brackets floating over the video.
    private static final int FULL_EXIT_W_DP = 68;
    private static final int FULL_EXIT_H_DP = 30;
    private static final int FULL_EXIT_TOP_DP = 10;
    private static final long POLL_MS = 150L;
    private static final long IGNORE_MS = 240L;

    private static final int M_DRAG = 0;
    private static final int M_LEFT = 1;
    private static final int M_RIGHT = 2;
    private static final int M_BOTTOM = 3;
    private static final int M_BOTTOM_LEFT = 4;
    private static final int M_BOTTOM_RIGHT = 5;
    private static final int M_TOP = 6;
    private static final int M_TOP_LEFT = 7;
    private static final int M_TOP_RIGHT = 8;

    private static Handler main;
    private static Context shellContext;
    private static String initError;

    private static boolean enabled;
    private static int displayId = -1;
    private static int realWidth, realHeight;
    private static int mirrorTaskId = -1;
    private static int mirrorTaskW, mirrorTaskH;
    private static int barPx, edgePx, topEdgePx, cornerPx;
    private static int workLeft, workTop, workRight, workBottom;
    private static float density;

    /** v20.29: current display density (for touch-assist snap radii). */
    static float densityPx() {
        return density > 0f ? density : 1.5f;
    }

    // v20.30: read-only view of the external display the chrome is armed on, shared with
    // the phone-screen mirror window (PhoneMirrorWindow) so it uses the same display
    // context / WindowManager / main Looper / metrics.
    static android.os.Handler handler() { return main; }
    static Context shellCtx() { return shellContext; }
    static Context displayCtx() { return displayContext; }
    static WindowManager chromeWm() { return windowManager; }
    static int chromeDisplayId() { return displayId; }
    static int chromeRealW() { return realWidth; }
    static int chromeRealH() { return realHeight; }
    private static Display display;
    private static DisplayManager displayManager;
    private static WindowManager windowManager;
    private static Context displayContext;
    private static boolean guardKeyguard;
    /** Developer overlay display (2560x1440/213): WMS reports its tasks invisible while the phone is locked; still useful for automated tests. */
    private static boolean overlayTestDisplay;
    private static boolean paused;

    // v20.6 (TNT-inspired): alignment guides shown while dragging / resizing a window.
    private static final int SNAP_DP = 10;
    private static final int GUIDE_NONE = Integer.MIN_VALUE;
    private static GuideView guideV, guideH;
    private static WindowManager.LayoutParams guideVLp, guideHLp;
    private static boolean guideVShown, guideHShown;

    /** Last time the OAD desktop had to be pulled back over ZTE's stock secondary launcher. */
    private static long lastOadRestoreAt;
    /** Task ids (topmost first) of the visible app windows before an overlay popup raised the desktop. */
    private static final java.util.ArrayList<Integer> savedAppStack = new java.util.ArrayList<>();

    /** v9: TV reflow window — stay maximised across wm size/density changes. */
    private static volatile long reflowUntil;
    private static volatile boolean reflowFit;
    private static final String[] VIDEO_PKGS = {
            "com.ss.android.ugc.aweme", "com.ss.android.ugc.aweme.lite",
            "com.phoenix.read", "com.kuaishou.nebula", "com.smile.gifmaker",
            "com.tencent.qqlive", "com.qiyi.video", "com.mgtv.caption",
            "com.youku.phone", "tv.danmaku.bili", "com.ss.android.article.video"
    };

    private static final SparseArray<Entry> entries = new SparseArray<>();
    private static final Set<Integer> strippedIds = new HashSet<>();
    /**
     * v20.27: task id -> rectangles occupied by the visible tasks ABOVE it (topmost first),
     * refreshed every poll. The edge strips are separate overlay windows, so a covered
     * window's border line (and its touchable resize strip) would otherwise stay painted on
     * top of the foreground window that covers it. layoutOverlays parks any strip whose
     * rectangle intersects one of these.
     */
    private static final java.util.HashMap<Integer, java.util.ArrayList<Rect>> higherByTask =
            new java.util.HashMap<>();
    // v11: tasks whose close button was just pressed. The close is an async binder call
    // and MyOS can keep listing the task as visible for a poll or two; without this the
    // poll re-created a title bar for the dying task, and if its strip transaction then
    // failed (stale token) the id never reached strippedIds, so the vanished-task sweep
    // missed it and the bar stayed until the app was force-stopped. Deadline lets a
    // failed close fall back to normal tracking.
    private static final java.util.HashMap<Integer, Long> closingUntil = new java.util.HashMap<>();
    /** v16: entries whose removal failed during pause/stop; retried until all handles are gone. */
    private static final ArrayList<Entry> orphanEntries = new ArrayList<>();
    private static final ArrayDeque<String> pendingEvents = new ArrayDeque<>();
    /** Last fullscreen state sent to launcher ("FULL 1"/"FULL 0") so ESC can be consumed only when needed. */
    private static boolean fullscreenPublished;
    private static Interaction interaction;
    private static long lastOverlayErrorLog;
    // v16: immediate reconcile on task-stack changes (fallback is still the 150 ms POLL).
    private static Object taskObserver;
    private static boolean taskObserverTried;
    private static int taskKickCount;
    /** v16: whether the desktop launcher is the topmost visible root task on the display. */
    private static boolean desktopWasOnTop;
    /** v19: task currently allowed to own chrome overlays; -1 when none/desktop. */
    private static int chromeOwnerTask = -1;
    /** v17: chrome was active before a hotplug invalidated its display; re-arm when ready. */
    private static boolean resumeAfterReplug;
    /** v20.7 (TNT): task ids pinned to stay above the other app windows. */
    private static final HashSet<Integer> pinnedTasks = new HashSet<>();
    private static long lastPinRaiseAt;
    /** v20.19: the root task currently kept as a system-fullscreen "竖屏全屏" window, or -1. */
    private static int phoneFullTaskId = -1;

    private WindowChrome() {
    }

    /** v16: ask ATM for task-stack callbacks once; polling keeps working if it is refused. */
    private static void registerTaskObserverLocked() {
        if (taskObserver != null || taskObserverTried || main == null) return;
        taskObserverTried = true;
        taskObserver = Wm.registerTaskStackListener(new Runnable() {
            @Override
            public void run() {
                if (main == null) return;
                main.removeCallbacks(TASK_KICK);
                main.post(TASK_KICK);
            }
        });
        if (taskObserver != null) log("task observer registered");
        else log("task observer unavailable; polling only");
    }

    private static final Runnable TASK_KICK = new Runnable() {
        @Override
        public void run() {
            if (!enabled) return;
            if (taskKickCount++ == 0) log("task observer wakeup active");
            try {
                pollOnce();
            } catch (Throwable t) {
                logThrottled("task kick: " + t);
            }
        }
    };

    /** Called once on the wmd main thread, after Looper.prepareMainLooper(). */
    static void init() {
        try {
            main = new Handler(Looper.getMainLooper());
            try { barAtBottom = new java.io.File(BAR_BOTTOM_FILE).exists(); } catch (Throwable ignored) {}
            registerTaskObserverLocked();
            // ActivityThread.systemMain() in an app_process started as uid 2000 gives us
            // a system Context; com.android.shell's package context is what makes
            // WindowManager/AppOps treat the overlay as shell's (probe verified visible).
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getMethod("systemMain").invoke(null);
            Context sys = (Context) atCls.getMethod("getSystemContext").invoke(at);
            shellContext = sys.createPackageContext("com.android.shell",
                    Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
            displayManager = (DisplayManager) shellContext.getSystemService(
                    Context.DISPLAY_SERVICE);
            log("init ok");
        } catch (Throwable t) {
            initError = String.valueOf(t);
            log("init failed: " + initError);
        }
    }

    static String initError() {
        return initError;
    }

    /** v10: socket thread — launcher reports which screen edge holds its taskbar. */
    static void setTaskbarEdge(String edge) {
        setTaskbarEdge(edge, null);
    }

    /** v20.24: edge is the work-area state (bottom|top|left|right|none); dock, when given
     *  (TASKBAR none <dock>), remembers where the tucked-away taskbar lived so the reveal
     *  handle follows that corner/edge even while the taskbar is collapsed. */
    static void setTaskbarEdge(String edge, String dock) {
        final int v = parseEdge(edge);
        int d = (dock == null || dock.isEmpty()) ? -1 : parseEdge(dock);
        if (d == EDGE_NONE) d = -1;
        final int dockEdge = d;
        if (main == null) {
            if (dockEdge >= 0) taskbarDockEdge = dockEdge;
            else if (v != EDGE_NONE) taskbarDockEdge = v;
            return;
        }
        main.post(() -> setTaskbarEdgeLocked(v, dockEdge));
    }

    private static int parseEdge(String edge) {
        if ("top".equals(edge)) return EDGE_TOP;
        if ("left".equals(edge)) return EDGE_LEFT;
        if ("right".equals(edge)) return EDGE_RIGHT;
        if ("none".equals(edge)) return EDGE_NONE;
        return EDGE_BOTTOM;
    }

    /** Bottom navigation-bar inset of the active display (0 on a TV/monitor without one). */
    private static int navBottomInsetLocked() {
        try {
            WindowMetrics metrics = windowManager.getCurrentWindowMetrics();
            WindowInsets insets = metrics.getWindowInsets();
            return insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars()).bottom;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /**
     * Recompute the usable work rectangle after a resize/density/caption/edge change.
     * A bottom or top taskbar shrinks height; a left/right rail shrinks width. Fullscreen
     * windows deliberately ignore this rectangle and cover the whole physical display.
     */
    private static void computeWorkLocked(int navBottom) {
        int taskbarPx = Math.round(TASKBAR_DP * density);
        int usableH = Math.max(barPx * 2, realHeight - navBottom);
        workLeft = 0;
        workTop = 0;
        workRight = realWidth;
        workBottom = usableH;
        switch (taskbarEdge) {
            case EDGE_TOP:
                workTop = Math.min(taskbarPx, Math.max(0, usableH - barPx * 2));
                workBottom = usableH;
                break;
            case EDGE_LEFT:
                workLeft = Math.min(taskbarPx, Math.max(0, realWidth - 200));
                workRight = realWidth;
                break;
            case EDGE_RIGHT:
                workLeft = 0;
                workRight = Math.max(200, realWidth - taskbarPx);
                break;
            case EDGE_NONE:
                // v20.20: taskbar collapsed — no strip is eaten from the display; the app
                // area gets the full panel and the taskbar reveal handle floats above it.
                break;
            default:
                workBottom = Math.max(barPx * 2, usableH - taskbarPx);
                break;
        }
    }

    /**
     * Content rect of a maximised window: the work area minus the caption bar strip above it.
     * Since v20 the task bounds are the app's content rect; the custom title bar is drawn in
     * the barPx band immediately above it instead of covering the top barPx of the app.
     */
    private static Rect maxRect() {
        int top = contentMinTop();
        int bottom = contentMaxBottom();
        if (bottom - top < 64) {
            top = workTop;
            bottom = workBottom;
        }
        return new Rect(workLeft, top, workRight, bottom);
    }

    /** Lowest y a window's content may start at so its title bar stays inside the work area. */
    private static int contentMinTop() {
        int top = barAtBottom ? workTop : workTop + barPx;
        if (top > workBottom - 64) top = workTop;
        return top;
    }

    /** Highest y a window's content may end at so a bottom touch bar stays inside the work area. */
    private static int contentMaxBottom() {
        if (!barAtBottom) return workBottom;
        int bottom = workBottom - barPx;
        if (bottom < workTop + 64) bottom = workBottom;
        return bottom;
    }

    private static Rect contentWork() {
        return new Rect(workLeft, contentMinTop(), workRight, contentMaxBottom());
    }

    private static int baseBarPx() {
        return Math.max(28, Math.round(captionDp * density));
    }

    private static int effectiveBarPx() {
        int px = baseBarPx();
        if (barAtBottom) px = Math.max(px, Math.round(BOTTOM_BAR_MIN_DP * density));
        return px;
    }

    /** Dock edge changed from Settings or a taskbar drag: move maximized windows immediately. */
    private static void setTaskbarEdgeLocked(int v, int dockEdge) {
        boolean dockChanged = dockEdge >= 0 && dockEdge != taskbarDockEdge;
        if (v == taskbarEdge && !dockChanged) return;
        taskbarEdge = v;
        if (dockEdge >= 0) taskbarDockEdge = dockEdge;
        else if (v != EDGE_NONE) taskbarDockEdge = v;
        if (!enabled || display == null || windowManager == null) return;
        DisplayMetrics dm = new DisplayMetrics();
        display.getRealMetrics(dm);
        density = dm.density > 0 ? dm.density : 1f;
        computeWorkLocked(navBottomInsetLocked());
        long now = SystemClock.uptimeMillis();
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.valueAt(i);
            if (e.suppressed) continue;
            if (e.fullscreen) {
                layoutOverlays(e);
                continue;
            }
            Rect want = new Rect(e.bounds);
            boolean changed = fitIntoWorkArea(e, want);
            if (e.maximized) {
                want = maxRect();
                changed = true;
            }
            if (changed && !want.equals(e.bounds)) {
                e.ignorePollUntil = now + IGNORE_MS;
                applyAnimated(e, want);
            }
            applyStrip(e, want, false);
            layoutOverlays(e);
        }
        log("taskbar edge=" + taskbarEdge + " dock=" + taskbarDockEdge + " work="
                + workLeft + "," + workTop + "-" + workRight + "," + workBottom);
        updateTaskbarRevealLocked();
    }

    // ── v20.20: taskbar drawer reveal handle (EDGE_NONE) ────────────────────

    private static View taskbarReveal;
    private static WindowManager.LayoutParams taskbarRevealLp;

    private static void removeTaskbarReveal() {
        if (windowManager != null && taskbarReveal != null) {
            try {
                windowManager.removeViewImmediate(taskbarReveal);
            } catch (Throwable ignored) {
            }
        }
        taskbarReveal = null;
        taskbarRevealLp = null;
    }

    /**
     * When the taskbar is tucked away (TASKBAR none) its pull-out handle has to sit above
     * every app window — a launcher view would be covered by a full-area window. A shell
     * overlay (same TYPE_STATUS_BAR_PANEL family as the title bars) draws a semi-transparent
     * OAD-blue rounded handle with a painted chevron (strokes only — wmd has no usable font).
     * Tapping it queues "TASKBAR_EXPAND" for the launcher to bring the bar back.
     *
     * v20.24: position follows where the taskbar was docked: bottom -> bottom-left, top ->
     * top-left; left/right rail -> that edge (vertically centred). The chevron points into
     * the screen (right on a left-edge handle, left on a right-edge handle).
     */
    private static void updateTaskbarRevealLocked() {
        if (!enabled || paused || display == null || windowManager == null) {
            removeTaskbarReveal();
            return;
        }
        if (taskbarEdge != EDGE_NONE) {
            removeTaskbarReveal();
            return;
        }
        int w = Math.max(1, Math.round(22 * density));
        int h = Math.max(1, Math.round(64 * density));
        int margin = Math.max(1, Math.round(10 * density));
        int dock = taskbarDockEdge;
        boolean rightEdge = dock == EDGE_RIGHT;
        int x = rightEdge ? Math.max(0, realWidth - w) : 0;
        int y;
        if (dock == EDGE_TOP) y = margin;
        else if (dock == EDGE_BOTTOM) y = Math.max(0, realHeight - h - margin);
        else y = Math.max(0, (realHeight - h) / 2);
        try {
            if (taskbarReveal == null) {
                taskbarReveal = new TaskbarRevealView(displayContext);
                taskbarRevealLp = makeLp(w, h, x, y, "OADChromeTaskbarReveal");
                windowManager.addView(taskbarReveal, taskbarRevealLp);
            } else {
                if (taskbarRevealLp != null && (taskbarRevealLp.width != w
                        || taskbarRevealLp.height != h || taskbarRevealLp.x != x
                        || taskbarRevealLp.y != y)) {
                    taskbarRevealLp.width = w;
                    taskbarRevealLp.height = h;
                    taskbarRevealLp.x = x;
                    taskbarRevealLp.y = y;
                    windowManager.updateViewLayout(taskbarReveal, taskbarRevealLp);
                }
                taskbarReveal.invalidate();
            }
        } catch (Throwable t) {
            logThrottled("taskbar reveal: " + t);
            removeTaskbarReveal();
        }
    }

    private static final class TaskbarRevealView extends View {
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        boolean pressed;

        TaskbarRevealView(Context c) {
            super(c);
            setClickable(true);
            setWillNotDraw(false);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            boolean rightEdge = taskbarDockEdge == EDGE_RIGHT;
            float r = Math.min(w, Math.max(8f, density * 9f));
            Path p = new Path();
            float[] radii = rightEdge
                    ? new float[]{r, r, 0, 0, 0, 0, r, r}
                    : new float[]{0, 0, r, r, r, r, 0, 0};
            p.addRoundRect(0, 0, w, h, radii, Path.Direction.CW);
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(pressed ? 0xF02F6FED : 0xCC2F6FED);
            canvas.drawPath(p, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, density));
            paint.setColor(0x55FFFFFF);
            canvas.drawPath(p, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(Math.max(2f, density * 1.9f));
            paint.setColor(0xFFFFFFFF);
            float cx = w * (rightEdge ? 0.60f : 0.40f), cy = h / 2f, s = Math.max(4f, w * 0.22f);
            if (rightEdge) {
                canvas.drawLine(cx + s, cy - s, cx - s, cy, paint);
                canvas.drawLine(cx - s, cy, cx + s, cy + s, paint);
            } else {
                canvas.drawLine(cx - s, cy - s, cx + s, cy, paint);
                canvas.drawLine(cx + s, cy, cx - s, cy + s, paint);
            }
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int a = ev.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN) {
                if (!primaryPointer(ev)) return true;
                pressed = true;
                invalidate();
                return true;
            }
            if (a == MotionEvent.ACTION_UP) {
                boolean was = pressed;
                pressed = false;
                invalidate();
                if (was) {
                    enqueueEvent("TASKBAR_EXPAND");
                    log("taskbar reveal tapped -> TASKBAR_EXPAND");
                }
                return true;
            }
            if (a == MotionEvent.ACTION_CANCEL) {
                pressed = false;
                invalidate();
                return true;
            }
            return true;
        }
    }

    /** v20.6: choose the top (keyboard/mouse) or bottom (touch, larger buttons) title bar. */
    static void setBarBottom(boolean bottom) {
        if (main == null) {
            barAtBottom = bottom;
            writeBarBottomFile(bottom);
            return;
        }
        main.post(() -> setBarBottomLocked(bottom));
    }

    private static void writeBarBottomFile(boolean bottom) {
        try {
            java.io.File f = new java.io.File(BAR_BOTTOM_FILE);
            if (bottom) {
                java.io.FileOutputStream out = new java.io.FileOutputStream(f);
                try { out.write('1'); } finally { out.close(); }
            } else {
                if (f.exists()) f.delete();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void setBarBottomLocked(boolean bottom) {
        if (barAtBottom == bottom) return;
        barAtBottom = bottom;
        writeBarBottomFile(bottom);
        if (!enabled || display == null || windowManager == null) {
            log("bar position=" + (bottom ? "bottom" : "top") + " (no live display yet)");
            return;
        }
        DisplayMetrics dm = new DisplayMetrics();
        display.getRealMetrics(dm);
        density = dm.density > 0 ? dm.density : 1f;
        barPx = effectiveBarPx();
        computeWorkLocked(navBottomInsetLocked());
        long now = SystemClock.uptimeMillis();
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.valueAt(i);
            if (e.suppressed) continue;
            if (e.fullscreen) {
                layoutOverlays(e);
                continue;
            }
            Rect want = new Rect(e.bounds);
            boolean changed = fitIntoWorkArea(e, want);
            if (e.maximized) {
                want = maxRect();
                changed = true;
            }
            if (changed && !want.equals(e.bounds)) {
                e.ignorePollUntil = now + IGNORE_MS;
                applyAnimated(e, want);
            } else {
                applyStrip(e, e.bounds, false);
            }
            layoutOverlays(e);
            if (e.bar != null) e.bar.invalidate();
        }
        log("bar position=" + (bottom ? "bottom" : "top") + " barPx=" + barPx + " work="
                + workLeft + "," + workTop + "-" + workRight + "," + workBottom);
    }

    /** Socket thread: enable chrome on the desktop display. */
    static boolean enable(int display) {
        if (main == null || shellContext == null) return false;
        main.post(() -> enableLocked(display));
        return true;
    }

    /** Socket thread: tear chrome down and release every strip / overlay. */
    static void stop() {
        resumeAfterReplug = false;
        if (main == null) {
            synchronized (pendingEvents) {
                pendingEvents.clear();
            }
            return;
        }
        main.post(WindowChrome::stopLocked);
    }

    /**
     * v17 (P0-2): the external display was removed or replaced. Drop every old window,
     * token, entry and pending event immediately so nothing can be re-added against a
     * dead display. If chrome was live, remember to re-arm after the new display is ready.
     */
    static void displayInvalidated(int oldDisplayId) {
        if (main == null) return;
        main.post(() -> invalidatedLocked(oldDisplayId));
    }

    /** v17: DisplayMirror reached ready for this display; resume chrome if hotplug dropped it. */
    static void displayReady(int newDisplayId) {
        if (main == null) return;
        main.post(() -> resumeLocked(newDisplayId));
    }

    private static void resumeLocked(int id) {
        if (!resumeAfterReplug || enabled) return;
        log("display ready " + id + " — re-arming chrome after hotplug");
        if (!enableLocked(id)) resumeAfterReplug = true;
    }

    private static void invalidatedLocked(int oldDisplayId) {
        boolean wasEnabled = enabled && (oldDisplayId < 0 || displayId == oldDisplayId);
        int oldEntries = entries.size();
        int oldOrphans = orphanEntries.size();
        if (wasEnabled) resumeAfterReplug = true;
        main.removeCallbacks(POLL);
        main.removeCallbacks(TASK_KICK);
        TaskbarShield.hide();
        if (windowManager != null) {
            for (int i = 0; i < entries.size(); i++) {
                Entry e = entries.valueAt(i);
                removeViews(e);
            }
            for (Entry e : orphanEntries) removeViews(e);
            removeGuides();
            removeTaskbarReveal();
        }
        entries.clear();
        orphanEntries.clear();
        strippedIds.clear();
        closingUntil.clear();
        synchronized (pendingEvents) {
            pendingEvents.clear();
        }
        enabled = false;
        paused = false;
        display = null;
        displayContext = null;
        windowManager = null;
        displayId = -1;
        desktopWasOnTop = false;
        chromeOwnerTask = -1;
        reflowUntil = 0;
        interaction = null;
        if (wasEnabled || oldEntries > 0 || oldOrphans > 0) {
            log("invalidated display=" + oldDisplayId + " entries=" + oldEntries
                    + " orphans=" + oldOrphans + " resume=" + resumeAfterReplug);
        }
    }

    /** Socket thread: user moved the title-bar height slider in Settings. */
    static void setCaptionDp(int dp) {
        final int v = Math.max(28, Math.min(64, dp));
        if (main == null) {
            captionDp = v;
            return;
        }
        main.post(() -> setCaptionDpLocked(v));
    }

    private static void setCaptionDpLocked(int v) {
        if (Math.abs(captionDp - v) < 0.01f) return;
        captionDp = v;
        if (!enabled || display == null || windowManager == null) return;
        DisplayMetrics dm = new DisplayMetrics();
        display.getRealMetrics(dm);
        density = dm.density > 0 ? dm.density : 1f;
        barPx = effectiveBarPx();
        computeWorkLocked(navBottomInsetLocked());
        long now = SystemClock.uptimeMillis();
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.valueAt(i);
            if (e.suppressed) continue;
            if (e.fullscreen) {
                layoutOverlays(e);
                continue;
            }
            Rect want = new Rect(e.bounds);
            boolean changed = fitIntoWorkArea(e, want);
            if (e.maximized) {
                want = maxRect();
                changed = true;
            }
            if (changed && !want.equals(e.bounds)) {
                e.ignorePollUntil = now + IGNORE_MS;
                applyAnimated(e, want);
            }
            applyStrip(e, want, false);
            layoutOverlays(e);
        }
        log("caption dp=" + v + " barPx=" + barPx + " work=" + workLeft + "," + workTop
                + "-" + workRight + "," + workBottom);
    }

    /**
     * Socket thread: TV mode changed resolution / DPI / fit. Keep already-full
     * windows maximised across the config change, and in fit mode pull video
     * apps back to a maximised work-area window even if the app itself reset
     * to windowed after the resize.
     */
    static void armTvReflow(boolean fit) {
        if (main == null) return;
        reflowFit = fit;
        reflowUntil = SystemClock.uptimeMillis() + 3200;
        main.post(() -> {
            reflowUntil = SystemClock.uptimeMillis() + 3200;
            reflowPass();
            main.postDelayed(WindowChrome::reflowPass, 300);
            main.postDelayed(WindowChrome::reflowPass, 800);
            main.postDelayed(WindowChrome::reflowPass, 1500);
            main.postDelayed(WindowChrome::reflowPass, 2600);
        });
    }

    private static void reflowPass() {
        if (!enabled || display == null || windowManager == null || paused) return;
        try {
            pollOnce();
        } catch (Throwable t) {
            logThrottled("reflow: " + t);
        }
    }

    private static boolean isVideoPkg(String pkg) {
        if (pkg == null) return false;
        for (String p : VIDEO_PKGS) if (p.equals(pkg)) return true;
        return pkg.contains("aweme") || pkg.contains("phoenix") || pkg.contains("shortplay");
    }

    /** Socket thread: one queued event (e.g. "MIN 313") or null when empty. */
    static String nextEvent() {
        synchronized (pendingEvents) {
            return pendingEvents.pollFirst();
        }
    }

    private static void enqueueEvent(String ev) {
        synchronized (pendingEvents) {
            pendingEvents.addLast(ev);
            while (pendingEvents.size() > 32) pendingEvents.removeFirst();
        }
    }

    /** Keep CaptionService's ESC filter armed exactly while an OAD fullscreen window is active. */
    private static void publishFullscreenState() {
        boolean any = false;
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.valueAt(i);
            if (!e.suppressed && e.fullscreen) { any = true; break; }
        }
        if (any == fullscreenPublished) return;
        fullscreenPublished = any;
        enqueueEvent("FULL " + (any ? "1" : "0"));
        log("fullscreen state -> " + any);
    }

    // ── lifecycle (main thread) ──────────────────────────────────────────────

    private static boolean enableLocked(int wanted) {
        if (wanted < 0 || shellContext == null) return false;
        if (enabled && displayId == wanted) return true;
        stopLocked();
        Display d = displayManager.getDisplay(wanted);
        if (d == null) {
            log("no display " + wanted);
            return false;
        }
        display = d;
        displayId = wanted;
        displayContext = shellContext.createDisplayContext(d);
        windowManager = (WindowManager) displayContext.getSystemService(Context.WINDOW_SERVICE);
        if (windowManager == null) {
            log("no WindowManager for display " + wanted);
            display = null;
            displayId = -1;
            return false;
        }
        DisplayMetrics dm = new DisplayMetrics();
        d.getRealMetrics(dm);
        density = dm.density > 0 ? dm.density : 1f;
        realWidth = dm.widthPixels;
        realHeight = dm.heightPixels;
        // Display.getRealMetrics often reports 0 on a freshly created virtual display.
        if (realWidth <= 0 || realHeight <= 0) {
            Point p = new Point();
            d.getRealSize(p);
            realWidth = p.x;
            realHeight = p.y;
        }
        if (realWidth <= 0 || realHeight <= 0) {
            log("display " + wanted + " has no size");
            display = null;
            displayId = -1;
            return false;
        }
        barPx = effectiveBarPx();
        edgePx = Math.max(10, Math.round(EDGE_DP * density));
        topEdgePx = Math.max(8, Math.round(TOP_EDGE_DP * density));
        cornerPx = Math.max(edgePx, Math.round(CORNER_DP * density));
        computeWorkLocked(navBottomInsetLocked());
        retireOrphanEntriesLocked();

        // Only the external/built-in displays wear the system keyguard. An overlay/virtual
        // display (used by tests and scrcpy) does not, so do not suppress chrome there
        // just because the phone itself is locked.
        // Display.getType() is @hide; reflect it (TYPE_INTERNAL=1, TYPE_EXTERNAL=2).
        int type = -1;
        try {
            Object v = Display.class.getMethod("getType").invoke(d);
            if (v instanceof Integer) type = (Integer) v;
        } catch (Throwable ignored) {
        }
        // Default to guarding when the type cannot be read: hiding chrome on the lock
        // screen matters more than showing it on an unusual display.
        guardKeyguard = type < 0 || type == 1 || type == 2;
        overlayTestDisplay = type == 4;

        enabled = true;
        paused = false;
        resumeAfterReplug = false;
        interaction = null;
        desktopWasOnTop = false;
        chromeOwnerTask = -1;
        fullscreenPublished = false;
        entries.clear();
        strippedIds.clear();
        closingUntil.clear();
        synchronized (pendingEvents) {
            pendingEvents.clear();
        }
        log("enabled display=" + wanted + " size=" + realWidth + "x" + realHeight
                + " density=" + density + " bar=" + barPx + " taskbarEdge=" + taskbarEdge
                + " work=" + workLeft + "," + workTop + "-" + workRight + "," + workBottom
                + " keyguardGuard=" + guardKeyguard + " type=" + type);
        main.removeCallbacks(POLL);
        main.post(POLL);
        updateTaskbarRevealLocked();
        PhoneMirrorWindow.onDisplayReady(wanted);
        return true;
    }

    private static void stopLocked() {
        enabled = false;
        PhoneMirrorWindow.onDisplayLost(displayId);
        TaskbarShield.hide();
        main.removeCallbacks(POLL);
        main.removeCallbacks(TASK_KICK);
        interaction = null;
        removeGuides();
        removeTaskbarReveal();
        clearAllStrips();
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.valueAt(i);
            if (!removeViews(e)) orphanEntries.add(e);
        }
        entries.clear();
        strippedIds.clear();
        closingUntil.clear();
        display = null;
        displayContext = null;
        windowManager = null;
        displayId = -1;
        paused = false;
        desktopWasOnTop = false;
        chromeOwnerTask = -1;
        if (fullscreenPublished) {
            fullscreenPublished = false;
            enqueueEvent("FULL 0");
        }
    }

    /** Remove all chrome while the display is off or the phone is on its keyguard. */
    private static void pauseLocked() {
        if (!paused) log("pausing (display off or keyguard)");
        PhoneMirrorWindow.onChromePause(true);
        TaskbarShield.hide();
        paused = true;
        interaction = null;
        removeGuides();
        removeTaskbarReveal();
        clearAllStrips();
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.valueAt(i);
            if (!removeViews(e)) orphanEntries.add(e);
        }
        entries.clear();
        strippedIds.clear();
        closingUntil.clear();
        desktopWasOnTop = false;
        chromeOwnerTask = -1;
        if (fullscreenPublished) {
            fullscreenPublished = false;
            enqueueEvent("FULL 0");
        }
    }

    /** v16: retry overlays that WindowManager refused to detach earlier (never leak handles). */
    private static void retireOrphanEntriesLocked() {
        if (orphanEntries.isEmpty()) return;
        for (int i = orphanEntries.size() - 1; i >= 0; i--) {
            Entry e = orphanEntries.get(i);
            if (removeViews(e)) {
                orphanEntries.remove(i);
                log("chrome retired orphan task=" + e.taskId);
            }
        }
    }

    private static void clearAllStrips() {
        if (strippedIds.isEmpty() || displayId < 0 || display == null) return;
        int d = displayId;
        for (Integer id : new ArrayList<>(strippedIds)) {
            try {
                Wm.TaskRec t = Wm.taskById(d, id);
                if (t == null || t.token == null) continue;
                Object wct = Wm.newTransaction();
                Wm.setAppBounds(wct, t.token, new Rect(t.bounds));
                Wm.applyTransaction(wct);
            } catch (Throwable ignored) {
            }
        }
    }

    private static void clearStrip(Wm.TaskRec t) {
        if (t == null || t.token == null) return;
        try {
            Object wct = Wm.newTransaction();
            Wm.setAppBounds(wct, t.token, new Rect(t.bounds));
            Wm.applyTransaction(wct);
        } catch (Throwable ignored) {
        }
        strippedIds.remove(t.taskId);
    }

    // ── task polling (main thread) ───────────────────────────────────────────

    /**
     * Follow the external display's current logical size / density. TV resolution presets,
     * custom sizes, DPI changes and the video-fit overscan all change realWidth/Height or
     * density at runtime. Without this, a daemon that came up at another size keeps stale
     * workRight/workBottom and clamps every new freeform window to the old screen size
     * (observed: 抖音 cast clamped to 1600x831 while the TV was 2240x1260).
     */
    private static void refreshMetricsLocked() {
        if (display == null || windowManager == null) return;
        DisplayMetrics dm = new DisplayMetrics();
        display.getRealMetrics(dm);
        int w = dm.widthPixels, h = dm.heightPixels;
        float dens = dm.density > 0 ? dm.density : 1f;
        if (w <= 0 || h <= 0) return;
        if (w == realWidth && h == realHeight && Math.abs(dens - density) < 0.001f) return;
        int oldWorkLeft = workLeft, oldWorkTop = workTop;
        int oldWorkRight = workRight, oldWorkBottom = workBottom;
        HashSet<Integer> wasFull = new HashSet<>();
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.valueAt(i);
            if (e.suppressed || e.fullscreen) continue;
            if (e.maximized || (e.bounds.left <= oldWorkLeft + 2
                    && e.bounds.top <= oldWorkTop + barPx + 4
                    && e.bounds.right >= oldWorkRight - 2
                    && e.bounds.bottom >= oldWorkBottom - 2)) {
                wasFull.add(e.taskId);
            }
        }
        // v20.7 (TNT): relative scale for every free window across a resolution change.
        float sx = w / (float) Math.max(1, realWidth);
        float sy = h / (float) Math.max(1, realHeight);
        density = dens;
        realWidth = w;
        realHeight = h;
        barPx = effectiveBarPx();
        edgePx = Math.max(10, Math.round(EDGE_DP * density));
        topEdgePx = Math.max(8, Math.round(TOP_EDGE_DP * density));
        cornerPx = Math.max(edgePx, Math.round(CORNER_DP * density));
        computeWorkLocked(navBottomInsetLocked());
        log("resized display=" + displayId + " size=" + realWidth + "x" + realHeight
                + " density=" + density + " bar=" + barPx + " work=" + workLeft + "," + workTop
                + "-" + workRight + "," + workBottom);
        long now = SystemClock.uptimeMillis();
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.valueAt(i);
            if (e.suppressed) continue;
            if (e.fullscreen) {
                if (e.phoneFull) {
                    // v20.19: a system fullscreen root task is resized to the new display by
                    // WMS itself; its bounds are synced from TaskInfo on the next poll. Only
                    // the exit pill needs to move.
                    layoutOverlays(e);
                    continue;
                }
                // TVSIZE/TVFIT/TVDPI can shrink or grow the logical display while a task is
                // in true fullscreen. Keep the task exactly on the new display rect or the
                // old bounds get cropped on the right/bottom (observed after TVFIT on a
                // 2240x1260 display: logical size became 1960x1102 but the app stayed
                // 2240x1260, cutting off the right-side action rail and bottom nav).
                Rect full = new Rect(0, 0, realWidth, realHeight);
                if (e.token != null && !full.equals(e.bounds)) {
                    try {
                        Object wct = Wm.newTransaction();
                        Wm.setBounds(wct, e.token, full);
                        Wm.setAppBounds(wct, e.token, new Rect(full));
                        Wm.transition(wct);
                        e.bounds.set(full);
                        e.ignorePollUntil = now + IGNORE_MS;
                        log("fullscreen resize task=" + e.taskId + " -> "
                                + realWidth + "x" + realHeight);
                    } catch (Throwable t) {
                        logThrottled("fullscreen resize: " + t);
                    }
                }
                layoutOverlays(e);
                continue;
            }
            if (wasFull.contains(e.taskId)) e.maximized = true;
            Rect want = new Rect(e.bounds);
            boolean changed = false;
            if (e.maxRestore != null) {
                e.maxRestore.set(Math.round(e.maxRestore.left * sx), Math.round(e.maxRestore.top * sy),
                        Math.round(e.maxRestore.right * sx), Math.round(e.maxRestore.bottom * sy));
            }
            if (!e.maximized) {
                // v20.7 (TNT): a resolution change keeps a free window's relative place and
                // size: scale its rect into the new logical screen (2240x1260 -> 1920x1080
                // -> back restores the exact original rectangle) instead of leaving it at
                // the old pixel size, where it shrank or overflowed the work area.
                want.set(Math.round(e.bounds.left * sx), Math.round(e.bounds.top * sy),
                        Math.round(e.bounds.right * sx), Math.round(e.bounds.bottom * sy));
                changed = !want.equals(e.bounds);
            }
            changed = fitIntoWorkArea(e, want) || changed;
            if (e.maximized) {
                want = maxRect();
                changed = true;
            }
            if (changed && !want.equals(e.bounds)) {
                e.ignorePollUntil = now + IGNORE_MS;
                applyAnimated(e, want);
            } else {
                applyStrip(e, e.bounds, false);
            }
            layoutOverlays(e);
        }
        updateTaskbarRevealLocked();
    }

    private static final Runnable POLL = new Runnable() {
        @Override
        public void run() {
            if (!enabled) return;
            try {
                pollOnce();
            } catch (Throwable t) {
                logThrottled("poll: " + t);
            }
            if (enabled) main.postDelayed(this, POLL_MS);
        }
    };

    private static void pollOnce() {
        if (display == null || windowManager == null) return;
        retireOrphanEntriesLocked();
        long pollNow = SystemClock.uptimeMillis();
        if (interaction != null && pollNow - interaction.lastTouchAt > 12000L) {
            // A touch stream can end without ACTION_UP/CANCEL when MyOS moves or removes
            // the window under the finger. Never let that freeze reconciliation forever.
            log("dropping stale interaction task=" + (interaction.e != null ? interaction.e.taskId : -1));
            interaction = null;
            hideGuides();
        }
        if (interaction != null) return;

        if (display.getState() != Display.STATE_ON) {
            pauseLocked();
            return;
        }
        if (guardKeyguard) {
            try {
                KeyguardManager km = (KeyguardManager) shellContext.getSystemService(
                        Context.KEYGUARD_SERVICE);
                if (km != null && (km.isKeyguardLocked() || km.isDeviceLocked())) {
                    pauseLocked();
                    return;
                }
            } catch (Throwable ignored) {
            }
        }
        if (paused) {
            paused = false;
            log("resuming chrome");
            PhoneMirrorWindow.onChromePause(false);
        }
        refreshMetricsLocked();

        List<Wm.TaskRec> tasks;
        try {
            tasks = Wm.tasksOnDisplay(displayId);
        } catch (Throwable t) {
            logThrottled("tasksOnDisplay: " + t);
            return;
        }
        if (tasks == null) return;
        long now = SystemClock.uptimeMillis();
        Set<Integer> present = new HashSet<>();
        for (Wm.TaskRec t : tasks) present.add(t.taskId);
        // v20.19: track the 竖屏全屏 task across app-side activity switches and daemon restarts.
        if (phoneFullTaskId > 0 && !present.contains(phoneFullTaskId)) {
            log("phonefull task=" + phoneFullTaskId + " gone");
            phoneFullTaskId = -1;
        }
        if (phoneFullTaskId < 0) {
            for (Wm.TaskRec t : tasks) {
                if (!t.visible || t.windowingMode != 1 || t.activityType == 2) continue;
                if (isDesktopTask(t) || "com.zte.mifavor.launcher".equals(t.pkg)) continue;
                if (t.bounds.left > 0 || t.bounds.top > 0 || t.bounds.right < realWidth
                        || t.bounds.bottom < realHeight) continue;
                phoneFullTaskId = t.taskId;
                log("phonefull adopt task=" + t.taskId + " " + t.pkg + "/" + t.activity);
                break;
            }
        }

        // v20.7 (TNT): pinned windows stay above the other app windows. If the topmost
        // visible freeform task is not pinned, raise the first visible pinned one.
        if (!pinnedTasks.isEmpty()) {
            synchronized (pinnedTasks) {
                pinnedTasks.retainAll(present);
            }
            Wm.TaskRec topApp = null;
            Wm.TaskRec pinTop = null;
            for (Wm.TaskRec t : tasks) {
                if (!t.visible || t.windowingMode != 5) continue;
                if (isDesktopTask(t) || isMirrorInputTask(t) || isTaskbarMenuTask(t)) continue;
                if (topApp == null) topApp = t;
                if (pinTop == null && pinnedTasks.contains(t.taskId)) pinTop = t;
                if (topApp != null && pinTop != null) break;
            }
            if (pinTop != null && pinTop != topApp && pinTop.token != null
                    && now - lastPinRaiseAt > 500L) {
                lastPinRaiseAt = now;
                try {
                    Object wct = Wm.newTransaction();
                    Wm.reorder(wct, pinTop.token, true);
                    Wm.transition(wct);
                    log("pin raise task=" + pinTop.taskId);
                } catch (Throwable t) {
                    logThrottled("pin raise: " + t);
                }
            }
        }

        // v16/v19: the launcher task is an opaque, full-display window. When it is the first
        // visible root task (top-to-bottom order verified by LIST/dumpsys), any still-listed
        // background app is behind it: its caption bar must be down even if MyOS leaves the
        // app's TaskInfo visible for a transition or a stale drawer state. In general only the
        // frontmost task may own trusted-overlay chrome: overlays from a background freeform
        // task sit ABOVE the foreground app (including its system dialogs) and swallow taps.
        Wm.TaskRec frontTask = null;
        for (Wm.TaskRec t : tasks) {
            if (!t.visible) continue;
            frontTask = t;
            break;
        }
        boolean desktopOnTop = frontTask != null && isDesktopTask(frontTask);
        // v20: MyOS restores its stock SecondaryDisplayLauncher over the external display
        // when the phone's recents are cleared (and OAD's process/launcher task vanishes).
        // Pull the OAD desktop back automatically instead of leaving a black/ZTE screen.
        if (frontTask != null && "com.zte.mifavor.launcher".equals(frontTask.pkg)
                && now - lastOadRestoreAt > 1800L) {
            lastOadRestoreAt = now;
            log("auto-restoring OAD desktop over ZTE launcher display=" + displayId);
            final int d = displayId;
            new Thread(() -> {
                try {
                    WmDaemon.sh("am start --user 0 --display " + d + " -n "
                            + LAUNCHER_PKG + "/.LauncherActivity");
                } catch (Throwable ignored) {
                }
            }, "oad-restore").start();
        }
        int desiredOwner = (frontTask != null && !desktopOnTop) ? frontTask.taskId : -1;
        if (desktopOnTop != desktopWasOnTop) {
            desktopWasOnTop = desktopOnTop;
            if (desktopOnTop) log("chrome suppressed: desktop on top");
            else log("chrome active: desktop behind");
        }
        if (desiredOwner != chromeOwnerTask) {
            log("chrome owner " + chromeOwnerTask + " -> " + desiredOwner
                    + (desktopOnTop ? " (desktop on top)" : ""));
            chromeOwnerTask = desiredOwner;
        }

        // v20.2: chrome belongs on every visible freeform window whose title bar is not
        // covered by a higher window. v19 kept only the single frontmost task's overlays
        // (to stop stale overlays swallowing taps over the desktop); applied to tiled /
        // side-by-side layouts that stripped the title bar from every non-front window
        // and left a dead 44px gap above it. Compute per-task visibility from the
        // top-to-bottom task order instead: a window's title strip is allowed when no
        // higher visible task's occupied rectangle (content + its caption strip) touches
        // it. The desktop / ZTE launcher occlude everything below them; a fullscreen task
        // occludes all others (only its exit pill is shown).
        HashSet<Integer> chromeAllowed = new HashSet<>();
        higherByTask.clear();
        int topAppTaskId = -1;
        boolean taskbarMenuUp = false;
        {
            java.util.ArrayList<Rect> higher = new java.util.ArrayList<>();
            for (Wm.TaskRec t : tasks) {
                if (!t.visible) continue;
                if (isMirrorInputTask(t)) continue;
                if (isTaskbarMenuTask(t)) {
                    // v20.7: the taskbar tile menu opens as a freeform window of its own
                    // over the lower part of the window it belongs to. Count it as an
                    // occluder so that window's chrome (its bottom caption strip above
                    // all) is detached while the menu is up; the overlay used to sit over
                    // the menu's last rows and swallow the taps meant for them.
                    taskbarMenuUp = true;
                    higher.add(new Rect(t.bounds));
                    continue;
                }
                boolean launcher = isDesktopTask(t) || "com.zte.mifavor.launcher".equals(t.pkg);
                if (launcher) {
                    Rect hr = new Rect(t.bounds);
                    if (barAtBottom) hr.bottom += barPx;
                    else if (t.bounds.top > 0) hr.top -= barPx;
                    higher.add(hr);
                    continue;
                }
                if (t.windowingMode != 5) {
                    // v20.19: the 竖屏全屏 system-fullscreen root task occludes everything
                    // below it (like a full-bounds freeform window) and owns only its exit pill.
                    if (t.taskId == phoneFullTaskId) {
                        higherByTask.put(t.taskId, new java.util.ArrayList<>(higher));
                        if (topAppTaskId < 0) topAppTaskId = t.taskId;
                        higher.add(new Rect(t.bounds));
                        chromeAllowed.add(t.taskId);
                    }
                    continue;
                }
                // Snapshot what is above THIS task before adding its own footprint.
                higherByTask.put(t.taskId, new java.util.ArrayList<>(higher));
                if (topAppTaskId < 0) topAppTaskId = t.taskId;
                // v20.27: in bottom-bar mode the title bar sits BELOW the content, so the
                // occlusion test has to look at that rectangle (and the task's footprint
                // must include it) rather than the old top-strip geometry.
                Rect bar = barAtBottom
                        ? new Rect(t.bounds.left, t.bounds.bottom, t.bounds.right, t.bounds.bottom + barPx)
                        : new Rect(t.bounds.left, t.bounds.top - barPx, t.bounds.right, t.bounds.top);
                boolean blocked = false;
                if (bar.height() > 0) {
                    for (Rect hr : higher) {
                        if (Rect.intersects(hr, bar)) { blocked = true; break; }
                    }
                }
                if (!blocked) chromeAllowed.add(t.taskId);
                Rect occ = new Rect(t.bounds);
                if (barAtBottom) occ.bottom += barPx;
                else if (t.bounds.top > 0) occ.top -= barPx;
                higher.add(occ);
            }
        }
        if (desktopOnTop || taskbarMenuUp) chromeAllowed.clear();

        // v11: reconcile by the UNION of entries and strippedIds, not strippedIds alone.
        // ensureViews() adds overlay windows before applyStrip() records an id; if the
        // strip fails (stale token right after a close/hide race) or a task vanishes
        // before the next poll, the old sweep never saw the entry and its title bar
        // lingered over the desktop. entries is the authoritative owner of every view.
        HashSet<Integer> tracked = new HashSet<>(strippedIds);
        for (int i = 0; i < entries.size(); i++) tracked.add(entries.keyAt(i));
        for (Integer id : tracked) {
            if (present.contains(id)) continue;
            Entry e = entries.get(id);
            if (e != null) {
                // v16: keep the entry while any overlay removal fails; dropping it here
                // after swallowing the exception was the one-way leak to a ghost bar.
                if (!removeViews(e)) {
                    logThrottled("sweep retry task=" + id);
                    continue;
                }
                entries.remove(id);
                log("chrome swept vanished task=" + id);
            }
            strippedIds.remove(id);
            closingUntil.remove(id);
        }
        // Expire failed-close guards; while guarded, never re-add overlays for the dying task.
        if (!closingUntil.isEmpty()) {
            for (java.util.Iterator<java.util.Map.Entry<Integer, Long>> it =
                    closingUntil.entrySet().iterator(); it.hasNext(); ) {
                java.util.Map.Entry<Integer, Long> ce = it.next();
                if (now > ce.getValue()) it.remove();
            }
        }

        // v20.2: an entry stays visible only while its title strip is unoccluded; every
        // other task (desktop on top, covered by a higher overlapping window, or covered
        // by a fullscreen task) gets its overlay views detached while its Entry state and
        // bounds stay tracked so it comes back intact the moment it is uncovered/tiled.
        {
            int hidden = 0, pending = 0;
            for (int i = 0; i < entries.size(); i++) {
                Entry e = entries.valueAt(i);
                if (chromeAllowed.contains(e.taskId)) continue;
                boolean hadViews = e.bar != null || e.leftEdge != null || e.rightEdge != null
                        || e.bottomEdge != null || e.fullExit != null;
                if (!hadViews) {
                    e.suppressed = true;
                    continue;
                }
                if (!removeViews(e)) {
                    pending++;
                    logThrottled("behind cleanup retry task=" + e.taskId);
                    continue;
                }
                e.suppressed = true;
                hidden++;
            }
            if (hidden > 0 || pending > 0) {
                log("chrome suppressed n=" + hidden + " pending=" + pending
                        + " kept=" + entries.size() + " allowed=" + chromeAllowed);
            }
        }

        for (Wm.TaskRec t : tasks) {
            if (closingUntil.containsKey(t.taskId)) {
                Entry oldClose = entries.get(t.taskId);
                if (oldClose != null) {
                    if (removeViews(oldClose)) entries.remove(t.taskId);
                    else logThrottled("close cleanup retry task=" + t.taskId);
                }
                continue;
            }
            if (isMirrorInputTask(t)) {
                // The transparent touch-capture activity must cover the whole external
                // display; otherwise MyOS gives it a small default freeform window and
                // touches outside that rectangle never reach the mirrored phone. It is
                // not a user window: no caption strip, clamp or exit pill.
                Entry oldMirror = entries.get(t.taskId);
                if (oldMirror != null) {
                    if (removeViews(oldMirror)) entries.remove(t.taskId);
                }
                enforceMirrorInputFull(t);
                continue;
            }
            if (isTaskbarMenuTask(t)) {
                Entry oldMenu = entries.get(t.taskId);
                if (oldMenu != null && removeViews(oldMenu)) entries.remove(t.taskId);
                continue;
            }
            if (isDesktopTask(t)) {
                Entry oldDesktop = entries.get(t.taskId);
                if (oldDesktop != null && removeViews(oldDesktop)) entries.remove(t.taskId);
                continue;
            }
            if (desktopOnTop) {             // covered by the desktop: no app chrome at all
                autoExitFullscreenIfNeeded(t, now);
                continue;
            }
            if (t.taskId != topAppTaskId) autoExitFullscreenIfNeeded(t, now);
            // v20.19: the 竖屏全屏 task stays tracked while it is a system fullscreen root
            // task (windowingMode 1); all other chrome still belongs to freeform (5) only.
            boolean phoneFullTask = t.taskId == phoneFullTaskId;
            boolean eligible = (t.visible || overlayTestDisplay)
                    && (t.windowingMode == 5 || phoneFullTask);
            if (!eligible) {
                Entry old = entries.get(t.taskId);
                if (old != null) {
                    if (removeViews(old)) entries.remove(t.taskId);
                    else logThrottled("ineligible cleanup retry task=" + t.taskId);
                }
                // A task that is merely minimised (hidden) keeps its strip while hidden; a
                // task that changed to fullscreen/non-freeform should be restored cleanly.
                if (t.visible && t.windowingMode != 5 && strippedIds.contains(t.taskId)) {
                    clearStrip(t);
                }
                continue;
            }
            Entry e = entries.get(t.taskId);
            if (e == null) {
                e = newEntry(t, now);
                entries.put(t.taskId, e);
            } else {
                e.suppressed = false;
            }
            if (e.fullscreen) {
                if (e.phoneFull && t.windowingMode == 5 && t.token != null
                        && now >= e.phoneFullReapplyAt && e.phoneFullReapplies < 400) {
                    // v20.19: one of the app's own activity switches (抖音 全屏观看 →
                    // LandscapeFeedActivity) dropped the root task back to freeform.
                    // Re-assert the system fullscreen task so isInMultiWindowMode() stays
                    // false and the 「全屏观看」 entry is still there when the user comes
                    // back to the feed. Bounded + throttled in case a launch keeps
                    // converting back.
                    e.phoneFullReapplyAt = now + 700L;
                    e.phoneFullReapplies++;
                    try {
                        Object wct = Wm.newTransaction();
                        Wm.setWindowingMode(wct, t.token, 1);
                        Rect full = new Rect(0, 0, realWidth, realHeight);
                        Wm.setBounds(wct, t.token, full);
                        Wm.setAppBounds(wct, t.token, new Rect(full));
                        Wm.transition(wct);
                        e.token = t.token;
                        e.bounds.set(full);
                        log("phonefull re-assert task=" + t.taskId
                                + " after app-side drop to freeform (" + e.phoneFullReapplies + ")");
                    } catch (Throwable tt) {
                        logThrottled("phonefull re-assert: " + tt);
                    }
                }
                // Full screen: the task owns the whole display and has no caption strip.
                // Keep tracking its bounds/token, but never let the freeform clamp or the
                // strip machinery pull it back above the taskbar.
                if (now >= e.ignorePollUntil) {
                    if (!e.bounds.equals(t.bounds)) e.bounds.set(t.bounds);
                    e.token = t.token;
                }
                if (!chromeAllowed.contains(t.taskId)) {
                    if (e.fullExit != null && removeViews(e)) e.suppressed = true;
                    continue;
                }
                if (!ensureExitChip(e)) continue;
                layoutOverlays(e);
                continue;
            } else if (now >= e.ignorePollUntil) {
                boolean coversFull = t.bounds.left <= 0 && t.bounds.top <= 0
                        && t.bounds.right >= realWidth && t.bounds.bottom >= realHeight
                        && t.appBounds.top <= t.bounds.top;
                if (coversFull && !e.fullscreen) {
                    e.fullRestore = new Rect(e.bounds);
                    e.fullRestoreMaximized = e.maximized;
                    if (removeViews(e)) e.fullscreen = true;
                }
                if (!e.bounds.equals(t.bounds)) {
                    e.bounds.set(t.bounds);
                    layoutOverlays(e);
                }
                e.token = t.token;
            } else {
                continue;
            }
            // v20.2: geom/token are tracked for every visible freeform task, but overlay
            // views only exist while this window's title strip is unoccluded.
            if (!chromeAllowed.contains(t.taskId)) {
                if (e.bar != null || e.leftEdge != null || e.rightEdge != null
                        || e.bottomEdge != null || e.fullExit != null) {
                    if (removeViews(e)) e.suppressed = true;
                } else {
                    e.suppressed = true;
                }
                continue;
            }
            if (!ensureViews(e)) continue;
            // Reserve the caption strip, and repair it after moves / external resizes.
            if (!hasStrip(t, e.bounds)) {
                applyStrip(e, e.bounds, false);
            }
            layoutOverlays(e);
        }
        // v20.27: window stacking changes which edges are covered even when no task's own
        // bounds changed; re-run the (idempotent, only-updates-on-change) overlay layout for
        // every tracked window so parked/restored strips follow the new z-order.
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.valueAt(i);
            if (e.suppressed) continue;
            if (e.fullscreen ? e.fullExit != null : e.bar != null) layoutOverlays(e);
        }
        applyReflowLocked(now);
        updateTaskbarShieldLocked(tasks, frontTask, desktopOnTop);
        publishFullscreenState();
    }

    /** v20: shell-uid touch catcher over the taskbar strip while a freeform app is in front. */
    private static void updateTaskbarShieldLocked(List<Wm.TaskRec> tasks, Wm.TaskRec frontTask,
                                                  boolean desktopOnTop) {
        boolean anyFull = false;
        int fullTaskId = -1;
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.valueAt(i);
            if (!e.suppressed && e.fullscreen) { anyFull = true; fullTaskId = e.taskId; break; }
        }
        boolean active = !desktopOnTop && frontTask != null && !isDesktopTask(frontTask)
                && !isTaskbarMenuTask(frontTask)
                && !"com.zte.mifavor.launcher".equals(frontTask.pkg)
                && taskbarEdge != EDGE_NONE
                && frontTask.windowingMode == 5 && !anyFull;
        if (!enabled || paused) active = false;
        int tb = Math.round(TASKBAR_DP * density);
        int x = 0, y = 0, w = 0, h = 0;
        if (active) {
            switch (taskbarEdge) {
                case EDGE_TOP:
                    x = 0; y = 0; w = realWidth; h = tb; break;
                case EDGE_LEFT:
                    x = 0; y = 0; w = tb; h = realHeight; break;
                case EDGE_RIGHT:
                    x = realWidth - tb; y = 0; w = tb; h = realHeight; break;
                default:
                    x = 0; y = realHeight - tb; w = realWidth; h = tb; break;
            }
        }
        TaskbarShield.update(displayContext, windowManager, displayId, x, y, w, h, active);
        // Keep the smart video crop worker in sync with whether any task is fullscreen.
        DisplayMirror.onFullscreenChanged(anyFull, fullTaskId);
    }

    /**
     * v19.2: a fullscreen task in the background would still cover the whole display
     * behind the foreground window (hiding the desktop/taskbar and all lower windows).
     * Restore it to an ordinary freeform window. Handles tasks with no Entry yet, e.g.
     * a fullscreen app that was already open across a wmd restart while another app
     * owns the foreground chrome.
     */
    private static void autoExitFullscreenIfNeeded(Wm.TaskRec t, long now) {
        if (!t.visible) return;
        Entry e = entries.get(t.taskId);
        if (e == null) {
            if (t.windowingMode != 5) return;
            boolean covers = t.bounds.left <= 0 && t.bounds.top <= 0
                    && t.bounds.right >= realWidth && t.bounds.bottom >= realHeight;
            if (!covers) return;
            e = newEntry(t, now);
            entries.put(t.taskId, e);
        }
        if (!e.fullscreen) return;
        // v20.19: a 竖屏全屏 root task (windowingMode 1) is a real fullscreen task too;
        // restore it to an ordinary freeform window when it loses the foreground.
        if (t.windowingMode != 5 && !e.phoneFull) return;
        exitFullscreen(e);
        boolean removed = removeViews(e);
        e.suppressed = true;
        log("chrome auto-exit fullscreen task=" + t.taskId + " removed=" + removed);
    }

    /** While a TV reflow is armed keep full-area/video windows filling the new work area. */
    private static void applyReflowLocked(long now) {
        if (now > reflowUntil || interaction != null) return;
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.valueAt(i);
            if (e.suppressed || e.fullscreen) continue;
            boolean wantMax = e.maximized || (reflowFit && isVideoPkg(e.pkg));
            if (!wantMax) continue;
            e.maximized = true;
            Rect want = maxRect();
            if (!want.equals(e.bounds)) {
                e.ignorePollUntil = now + IGNORE_MS;
                applyAnimated(e, want);
            }
            applyStrip(e, want, false);
            layoutOverlays(e);
        }
    }

    private static boolean isMirrorInputTask(Wm.TaskRec t) {
        return LAUNCHER_PKG.equals(t.pkg)
                && "com.ccrstech.openandroiddex.launcher.MirrorInputActivity".equals(t.activity);
    }

    private static void enforceMirrorInputFull(Wm.TaskRec t) {
        boolean full = t.bounds.left <= 0 && t.bounds.top <= 0
                && t.bounds.right >= realWidth && t.bounds.bottom >= realHeight
                && t.appBounds.top <= 0 && t.appBounds.left <= 0;
        if (full && t.taskId == mirrorTaskId
                && mirrorTaskW == realWidth && mirrorTaskH == realHeight) return;
        if (t.token == null || realWidth <= 0 || realHeight <= 0) return;
        try {
            Rect fullRect = new Rect(0, 0, realWidth, realHeight);
            Object wct = Wm.newTransaction();
            Wm.setBounds(wct, t.token, fullRect);
            Wm.setAppBounds(wct, t.token, new Rect(fullRect));
            Wm.transition(wct);
            mirrorTaskId = t.taskId;
            mirrorTaskW = realWidth;
            mirrorTaskH = realHeight;
            log("mirror input full task=" + t.taskId + " " + realWidth + "x" + realHeight
                    + (full ? "" : " was=" + t.bounds.toShortString()));
        } catch (Throwable e) {
            log("mirror input full failed: " + e);
        }
    }

    private static boolean isTaskbarMenuTask(Wm.TaskRec t) {
        return LAUNCHER_PKG.equals(t.pkg) && TASKBAR_MENU_ACTIVITY.equals(t.activity);
    }

    private static boolean isDesktopTask(Wm.TaskRec t) {
        // Both tasks belong to the OAD process itself: the desktop shell and the transparent
        // touch-capture activity used by mirror mode. Neither is a user app window; the chrome
        // must not strip them, clamp them or add a fullscreen-exit pill over the mirror.
        return LAUNCHER_PKG.equals(t.pkg) && (LAUNCHER_ACTIVITY.equals(t.activity)
                || "com.ccrstech.openandroiddex.launcher.MirrorInputActivity".equals(t.activity));
    }

    private static final class Entry {
        int taskId;
        Object token;
        WindowManager wm;               // WindowManager the overlay views were added through
        String pkg = "";
        String activity = "";
        final Rect bounds = new Rect();
        Rect maxRestore;
        boolean maximized;
        boolean fullscreen;
        boolean phoneFull;                 // v20.19: fullscreen = system fullscreen root task (竖屏全屏)
        long phoneFullReapplyAt;           // v20.19: throttle for re-asserting the fullscreen root task
        int phoneFullReapplies;            // v20.19: how many times we re-asserted after app-side drops
        boolean suppressed;                // chrome views detached while desktop is on top; state kept
        Rect fullRestore;                 // bounds to return to after full screen
        boolean fullRestoreMaximized;     // whether it was maximized before full screen
        int minW, minH;
        long ignorePollUntil;
        long lastTapAt;
        int lastTapTask = -1;

        TitleBarView bar;
        EdgeView leftEdge, rightEdge, bottomEdge, topEdge;
        WindowManager.LayoutParams barLp, leftLp, rightLp, bottomLp, topLp;
        FullscreenExitView fullExit;
        WindowManager.LayoutParams fullExitLp;
        int lpBarX, lpBarY, lpBarW, lpBarH;
        int lpLeftX, lpLeftY, lpLeftW, lpLeftH;
        int lpRightX, lpRightY, lpRightW, lpRightH;
        int lpBottomX, lpBottomY, lpBottomW, lpBottomH;
    }

    private static Entry newEntry(Wm.TaskRec t, long now) {
        Entry e = new Entry();
        e.taskId = t.taskId;
        e.token = t.token;
        e.pkg = t.pkg;
        e.activity = t.activity;
        e.bounds.set(t.bounds);
        // v20: earlier OAD versions kept the task bounds INCLUDING the caption strip and
        // only inset appBounds. Apps drew from the task's top, so the title bar covered
        // their top barPx (Douyin's tab row was visibly clipped). Migrate a surviving old
        // window by moving its content bounds down to the old appBounds top: the bar stays
        // where it was and the task now ends below it.
        boolean legacyStrip = t.appBounds.top > t.bounds.top + 2
                && t.appBounds.top <= t.bounds.top + barPx + 4
                && t.appBounds.bottom == t.bounds.bottom;
        if (legacyStrip) e.bounds.top = t.appBounds.top;
        boolean migrated = legacyStrip;
        e.minW = t.minWidth > 0 ? t.minWidth
                : Math.round((t.defaultMinDp > 0 ? t.defaultMinDp : 200) * density);
        e.minH = t.minHeight > 0 ? t.minHeight
                : Math.round((t.defaultMinDp > 0 ? t.defaultMinDp : 140) * density);
        int workW = Math.max(1, workRight - workLeft);
        int workH = Math.max(1, workBottom - workTop);
        e.minW = Math.min(e.minW, Math.max(64, workW));
        e.minH = Math.min(e.minH, Math.max(barPx + 64, workH));

        // A window already covering the whole display with no caption strip is one
        // of our fullscreen windows surviving a daemon restart: restore the exit pill
        // rather than clamping it back above the taskbar.
        boolean alreadyFull = e.bounds.left == 0 && e.bounds.top == 0
                && e.bounds.right >= realWidth && e.bounds.bottom >= realHeight
                && t.appBounds.top <= e.bounds.top;
        if (alreadyFull) {
            e.fullscreen = true;
            e.phoneFull = t.windowingMode != 5;       // v20.19: system fullscreen root task
            if (e.phoneFull) phoneFullTaskId = t.taskId;
            e.fullRestore = defaultRestore(e);
            e.fullRestoreMaximized = false;
            ensureExitChip(e);
            layoutOverlays(e);
            log("attached fullscreen task=" + t.taskId + " " + t.pkg + "/" + t.activity
                    + " bounds=" + e.bounds.toShortString()
                    + (e.phoneFull ? " phoneFull" : ""));
            return e;
        }

        boolean wasFullWork = e.bounds.equals(maxRect())
                || (e.bounds.left == workLeft && e.bounds.top == workTop
                    && e.bounds.right == workRight && e.bounds.bottom == workBottom);
        if (wasFullWork) {
            migrated = true;
            e.maximized = true;
            e.bounds.set(maxRect());
        }
        boolean changed = fitIntoWorkArea(e, e.bounds);
        // A window restored at the content-maximised rect after a daemon restart is still a
        // maximised window: keep its restore button / drag-to-restore working.
        if (e.bounds.equals(maxRect())) {
            e.maximized = true;
            e.maxRestore = defaultRestore(e);
        }
        ensureViews(e);
        if (changed || migrated) {
            applyAnimated(e, e.bounds);
            e.ignorePollUntil = now + IGNORE_MS;
        } else {
            applyStrip(e, e.bounds, false);
        }
        layoutOverlays(e);
        log("attached task=" + t.taskId + " " + t.pkg + "/" + t.activity
                + " bounds=" + e.bounds.toShortString() + (changed ? " (clamped)" : ""));
        return e;
    }

    /** Clamp an existing/new window's content rect inside the usable area (title bar stays visible). */
    private static boolean fitIntoWorkArea(Entry e, Rect r) {
        Rect original = new Rect(r);
        Rect area = contentWork();
        int ww = Math.max(1, area.width());
        int wh = Math.max(1, area.height());
        int minW = Math.min(e.minW, ww);
        int minH = Math.min(e.minH, wh);
        if (r.width() > ww) r.right = r.left + ww;
        if (r.height() > wh) r.bottom = r.top + wh;
        if (r.left < area.left) r.offsetTo(area.left, r.top);
        if (r.top < area.top) r.offsetTo(r.left, area.top);
        if (r.right > area.right) r.offsetTo(area.right - r.width(), r.top);
        if (r.bottom > area.bottom) r.offsetTo(r.left, area.bottom - r.height());
        if (r.width() < minW) {
            r.right = r.left + minW;
            if (r.right > area.right) {
                r.right = area.right;
                r.left = Math.max(area.left, area.right - minW);
            }
        }
        if (r.height() < minH) {
            r.bottom = r.top + minH;
            if (r.bottom > area.bottom) {
                r.bottom = area.bottom;
                r.top = Math.max(area.top, area.bottom - minH);
            }
        }
        return !r.equals(original);
    }

    // ── strip / geometry ─────────────────────────────────────────────────────

    /** v20: app bounds now equal the content rect; no caption inset is applied anymore. */
    private static boolean hasStrip(Wm.TaskRec t, Rect b) {
        return t.appBounds.left == b.left && t.appBounds.top == b.top
                && t.appBounds.right == b.right && t.appBounds.bottom == b.bottom;
    }

    private static Rect stripApp(Rect b) {
        return new Rect(b);
    }

    /** Reserve (or re-reserve) the caption strip for an entry. */
    private static void applyStrip(Entry e, Rect b, boolean transition) {
        if (e.token == null) return;
        try {
            Object wct = Wm.newTransaction();
            Wm.setAppBounds(wct, e.token, stripApp(b));
            if (transition) Wm.transition(wct);
            else Wm.applyTransaction(wct);
            strippedIds.add(e.taskId);
        } catch (Throwable t) {
            logThrottled("strip " + e.taskId + ": " + t);
        }
    }

    /** Per-frame move/resize: bounds + strip in one transaction. */
    private static void applyLive(Entry e, Rect r) {
        if (e.token == null) return;
        try {
            Object wct = Wm.newTransaction();
            Wm.setBounds(wct, e.token, r);
            Wm.setAppBounds(wct, e.token, stripApp(r));
            Wm.applyTransaction(wct);
            strippedIds.add(e.taskId);
            e.bounds.set(r);
            layoutOverlays(e);
        } catch (Throwable t) {
            logThrottled("live " + e.taskId + ": " + t);
        }
    }

    /** One-shot resize/move with a transition (maximize / restore / initial clamp). */
    private static void applyAnimated(Entry e, Rect r) {
        if (e.token == null) return;
        try {
            Object wct = Wm.newTransaction();
            Wm.setBounds(wct, e.token, r);
            Wm.setAppBounds(wct, e.token, stripApp(r));
            Wm.transition(wct);
            strippedIds.add(e.taskId);
            e.bounds.set(r);
            layoutOverlays(e);
        } catch (Throwable t) {
            logThrottled("animated " + e.taskId + ": " + t);
        }
    }

    /** End of a drag/resize: transition re-crops the surface on the final geometry. */
    private static void finishGeometry(Entry e) {
        e.ignorePollUntil = SystemClock.uptimeMillis() + IGNORE_MS;
        if (e.token == null) return;
        try {
            Object wct = Wm.newTransaction();
            Wm.setBounds(wct, e.token, e.bounds);
            Wm.setAppBounds(wct, e.token, stripApp(e.bounds));
            Wm.transition(wct);
            strippedIds.add(e.taskId);
        } catch (Throwable t) {
            logThrottled("finish " + e.taskId + ": " + t);
        }
    }

    private static void toggleMaximize(Entry e) {
        if (e.token == null) return;
        Rect r = new Rect(e.bounds);
        if (e.maximized) {
            Rect target = e.maxRestore != null ? new Rect(e.maxRestore) : defaultRestore(e);
            fitIntoWorkArea(e, target);
            e.maximized = false;
            e.maxRestore = null;
            applyAnimated(e, target);
        } else {
            e.maxRestore = new Rect(e.bounds);
            Rect target = maxRect();
            e.maximized = true;
            applyAnimated(e, target);
        }
        e.ignorePollUntil = SystemClock.uptimeMillis() + IGNORE_MS;
        if (e.bar != null) e.bar.invalidate();
    }

    /** v20.5.3: toggle maximize/restore from the taskbar right-click menu (standalone Z50U). */
    static void toggleMaximizeTask(int taskId) {
        if (main == null) return;
        main.post(() -> {
            Entry e = entries.get(taskId);
            if (e != null) toggleMaximize(e);
            else log("togglemax: no entry task=" + taskId);
        });
    }

    /** v20.7 (TNT): pin/unpin a window on top (taskbar menu). */
    static void setPinnedTask(int taskId, boolean on) {
        if (main == null) return;
        main.post(() -> {
            synchronized (pinnedTasks) {
                if (on) pinnedTasks.add(taskId);
                else pinnedTasks.remove(taskId);
            }
            lastPinRaiseAt = 0;
            log("pin task=" + taskId + " on=" + on + " pinned=" + pinnedTasks);
        });
    }

    /** v20.7: pinned task ids for the launcher's menu state ("OK [id id ...]"). */
    static String pinnedList() {
        StringBuilder b = new StringBuilder("OK");
        synchronized (pinnedTasks) {
            for (Integer id : pinnedTasks) b.append(' ').append(id);
        }
        return b.toString();
    }

    /** v20.7 (TNT): close every other app window on the display, keeping keepTaskId. */
    static String closeOtherTasks(int displayId, int keepTaskId) {
        int closed = 0;
        try {
            List<Wm.TaskRec> ts = Wm.tasksOnDisplay(displayId);
            if (ts != null) {
                for (Wm.TaskRec t : ts) {
                    if (t.taskId == keepTaskId || t.windowingMode != 5) continue;
                    if (LAUNCHER_PKG.equals(t.pkg)) continue;
                    try {
                        WmDaemon.closeAppTask(t.taskId);
                        closed++;
                    } catch (Throwable ignored) {
                    }
                }
            }
        } catch (Throwable t) {
            return "ERR " + t;
        }
        log("closeothers keep=" + keepTaskId + " closed=" + closed);
        return "OK " + closed;
    }

    /** v20.6 (TNT-inspired): window display strategies chosen from a taskbar tile's menu. */
    static final int WINDOW_RESET = 0;       // default centred 68x72% window
    static final int WINDOW_PHONE = 1;       // 9:19.5 tall phone-shaped window (86% height)
    static final int WINDOW_SCALED = 2;      // same phone aspect, enlarged to full work height
    static final int WINDOW_LANDSCAPE = 3;   // maximised landscape desktop window
    static final int WINDOW_FULL = 4;        // true fullscreen
    static final int WINDOW_WIDE = 5;        // v20.12: 19.5:9 landscape "wide" window (forced-landscape shaped)
    /**
     * v20.19 (全屏观看 / 竖屏全屏): a real fullscreen root task on the external display
     * (WINDOWING_MODE_FULLSCREEN), not a freeform window stretched to full bounds.
     *
     * <p>MyOS desktop mode (force_desktop_mode_on_external_displays=1) puts every task on
     * the external display into a freeform root task, so Activity.isInMultiWindowMode()
     * is true there — and Douyin hides its 「全屏观看」 entry (view r-g / o4c) whenever it
     * is in multi-window mode. That is why "投到外接屏 → 最大化 / 全屏" never showed the
     * entry at any density. Flip the root task to fullscreen instead: WMS letterboxes the
     * portrait-locked feed into a phone-proportioned window (521..1640 x 1440 at 213dpi,
     * 840x1025dp), isInMultiWindowMode() becomes false, Douyin draws 全屏观看 and tapping
     * it opens its full-screen LandscapeFeedActivity (verified on the Z50U, 2027-01-01).
     * The mode is a tracked fullscreen Entry: OAD's exit pill / ESC restores it to a
     * freeform window at the previous bounds, and it re-asserts itself if one of the
     * app's own activity switches drops the task back to freeform.
     */
    static final int WINDOW_PHONE_FULL = 6;

    static void setWindowModeTask(int taskId, int mode) {
        if (main == null) return;
        main.post(() -> {
            if (!enabled || paused || display == null) {
                log("windowmode ignored: chrome not live task=" + taskId + " mode=" + mode);
                return;
            }
            Entry e = entries.get(taskId);
            if (e == null || e.suppressed || e.token == null) {
                log("windowmode: no live entry task=" + taskId + " mode=" + mode);
                return;
            }
            applyWindowMode(e, mode);
        });
    }

    private static Rect centeredInWork(int w, int h) {
        Rect a = contentWork();
        w = Math.max(1, Math.min(w, a.width()));
        h = Math.max(1, Math.min(h, a.height()));
        int left = a.left + (a.width() - w) / 2;
        int top = a.top + (a.height() - h) / 2;
        return new Rect(left, top, left + w, top + h);
    }

    private static Rect phoneRatioRect(Entry e, float heightFraction) {
        Rect a = contentWork();
        int h = Math.max(64, Math.round(a.height() * heightFraction));
        int w = Math.round(h * 9f / 19.5f);
        int minW = Math.min(e.minW, a.width());
        if (w < minW) {
            w = minW;
            h = Math.round(w * 19.5f / 9f);
            if (h > a.height()) {
                h = a.height();
                w = Math.round(h * 9f / 19.5f);
            }
        }
        return centeredInWork(w, h);
    }

    /** v20.12: a wide 19.5:9 landscape window in the work area (the mirror of the phone-ratio window). */
    private static Rect wideLandscapeRect(Entry e) {
        Rect a = contentWork();
        int w = a.width();
        int h = Math.max(64, Math.round(w * 9f / 19.5f));
        if (h > a.height()) {
            h = a.height();
            w = Math.round(h * 19.5f / 9f);
        }
        if (h < e.minH) h = Math.min(a.height(), e.minH);
        if (w < e.minW) w = Math.min(a.width(), e.minW);
        return centeredInWork(w, h);
    }
    private static Rect scaledPhoneRect(Entry e) {
        Rect a = contentWork();
        float aspect = 9f / 19.5f;
        if (!e.maximized && !e.fullscreen && e.bounds.height() > e.bounds.width() * 1.1f) {
            aspect = (float) e.bounds.width() / e.bounds.height();
        }
        if (aspect <= 0f || aspect > 1f) aspect = 9f / 19.5f;
        int h = a.height();
        int w = Math.round(h * aspect);
        if (w > a.width()) {
            w = a.width();
            h = Math.round(w / aspect);
        }
        if (w < e.minW) {
            w = Math.min(a.width(), e.minW);
            h = Math.min(a.height(), Math.round(w / aspect));
        }
        Rect r = centeredInWork(w, h);
        fitIntoWorkArea(e, r);
        return r;
    }

    private static Rect defaultWindowRect(Entry e) {
        Rect a = contentWork();
        int w = Math.max(e.minW, Math.round(a.width() * 0.68f));
        w = Math.min(w, a.width());
        int h = Math.max(e.minH, Math.round(a.height() * 0.72f));
        h = Math.min(h, a.height());
        return centeredInWork(w, h);
    }

    private static void applyWindowMode(Entry e, int mode) {
        if (mode < WINDOW_RESET || mode > WINDOW_PHONE_FULL) mode = WINDOW_RESET;
        long now = SystemClock.uptimeMillis();
        // v20.19: 竖屏全屏 — the real fullscreen root task path (see WINDOW_PHONE_FULL).
        if (mode == WINDOW_PHONE_FULL) {
            if (!e.phoneFull) enterPhoneFull(e);
            log("windowmode task=" + e.taskId + " mode=phonefull -> " + e.bounds.toShortString());
            return;
        }
        if (e.fullscreen && mode != WINDOW_FULL) exitFullscreen(e);
        if (mode == WINDOW_FULL) {
            if (e.phoneFull) exitFullscreen(e);       // back to a freeform window first
            if (!e.fullscreen) enterFullscreen(e);
            log("windowmode task=" + e.taskId + " mode=full -> " + e.bounds.toShortString());
            return;
        }
        Rect target;
        if (mode == WINDOW_PHONE) {
            e.maximized = false;
            e.maxRestore = null;
            target = phoneRatioRect(e, 0.86f);
        } else if (mode == WINDOW_SCALED) {
            e.maximized = false;
            e.maxRestore = null;
            target = scaledPhoneRect(e);
        } else if (mode == WINDOW_WIDE) {
            e.maximized = false;
            e.maxRestore = null;
            target = wideLandscapeRect(e);
        } else if (mode == WINDOW_LANDSCAPE) {
            target = maxRect();
            if (!e.maximized) {
                e.maxRestore = new Rect(e.bounds);
                e.maximized = true;
            }
        } else {
            e.maximized = false;
            e.maxRestore = null;
            target = defaultWindowRect(e);
        }
        fitIntoWorkArea(e, target);
        applyAnimated(e, target);
        e.ignorePollUntil = now + IGNORE_MS;
        if (e.bar != null) e.bar.invalidate();
        log("windowmode task=" + e.taskId + " mode=" + mode + " max=" + e.maximized
                + " -> " + e.bounds.toShortString());
    }

    /** v20.5.5: external keyboard ESC leaves an active OAD fullscreen window. */
    static void exitFullscreenActive() {
        if (main == null) return;
        main.post(() -> {
            if (!enabled || paused || display == null) return;
            int exited = 0;
            for (int i = entries.size() - 1; i >= 0; i--) {
                Entry e = entries.valueAt(i);
                if (!e.suppressed && e.fullscreen) {
                    log("ESC exit fullscreen task=" + e.taskId);
                    exitFullscreen(e);
                    exited++;
                }
            }
            if (exited == 0) log("ESC ignored: no active fullscreen");
            publishFullscreenState();
        });
    }

    /**
     * True full screen: window bounds AND app bounds cover the entire physical display
     * (including OAD's taskbar strip), and the normal title bar / resize strips are taken
     * down. A small translucent exit pill stays at top centre; clicking it restores the
     * previous bounds and maximised state.
     */
    private static void toggleFullscreen(Entry e) {
        if (e.token == null) return;
        if (e.fullscreen) {
            exitFullscreen(e);
        } else {
            enterFullscreen(e);
        }
    }

    private static void enterFullscreen(Entry e) {
        if (e.fullscreen || e.token == null) return;
        // Normal chrome would cover the app's own top strip; take it down first. If a
        // handle refuses to detach, abort now and let the next poll retry, instead of
        // adding the exit pill on top of a half-removed title bar.
        if (!removeViews(e)) {
            logThrottled("fullscreen cleanup retry task=" + e.taskId);
            return;
        }
        e.fullRestore = new Rect(e.bounds);
        e.fullRestoreMaximized = e.maximized;
        e.fullscreen = true;
        ensureExitChip(e);
        Rect full = new Rect(0, 0, realWidth, realHeight);
        try {
            Object wct = Wm.newTransaction();
            Wm.setBounds(wct, e.token, full);
            Wm.setAppBounds(wct, e.token, new Rect(full));
            Wm.transition(wct);
            e.bounds.set(full);
            strippedIds.remove(e.taskId);
        } catch (Throwable t) {
            log("fullscreen " + e.taskId + ": " + t);
        }
        e.ignorePollUntil = SystemClock.uptimeMillis() + IGNORE_MS;
        layoutOverlays(e);
        publishFullscreenState();
    }

    /**
     * v20.19 竖屏全屏（全屏观看）: move the root task from freeform to a real system
     * fullscreen task (WINDOWING_MODE_FULLSCREEN = 1) through a WindowContainerTransaction.
     *
     * <p>WMS then letterboxes the portrait-locked activity to a phone-proportioned window
     * in the middle of the external display and Activity.isInMultiWindowMode() turns false.
     * Douyin only draws its 「全屏观看」 entry (r-g / o4c) when that is false — in a freeform
     * window (最大化 / OAD 全屏 / 任意密度) it is INVISIBLE. Verified A/B on the same task
     * and video: freeform 5 → r-g I; fullscreen 1 → r-g V, 全屏观看 visible, tapping it opens
     * LandscapeFeedActivity full-screen. The exit pill / ESC restores the freeform window.
     */
    private static void enterPhoneFull(Entry e) {
        if (e.token == null || e.phoneFull) return;
        if (!removeViews(e)) {
            logThrottled("phonefull cleanup retry task=" + e.taskId);
            return;
        }
        if (!e.fullscreen) {
            e.fullRestore = new Rect(e.bounds);
            e.fullRestoreMaximized = e.maximized;
        }
        try {
            Object wct = Wm.newTransaction();
            Wm.setWindowingMode(wct, e.token, 1 /* WINDOWING_MODE_FULLSCREEN */);
            // The task may still carry explicit freeform bounds (a 手机比例小窗 etc.):
            // windmode alone keeps them. Set the full display rect in the same transaction
            // so WMS letterboxes the activity against the display (521..1640 x 1440 @213).
            Rect full = new Rect(0, 0, realWidth, realHeight);
            Wm.setBounds(wct, e.token, full);
            Wm.setAppBounds(wct, e.token, new Rect(full));
            Wm.transition(wct);
            e.bounds.set(full);
        } catch (Throwable t) {
            log("phonefull " + e.taskId + ": " + t);
            return;
        }
        e.fullscreen = true;
        e.phoneFull = true;
        e.phoneFullReapplies = 0;
        long now = SystemClock.uptimeMillis();
        e.phoneFullReapplyAt = now + 700L;
        e.ignorePollUntil = now + IGNORE_MS;
        phoneFullTaskId = e.taskId;
        ensureExitChip(e);
        layoutOverlays(e);
        publishFullscreenState();
        log("phonefull task=" + e.taskId + " -> system fullscreen (windowing mode 1), restore="
                + (e.fullRestore != null ? e.fullRestore.toShortString() : "-"));
    }

    private static void exitFullscreen(Entry e) {
        if (!e.fullscreen) return;
        boolean wasPhoneFull = e.phoneFull;
        e.fullscreen = false;
        e.phoneFull = false;
        if (phoneFullTaskId == e.taskId) phoneFullTaskId = -1;
        Rect target = e.fullRestore != null ? new Rect(e.fullRestore) : defaultRestore(e);
        e.maximized = e.fullRestoreMaximized;
        e.fullRestore = null;
        e.fullRestoreMaximized = false;
        removeViews(e);
        fitIntoWorkArea(e, target);
        if (wasPhoneFull && e.token != null) {
            // v20.19: turn the system fullscreen root task back into a freeform window at
            // the remembered rect (one transaction: mode + bounds together).
            try {
                Object wct = Wm.newTransaction();
                Wm.setWindowingMode(wct, e.token, 5 /* WINDOWING_MODE_FREEFORM */);
                Wm.setBounds(wct, e.token, target);
                Wm.setAppBounds(wct, e.token, target);
                Wm.transition(wct);
                e.bounds.set(target);
                log("phonefull exit task=" + e.taskId + " -> freeform window " + target.toShortString());
            } catch (Throwable t) {
                log("phonefull exit " + e.taskId + ": " + t);
            }
        }
        ensureViews(e);
        applyAnimated(e, target);
        e.ignorePollUntil = SystemClock.uptimeMillis() + IGNORE_MS;
        if (e.bar != null) e.bar.invalidate();
        publishFullscreenState();
    }

    private static Rect defaultRestore(Entry e) {
        Rect area = contentWork();
        int ww = Math.max(1, area.width());
        int wh = Math.max(1, area.height());
        int w = Math.min(ww * 3 / 4, Math.max(e.minW, e.bounds.width()));
        int h = Math.min(wh * 3 / 4, Math.max(e.minH, e.bounds.height()));
        int left = area.left + Math.max(0, (ww - w) / 2);
        int top = area.top + Math.max(0, (wh - h) / 2);
        return new Rect(left, top, left + w, top + h);
    }

    private static void performButton(Entry e, int idx) {
        switch (idx) {
            case 0: // minimize — let CaptionService keep its minimised map / taskbar pin
                enqueueEvent("MIN " + e.taskId);
                break;
            case 1: // maximize / restore
                toggleMaximize(e);
                break;
            case 2: // full screen / exit full screen
                toggleFullscreen(e);
                break;
            case 3: // v20.20: 竖屏全屏（全屏观看）— system fullscreen root task on the external display
                applyWindowMode(e, WINDOW_PHONE_FULL);
                log("titlebar phonefull task=" + e.taskId);
                break;
            case 4: // close
                closingUntil.put(e.taskId, SystemClock.uptimeMillis() + 3500L);
                try {
                    WmDaemon.closeAppTask(e.taskId);
                } catch (Throwable t) {
                    log("close " + e.taskId + ": " + t);
                }
                if (removeViews(e)) {
                    entries.remove(e.taskId);
                    strippedIds.remove(e.taskId);
                } else {
                    // Keep the Entry so pollOnce retries the detach under the closing guard;
                    // the old code dropped it here and left an unreachable ghost bar.
                    logThrottled("close cleanup retry task=" + e.taskId);
                }
                break;
        }
    }

    // ── overlay windows ─────────────────────────────────────────────────────

    private static WindowManager.LayoutParams makeLp(int w, int h, int x, int y, String title) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                Math.max(1, w), Math.max(1, h),
                TYPE_STATUS_BAR_PANEL,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.LEFT;
        lp.x = x;
        lp.y = y;
        lp.packageName = "com.android.shell";
        lp.setTitle(title);
        return lp;
    }

    private static boolean ensureViews(Entry e) {
        if (e.fullscreen) return ensureExitChip(e);
        if (e.bar != null && e.leftEdge != null && e.rightEdge != null && e.bottomEdge != null
                && e.topEdge != null && e.fullExit == null) {
            return true;
        }
        // A previous add/remove partially failed: clear the surviving handles first, and
        // if WindowManager still refuses, retry on the next poll rather than building a
        // second set of overlays with stale views left behind.
        if (e.bar != null || e.leftEdge != null || e.rightEdge != null || e.bottomEdge != null
                || e.topEdge != null || e.fullExit != null) {
            if (!removeViews(e)) return false;
        }
        if (windowManager == null || displayContext == null) return false;
        e.wm = windowManager;
        try {
            int w = Math.max(1, e.bounds.width());
            int x = e.bounds.left, y = e.bounds.top - barPx;
            e.bar = new TitleBarView(displayContext, e);
            e.barLp = makeLp(w, barPx, x, y, "OADChromeBar-" + e.taskId);
            windowManager.addView(e.bar, e.barLp);
            e.lpBarW = w; e.lpBarH = barPx; e.lpBarX = x; e.lpBarY = y;

            e.leftEdge = new EdgeView(displayContext, e, M_LEFT);
            e.rightEdge = new EdgeView(displayContext, e, M_RIGHT);
            e.bottomEdge = new EdgeView(displayContext, e, M_BOTTOM);
            // v20.7: top edge grip, active in bottom title-bar mode (see layoutOverlays).
            e.topEdge = new EdgeView(displayContext, e, M_TOP);
            e.leftLp = makeLp(1, 1, 0, 0, "OADChromeL-" + e.taskId);
            e.rightLp = makeLp(1, 1, 0, 0, "OADChromeR-" + e.taskId);
            e.bottomLp = makeLp(1, 1, 0, 0, "OADChromeB-" + e.taskId);
            e.topLp = makeLp(1, 1, -4, -4, "OADChromeT-" + e.taskId);
            windowManager.addView(e.leftEdge, e.leftLp);
            windowManager.addView(e.rightEdge, e.rightLp);
            windowManager.addView(e.bottomEdge, e.bottomLp);
            windowManager.addView(e.topEdge, e.topLp);
            return true;
        } catch (Throwable t) {
            logThrottled("add overlay: " + t);
            removeViews(e);
            return false;
        }
    }

    private static boolean ensureExitChip(Entry e) {
        if (e.fullExit != null) return true;
        if (windowManager == null || displayContext == null) return false;
        e.wm = windowManager;
        try {
            e.fullExit = new FullscreenExitView(displayContext, e);
            e.fullExitLp = makeLp(1, 1, 0, 0, "OADChromeFullExit-" + e.taskId);
            windowManager.addView(e.fullExit, e.fullExitLp);
            return true;
        } catch (Throwable t) {
            logThrottled("add fullscreen exit: " + t);
            e.fullExit = null;
            e.fullExitLp = null;
            return false;
        }
    }

    /**
     * Remove all five overlay windows. Returns true only when every non-null view was
     * detached (or was already detached, IllegalArgumentException). v16: callers keep the
     * Entry and retry when a real removal failure leaves a handle alive; previously this
     * method swallowed the failure, nulled every field and the caller dropped the Entry,
     * making the surviving OADChromeBar impossible to sweep.
     */
    private static boolean removeViews(Entry e) {
        WindowManager wm = e.wm != null ? e.wm : windowManager;
        if (wm != null) {
            View[] views = {e.bar, e.leftEdge, e.rightEdge, e.bottomEdge, e.fullExit, e.topEdge};
            View[] kept = new View[views.length];
            boolean ok = true;
            for (int i = 0; i < views.length; i++) {
                View v = views[i];
                if (v == null) continue;
                try {
                    wm.removeViewImmediate(v);
                } catch (IllegalArgumentException gone) {
                    // Already detached (e.g. WindowManager tore it down with its display).
                } catch (Throwable t) {
                    logThrottled("remove overlay: " + t);
                    kept[i] = v;
                    ok = false;
                }
            }
            e.bar = (TitleBarView) kept[0];
            e.leftEdge = (EdgeView) kept[1];
            e.rightEdge = (EdgeView) kept[2];
            e.bottomEdge = (EdgeView) kept[3];
            e.fullExit = (FullscreenExitView) kept[4];
            e.topEdge = (EdgeView) kept[5];
            if (e.bar == null) { e.barLp = null; e.lpBarW = 0; e.lpBarH = 0; e.lpBarX = 0; e.lpBarY = 0; }
            if (e.leftEdge == null) e.leftLp = null;
            if (e.rightEdge == null) e.rightLp = null;
            if (e.bottomEdge == null) e.bottomLp = null;
            if (e.topEdge == null) e.topLp = null;
            if (e.fullExit == null) e.fullExitLp = null;
            if (ok) e.wm = null;
            return ok;
        }
        if (e.bar != null || e.leftEdge != null || e.rightEdge != null || e.bottomEdge != null
                || e.topEdge != null || e.fullExit != null) {
            return false;       // no WindowManager to detach through; keep retrying later
        }
        return true;
    }

    private static void layoutOverlays(Entry e) {
        if (windowManager == null) return;
        if (e.fullscreen) {
            if (e.fullExit == null || e.fullExitLp == null) return;
            int cw = Math.max(1, Math.round(FULL_EXIT_W_DP * density));
            int ch = Math.max(1, Math.round(FULL_EXIT_H_DP * density));
            int cx = Math.max(0, (realWidth - cw) / 2);
            int cy = Math.max(0, Math.round(FULL_EXIT_TOP_DP * density));
            int ww = cw, wh = ch, gx = 0, gy = 0;
            // v20.7: under an active display-projection crop the logical layer space and
            // the physical panel no longer coincide. Everything in the layer stack (this
            // capsule included) is DRAWN where the projection puts it, while the input
            // viewport is not projected: a tap at a physical point is reported in plain
            // logical coordinates. Cover BOTH the spot the projection draws the glyph at
            // and the spot where taps on it are reported, and draw the glyph at its
            // projected position inside that window. Before this, a tap on the visible
            // capsule missed its window (crop [112,174][2052,1294] -> dest
            // [0,96][2160,1343]: glyph drawn at y~108, taps reported logical y 108, window
            // sat at y 185).
            int[] g = DisplayMirror.cropViewGeom();
            if (g != null && g[8] > 0 && g[9] > 0 && g[10] > 0 && g[11] > 0
                    && g[2] > g[0] && g[3] > g[1] && g[6] > g[4] && g[7] > g[5]) {
                float kx = (g[6] - g[4]) / (float) (g[2] - g[0]);
                float ky = (g[7] - g[5]) / (float) (g[3] - g[1]);
                float pvx = (g[4] + g[6]) / 2f;
                float pvy = g[5] + Math.round(FULL_EXIT_TOP_DP * density);
                float lvx = g[0] + (pvx - g[4]) / kx;       // logical pos the projection draws at
                float lvy = g[1] + (pvy - g[5]) / ky;
                float ltx = pvx * g[8] / (float) g[10];     // logical pos a tap is reported at
                float lty = pvy * g[9] / (float) g[11];
                int vx0 = Math.round(lvx - cw / 2f), vy0 = Math.round(lvy - ch / 2f);
                int tx0 = Math.round(ltx - cw / 2f), ty0 = Math.round(lty - ch / 2f);
                int x0 = Math.max(0, Math.min(vx0, tx0));
                int y0 = Math.max(0, Math.min(vy0, ty0));
                int x1 = Math.min(realWidth, Math.max(vx0 + cw, tx0 + cw));
                int y1 = Math.min(realHeight, Math.max(vy0 + ch, ty0 + ch));
                ww = Math.max(1, x1 - x0);
                wh = Math.max(1, y1 - y0);
                gx = vx0 - x0;
                gy = vy0 - y0;
                cx = x0;
                cy = y0;
            }
            if (e.fullExit.glyphW != cw || e.fullExit.glyphH != ch
                    || e.fullExit.glyphX != gx || e.fullExit.glyphY != gy) {
                e.fullExit.glyphX = gx; e.fullExit.glyphY = gy;
                e.fullExit.glyphW = cw; e.fullExit.glyphH = ch;
                e.fullExit.invalidate();
            }
            WindowManager.LayoutParams lp = e.fullExitLp;
            if (lp.width != ww || lp.height != wh || lp.x != cx || lp.y != cy) {
                lp.width = ww; lp.height = wh; lp.x = cx; lp.y = cy;
                try { windowManager.updateViewLayout(e.fullExit, lp); } catch (Throwable ignored) {}
            }
            return;
        }
        if (e.bar == null) return;
        Rect b = e.bounds;
        int w = Math.max(1, b.width());
        // Top mode: bar immediately ABOVE the content. Bottom (touch) mode: bar immediately
        // BELOW the content, like TNT's thumb-reachable bottom title strip; contentWork()
        // reserves the strip so it never overlaps the docked taskbar.
        int barY = barAtBottom ? b.bottom : b.top - barPx;
        if (e.barLp.width != w || e.barLp.height != barPx
                || e.barLp.x != b.left || e.barLp.y != barY) {
            e.barLp.width = w; e.barLp.height = barPx;
            e.barLp.x = b.left; e.barLp.y = barY;
            try { windowManager.updateViewLayout(e.bar, e.barLp); } catch (Throwable ignored) {}
        }
        // Resize strips: straddle the task boundary, biased outward so the grip is easy to hit
        // from the desktop but steals only a narrow strip of app content. Near a screen edge
        // the strip slides inward so the full grip stays reachable (e.g. a maximised window).
        int inner = Math.max(4, Math.round(EDGE_INNER_DP * density));
        int outer = Math.max(1, edgePx - inner);
        int maxX = Math.max(0, realWidth - edgePx);
        int maxY = Math.max(0, realHeight - edgePx);
        // v20.6: side and bottom resize strips stay strictly INSIDE the app content
        // bounds so they never sit on top of the title bar. Earlier strips straddled the
        // bar edges; with the touch-friendly bottom bar (75 px tall) the bottom strip
        // covered the whole bar and swallowed every button tap, and the right strip
        // covered most of the close button on both layouts.
        int leftX = Math.max(0, Math.min(maxX, b.left - outer));
        int rightX = Math.max(0, Math.min(maxX, b.right - inner));
        int maxBottomY = Math.max(0, Math.min(maxY, workBottom - edgePx));
        int bottomY = Math.max(0, Math.min(maxBottomY, b.bottom - edgePx));
        int sideH = Math.max(1, b.height());
        // v20.27: a resize strip is its own overlay window, so while ANOTHER window lies
        // above this one its strip would still be painted (and stay touchable) over that
        // higher window. Park each strip whose rectangle intersects anything above this
        // task; the topmost window keeps all of its edges.
        layoutEdgeMaybeOccluded(e, e.leftEdge, e.leftLp,
                new Rect(leftX, b.top, leftX + edgePx, b.top + sideH),
                leftX, b.top, edgePx, sideH, b.left - leftX);
        layoutEdgeMaybeOccluded(e, e.rightEdge, e.rightLp,
                new Rect(rightX, b.top, rightX + edgePx, b.top + sideH),
                rightX, b.top, edgePx, sideH, b.right - rightX);
        layoutEdgeMaybeOccluded(e, e.bottomEdge, e.bottomLp,
                new Rect(b.left, bottomY, b.left + w, bottomY + edgePx),
                b.left, bottomY, w, edgePx, b.bottom - bottomY);
        // v20.7: in BOTTOM title-bar mode the top edge of the content has no title bar to
        // carry the top resize zone, so this dedicated grip strip takes it over. Top-bar
        // mode keeps the resize zone inside the title bar itself and parks the strip off
        // screen (1x1 at -4,-4, not touchable in practice).
        if (e.topEdge != null && e.topLp != null) {
            if (barAtBottom) {
                int topY = Math.max(0, b.top - outer);
                int topH = Math.max(1, (b.top - topY) + inner);
                layoutEdgeMaybeOccluded(e, e.topEdge, e.topLp,
                        new Rect(b.left, topY, b.left + w, topY + topH),
                        b.left, topY, w, topH, Math.max(1, b.top - topY));
            } else if (e.topLp.width != 1 || e.topLp.height != 1
                    || e.topLp.x != -4 || e.topLp.y != -4) {
                layoutEdge(e.topEdge, e.topLp, -4, -4, 1, 1, 0);
            }
        }
    }

    /** v20.27: lay out a resize strip unless a higher window's rectangle covers it. */
    private static void layoutEdgeMaybeOccluded(Entry e, View v, WindowManager.LayoutParams lp,
                                                Rect strip, int x, int y, int w, int h, int linePos) {
        if (v == null || lp == null) return;
        if (coveredByHigher(e.taskId, strip)) {
            // Park off screen: a 1x1 transparent window at -4,-4 draws nothing and cannot
            // swallow touches meant for the window above.
            if (lp.width != 1 || lp.height != 1 || lp.x != -4 || lp.y != -4) {
                layoutEdge(v, lp, -4, -4, 1, 1, 0);
            }
            return;
        }
        layoutEdge(v, lp, x, y, w, h, linePos);
    }

    private static boolean coveredByHigher(int taskId, Rect r) {
        java.util.ArrayList<Rect> above = higherByTask.get(taskId);
        if (above == null || above.isEmpty()) return false;
        for (Rect hr : above) {
            if (Rect.intersects(hr, r)) return true;
        }
        return false;
    }

    private static void layoutEdge(View v, WindowManager.LayoutParams lp,
                                   int x, int y, int w, int h, int linePos) {
        if (v == null || lp == null) return;
        w = Math.max(1, w); h = Math.max(1, h);
        if (v instanceof EdgeView) ((EdgeView) v).setLinePos(linePos);
        if (lp.width != w || lp.height != h || lp.x != x || lp.y != y) {
            lp.width = w; lp.height = h; lp.x = x; lp.y = y;
            try { windowManager.updateViewLayout(v, lp); } catch (Throwable ignored) {}
        }
    }

    private static PointerIcon pointerIcon(View v, int type) {
        try {
            return PointerIcon.getSystemIcon(v.getContext(), type);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Resize edge: a translucent grip window with a faint visible window border. */
    private static final class EdgeView extends View {
        final Entry entry;
        final int mode;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        int linePx = -1;

        EdgeView(Context c, Entry e, int mode) {
            super(c);
            this.entry = e;
            this.mode = mode;
            setClickable(true);
            setWillNotDraw(false);
        }

        void setLinePos(int px) {
            if (linePx != px) {
                linePx = px;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float stroke = Math.max(1.5f, density * 1.2f);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(stroke);
            // A thin bright line on the window boundary makes the resize zone visible
            // instead of an invisible 21px strip that only a lucky drag finds.
            paint.setColor(0x70E8EEF7);
            if (mode == M_BOTTOM || mode == M_TOP) {
                float y = linePx >= 0 ? linePx : h / 2f;
                canvas.drawLine(0, y, w, y, paint);
            } else {
                float x = linePx >= 0 ? linePx : w / 2f;
                canvas.drawLine(x, 0, x, h, paint);
            }
        }

        @Override
        public PointerIcon onResolvePointerIcon(MotionEvent event, int pointerIndex) {
            int type;
            if (mode == M_BOTTOM || mode == M_TOP) {
                float vx = event != null ? event.getX() : getWidth() / 2f;
                int w = Math.max(1, getWidth());
                if (mode == M_BOTTOM) {
                    if (w > 2 * cornerPx && vx <= cornerPx) {
                        type = PointerIcon.TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW;
                    } else if (w > 2 * cornerPx && vx >= w - cornerPx) {
                        type = PointerIcon.TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW;
                    } else {
                        type = PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW;
                    }
                } else {
                    if (w > 2 * cornerPx && vx <= cornerPx) {
                        type = PointerIcon.TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW;
                    } else if (w > 2 * cornerPx && vx >= w - cornerPx) {
                        type = PointerIcon.TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW;
                    } else {
                        type = PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW;
                    }
                }
            } else {
                type = PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW;
            }
            PointerIcon icon = pointerIcon(this, type);
            return icon != null ? icon : super.onResolvePointerIcon(event, pointerIndex);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            return edgeTouch(entry, mode, ev);
        }
    }

    /**
     * v20.20: the Douyin 「全屏观看」-style device-rotate glyph — a rounded-rect screen with a
     * curved arrow wrapping its top-right corner. Strokes + a filled arrowhead only: wmd has
     * no usable font, so nothing is drawn with text (see the header note). Shared by the
     * fullscreen exit capsule and the title bar's fullscreen button.
     */
    private static void drawRotateGlyph(Canvas canvas, Paint paint, float cx, float cy,
                                        float s, float stroke, int color) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(stroke);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeJoin(Paint.Join.ROUND);
        paint.setColor(color);
        float w = s * 1.9f, h = s * 1.18f;
        float left = cx - w / 2f, top = cy - h / 2f + s * 0.2f;
        float r = Math.max(2f, s * 0.3f);
        canvas.drawRoundRect(new android.graphics.RectF(left, top, left + w, top + h), r, r, paint);
        android.graphics.RectF oval = new android.graphics.RectF(
                cx - s * 1.12f, cy - s * 0.98f, cx + s * 1.12f, cy + s * 1.06f);
        canvas.drawArc(oval, -88f, 60f, false, paint);
        float endDeg = -28f;
        float ex = (oval.left + oval.right) / 2f
                + (oval.width() / 2f) * (float) Math.cos(Math.toRadians(endDeg));
        float ey = (oval.top + oval.bottom) / 2f
                + (oval.height() / 2f) * (float) Math.sin(Math.toRadians(endDeg));
        paint.setStyle(Paint.Style.FILL);
        float ah = Math.max(2.2f, s * 0.42f);
        Path tri = new Path();
        tri.moveTo(ex + ah * 0.85f, ey + ah * 0.35f);
        tri.lineTo(ex - ah * 0.95f, ey - ah * 0.05f);
        tri.lineTo(ex + ah * 0.15f, ey - ah * 1.0f);
        tri.close();
        canvas.drawPath(tri, paint);
    }

    /** v20.5.5: fullscreen exit control shown only in full screen; one tap restores the window. */
    private static final class FullscreenExitView extends View {
        final Entry entry;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        boolean pressed;
        boolean ignored;
        // v20.7: glyph rectangle inside the (possibly enlarged) touch window; the window
        // may span both the projected draw position and the un-projected tap position.
        int glyphX, glyphY, glyphW, glyphH;

        FullscreenExitView(Context c, Entry e) {
            super(c);
            this.entry = e;
            setClickable(true);
            setWillNotDraw(false);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float cx = glyphW > 0 ? glyphX + glyphW / 2f : w / 2f;
            float cy = glyphH > 0 ? glyphY + glyphH / 2f : h / 2f;
            float cw = glyphW > 0 ? glyphW : Math.max(1f, w);
            float chh = glyphH > 0 ? glyphH : Math.max(1f, h);
            // v20.20: translucent dark capsule (抖音「全屏观看」的胶囊底) with a soft hairline,
            // pressed state brightens it; the rotate-device glyph sits centred inside.
            android.graphics.RectF cap = new android.graphics.RectF(
                    cx - cw / 2f, cy - chh / 2f, cx + cw / 2f, cy + chh / 2f);
            float r = chh / 2f;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(pressed ? 0xB8000000 : 0x70000000);
            canvas.drawRoundRect(cap, r, r, paint);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1f, density * 0.9f));
            paint.setColor(pressed ? 0x77FFFFFF : 0x38FFFFFF);
            canvas.drawRoundRect(cap, r, r, paint);
            drawRotateGlyph(canvas, paint, cx, cy, Math.max(4f, chh * 0.28f),
                    Math.max(1.6f, density * 1.5f), pressed ? 0xFFFFFFFF : 0xF2FFFFFF);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                if (!primaryPointer(ev)) {
                    pressed = false;
                    ignored = true;
                    invalidate();
                    return true;
                }
                ignored = false;
                pressed = true;
                invalidate();
                return true;
            }
            if (action == MotionEvent.ACTION_UP) {
                if (ignored) {
                    ignored = false;
                    return true;
                }
                pressed = false;
                invalidate();
                toggleFullscreen(entry);
                return true;
            }
            if (action == MotionEvent.ACTION_CANCEL) {
                pressed = false;
                ignored = false;
                invalidate();
                return true;
            }
            return true;
        }
    }

    /**
     * One title bar. 44dp tall; rightmost 5 button slots (minimise, maximise/restore,
     * fullscreen, 竖屏全屏/全屏观看, close); the rest is a drag area, with a thin top zone /
     * top corners acting as resize handles. No text is drawn — glyphs are strokes/rectangles.
     */
    private static final class TitleBarView extends View {
        final Entry entry;
        final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        int pressedButton;

        TitleBarView(Context c, Entry e) {
            super(c);
            this.entry = e;
            setWillNotDraw(false);
            setClickable(true);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float r = Math.max(6f, h * 0.22f);
            paint.setStyle(Paint.Style.FILL);
            // v12: opaque caption bar — a 90% alpha bar let bright app content
            // (e.g. Hongguo player top row / video) bleed through and sit behind
            // the window buttons, which read as overlapping ghost text.
            paint.setColor(0xFF1A1F29);
            Path path = new Path();
            float[] radii = barAtBottom
                    ? new float[]{0, 0, 0, 0, r, r, r, r}
                    : new float[]{r, r, r, r, 0, 0, 0, 0};
            path.addRoundRect(0, 0, w, h, radii, Path.Direction.CW);
            canvas.drawPath(path, paint);

            // hairline on the edge touching the app content
            paint.setColor(0x33FFFFFF);
            if (barAtBottom) canvas.drawRect(0, 0, w, 1, paint);
            else canvas.drawRect(0, h - 1, w, h, paint);

            // drag grip on the left
            paint.setColor(0xB8FFFFFF);
            float gap = Math.max(2f, density * 2.2f);
            float gx = Math.max(10f, density * 12f);
            float gy = h / 2f;
            float seg = Math.max(6f, density * 8f);
            paint.setStrokeWidth(Math.max(1.5f, density * 1.5f));
            paint.setStrokeCap(Paint.Cap.ROUND);
            for (int i = -1; i <= 1; i++) {
                float yy = gy + i * gap * 1.4f;
                canvas.drawLine(gx, yy, gx + seg, yy, paint);
                canvas.drawLine(gx + seg + gap, yy, gx + seg * 2 + gap, yy, paint);
            }

            float bw = buttonWidth(w, h);
            float bx0 = w - 5 * bw;
            // subtle separators / pressed background
            for (int i = 0; i < 5; i++) {
                float left = bx0 + i * bw;
                if (pressedButton == i + 1) {
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(0x33FFFFFF);
                    canvas.drawRoundRect(left + 3, 4, left + bw - 3, h - 4,
                            Math.max(4f, density * 5f), Math.max(4f, density * 5f), paint);
                }
                float cy = h / 2f, cx = left + bw / 2f;
                paint.setColor(0xF2FFFFFF);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(Math.max(2f, density * 1.8f));
                paint.setStrokeCap(Paint.Cap.SQUARE);
                float s = Math.max(5f, h * 0.13f);
                if (i == 0) { // minimise: a short horizontal line
                    canvas.drawLine(cx - s, cy, cx + s, cy, paint);
                } else if (i == 1) { // maximise / restore
                    if (entry.maximized) {
                        canvas.drawRect(cx - s + 2, cy - s - 2, cx + s - 1, cy + s - 2, paint);
                        canvas.drawRect(cx - s - 1, cy - s + 2, cx + s - 3, cy + s, paint);
                    } else {
                        canvas.drawRect(cx - s, cy - s, cx + s, cy + s, paint);
                    }
                } else if (i == 2) { // v20.20 full screen: Douyin-style rotate-device glyph
                    drawRotateGlyph(canvas, paint, cx, cy, Math.max(4.6f, s * 0.78f),
                            Math.max(1.6f, density * 1.5f), 0xF2FFFFFF);
                } else if (i == 3) { // v20.20 竖屏全屏（全屏观看）: portrait phone + play glyph
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(Math.max(2f, density * 1.7f));
                    paint.setStrokeCap(Paint.Cap.ROUND);
                    paint.setStrokeJoin(Paint.Join.ROUND);
                    paint.setColor(0xF2FFFFFF);
                    float pw = s * 1.05f, ph = s * 1.7f;
                    float pl = cx - pw / 2f, pt = cy - ph / 2f;
                    canvas.drawRoundRect(new android.graphics.RectF(pl, pt, pl + pw, pt + ph),
                            pw * 0.3f, pw * 0.3f, paint);
                    Path tri = new Path();
                    tri.moveTo(cx - pw * 0.18f, cy - ph * 0.15f);
                    tri.lineTo(cx + pw * 0.24f, cy);
                    tri.lineTo(cx - pw * 0.18f, cy + ph * 0.15f);
                    tri.close();
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawPath(tri, paint);
                } else { // close: X
                    canvas.drawLine(cx - s, cy - s, cx + s, cy + s, paint);
                    canvas.drawLine(cx + s, cy - s, cx - s, cy + s, paint);
                }
            }
        }

        @Override
        public PointerIcon onResolvePointerIcon(MotionEvent event, int pointerIndex) {
            if (event != null) {
                int w = Math.max(1, getWidth());
                int h = Math.max(1, getHeight());
                float vx = event.getX(), vy = event.getY();
                float bw = buttonWidth(w, h);
                float bx0 = w - 5 * bw;
                if (!barAtBottom && vx < bx0 && vy <= topEdgePx) {
                    int type;
                    if (vx <= cornerPx) {
                        type = PointerIcon.TYPE_TOP_LEFT_DIAGONAL_DOUBLE_ARROW;
                    } else if (vx >= w - cornerPx) {
                        type = PointerIcon.TYPE_TOP_RIGHT_DIAGONAL_DOUBLE_ARROW;
                    } else {
                        type = PointerIcon.TYPE_VERTICAL_DOUBLE_ARROW;
                    }
                    PointerIcon icon = pointerIcon(this, type);
                    if (icon != null) return icon;
                }
            }
            return super.onResolvePointerIcon(event, pointerIndex);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            return barTouch(entry, this, ev);
        }
    }

    private static float buttonWidth(int w, int h) {
        // Five buttons (min / max / fullscreen / 竖屏全屏 / close), leaving 1/6 of the bar as
        // drag area even on a minimum-width window.
        return Math.max(1f, Math.min(h, w / 6f));
    }

    // ── v20.6 (TNT-inspired): alignment guides + edge/window snapping ───────

    /** Thin bright guide line drawn in its own non-touchable overlay window. */
    private static final class GuideView extends View {
        GuideView(Context c) { super(c); setWillNotDraw(false); }
        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            Paint p = new Paint();
            p.setColor(0xCC66B8FF);
            canvas.drawRect(0, 0, w, h, p);
        }
    }

    private static void ensureGuides() {
        if (windowManager == null || displayContext == null) return;
        if (guideV == null) {
            try {
                GuideView v = new GuideView(displayContext);
                WindowManager.LayoutParams lp = makeLp(1, 1, -4, -4, "OADGuideV");
                lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                windowManager.addView(v, lp);
                guideV = v; guideVLp = lp; guideVShown = false;
            } catch (Throwable t) { log("guideV add: " + t); }
        }
        if (guideH == null) {
            try {
                GuideView v = new GuideView(displayContext);
                WindowManager.LayoutParams lp = makeLp(1, 1, -4, -4, "OADGuideH");
                lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
                windowManager.addView(v, lp);
                guideH = v; guideHLp = lp; guideHShown = false;
            } catch (Throwable t) { log("guideH add: " + t); }
        }
    }

    private static void showGuides(int gx, int gy) {
        if (gx == GUIDE_NONE && gy == GUIDE_NONE && !guideVShown && !guideHShown) return;
        ensureGuides();
        int thick = Math.max(2, Math.round(1.5f * density));
        if (guideV != null && guideVLp != null && windowManager != null) {
            try {
                if (gx != GUIDE_NONE) {
                    guideVLp.width = thick;
                    guideVLp.height = Math.max(1, realHeight);
                    guideVLp.x = Math.max(0, Math.min(realWidth - thick, gx - thick / 2));
                    guideVLp.y = 0;
                    windowManager.updateViewLayout(guideV, guideVLp);
                    guideVShown = true;
                } else if (guideVShown) {
                    guideVLp.width = 1; guideVLp.height = 1; guideVLp.x = -4; guideVLp.y = -4;
                    windowManager.updateViewLayout(guideV, guideVLp);
                    guideVShown = false;
                }
            } catch (Throwable ignored) {}
        }
        if (guideH != null && guideHLp != null && windowManager != null) {
            try {
                if (gy != GUIDE_NONE) {
                    guideHLp.width = Math.max(1, realWidth);
                    guideHLp.height = thick;
                    guideHLp.x = 0;
                    guideHLp.y = Math.max(0, Math.min(realHeight - thick, gy - thick / 2));
                    windowManager.updateViewLayout(guideH, guideHLp);
                    guideHShown = true;
                } else if (guideHShown) {
                    guideHLp.width = 1; guideHLp.height = 1; guideHLp.x = -4; guideHLp.y = -4;
                    windowManager.updateViewLayout(guideH, guideHLp);
                    guideHShown = false;
                }
            } catch (Throwable ignored) {}
        }
    }

    private static void hideGuides() { showGuides(GUIDE_NONE, GUIDE_NONE); }

    private static void removeGuides() {
        if (windowManager != null) {
            if (guideV != null) { try { windowManager.removeViewImmediate(guideV); } catch (Throwable ignored) {} }
            if (guideH != null) { try { windowManager.removeViewImmediate(guideH); } catch (Throwable ignored) {} }
        }
        guideV = null; guideH = null; guideVLp = null; guideHLp = null;
        guideVShown = false; guideHShown = false;
    }

    /** Snap anchors collected from the work area and the other on-screen windows. */
    private static final class Anchors {
        int[] left, centerX, right, top, centerY, bottom;
        int nl, nc, nr, nt, ncy, nb;
    }

    private static boolean snappable(Entry o, Entry self) {
        if (o == null || o == self || o.taskId == self.taskId) return false;
        if (o.suppressed || o.fullscreen || o.bar == null) return false;
        return o.bounds.width() > 0 && o.bounds.height() > 0;
    }

    private static Anchors collectAnchors(Entry self) {
        int n = entries.size();
        Anchors a = new Anchors();
        a.left = new int[1 + 2 * n]; a.centerX = new int[1 + n]; a.right = new int[1 + 2 * n];
        a.top = new int[1 + 2 * n]; a.centerY = new int[1 + n]; a.bottom = new int[1 + 2 * n];
        int cTop = contentMinTop(), cBottom = contentMaxBottom();
        a.left[a.nl++] = workLeft;
        a.centerX[a.nc++] = (workLeft + workRight) / 2;
        a.right[a.nr++] = workRight;
        a.top[a.nt++] = cTop;
        a.centerY[a.ncy++] = (cTop + cBottom) / 2;
        a.bottom[a.nb++] = cBottom;
        for (int i = 0; i < entries.size(); i++) {
            Entry o = entries.valueAt(i);
            if (!snappable(o, self)) continue;
            a.left[a.nl++] = o.bounds.left;
            a.left[a.nl++] = o.bounds.right;       // side-by-side neighbour
            a.centerX[a.nc++] = o.bounds.centerX();
            a.right[a.nr++] = o.bounds.right;
            a.right[a.nr++] = o.bounds.left;       // side-by-side neighbour
            a.top[a.nt++] = o.bounds.top;
            a.top[a.nt++] = o.bounds.bottom;       // stacked neighbour
            a.centerY[a.ncy++] = o.bounds.centerY();
            a.bottom[a.nb++] = o.bounds.bottom;
            a.bottom[a.nb++] = o.bounds.top;       // stacked neighbour
        }
        return a;
    }

    /** Move snap: aligns left/centre/right and top/centre/bottom to edges and centres. */
    private static void snapDrag(Entry self, Rect r, int[] out) {
        int th = Math.max(8, Math.round(SNAP_DP * density));
        Anchors a = collectAnchors(self);
        int gx = GUIDE_NONE, gy = GUIDE_NONE;
        int bestAbs = th + 1, bestDx = 0;
        for (int i = 0; i < a.nl; i++) {
            int d = a.left[i] - r.left, ad = Math.abs(d);
            if (ad < bestAbs) { bestAbs = ad; bestDx = d; gx = a.left[i]; }
        }
        for (int i = 0; i < a.nc; i++) {
            int d = a.centerX[i] - r.centerX(), ad = Math.abs(d);
            if (ad < bestAbs) { bestAbs = ad; bestDx = d; gx = a.centerX[i]; }
        }
        for (int i = 0; i < a.nr; i++) {
            int d = a.right[i] - r.right, ad = Math.abs(d);
            if (ad < bestAbs) { bestAbs = ad; bestDx = d; gx = a.right[i]; }
        }
        if (gx != GUIDE_NONE && (r.left + bestDx < workLeft || r.right + bestDx > workRight)) {
            gx = GUIDE_NONE; bestDx = 0;
        }
        if (gx != GUIDE_NONE) r.offset(bestDx, 0);

        int cTop = contentMinTop(), cBottom = contentMaxBottom();
        bestAbs = th + 1;
        int bestDy = 0;
        for (int i = 0; i < a.nt; i++) {
            int d = a.top[i] - r.top, ad = Math.abs(d);
            if (ad < bestAbs) { bestAbs = ad; bestDy = d; gy = a.top[i]; }
        }
        for (int i = 0; i < a.ncy; i++) {
            int d = a.centerY[i] - r.centerY(), ad = Math.abs(d);
            if (ad < bestAbs) { bestAbs = ad; bestDy = d; gy = a.centerY[i]; }
        }
        for (int i = 0; i < a.nb; i++) {
            int d = a.bottom[i] - r.bottom, ad = Math.abs(d);
            if (ad < bestAbs) { bestAbs = ad; bestDy = d; gy = a.bottom[i]; }
        }
        if (gy != GUIDE_NONE && (r.top + bestDy < cTop || r.bottom + bestDy > cBottom)) {
            gy = GUIDE_NONE; bestDy = 0;
        }
        if (gy != GUIDE_NONE) r.offset(0, bestDy);
        out[0] = gx; out[1] = gy;
    }

    /** Resize snap: only the edge being dragged is pulled to anchors. */
    private static void snapResize(Entry self, Rect r, int mode, int[] out) {
        boolean left = mode == M_LEFT || mode == M_TOP_LEFT || mode == M_BOTTOM_LEFT;
        boolean right = mode == M_RIGHT || mode == M_TOP_RIGHT || mode == M_BOTTOM_RIGHT;
        boolean top = mode == M_TOP || mode == M_TOP_LEFT || mode == M_TOP_RIGHT;
        boolean bottom = mode == M_BOTTOM || mode == M_BOTTOM_LEFT || mode == M_BOTTOM_RIGHT;
        int th = Math.max(8, Math.round(SNAP_DP * density));
        Anchors a = collectAnchors(self);
        int gx = GUIDE_NONE, gy = GUIDE_NONE;
        int cTop = contentMinTop(), cBottom = contentMaxBottom();
        if (left) {
            int bestAbs = th + 1, bestCand = 0;
            for (int i = 0; i < a.nl; i++) {
                int c = a.left[i];
                if (c < workLeft || c > workRight || r.right - c < self.minW) continue;
                int ad = Math.abs(c - r.left);
                if (ad < bestAbs) { bestAbs = ad; bestCand = c; }
            }
            if (bestAbs <= th) { r.left = bestCand; gx = bestCand; }
        } else if (right) {
            int bestAbs = th + 1, bestCand = 0;
            for (int i = 0; i < a.nr; i++) {
                int c = a.right[i];
                if (c < workLeft || c > workRight || c - r.left < self.minW) continue;
                int ad = Math.abs(c - r.right);
                if (ad < bestAbs) { bestAbs = ad; bestCand = c; }
            }
            if (bestAbs <= th) { r.right = bestCand; gx = bestCand; }
        }
        if (top) {
            int bestAbs = th + 1, bestCand = 0;
            for (int i = 0; i < a.nt; i++) {
                int c = a.top[i];
                if (c < cTop || c > cBottom || r.bottom - c < self.minH) continue;
                int ad = Math.abs(c - r.top);
                if (ad < bestAbs) { bestAbs = ad; bestCand = c; }
            }
            if (bestAbs <= th) { r.top = bestCand; gy = bestCand; }
        } else if (bottom) {
            int bestAbs = th + 1, bestCand = 0;
            for (int i = 0; i < a.nb; i++) {
                int c = a.bottom[i];
                if (c < cTop || c > cBottom || c - r.top < self.minH) continue;
                int ad = Math.abs(c - r.bottom);
                if (ad < bestAbs) { bestAbs = ad; bestCand = c; }
            }
            if (bestAbs <= th) { r.bottom = bestCand; gy = bestCand; }
        }
        out[0] = gx; out[1] = gy;
    }

    // ── touch handling ──────────────────────────────────────────────────────

    private static final class Interaction {
        Entry e;
        int mode = M_DRAG;
        int button;           // 1=min, 2=max/restore, 3=fullscreen, 4=close; 0=not a button
        float downX, downY;
        final Rect start = new Rect();
        boolean started;
        long lastTouchAt;
    }

    /**
     * A finger/pen reports no mouse button (0) and the left button reports PRIMARY.
     * Secondary (right), tertiary (middle) and side buttons must never be mistaken for
     * the primary press by the window chrome: before v20.5.2 a right-click on a title
     * bar button closed/minimised the window, a right-click on the bar could drag it,
     * and a right-click on the fullscreen exit pill restored the window.
     */
    private static boolean primaryPointer(MotionEvent ev) {
        int buttons = ev.getButtonState();
        return buttons == 0 || (buttons & MotionEvent.BUTTON_PRIMARY) != 0;
    }

    private static boolean barTouch(Entry e, TitleBarView bar, MotionEvent ev) {
        int action = ev.getActionMasked();
        float rawX = ev.getRawX(), rawY = ev.getRawY();
        if (interaction != null) interaction.lastTouchAt = SystemClock.uptimeMillis();
        if (action == MotionEvent.ACTION_DOWN) {
            if (!primaryPointer(ev)) return true;
            if (interaction != null) return false;
            Interaction d = new Interaction();
            d.e = e;
            d.lastTouchAt = SystemClock.uptimeMillis();
            d.downX = rawX;
            d.downY = rawY;
            d.start.set(e.bounds);
            float vx = ev.getX(), vy = ev.getY();
            int w = Math.max(1, bar.getWidth());
            int h = Math.max(1, bar.getHeight());
            float bw = buttonWidth(w, h);
            float bx0 = w - 5 * bw;
            if (vx >= bx0) {
                int idx = (int) ((vx - bx0) / bw);
                if (idx < 0) idx = 0;
                if (idx > 4) idx = 4;
                d.button = idx + 1;
            } else if (!barAtBottom && vy <= topEdgePx) {
                if (vx <= cornerPx) d.mode = M_TOP_LEFT;
                else if (vx >= w - cornerPx) d.mode = M_TOP_RIGHT;
                else d.mode = M_TOP;
            } else {
                d.mode = M_DRAG;
            }
            interaction = d;
            bar.pressedButton = d.button;
            bar.invalidate();
            return true;
        }
        Interaction d = interaction;
        if (d == null || d.e != e) return false;
        if (action == MotionEvent.ACTION_MOVE) {
            if (d.button != 0) return true;
            if (!d.started) {
                float dx = rawX - d.downX, dy = rawY - d.downY;
                float slop = Math.max(8f, density * 7f);
                if (Math.hypot(dx, dy) < slop) return true;
                d.started = true;
                if (d.mode == M_DRAG && e.maximized) {
                    // Dragging a maximised window restores it under the pointer first.
                    Rect r = e.maxRestore != null ? new Rect(e.maxRestore) : defaultRestore(e);
                    fitIntoWorkArea(e, r);
                    int left = Math.round(rawX - r.width() / 2f);
                    // Top bar: content starts half a bar below the pointer. Bottom bar:
                    // content ends half a bar above the pointer.
                    int top = barAtBottom
                            ? Math.round(rawY - r.height() - barPx / 2f)
                            : Math.round(rawY + barPx / 2f);
                    r.offsetTo(left, top);
                    fitIntoWorkArea(e, r);
                    e.maximized = false;
                    e.maxRestore = null;
                    d.start.set(r);
                    d.downX = rawX;
                    d.downY = rawY;
                    applyLive(e, r);
                    return true;
                }
            }
            Rect r = new Rect(d.start);
            int[] guides = new int[]{GUIDE_NONE, GUIDE_NONE};
            if (d.mode == M_DRAG) {
                r.offset(Math.round(rawX - d.downX), Math.round(rawY - d.downY));
                fitIntoWorkArea(e, r);
                snapDrag(e, r, guides);
            } else {
                resizeDelta(r, d.mode, rawX - d.downX, rawY - d.downY);
                clampResize(e, r, d.mode);
                snapResize(e, r, d.mode, guides);
                clampResize(e, r, d.mode);
            }
            showGuides(guides[0], guides[1]);
            applyLive(e, r);
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            interaction = null;
            hideGuides();
            if (d.button != 0) {
                bar.pressedButton = 0;
                bar.invalidate();
                if (action == MotionEvent.ACTION_UP) {
                    float vx = ev.getX();
                    int w = Math.max(1, bar.getWidth());
                    int h = Math.max(1, bar.getHeight());
                    float bw = buttonWidth(w, h);
                    float bx0 = w - 5 * bw;
                    int idx = (int) ((vx - bx0) / bw);
                    int want = d.button - 1;
                    if (vx >= bx0 && idx == want) performButton(e, want);
                }
                return true;
            }
            if (d.started) {
                e.maximized = false;
                e.maxRestore = null;
                finishGeometry(e);
            } else if (action == MotionEvent.ACTION_UP && d.mode == M_DRAG) {
                long now = SystemClock.uptimeMillis();
                if (now - e.lastTapAt < 320 && e.lastTapTask == e.taskId) {
                    e.lastTapAt = 0;
                    toggleMaximize(e);
                } else {
                    e.lastTapAt = now;
                    e.lastTapTask = e.taskId;
                }
            }
            return true;
        }
        return true;
    }

    private static boolean edgeTouch(Entry e, int mode, MotionEvent ev) {
        int action = ev.getActionMasked();
        float rawX = ev.getRawX(), rawY = ev.getRawY();
        // v18: keep the watchdog lease alive for edge drags too. Without this the
        // 150 ms reconciliation poll saw lastTouchAt=0, dropped the interaction mid-drag,
        // and every remaining MOVE was ignored — the edge grip "never caught".
        if (interaction != null) interaction.lastTouchAt = SystemClock.uptimeMillis();
        if (action == MotionEvent.ACTION_DOWN) {
            if (!primaryPointer(ev)) return true;
            if (interaction != null) return false;
            // Bottom strip doubles as bottom-left / bottom-right corner when near the ends.
            int actualMode = mode;
            if (mode == M_BOTTOM) {
                float vx = ev.getX();
                int w = Math.max(1, e.bottomEdge != null ? e.bottomEdge.getWidth() : e.bounds.width());
                if (vx <= cornerPx) actualMode = M_BOTTOM_LEFT;
                else if (vx >= w - cornerPx) actualMode = M_BOTTOM_RIGHT;
            } else if (mode == M_TOP) {
                float vx = ev.getX();
                int w = Math.max(1, e.topEdge != null ? e.topEdge.getWidth() : e.bounds.width());
                if (vx <= cornerPx) actualMode = M_TOP_LEFT;
                else if (vx >= w - cornerPx) actualMode = M_TOP_RIGHT;
            }
            Interaction d = new Interaction();
            d.e = e;
            d.mode = actualMode;
            d.downX = rawX;
            d.downY = rawY;
            d.start.set(e.bounds);
            d.lastTouchAt = SystemClock.uptimeMillis();
            interaction = d;
            return true;
        }
        Interaction d = interaction;
        if (d == null || d.e != e) return false;
        if (action == MotionEvent.ACTION_MOVE) {
            if (!d.started) {
                float dx = rawX - d.downX, dy = rawY - d.downY;
                if (Math.hypot(dx, dy) < Math.max(6f, density * 4f)) return true;
                d.started = true;
            }
            Rect r = new Rect(d.start);
            int[] guides = new int[]{GUIDE_NONE, GUIDE_NONE};
            resizeDelta(r, d.mode, rawX - d.downX, rawY - d.downY);
            clampResize(e, r, d.mode);
            snapResize(e, r, d.mode, guides);
            clampResize(e, r, d.mode);
            showGuides(guides[0], guides[1]);
            applyLive(e, r);
            return true;
        }
        if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            interaction = null;
            hideGuides();
            if (d.started) {
                e.maximized = false;
                e.maxRestore = null;
                finishGeometry(e);
            }
            return true;
        }
        return true;
    }

    private static void resizeDelta(Rect r, int mode, float dx, float dy) {
        int ddx = Math.round(dx), ddy = Math.round(dy);
        if (mode == M_LEFT || mode == M_TOP_LEFT || mode == M_BOTTOM_LEFT) r.left += ddx;
        if (mode == M_RIGHT || mode == M_TOP_RIGHT || mode == M_BOTTOM_RIGHT) r.right += ddx;
        if (mode == M_TOP || mode == M_TOP_LEFT || mode == M_TOP_RIGHT) r.top += ddy;
        if (mode == M_BOTTOM || mode == M_BOTTOM_LEFT || mode == M_BOTTOM_RIGHT) r.bottom += ddy;
    }

    private static void clampResize(Entry e, Rect r, int mode) {
        boolean left = mode == M_LEFT || mode == M_TOP_LEFT || mode == M_BOTTOM_LEFT;
        boolean right = mode == M_RIGHT || mode == M_TOP_RIGHT || mode == M_BOTTOM_RIGHT;
        boolean top = mode == M_TOP || mode == M_TOP_LEFT || mode == M_TOP_RIGHT;
        boolean bottom = mode == M_BOTTOM || mode == M_BOTTOM_LEFT || mode == M_BOTTOM_RIGHT;
        int minTop = contentMinTop();
        if (left) r.left = Math.min(Math.max(r.left, workLeft), r.right - e.minW);
        if (right) r.right = Math.max(Math.min(r.right, workRight), r.left + e.minW);
        if (top) r.top = Math.min(Math.max(r.top, minTop), r.bottom - e.minH);
        if (bottom) r.bottom = Math.max(Math.min(r.bottom, contentMaxBottom()), r.top + e.minH);
        // Whatever happens, never hand WindowManager an empty / inverted rect.
        if (r.right <= r.left) r.right = r.left + e.minW;
        if (r.bottom <= r.top) r.bottom = r.top + e.minH;
    }

    // ── v20: overlay desktop stack save / restore + tile layouts ──────────────

    /** Snapshot visible freeform app tasks (topmost first) while the desktop is still behind them. */
    static synchronized String saveAppStack(int d) {
        savedAppStack.clear();
        try {
            List<Wm.TaskRec> ts = Wm.tasksOnDisplay(d);
            if (ts != null) {
                for (Wm.TaskRec t : ts) {
                    if (!t.visible || t.windowingMode != 5) continue;
                    if (isDesktopTask(t) || isMirrorInputTask(t) || isTaskbarMenuTask(t)) continue;
                    if ("com.zte.mifavor.launcher".equals(t.pkg)) continue;
                    savedAppStack.add(t.taskId);
                }
            }
        } catch (Throwable e) {
            log("stack save failed: " + e);
        }
        log("stack saved " + savedAppStack);
        return "OK " + savedAppStack.size();
    }

    /**
     * Raise the saved app windows above the desktop again, bottom-most first so their
     * original z-order is preserved. With {@code keepNew}, a task that appeared since the
     * save (the app launched from the overlay drawer) is raised last and stays on top.
     */
    static synchronized String restoreAppStack(int d, boolean keepNew) {
        int moved = 0;
        try {
            List<Wm.TaskRec> cur = Wm.tasksOnDisplay(d);
            Integer newTop = null;
            if (keepNew && cur != null) {
                for (Wm.TaskRec t : cur) {
                    if (!t.visible || t.windowingMode != 5) continue;
                    if (isDesktopTask(t) || isMirrorInputTask(t) || isTaskbarMenuTask(t)) continue;
                    if ("com.zte.mifavor.launcher".equals(t.pkg)) continue;
                    if (savedAppStack.contains(t.taskId)) continue;
                    newTop = t.taskId;
                    break;
                }
            }
            for (int i = savedAppStack.size() - 1; i >= 0; i--) {
                int id = savedAppStack.get(i);
                Wm.TaskRec t = null;
                try { t = Wm.taskById(d, id); } catch (Throwable ignored) {}
                if (t == null || t.token == null) continue;
                try {
                    Object wct = Wm.newTransaction();
                    Wm.reorder(wct, t.token, true);
                    Wm.transition(wct);
                    moved++;
                } catch (Throwable ignored) {
                }
            }
            if (newTop != null) {
                Wm.TaskRec nt = Wm.taskById(d, newTop);
                if (nt != null && nt.token != null) {
                    try {
                        Object wct = Wm.newTransaction();
                        Wm.reorder(wct, nt.token, true);
                        Wm.transition(wct);
                    } catch (Throwable ignored) {
                    }
                }
            }
            log("stack restored moved=" + moved + " keepNew=" + keepNew + " newTop=" + newTop);
        } catch (Throwable e) {
            log("stack restore failed: " + e);
        }
        return "OK " + moved;
    }

    /** Tile/cascade the tracked app windows inside the usable work area (main thread). */
    static void tile(String mode) {
        if (main == null) return;
        main.post(() -> {
            try {
                tileLocked(mode);
            } catch (Throwable t) {
                log("tile failed: " + t);
            }
        });
    }

    private static void tileLocked(String mode) {
        if (!enabled || display == null) return;
        ArrayList<Entry> list = new ArrayList<>();
        final java.util.HashMap<Integer, Rect> spatial = new java.util.HashMap<>();
        try {
            List<Wm.TaskRec> ts = Wm.tasksOnDisplay(displayId);
            if (ts != null) {
                for (Wm.TaskRec t : ts) {
                    if (t.windowingMode != 5 || closingUntil.containsKey(t.taskId)) continue;
                    Entry e = entries.get(t.taskId);
                    if (e == null || e.fullscreen) continue;
                    if (t.token != null) e.token = t.token;
                    spatial.put(t.taskId, new Rect(t.bounds));
                    list.add(e);
                }
            }
        } catch (Throwable t) {
            log("tile list failed: " + t);
            return;
        }
        int n = list.size();
        if (n == 0) return;
        Rect a = contentWork();
        int gap = Math.max(4, Math.round(8 * density));
        int W = a.width(), H = a.height();
        final int rowBand = Math.max(1, H / 2);
        // v20.4: order tiles by where the windows currently are, not by the task stack.
        // cols -> left to right (top to bottom on ties), rows -> top to bottom (left to
        // right on ties), grid/cascade -> reading order: upper half first, then left to right.
        // Previously Wm.tasksOnDisplay order decided the slots, so a left/right pair could be
        // swapped or a grid could reorder a row the user had already arranged.
        list.sort((e1, e2) -> {
            Rect r1 = spatial.get(e1.taskId), r2 = spatial.get(e2.taskId);
            if (r1 == null || r2 == null) return Integer.compare(e1.taskId, e2.taskId);
            int c;
            if ("cols".equals(mode)) {
                c = Integer.compare(r1.centerX(), r2.centerX());
                if (c != 0) return c;
                c = Integer.compare(r1.centerY(), r2.centerY());
                if (c != 0) return c;
            } else if ("rows".equals(mode)) {
                c = Integer.compare(r1.centerY(), r2.centerY());
                if (c != 0) return c;
                c = Integer.compare(r1.centerX(), r2.centerX());
                if (c != 0) return c;
            } else {
                c = Integer.compare(r1.top / rowBand, r2.top / rowBand);
                if (c != 0) return c;
                c = Integer.compare(r1.centerX(), r2.centerX());
                if (c != 0) return c;
                c = Integer.compare(r1.top, r2.top);
                if (c != 0) return c;
            }
            return Integer.compare(e1.taskId, e2.taskId);
        });
        Log.i(TAG, "tile order mode=" + mode + " ids=" + list.stream()
                .map(x -> String.valueOf(x.taskId)).collect(java.util.stream.Collectors.joining(",")));
        int step = Math.max(16, Math.round(30 * density));
        for (int i = 0; i < n; i++) {
            Entry e = list.get(i);
            Rect r;
            if ("cols".equals(mode)) {
                int w = (W - gap * (n - 1)) / n;
                int x = a.left + i * (w + gap);
                if (i == n - 1) w = a.right - x;
                r = new Rect(x, a.top, x + w, a.bottom);
            } else if ("rows".equals(mode)) {
                int h = (H - gap * (n - 1)) / n;
                int y = a.top + i * (h + gap);
                if (i == n - 1) h = a.bottom - y;
                r = new Rect(a.left, y, a.right, y + h);
            } else if ("grid".equals(mode)) {
                int cols = n <= 1 ? 1 : 2;
                int rows = (n + cols - 1) / cols;
                int cw = (W - gap * (cols - 1)) / cols;
                int ch = (H - gap * (rows - 1)) / rows;
                int col = i % cols, row = i / cols;
                int x = a.left + col * (cw + gap);
                int y = a.top + row * (ch + gap);
                r = new Rect(x, y, x + cw, y + ch);
            } else { // cascade
                int w = Math.min(W, Math.round(W * 0.72f));
                int h = Math.min(H, Math.round(H * 0.76f));
                int spanX = Math.max(0, W - w);
                int spanY = Math.max(0, H - h);
                int offX = n == 1 ? spanX / 2 : (spanX * i) / Math.max(1, n - 1);
                int offY = n == 1 ? spanY / 2 : (spanY * i) / Math.max(1, n - 1);
                if (spanX > step * Math.max(0, n - 1)) offX = (spanX - step * (n - 1)) / 2 + step * i;
                r = new Rect(a.left + offX, a.top + offY, a.left + offX + w, a.top + offY + h);
            }
            fitIntoWorkArea(e, r);
            e.maximized = false;
            e.maxRestore = null;
            e.ignorePollUntil = SystemClock.uptimeMillis() + IGNORE_MS;
            applyAnimated(e, r);
            layoutOverlays(e);
        }
        log("tiled n=" + n + " mode=" + mode);
    }

    // ── logging ─────────────────────────────────────────────────────────────

    static void log(String msg) {
        Log.i(TAG, msg);
        System.out.println("chrome: " + msg);
    }

    private static void logThrottled(String msg) {
        long now = SystemClock.uptimeMillis();
        if (now - lastOverlayErrorLog < 3000L) return;
        lastOverlayErrorLog = now;
        log(msg);
    }
}
