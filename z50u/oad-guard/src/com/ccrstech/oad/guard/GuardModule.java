package com.ccrstech.oad.guard;

import android.app.Dialog;
import android.app.Presentation;
import android.util.Log;
import android.view.Window;
import android.view.WindowManager;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import java.lang.reflect.Executable;

/** OAD Z50U companion module: neutralize app Presentation overlays that steal input on HDMI. */
public final class GuardModule extends XposedModule {
    private static final String TAG = "OADGuard";
    private static final int FLAGS =
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
    private boolean hooked;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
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
        if (hooked) return;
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
            hooked = true;
            Log.i(TAG, "hook installed via " + src);
        } catch (Throwable t) {
            Log.e(TAG, "hook failed via " + src, t);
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
