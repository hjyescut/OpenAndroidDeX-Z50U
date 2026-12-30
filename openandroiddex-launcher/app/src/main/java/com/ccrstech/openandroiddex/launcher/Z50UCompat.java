package com.ccrstech.openandroiddex.launcher;

import android.app.Activity;
import android.app.ActivityOptions;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Build;
import android.provider.Settings;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.Window;

import java.lang.reflect.Method;

/**
 * nubia Z50 Ultra (NX712J) / MyOS 13 (Android 13) standalone compatibility.
 *
 * <p>This is the Z50U fork's device glue. Open Android DeX's standalone launcher
 * depends on two settings that a computer normally applies over adb:
 * {@code hidden_api_policy=1} (so {@code setLaunchWindowingMode} can put apps in
 * freeform windows) and the overlay permission. On the Z50U the Magisk module
 * {@code z50u_openandroiddex} applies both at boot; this class is the in-app
 * companion that logs the device profile, repairs the hidden-API policy when the
 * app itself was granted WRITE_SECURE_SETTINGS, and turns silent reflection
 * failures into a diagnostic line instead of a window that mysteriously opens
 * full-screen.
 *
 * <p>Kept deliberately small and Android-13-only in effect: on any other device
 * every method is a no-op with one cheap manufacturer check.
 */
final class Z50UCompat {
    private static final String MANUFACTURER_NUBIA = "nubia";
    private static final String MANUFACTURER_ZTE = "zte";
    private static final String KEY_HIDDEN_API_POLICY = "hidden_api_policy";
    private static final int HIDDEN_API_POLICY_LOG_ONLY = 1;

    private static Method setLaunchWindowingMode;
    private static boolean windowingLookupDone;
    private static boolean windowingFailureLogged;
    private static boolean prepared;

    private Z50UCompat() {
    }

    /** True on a nubia/ZTE phone running MyOS (the Z50U target, also future MyOS ports). */
    static boolean isZteMyOs() {
        String maker = Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.toLowerCase();
        if (!MANUFACTURER_NUBIA.equals(maker) && !MANUFACTURER_ZTE.equals(maker)) return false;
        String display = Build.DISPLAY == null ? "" : Build.DISPLAY;
        String fingerprint = Build.FINGERPRINT == null ? "" : Build.FINGERPRINT;
        return display.startsWith("MyOS") || display.contains("MyOS")
                || fingerprint.contains("/MyOS") || fingerprint.contains("MyOS");
    }

    /**
     * MyOS 13 force-hides {@code TYPE_APPLICATION_OVERLAY} windows on a
     * secondary display: WindowManager marks them
     * {@code mForceHideNonSystemOverlayWindow=true} and they never become
     * visible, while a {@code TYPE_ACCESSIBILITY_OVERLAY} from CaptionService
     * does show. Callers use this to skip app-overlay windows there and take
     * their accessibility-overlay or in-activity path instead.
     */
    static boolean isMyOsSecondaryDisplay(Display display) {
        return isZteMyOs() && display != null
                && display.getDisplayId() != Display.DEFAULT_DISPLAY;
    }

    /**
     * Called once from {@link LauncherActivity#onCreate}. Logs the exact Z50U
     * environment in the OpenDeX logcat timeline and makes sure the hidden-API
     * policy needed for freeform launches is in place.
     */
    static void prepareStandalone(Context context) {
        if (!isZteMyOs()) return;
        if (!prepared) {
            prepared = true;
            DexLog.step("z50u", "MyOS profile: " + Build.MANUFACTURER + " " + Build.MODEL
                    + " / " + Build.DISPLAY + " / Android " + Build.VERSION.RELEASE
                    + " (SDK " + Build.VERSION.SDK_INT + ")");
        }
        ensureHiddenApiPolicy(context);
    }

    /**
     * Set hidden_api_policy=1 when the module granted this app
     * WRITE_SECURE_SETTINGS. The policy is read for every newly started app
     * process; setting it here means a later relaunch of the desktop (or an app it
     * starts after this point) does not need the boot script to have done it first.
     */
    private static void ensureHiddenApiPolicy(Context context) {
        try {
            int current = Settings.Global.getInt(context.getContentResolver(),
                    KEY_HIDDEN_API_POLICY, 0);
            if (current == HIDDEN_API_POLICY_LOG_ONLY) return;
            if (context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                    != PackageManager.PERMISSION_GRANTED) {
                DexLog.warn("z50u", "hidden_api_policy=" + current
                        + "; grant WRITE_SECURE_SETTINGS (module does) for freeform windows");
                return;
            }
            boolean ok = Settings.Global.putInt(context.getContentResolver(),
                    KEY_HIDDEN_API_POLICY, HIDDEN_API_POLICY_LOG_ONLY);
            DexLog.step("z50u", "hidden_api_policy " + current + " -> "
                    + HIDDEN_API_POLICY_LOG_ONLY + (ok ? " (applied)" : " (refused)"));
        } catch (Throwable t) {
            DexLog.warn("z50u", "cannot read/write hidden_api_policy", t);
        }
    }

    /**
     * Put an ActivityOptions into freeform windowing mode through the hidden
     * {@code setLaunchWindowingMode} API. Upstream swallowed every failure here;
     * on a device without hidden_api_policy=1 that produces full-screen windows
     * with no clue why. Cache the Method and log the failure once.
     */
    static void applyFreeformWindowingMode(ActivityOptions opts) {
        try {
            if (!windowingLookupDone) {
                windowingLookupDone = true;
                setLaunchWindowingMode = ActivityOptions.class
                        .getMethod("setLaunchWindowingMode", int.class);
            }
            if (setLaunchWindowingMode == null) throw new NoSuchMethodException("setLaunchWindowingMode");
            setLaunchWindowingMode.invoke(opts, 5 /* WINDOWING_MODE_FREEFORM */);
        } catch (Throwable t) {
            if (!windowingFailureLogged) {
                windowingFailureLogged = true;
                DexLog.warn("z50u", "setLaunchWindowingMode unavailable — windows may open "
                        + "full-screen (hidden_api_policy=1 needed; MyOS 13 SDK "
                        + Build.VERSION.SDK_INT + ")", t);
            }
        }
    }

    private static boolean captionHiddenLogged;

    /**
     * Z50U/MyOS desktop mode (force_desktop_mode_on_external_displays=1) puts
     * EVERY task on the external display into a freeform root task — including
     * our own LauncherActivity when started there without bounds. WMS still
     * reports the activity's windowing mode as fullscreen (so the desktop fills
     * the panel), but PhoneWindow's DecorView sees a freeform display and adds
     * the framework DecorCaptionView (a 64 px black strip with maximize/close
     * above our UI). The desktop draws its own taskbar and never wants that
     * caption.
     *
     * <p>Two layers, both safe and idempotent: (1) set the layout system-UI
     * flags that make DecorView.isFillingScreen() true and ask the hidden
     * updateDecorCaptionStatus() to rebuild its decor; (2) if a framework
     * caption view still exists (older builds / no hidden API), hide it and
     * remove the top padding it imposed on the content sibling. Called on
     * create, resume and configuration change; no-op on the phone display.
     */
    static void hideFreeformCaption(Activity activity) {
        if (activity == null || !isZteMyOs()) return;
        Display display = activity.getDisplay();
        if (display == null || display.getDisplayId() == Display.DEFAULT_DISPLAY) return;
        try {
            Window w = activity.getWindow();
            View decor = w.getDecorView();
            if (decor == null) return;
            decor.setSystemUiVisibility(decor.getSystemUiVisibility()
                    | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
            try {
                Method m = decor.getClass().getDeclaredMethod(
                        "updateDecorCaptionStatus", Configuration.class);
                m.setAccessible(true);
                m.invoke(decor, activity.getResources().getConfiguration());
            } catch (Throwable ignored) {
                // hidden API unavailable — the view-level fallback below still works
            }
            stripFrameworkCaption(decor);
            decor.post(() -> stripFrameworkCaption(decor));
        } catch (Throwable t) {
            DexLog.warn("z50u", "hideFreeformCaption failed", t);
        }
    }

    private static void stripFrameworkCaption(View decor) {
        if (decor == null) return;
        try {
            int id = decor.getResources().getIdentifier("caption", "id", "android");
            if (id == 0) return;
            View cap = decor.findViewById(id);
            if (cap == null) return;
            if (cap.getVisibility() != View.GONE) {
                cap.setVisibility(View.GONE);
                if (!captionHiddenLogged) {
                    captionHiddenLogged = true;
                    DexLog.step("z50u", "hid the framework freeform caption on the external desktop");
                }
            }
            ViewParent p = cap.getParent();
            if (p instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) p;
                g.setPadding(g.getPaddingLeft(), 0, g.getPaddingRight(), g.getPaddingBottom());
                for (int i = 0; i < g.getChildCount(); i++) {
                    View c = g.getChildAt(i);
                    if (c == cap) continue;
                    if (c.getPaddingTop() != 0) {
                        c.setPadding(c.getPaddingLeft(), 0, c.getPaddingRight(), c.getPaddingBottom());
                    }
                    ViewGroup.LayoutParams lp = c.getLayoutParams();
                    if (lp instanceof ViewGroup.MarginLayoutParams
                            && ((ViewGroup.MarginLayoutParams) lp).topMargin != 0) {
                        ((ViewGroup.MarginLayoutParams) lp).topMargin = 0;
                        c.setLayoutParams(lp);
                    }
                }
                g.requestLayout();
            }
            decor.requestLayout();
        } catch (Throwable ignored) {
        }
    }
}