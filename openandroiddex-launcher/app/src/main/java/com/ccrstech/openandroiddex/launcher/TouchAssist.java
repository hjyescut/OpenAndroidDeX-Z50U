package com.ccrstech.openandroiddex.launcher;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * v20.29: 触控辅助 (touch click-assist) switch, shared by the phone 投屏中心,
 * the desktop 投屏中心, CaptionService (which feeds clickable target bounds) and wmd
 * (which routes the external touchscreen through oad-touch + TouchRouter while active).
 *
 * <p>Why: on a high-resolution external monitor (default 2048x1536@213 etc.), some apps
 * draw tiny icons / touch areas. Without changing display DPI or resolution, a tap that
 * lands just outside every clickable control but within ~22dp of a SMALL clickable node
 * (from the accessibility tree) is moved to that node's centre before injection, so the
 * effective hit area of small icons is enlarged. Taps already inside a control, drags,
 * long-presses and multi-touch are untouched.
 */
final class TouchAssist {
    static final String KEY = "touch_assist";

    private TouchAssist() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(LauncherActivity.PREFS, Context.MODE_PRIVATE);
    }

    static boolean isEnabled(Context c) {
        try {
            return prefs(c).getBoolean(KEY, true);
        } catch (Throwable t) {
            return false;
        }
    }

    static void setEnabled(Context c, boolean on) {
        try {
            prefs(c).edit().putBoolean(KEY, on).apply();
        } catch (Throwable ignored) {
        }
        syncToWmd(c);
    }

    /** Push the saved switch state to wmd (called at desktop start / after a toggle). */
    static void syncToWmd(Context c) {
        final boolean on = isEnabled(c);
        Thread t = new Thread(() -> {
            WmClient w = new WmClient();
            try {
                w.touchAssist(on);
            } catch (Throwable ignored) {
            } finally {
                w.shutdown();
            }
        }, "oad-touch-assist");
        t.setDaemon(true);
        t.start();
    }
}
