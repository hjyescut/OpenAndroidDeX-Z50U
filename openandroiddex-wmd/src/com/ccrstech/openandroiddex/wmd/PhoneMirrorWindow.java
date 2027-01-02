package com.ccrstech.openandroiddex.wmd;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceControl;
import android.view.View;
import android.view.WindowManager;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * v20.30: 手机屏幕镜像窗口 — the phone's own display mirrored live into a movable,
 * resizable, touch-interactive floating window on the OAD desktop (TV mode).
 *
 * <p>The window is one shell-trusted {@code TYPE_STATUS_BAR_PANEL} overlay owned by wmd:
 * a single custom View (not a ViewGroup — ViewRootImpl's autofill helper calls
 * getSystemService on a ViewGroup's first child and would crash this app_process without a
 * registered Application; a plain View short-circuits it, the same reason WindowChrome's
 * bars are plain Views), drawn as shapes only. The phone picture is a separate
 * SurfaceControl layer at {@link #LAYER_Z} over the content rect: {@link ScreenMirror}
 * mirrors display 0 into that layer's Surface (same SurfaceFlinger path as full mirror
 * mode; no MediaProjection dialog, no phone display change). The overlay window sits
 * beneath the picture for input: touching the picture injects the ScreenInput finger into
 * display 0, the title bar moves the window, the edges / bottom-right grip resize it, and
 * the close glyph closes it.
 *
 * <p>The enabled state and bounds persist in {@code /data/local/tmp/oadx-mirrorwin}; the
 * window shows only in TV mode (full mirror mode hides it, returning to TV restores it).
 */
final class PhoneMirrorWindow {
    private static final String STATE_FILE = "/data/local/tmp/oadx-mirrorwin";
    private static final int LAYER_Z = 100_000;

    private static volatile boolean enabled;
    private static volatile boolean shown;
    private static volatile boolean touchSuspended;
    private static boolean loaded;
    private static boolean mirrorMode;
    private static boolean chromePaused;

    private static Handler main;
    private static Context ctx;
    private static WindowManager wm;
    private static int displayId = -1;
    private static int dispW, dispH;
    private static float density = 1.5f;

    private static int rx, ry, rw, rh;
    private static View root;
    private static WindowManager.LayoutParams lp;
    private static ScreenMirror mirror;
    private static SurfaceControl layer;
    private static Surface layerSurface;
    private static int layerW, layerH;
    private static int contentX, contentY, contentW, contentH;
    private static int phoneW, phoneH;
    private static int lastPw, lastPh, lastRot;
    private static boolean tickRunning;
    private static int titleH, edgePx, cornerPx, minW, minH;

    private PhoneMirrorWindow() {
    }

    private static void log(String s) {
        System.out.println("mirror win: " + s);
        System.out.flush();
    }

    /** Ignore overlay touches while a focus handoff injects its own cancel-press on the desktop. */
    static void setTouchSuspended(boolean on) {
        touchSuspended = on;
    }

    // v20.30: content touches are injected into display 0 on a worker thread AFTER handing
    // the top focused display to the phone (MyOS drops injected touches on an unfocused
    // display). WmDaemon's TempFocus hold also stops PhoneCastBar from bouncing focus back.
    private static final Object TOUCH_LOCK = new Object();
    private static final java.util.ArrayDeque<int[]> touchQueue = new java.util.ArrayDeque<>();
    private static Thread touchWorker;

    private static void enqueuePhoneTouch(int action, int px, int py) {
        synchronized (TOUCH_LOCK) {
            touchQueue.addLast(new int[]{action, px, py});
            if (touchWorker == null) {
                touchWorker = new Thread(PhoneMirrorWindow::touchWorkerLoop, "oad-mirror-touch");
                touchWorker.setDaemon(true);
                touchWorker.start();
            } else {
                TOUCH_LOCK.notifyAll();
            }
        }
    }

    private static void touchWorkerLoop() {
        boolean down = false;
        while (true) {
            int[] ev;
            synchronized (TOUCH_LOCK) {
                while (touchQueue.isEmpty()) {
                    try {
                        TOUCH_LOCK.wait(2000);
                    } catch (InterruptedException ignored) {
                    }
                    if (touchQueue.isEmpty() && root == null) {
                        touchWorker = null;
                        return;
                    }
                }
                ev = touchQueue.pollFirst();
            }
            int a = ev[0], px = ev[1], py = ev[2];
            try {
                if (a == MotionEvent.ACTION_DOWN) {
                    if (!down) {
                        down = true;
                        WmDaemon.tempFocusBegin("mirror", 0);
                    }
                    DisplayMirror.phoneMirrorPointer(true, px, py);
                } else if (a == MotionEvent.ACTION_MOVE) {
                    if (down) DisplayMirror.phoneMirrorPointer(true, px, py);
                } else {
                    if (down) {
                        if (a == MotionEvent.ACTION_CANCEL) {
                            DisplayMirror.phoneMirrorCancel();
                        } else {
                            DisplayMirror.phoneMirrorPointer(false, px, py);
                        }
                        down = false;
                        WmDaemon.tempFocusEnd("mirror");
                    }
                }
            } catch (Throwable t) {
                log("touch forward: " + t);
                if (down) {
                    down = false;
                    try { WmDaemon.tempFocusEnd("mirror"); } catch (Throwable ignored) { }
                }
            }
        }
    }

    private static int dp(float v) {
        return Math.max(1, Math.round(v * density));
    }

    // ── state / persistence ─────────────────────────────────────────────────

    private static synchronized void ensureLoadedLocked() {
        if (loaded) return;
        loaded = true;
        try {
            File f = new File(STATE_FILE);
            if (!f.exists()) return;
            byte[] buf = new byte[(int) Math.min(256, f.length())];
            FileInputStream in = new FileInputStream(f);
            try {
                int n = in.read(buf);
                if (n <= 0) return;
                String[] a = new String(buf, 0, n).trim().split("\\s+");
                if (a.length < 1) return;
                enabled = "1".equals(a[0]);
                if (a.length >= 5) {
                    rx = Integer.parseInt(a[1]);
                    ry = Integer.parseInt(a[2]);
                    rw = Integer.parseInt(a[3]);
                    rh = Integer.parseInt(a[4]);
                }
            } finally {
                try { in.close(); } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) {
        }
    }

    private static synchronized void saveLocked() {
        try {
            String s = enabled
                    ? ("1 " + rx + " " + ry + " " + rw + " " + rh + "\n")
                    : "0\n";
            FileOutputStream out = new FileOutputStream(STATE_FILE);
            try {
                out.write(s.getBytes("UTF-8"));
            } finally {
                try { out.close(); } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) {
        }
    }

    /** CASTSTATE suffix: whether the user switch is on. */
    static String castState() {
        ensureLoadedLocked();
        return " mirrorWin=" + (enabled ? 1 : 0);
    }

    // ── commands (socket thread) / lifecycle (main thread) ──────────────────

    /** "MIRRORWIN 0|1" — enable/disable the phone mirror window. */
    static synchronized String setEnabled(boolean on) {
        ensureLoadedLocked();
        enabled = on;
        saveLocked();
        Handler h = main != null ? main : WindowChrome.handler();
        if (h != null) {
            h.post(() -> {
                synchronized (PhoneMirrorWindow.class) {
                    if (enabled) {
                        if (!mirrorMode && !chromePaused && displayId > 0 && wm != null) {
                            showLocked();
                        }
                    } else {
                        removeWindowLocked("toggle off");
                    }
                }
            });
        }
        log("switch " + (on ? "on" : "off"));
        return "OK " + (on ? 1 : 0);
    }

    /** WindowChrome armed chrome on the external display (main thread). */
    static synchronized void onDisplayReady(int id) {
        main = WindowChrome.handler();
        ctx = WindowChrome.displayCtx();
        wm = WindowChrome.chromeWm();
        dispW = WindowChrome.chromeRealW();
        dispH = WindowChrome.chromeRealH();
        density = WindowChrome.densityPx();
        displayId = id;
        chromePaused = false;
        ensureLoadedLocked();
        log("display ready " + id + " " + dispW + "x" + dispH + " density=" + density);
        if (enabled && !mirrorMode) showLocked();
    }

    /** WindowChrome lost the display (main thread). */
    static synchronized void onDisplayLost(int id) {
        if (id >= 0 && displayId >= 0 && id != displayId) return;
        removeWindowLocked("display lost");
        displayId = -1;
        wm = null;
        ctx = null;
        dispW = dispH = 0;
    }

    /** Keyguard / display off pause and resume from WindowChrome (main thread). */
    static synchronized void onChromePause(boolean paused) {
        if (chromePaused == paused) return;
        chromePaused = paused;
        if (paused) {
            removeWindowLocked("display paused");
        } else if (enabled && !mirrorMode && displayId > 0 && wm != null) {
            showLocked();
        }
    }

    /** DisplayMirror entered/left full mirror mode (socket thread). */
    static void setMirrorMode(boolean on) {
        Handler h = WindowChrome.handler();
        if (h == null) {
            mirrorMode = on;
            return;
        }
        h.post(() -> {
            synchronized (PhoneMirrorWindow.class) {
                if (mirrorMode == on) return;
                mirrorMode = on;
                if (on) {
                    removeWindowLocked("mirror mode");
                } else if (enabled && !chromePaused && displayId > 0 && wm != null) {
                    showLocked();
                }
            }
        });
    }

    // ── window geometry (main thread) ───────────────────────────────────────

    private static void defaultBoundsLocked() {
        int th = dp(40f);
        int contentH = Math.round(dispH * 0.60f);
        int contentW = Math.max(1, Math.round(contentH * 1116f / 2480f));
        rw = contentW + 2 * dp(12f);
        rh = contentH + th + dp(12f);
        rx = Math.max(0, dispW - rw - dp(24f));
        ry = Math.max(0, (dispH - rh) / 2);
    }

    private static void clampBoundsLocked() {
        minW = dp(180f);
        minH = dp(260f);
        if (rw <= 0 || rh <= 0) defaultBoundsLocked();
        rw = Math.max(minW, Math.min(rw, Math.max(minW, dispW)));
        rh = Math.max(minH, Math.min(rh, Math.max(minH, dispH)));
        rx = Math.max(0, Math.min(rx, Math.max(0, dispW - rw)));
        ry = Math.max(0, Math.min(ry, Math.max(0, dispH - rh)));
    }

    private static void computeContentRectLocked() {
        contentX = rx + edgePx;
        contentY = ry + titleH;
        contentW = Math.max(1, rw - 2 * edgePx);
        contentH = Math.max(1, rh - titleH - edgePx);
    }

    private static void showLocked() {
        if (root != null || wm == null || ctx == null || displayId <= 0 || dispW <= 0 || dispH <= 0) {
            return;
        }
        titleH = dp(40f);
        edgePx = dp(12f);
        cornerPx = dp(28f);
        clampBoundsLocked();
        computeContentRectLocked();
        MirrorView v = new MirrorView(ctx);
        v.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        root = v;
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                rw, rh,
                WindowChrome.TYPE_STATUS_BAR_PANEL,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.LEFT;
        p.x = rx;
        p.y = ry;
        p.packageName = "com.android.shell";
        p.setTitle("OAD Phone Mirror Window");
        lp = p;
        try {
            wm.addView(root, p);
            shown = true;
        } catch (Throwable t) {
            log("show failed: " + t);
            root = null;
            shown = false;
            return;
        }
        ensureLayerLocked();
        saveLocked();
        log("shown display=" + displayId + " " + rx + "," + ry + " " + rw + "x" + rh
                + " content=" + contentW + "x" + contentH);
        if (!tickRunning) {
            tickRunning = true;
            if (main != null) main.postDelayed(TICK, 1000);
        }
    }

    private static void releaseLayerLocked() {
        if (mirror != null) {
            try { mirror.hide(); } catch (Throwable ignored) { }
            mirror = null;
        }
        if (layerSurface != null) {
            try { layerSurface.release(); } catch (Throwable ignored) { }
            layerSurface = null;
        }
        if (layer != null) {
            try { layer.release(); } catch (Throwable ignored) { }
            layer = null;
        }
        layerW = layerH = 0;
        phoneW = phoneH = 0;
        lastPw = lastPh = lastRot = 0;
    }

    private static void removeWindowLocked(String why) {
        if (root == null) {
            shown = false;
            return;
        }
        releaseLayerLocked();
        try {
            if (wm != null) wm.removeView(root);
        } catch (Throwable ignored) {
        }
        root = null;
        lp = null;
        shown = false;
        log("hidden (" + why + ")");
    }

    private static void closeFromWindowLocked() {
        synchronized (PhoneMirrorWindow.class) {
            enabled = false;
            saveLocked();
            removeWindowLocked("closed by user");
        }
        log("switch off (window close)");
    }

    private static void applyGeometryLocked() {
        if (root == null || wm == null || lp == null) return;
        computeContentRectLocked();
        lp.x = rx;
        lp.y = ry;
        lp.width = rw;
        lp.height = rh;
        try {
            wm.updateViewLayout(root, lp);
        } catch (Throwable ignored) {
        }
        if (layer != null && layerW == contentW && layerH == contentH) {
            try {
                SurfaceControl.Transaction t = new SurfaceControl.Transaction();
                t.setPosition(layer, contentX, contentY);
                t.apply();
            } catch (Throwable ignored) {
            }
        } else if (layer != null && main != null) {
            main.removeCallbacks(SYNC_LAYER);
            main.postDelayed(SYNC_LAYER, 70);
        }
    }

    private static void syncLayerNowLocked() {
        if (root == null) return;
        if (main != null) main.removeCallbacks(SYNC_LAYER);
        computeContentRectLocked();
        if (layer != null && layerW == contentW && layerH == contentH) {
            try {
                SurfaceControl.Transaction t = new SurfaceControl.Transaction();
                t.setPosition(layer, contentX, contentY);
                t.apply();
            } catch (Throwable ignored) {
            }
        } else {
            ensureLayerLocked();
        }
    }

    private static final Runnable SYNC_LAYER = new Runnable() {
        @Override
        public void run() {
            synchronized (PhoneMirrorWindow.class) {
                if (root != null) syncLayerNowLocked();
            }
        }
    };

    /** Own the SurfaceControl picture layer for the current content rect (main thread). */
    private static void ensureLayerLocked() {
        if (contentW <= 0 || contentH <= 0) return;
        if (layer != null && layerW == contentW && layerH == contentH) {
            try {
                SurfaceControl.Transaction t = new SurfaceControl.Transaction();
                t.setPosition(layer, contentX, contentY);
                t.apply();
            } catch (Throwable ignored) {
            }
            return;
        }
        int stack = DisplayMirror.externalLayerStack();
        if (stack <= 0) {
            log("no layer stack yet, retry layer");
            if (main != null) {
                main.removeCallbacks(SYNC_LAYER);
                main.postDelayed(SYNC_LAYER, 300);
            }
            return;
        }
        releaseLayerLocked();
        SurfaceControl l = null;
        Surface s = null;
        try {
            l = new SurfaceControl.Builder()
                    .setName("OAD phone mirror window")
                    .setBufferSize(contentW, contentH)
                    .setFormat(PixelFormat.RGBA_8888)
                    .setOpaque(true)
                    .setHidden(true)
                    .build();
            s = new Surface(l);
            SurfaceControl.Transaction t = new SurfaceControl.Transaction();
            try {
                Refl.callSig(t, "setLayerStack",
                        new Class<?>[]{SurfaceControl.class, int.class}, l, stack);
            } catch (Throwable ignored) {
            }
            if (Refl.hasMethod(t.getClass(), "setTrustedOverlay",
                    SurfaceControl.class, boolean.class)) {
                Refl.callSig(t, "setTrustedOverlay",
                        new Class<?>[]{SurfaceControl.class, boolean.class}, l, true);
            }
            t.setLayer(l, LAYER_Z);
            t.setPosition(l, contentX, contentY);
            t.setVisibility(l, true);
            t.apply();
        } catch (Throwable e) {
            try { if (s != null) s.release(); } catch (Throwable ignored) { }
            try { if (l != null) l.release(); } catch (Throwable ignored) { }
            log("layer refused: " + e);
            return;
        }
        layer = l;
        layerSurface = s;
        layerW = contentW;
        layerH = contentH;
        if (mirror == null) mirror = new ScreenMirror();
        updatePictureLocked();
    }

    private static void updatePictureLocked() {
        if (mirror == null || layerSurface == null || !layerSurface.isValid()
                || layerW <= 0 || layerH <= 0) return;
        try {
            PhoneScreen ps = PhoneScreen.now();
            Rect d = fitIn(ps.width, ps.height, layerW, layerH);
            mirror.showFitted(ps, layerSurface, layerW, layerH, d);
            phoneW = ps.width;
            phoneH = ps.height;
            lastPw = ps.width;
            lastPh = ps.height;
            lastRot = ps.rot;
            DisplayMirror.phoneScreenDims(ps.width, ps.height);
            log("picture " + ps.width + "x" + ps.height + " in " + layerW + "x" + layerH
                    + " dest=" + d.left + "," + d.top + "," + d.right + "," + d.bottom);
        } catch (Throwable t) {
            log("picture failed: " + t);
        }
    }

    // ── the window's single view: shapes + all touch gestures ───────────────

    private static final class MirrorView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int mode = -1;       // 0 drag, 1 left, 2 right, 3 top, 4 bottom, 5 corner, 6 close, 7 phone
        private float downRawX, downRawY;
        private int startX, startY, startW, startH;
        private int lastPx, lastPy;

        MirrorView(Context c) {
            super(c);
            setWillNotDraw(false);
            setClickable(true);
            setBackgroundColor(0x00000000);
        }

        @Override
        protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            // whole window dark (visible border around the picture layer)
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFF10151D);
            c.drawRect(0, 0, w, h, p);
            // title bar
            p.setColor(0xF01B2230);
            c.drawRect(0, 0, w, titleH, p);
            // phone glyph left
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1.5f, dp(1.3f)));
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            p.setColor(0xFF9FB6D8);
            float gx = dp(12f), gy = (titleH - dp(16f)) / 2f;
            c.drawRoundRect(new RectF(gx, gy, gx + dp(10f), gy + dp(16f)),
                    dp(2.2f), dp(2.2f), p);
            c.drawLine(gx + dp(3.5f), gy + dp(13.5f),
                    gx + dp(6.5f), gy + dp(13.5f), p);
            // drag affordance dots in the middle
            p.setStyle(Paint.Style.FILL);
            p.setColor(0xFF6C7F99);
            for (int i = -1; i <= 1; i++) {
                c.drawCircle(w / 2f + i * dp(5f), titleH / 2f, Math.max(1f, dp(1.15f)), p);
            }
            // close X right
            float cx = w - dp(21f), cy = titleH / 2f, r = dp(5.5f);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(Math.max(1.5f, dp(1.5f)));
            p.setColor(0xFFE8EEF7);
            c.drawLine(cx - r, cy - r, cx + r, cy + r, p);
            c.drawLine(cx + r, cy - r, cx - r, cy + r, p);
            // divider under title bar
            p.setStrokeWidth(1f);
            p.setColor(0x33FFFFFF);
            c.drawLine(0, titleH - 0.5f, w, titleH - 0.5f, p);
            // resize grip in the bottom-right border corner
            p.setColor(0xDDE8EEF7);
            p.setStrokeWidth(Math.max(1.4f, dp(1.2f)));
            for (int i = 0; i < 3; i++) {
                float o = dp(3f) + i * dp(3.2f);
                c.drawLine(w - o, h - edgePx + dp(2f), w - dp(2f), h - o, p);
            }
        }

        private void captureResizeStart(MotionEvent e) {
            downRawX = e.getRawX();
            downRawY = e.getRawY();
            startX = rx;
            startY = ry;
            startW = rw;
            startH = rh;
        }

        @Override
        public boolean onTouchEvent(MotionEvent e) {
            int action = e.getActionMasked();
            if (touchSuspended) {
                mode = -1;
                return true;
            }
            float x = e.getX(), y = e.getY();
            float w = getWidth(), h = getHeight();
            int topEdge = Math.max(6, dp(6f));
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    if (y < titleH) {
                        if (x >= w - dp(42f)) {
                            mode = 6;
                        } else if (y < topEdge) {
                            mode = 3;
                            captureResizeStart(e);
                        } else {
                            mode = 0;
                            downRawX = e.getRawX();
                            downRawY = e.getRawY();
                            startX = rx;
                            startY = ry;
                        }
                    } else if (x < edgePx) {
                        mode = 1;
                        captureResizeStart(e);
                    } else if (x > w - edgePx) {
                        mode = 2;
                        captureResizeStart(e);
                    } else if (y > h - edgePx) {
                        if (x >= w - cornerPx) {
                            mode = 5;
                        } else {
                            mode = 4;
                        }
                        captureResizeStart(e);
                    } else {
                        mode = 7;
                        forwardPhone(e, MotionEvent.ACTION_DOWN);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (mode == 0) {
                        int nx = startX + Math.round(e.getRawX() - downRawX);
                        int ny = startY + Math.round(e.getRawY() - downRawY);
                        rx = Math.max(0, Math.min(nx, Math.max(0, dispW - rw)));
                        ry = Math.max(0, Math.min(ny, Math.max(0, dispH - rh)));
                        applyGeometryLocked();
                    } else if (mode >= 1 && mode <= 5) {
                        dragResize(mode, e);
                    } else if (mode == 7) {
                        forwardPhone(e, MotionEvent.ACTION_MOVE);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (mode == 6 && action == MotionEvent.ACTION_UP
                            && x >= w - dp(42f) && y < titleH) {
                        closeFromWindowLocked();
                    } else if (mode == 0) {
                        synchronized (PhoneMirrorWindow.class) {
                            saveLocked();
                        }
                    } else if (mode >= 1 && mode <= 5) {
                        saveLocked();
                        syncLayerNowLocked();
                    } else if (mode == 7) {
                        forwardPhone(e, action);
                    }
                    mode = -1;
                    return true;
            }
            return true;
        }

        private void dragResize(int m, MotionEvent e) {
            int dx = Math.round(e.getRawX() - downRawX);
            int dy = Math.round(e.getRawY() - downRawY);
            int nx = startX, ny = startY, nw = startW, nh = startH;
            if (m == 1 || m == 5) {
                nx = startX + dx;
                nw = startW - dx;
                if (nw < minW) {
                    nw = minW;
                    nx = startX + startW - minW;
                }
                if (nx < 0) {
                    nx = 0;
                    nw = startX + startW;
                }
            } else if (m == 2 || m == 5) {
                nw = Math.max(minW, Math.min(dispW - startX, startW + dx));
            }
            if (m == 3 || m == 5) {
                ny = startY + dy;
                nh = startH - dy;
                if (nh < minH) {
                    nh = minH;
                    ny = startY + startH - minH;
                }
                if (ny < 0) {
                    ny = 0;
                    nh = startY + startH;
                }
            } else if (m == 4 || m == 5) {
                nh = Math.max(minH, Math.min(dispH - startY, startH + dy));
            }
            rx = nx;
            ry = ny;
            rw = Math.max(minW, Math.min(nw, dispW - nx));
            rh = Math.max(minH, Math.min(nh, dispH - ny));
            applyGeometryLocked();
        }

        private void forwardPhone(MotionEvent e, int action) {
            synchronized (PhoneMirrorWindow.class) {
                if (phoneW <= 0 || phoneH <= 0) return;
                float cx = e.getX() - edgePx;
                float cy = e.getY() - titleH;
                Rect d = fitIn(phoneW, phoneH, contentW, contentH);
                float fx = clamp((cx - d.left) / Math.max(1f, d.width()), 0f, 1f);
                float fy = clamp((cy - d.top) / Math.max(1f, d.height()), 0f, 1f);
                int px = Math.round(fx * (phoneW - 1));
                int py = Math.round(fy * (phoneH - 1));
                lastPx = px;
                lastPy = py;
                enqueuePhoneTouch(action, px, py);
            }
        }
    }

    private static Rect fitIn(int sw, int sh, int dw, int dh) {
        if (sw <= 0 || sh <= 0 || dw <= 0 || dh <= 0) return new Rect(0, 0, dw, dh);
        if ((long) sw * dh > (long) dw * sh) {
            int w = dw;
            int h = Math.max(1, Math.round((float) dw * sh / sw));
            int top = (dh - h) / 2;
            return new Rect(0, top, w, top + h);
        }
        int h = dh;
        int w = Math.max(1, Math.round((float) dh * sw / sh));
        int left = (dw - w) / 2;
        return new Rect(left, 0, left + w, h);
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static final Runnable TICK = new Runnable() {
        @Override
        public void run() {
            synchronized (PhoneMirrorWindow.class) {
                if (root == null) {
                    tickRunning = false;
                    return;
                }
                try {
                    if (layer == null) {
                        ensureLayerLocked();
                    } else {
                        PhoneScreen ps = PhoneScreen.now();
                        if (ps.width != lastPw || ps.height != lastPh || ps.rot != lastRot) {
                            updatePictureLocked();
                        }
                    }
                } catch (Throwable ignored) {
                }
                if (main != null) main.postDelayed(this, 1000);
            }
        }
    };
}
