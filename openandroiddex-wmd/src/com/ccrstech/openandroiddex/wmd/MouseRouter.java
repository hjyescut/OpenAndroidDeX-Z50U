package com.ccrstech.openandroiddex.wmd;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;

import java.io.ByteArrayOutputStream;

/**
 * v11: physical mouse router for the Z50U cast panel's "phone screen" focus.
 *
 * MyOS 13 associates every real pointer (USB/BT mouse) with the wired external
 * display: even with FocusedDisplayId forced to 0, raw REL_X/REL_Y motion keeps
 * moving a hardware cursor on the external panel and its first movement flips
 * the focused display straight back to HDMI. Android 13 offers apps no public
 * API to re-associate an input device with another display.
 *
 * So while focus is on the phone screen and an external display exists, wmd
 * starts the root helper {@code oad-mouse} (shipped by the Magisk module under
 * /data/local/tmp/z50u_openandroiddex). It EVIOCGRABs every evdev mouse (so
 * the ROM's external cursor is frozen and cannot steal focus) and streams
 * "HID dx dy buttons wheel hwheel" to wmd over localhost. wmd keeps a virtual
 * cursor on display 0, draws it with a root SurfaceFlinger layer (PadPointer),
 * and injects hover / press / wheel through AppInput's display-0 injector.
 *
 * v20.2 latency work (the "mouse is very laggy on the phone screen" report):
 *  - Every HID report used to run PhoneScreen.now() (a DisplayManagerGlobal
 *    binder query plus a full reflection walk and supportedModes scan), a
 *    synchronous SurfaceFlinger transaction (PadPointer.moveTo) and a binder
 *    InputManager.injectInputEvent — all serialized on the socket thread.
 *    On a loaded phone (Douyin/Hongguo + system_server at 100% CPU) a stream
 *    of 125–1000 Hz reports backed up in that thread and the cursor visibly
 *    stuttered.
 *  - Now HID lines only accumulate dx/dy/wheel state and wake a dedicated
 *    dispatcher. The dispatcher coalesces motion for ~6 ms and applies at
 *    most one position/input pair per window (~160 Hz), the phone size is
 *    re-read at most twice a second, and button transitions still flush
 *    immediately so a quick click can never be swallowed by coalescing.
 *
 * Switching back to the external display stops the helper: its evdev fds are
 * closed, the ROM's native pointer and acceleration take over again, and the
 * extra arrow on the phone is removed. The helper also exits if wmd dies or
 * closes its socket, so the physical mouse can never stay grabbed with nobody
 * forwarding it.
 */
final class MouseRouter {
    private static final String BIN = "/data/local/tmp/z50u_openandroiddex/oad-mouse";
    private static final String LOG = "/data/local/tmp/z50u_openandroiddex/oad-mouse.log";
    private static final Object OWNER = new Object();
    private static final long COALESCE_MS = 6L;
    private static final long SIZE_CHECK_MS = 500L;

    private static Process proc;
    private static volatile boolean active;
    private static int x, y;
    private static int lastW, lastH;
    private static long lastSizeCheckMs;
    private static int arrowW, arrowH;
    private static byte[] arrowPng;
    private static Thread worker;
    /** v20.24: PadPointer arrow currently drawn on display 0 (shown on first real HID). */
    private static volatile boolean arrowLive;
    /** v20.24: grabbed mouse count reported by oad-mouse; -1 = not reported yet (old helper). */
    private static volatile int mouseCount = -1;

    // Pending input, guarded by MouseRouter.class.
    private static int accDx, accDy, accWheel, accHWheel, accButtons;
    private static boolean dirty;

    private MouseRouter() {
    }

    private static void log(String s) {
        System.out.println("mouse: " + s);
        System.out.flush();
    }

    private static void sh(String cmd) {
        try {
            Process p = new ProcessBuilder("su", "-c", cmd)
                    .redirectErrorStream(true).start();
            p.waitFor();
        } catch (Throwable t) {
            log("sh failed: " + t);
        }
    }

    static boolean active() {
        return active;
    }

    /** v20.24: oad-mouse reports how many mice it currently owns (0 when none/unplugged). */
    static synchronized void mice(int count) {
        if (count < 0) count = 0;
        if (!active) return;
        boolean changed = count != mouseCount;
        mouseCount = count;
        if (changed) log("mice=" + count);
        if (count == 0) hideArrowLocked("no mouse");
    }

    private static void hideArrowLocked(String why) {
        if (arrowLive) log("hide arrow (" + why + ")");
        arrowLive = false;
        try {
            PadPointer.remove(0);
        } catch (Throwable ignored) {
        }
        try {
            AppInput in = WmDaemon.padInput(0);
            in.releaseAll();
            in.left();
        } catch (Throwable ignored) {
        }
    }

    /** Build the same kind of white/black arrow the desktop pointer uses. */
    private static byte[] arrowPng() {
        if (arrowPng != null) return arrowPng;
        int w = 40, h = 40;
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Path p = new Path();
        p.moveTo(4, 3);
        p.lineTo(4, 29);
        p.lineTo(11, 22.5f);
        p.lineTo(16, 34);
        p.lineTo(21, 32);
        p.lineTo(16, 20.5f);
        p.lineTo(26, 20.5f);
        p.close();
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setColor(0xFF101418);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(3.0f);
        stroke.setStrokeJoin(Paint.Join.ROUND);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        c.drawPath(p, stroke);
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(0xFFFFFFFF);
        fill.setStyle(Paint.Style.FILL);
        c.drawPath(p, fill);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        b.compress(Bitmap.CompressFormat.PNG, 100, out);
        b.recycle();
        arrowW = 4;
        arrowH = 3;
        arrowPng = out.toByteArray();
        return arrowPng;
    }

    private static void ensureWorker() {
        if (worker != null) return;
        worker = new Thread(MouseRouter::dispatchLoop, "wmd-mouse-dispatch");
        worker.setDaemon(true);
        worker.start();
    }

    /** Applies accumulated relative motion on display 0. Caller holds MouseRouter.class. */
    private static void applyLocked(int dx, int dy, int buttons, int wheel, int hwheel) {
        long now = SystemClock.uptimeMillis();
        if (lastW <= 0 || lastH <= 0 || now - lastSizeCheckMs >= SIZE_CHECK_MS
                || now < lastSizeCheckMs) {
            lastSizeCheckMs = now;
            try {
                PhoneScreen ps = PhoneScreen.now();
                if (ps.width > 0 && ps.height > 0) {
                    if (ps.width != lastW || ps.height != lastH) {
                        lastW = ps.width;
                        lastH = ps.height;
                        x = Math.min(x, lastW - 1);
                        y = Math.min(y, lastH - 1);
                    }
                }
            } catch (Throwable t) {
                // keep the last known size; the next window tries again
            }
        }
        if (lastW <= 0 || lastH <= 0) return;
        int nx = x + dx;
        int ny = y + dy;
        if (nx < 0) nx = 0;
        if (nx > lastW - 1) nx = lastW - 1;
        if (ny < 0) ny = 0;
        if (ny > lastH - 1) ny = lastH - 1;
        x = nx;
        y = ny;
        int b = buttons & 0x1F;
        try {
            // v20.24: do not draw an arrow at start() before any mouse exists/moves -
            // it used to sit frozen in the middle when no physical mouse was captured.
            if (mouseCount != 0 && !arrowLive) {
                PadPointer.set(OWNER, 0, x, y, 4, 3, arrowPng());
                arrowLive = true;
            }
            if (arrowLive) PadPointer.moveTo(0, x, y);
        } catch (Throwable ignored) {
        }
        try {
            AppInput in = WmDaemon.padInput(0);
            in.pointer(x, y, b, 0);
            if (wheel != 0 || hwheel != 0) {
                in.scroll(x, y, hwheel, wheel, 0);
            }
        } catch (Throwable t) {
            log("inject failed: " + t);
        }
    }

    private static void dispatchLoop() {
        while (true) {
            synchronized (MouseRouter.class) {
                while (!dirty) {
                    try {
                        MouseRouter.class.wait();
                    } catch (InterruptedException e) {
                        return;
                    }
                    if (!active || !dirty) {
                        // stop() cleared state while we waited; keep waiting for next capture
                        if (!dirty) continue;
                    }
                }
            }
            try {
                Thread.sleep(COALESCE_MS);
            } catch (InterruptedException e) {
                return;
            }
            synchronized (MouseRouter.class) {
                if (!active) {
                    dirty = false;
                    accDx = accDy = accWheel = accHWheel = 0;
                    continue;
                }
                if (!dirty) continue; // a button transition already flushed everything
                int dx = accDx, dy = accDy, b = accButtons;
                int wh = accWheel, hw = accHWheel;
                accDx = accDy = accWheel = accHWheel = 0;
                dirty = false;
                applyLocked(dx, dy, b, wh, hw);
            }
        }
    }

    /** Hand the physical pointer to display 0 (only while an external display is attached). */
    static synchronized void start(int externalId) {
        if (externalId <= 0) {
            stopLocked("no external display");
            return;
        }
        ensureWorker();
        if (active) return;
        PhoneScreen ps = PhoneScreen.now();
        if (ps.width <= 0 || ps.height <= 0) {
            log("start: phone size unknown");
            return;
        }
        lastW = ps.width;
        lastH = ps.height;
        lastSizeCheckMs = SystemClock.uptimeMillis();
        x = lastW / 2;
        y = lastH / 2;
        accDx = accDy = accWheel = accHWheel = 0;
        accButtons = 0;
        dirty = false;
        arrowLive = false;
        mouseCount = -1;
        try {
            sh("pkill -TERM -x oad-mouse 2>/dev/null");
            proc = new ProcessBuilder("su", "-c",
                    "exec " + BIN + " 7191 >>" + LOG + " 2>&1")
                    .redirectErrorStream(true).start();
            active = true;
            log("capture started on display 0");
        } catch (Throwable t) {
            active = false;
            PadPointer.remove(0);
            log("capture start failed: " + t);
        }
    }

    /** Give the mouse back to the ROM (external display native pointer). */
    static synchronized void stop() {
        stopLocked("focus changed");
    }

    private static void stopLocked(String why) {
        boolean had = active || proc != null || arrowLive;
        active = false;
        dirty = false;
        mouseCount = -1;
        arrowLive = false;
        accDx = accDy = accWheel = accHWheel = 0;
        try {
            PadPointer.remove(0);
        } catch (Throwable ignored) {
        }
        if (!had) return;
        try {
            AppInput in = WmDaemon.padInput(0);
            in.releaseAll();
            in.left();
        } catch (Throwable ignored) {
        }
        Process p = proc;
        proc = null;
        if (p != null) {
            try {
                p.destroy();
            } catch (Throwable ignored) {
            }
        }
        // Magisk su may fork a shell; make sure the helper itself is gone so
        // EVIOCGRAB is released even if Process.destroy missed it.
        sh("pkill -TERM -x oad-mouse 2>/dev/null");
        log("capture stopped (" + why + ")");
    }

    /**
     * "HID dx dy buttons wheel hwheel" from the root helper. Coordinates are
     * clamped to the current phone display; buttons use MotionEvent.BUTTON_*
     * (1 primary, 2 secondary, 4 tertiary, 8 back, 16 forward).
     */
    static synchronized String hid(int dx, int dy, int buttons, int wheel, int hwheel) {
        if (!active) return "ERR no mouse capture";
        int b = buttons & 0x1F;
        boolean buttonChange = b != accButtons;
        accDx += dx;
        accDy += dy;
        accWheel += wheel;
        accHWheel += hwheel;
        accButtons = b;
        if (buttonChange) {
            // Click transitions must never be collapsed away: flush any pending motion
            // plus this button state synchronously.
            int fdx = accDx, fdy = accDy, fwh = accWheel, fhw = accHWheel;
            accDx = accDy = accWheel = accHWheel = 0;
            dirty = false;
            applyLocked(fdx, fdy, b, fwh, fhw);
            return "OK " + x + " " + y;
        }
        dirty = true;
        MouseRouter.class.notifyAll();
        return "OK " + x + " " + y;
    }
}
