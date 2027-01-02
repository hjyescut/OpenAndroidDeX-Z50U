package com.ccrstech.openandroiddex.launcher;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * v20.27: the phone-side OAD guard switch shared by the QS tile, the app-icon home
 * ({@link OadPhoneActivity}), the LauncherActivity and {@link OadGuardService}.
 *
 * <p>When on (the default after the first install of this build), a low-key foreground
 * service keeps the launcher process important, re-checks that the accessibility service
 * which hosts the phone cast bar is still enabled, and asks wmd to bring the OAD desktop
 * back whenever it is missing on the external display. The Magisk module's oadctl watcher
 * remains the lower-level safety net; this is what the quick-settings tile's active state
 * actually represents and toggles.
 */
final class OadGuard {
    static final String KEY_GUARD = "oad_guard_enabled";

    private OadGuard() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(LauncherActivity.PREFS, Context.MODE_PRIVATE);
    }

    static boolean isEnabled(Context c) {
        try {
            return prefs(c).getBoolean(KEY_GUARD, true);
        } catch (Throwable t) {
            return true;
        }
    }

    static void setEnabled(Context c, boolean on) {
        try {
            prefs(c).edit().putBoolean(KEY_GUARD, on).apply();
        } catch (Throwable ignored) {
        }
        if (on) start(c);
        else stop(c);
        updateTile(c);
    }

    static void start(Context c) {
        try {
            Intent i = new Intent(c, OadGuardService.class);
            if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i);
            else c.startService(i);
        } catch (Throwable t) {
            DexLog.warn("guard", "cannot start OadGuardService", t);
        }
    }

    static void stop(Context c) {
        try {
            c.stopService(new Intent(c, OadGuardService.class));
        } catch (Throwable ignored) {
        }
    }

    static void resumeIfEnabled(Context c) {
        if (isEnabled(c)) start(c);
    }

    /** Ask SystemUI to re-read the tile's state after the switch changed elsewhere. */
    static void updateTile(Context c) {
        try {
            android.service.quicksettings.TileService.requestListeningState(c,
                    new ComponentName(c, OadTileService.class));
        } catch (Throwable ignored) {
        }
    }
}
