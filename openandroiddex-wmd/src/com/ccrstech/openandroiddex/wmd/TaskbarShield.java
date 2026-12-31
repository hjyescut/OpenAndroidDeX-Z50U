package com.ccrstech.openandroiddex.wmd;

import android.content.Context;
import android.graphics.PixelFormat;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

import java.io.PrintWriter;
import java.util.Locale;

/**
 * Transparent shell-uid touch catcher over the external display's taskbar strip.
 *
 * MyOS draws its freeform apps above the desktop task (including its taskbar), but a
 * TYPE_STATUS_BAR_PANEL owned by wmd sits above the apps. Instead of raising the opaque
 * desktop task (which hides every freeform window on MyOS), touches caught here are
 * forwarded over a dedicated loopback connection to the launcher's taskbar view and
 * dispatched there directly.
 */
final class TaskbarShield {
    private static View view;
    private static WindowManager wm;
    private static int curX, curY, curW, curH;

    private static volatile PrintWriter sink;

    private TaskbarShield() {}

    /** Called from a TASKBAR_INPUT connection thread. */
    static void setSink(PrintWriter out) {
        sink = out;
    }

    static void clearSink(PrintWriter out) {
        if (sink == out) sink = null;
    }

    private static void emit(String line) {
        PrintWriter out = sink;
        if (out == null) return;
        try {
            out.println(line);
            out.flush();
        } catch (Throwable t) {
            sink = null;
        }
    }

    /** Must run on the WindowChrome main thread. */
    static void update(Context ctx, WindowManager manager, int displayId,
                       int x, int y, int w, int h, boolean active) {
        if (!active) {
            remove(manager);
            return;
        }
        if (ctx == null || manager == null) return;
        try {
            if (view == null || wm != manager) {
                remove(wm);
                wm = manager;
                view = new ShieldView(ctx);
                view.setBackgroundColor(0x00000000);
                view.setClickable(true);
                view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                        Math.max(1, w), Math.max(1, h),
                        WindowChrome.TYPE_STATUS_BAR_PANEL,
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
                lp.setTitle("OADTaskbarShield-" + displayId);
                wm.addView(view, lp);
                curX = x; curY = y; curW = w; curH = h;
            } else if (curX != x || curY != y || curW != w || curH != h) {
                WindowManager.LayoutParams lp = (WindowManager.LayoutParams) view.getLayoutParams();
                lp.x = x;
                lp.y = y;
                lp.width = Math.max(1, w);
                lp.height = Math.max(1, h);
                wm.updateViewLayout(view, lp);
                curX = x; curY = y; curW = w; curH = h;
            }
        } catch (Throwable t) {
            WindowChrome.log("taskbar shield: " + t);
            remove(manager);
        }
    }

    static void hide() {
        remove(wm);
    }

    private static void remove(WindowManager manager) {
        View v = view;
        WindowManager m = manager != null ? manager : wm;
        view = null;
        wm = null;
        if (v == null || m == null) return;
        try {
            m.removeViewImmediate(v);
        } catch (Throwable ignored) {
        }
    }

    private static final class ShieldView extends View {
        ShieldView(Context c) {
            super(c);
            setWillNotDraw(true);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            String kind;
            switch (action) {
                case MotionEvent.ACTION_DOWN: kind = "D"; break;
                case MotionEvent.ACTION_MOVE: kind = "M"; break;
                case MotionEvent.ACTION_UP: kind = "U"; break;
                case MotionEvent.ACTION_CANCEL: kind = "C"; break;
                default: return true;
            }
            // v20.5.2: carry the mouse button state (MotionEvent.BUTTON_*). The old
            // D/M/U/C-only stream made the launcher rebuild every shield event as a
            // plain finger touch, so a right-click on a taskbar tile arrived as a
            // left-click and could never open the tile's context menu.
            emit(String.format(Locale.US, "%s %.2f %.2f %d %d", kind, ev.getX(), ev.getY(),
                    SystemClock.uptimeMillis(), ev.getButtonState()));
            return true;
        }
    }
}
