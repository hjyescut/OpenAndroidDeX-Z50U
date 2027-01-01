package com.ccrstech.oad.guard;

import android.app.Dialog;
import android.app.Presentation;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;

/**
 * OAD Z50U companion module.
 *
 * <p>v1.2: neutralize app Presentation overlays that steal input on HDMI.
 * <p>v1.3: hide MyOS's native DecorCaptionView caption strip. On MyOS 13 every freeform task
 * draws a 42px tall caption with maximize_window/close_window buttons inside the app window.
 * OAD draws its own title bar, so those native glyphs appear as duplicate tiny icons under
 * OAD's title bar (Douyin, Hongguo, ...). Setting the caption view GONE makes
 * DecorCaptionView.onMeasure/onLayout reserve 0px and the app content fills the window.
 */
public final class GuardModule extends XposedModule {
    private static final String TAG = "OADGuard";
    private static final int FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
    /** com.android.internal.R.id.caption (0x0102023d) */
    private static final int ID_CAPTION = 0x0102023d;
    private boolean dialogHooked;
    private boolean captionHooked;
    /** v1.8 probe: process name + the isInMultiWindowMode experiment (Douyin only). */
    private String processName = "";
    private boolean multiWindowHooked;
    private int multiWindowCalls;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        processName = param.getProcessName() == null ? "" : param.getProcessName();
        Log.i(TAG, "onModuleLoaded " + param.getProcessName());
        install("module:" + param.getProcessName());
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        Log.i(TAG, "onPackageLoaded " + param.getPackageName());
        install("loaded:" + param.getPackageName());
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        Log.i(TAG, "onPackageReady " + param.getPackageName());
        install("ready:" + param.getPackageName());
    }

    private synchronized void install(String src) {
        if (!dialogHooked) {
            try {
                Executable show = Dialog.class.getMethod("show");
                hook(show).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) {
                        Object self = chain.getThisObject();
                        boolean presentation = self instanceof Presentation;
                        if (presentation) applyFlags((Dialog) self);
                        Object result = chain.proceed();
                        if (presentation) applyFlags((Dialog) self);
                        return result;
                    }
                });
                dialogHooked = true;
                Log.i(TAG, "dialog hook installed via " + src);
            } catch (Throwable t) {
                Log.e(TAG, "dialog hook failed via " + src, t);
            }
        }
        if (!captionHooked) {
            try {
                Class<?> dcv = Class.forName("com.android.internal.widget.DecorCaptionView");
                Method onFinish = dcv.getDeclaredMethod("onFinishInflate");
                Method setPhone = dcv.getDeclaredMethod("setPhoneWindow",
                        Class.forName("com.android.internal.policy.PhoneWindow"), boolean.class);
                Method onConfig = dcv.getDeclaredMethod("onConfigurationChanged", boolean.class);
                hookHide(onFinish);
                hookHide(setPhone);
                hookHide(onConfig);
                captionHooked = true;
                Log.i(TAG, "caption hook installed via " + src);
            } catch (Throwable t) {
                Log.e(TAG, "caption hook failed via " + src, t);
            }
        }
        // v1.8 probe: Douyin hides its 「全屏观看」 entry (r-g / o4c) in freeform windows —
        // is it the Activity.isInMultiWindowMode() check? Log calls and force false.
        if (!multiWindowHooked && processName != null && processName.contains("aweme")) {
            try {
                Method mw = android.app.Activity.class.getDeclaredMethod("isInMultiWindowMode");
                mw.setAccessible(true);
                hook(mw).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) {
                        Object orig = null;
                        try {
                            orig = chain.proceed();
                        } catch (Throwable ignored) {
                        }
                        int n = multiWindowCalls++;
                        if (n < 10) {
                            Object self = chain.getThisObject();
                            Log.i(TAG, "isInMultiWindowMode call#" + n + " orig=" + orig
                                    + " activity=" + (self == null ? "?" : self.getClass().getName()));
                        }
                        return Boolean.FALSE;
                    }
                });
                multiWindowHooked = true;
                Log.i(TAG, "multi-window probe hook installed via " + src);
            } catch (Throwable t) {
                Log.e(TAG, "multi-window probe failed via " + src, t);
            }
        }
    }

    /** Run proceed() first (so MyOS's own updateCaptionVisibility has run) then hide mCaption. */
    private void hookHide(Method m) {
        m.setAccessible(true);
        hook(m).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) {
                Object result = chain.proceed();
                try {
                    hideCaption(chain.getThisObject());
                } catch (Throwable ignored) {
                }
                return result;
            }
        });
    }

    private static void hideCaption(Object self) {
        if (!(self instanceof View)) return;
        View v = (View) self;
        View caption = v.findViewById(ID_CAPTION);
        if (caption != null && caption.getVisibility() != View.GONE) {
            caption.setVisibility(View.GONE);
        }
    }

    private static void applyFlags(Dialog dialog) {
        try {
            Window w = dialog.getWindow();
            if (w != null) {
                w.addFlags(FLAGS);
            }
        } catch (Throwable ignored) {
        }
    }
}
