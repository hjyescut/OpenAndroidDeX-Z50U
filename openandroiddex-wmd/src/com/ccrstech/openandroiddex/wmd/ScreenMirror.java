package com.ccrstech.openandroiddex.wmd;

import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Build;
import android.os.IBinder;
import android.view.Display;
import android.view.Surface;

/**
 * The phone's own screen, drawn a second time into a surface of ours, at a size
 * of ours: Android composes it for us as it composes the screen, scaled on the
 * way, and nothing on the phone changes.
 *
 * <p>From Android 14 DisplayManager makes a virtual display that mirrors
 * display 0. Before it, and where a maker's 14 refuses, a display is made with
 * SurfaceFlinger itself and told to show the same layers, which Android 10 to 14
 * let the shell do. The order, and what each version wants, are scrcpy's (its
 * ScreenCapture), which has met far more phones.
 *
 * <p>Each new picture gets a new display. One that is given another size goes on
 * fitting the screen into the size it had: on a DOOGEE N55 (Android 16) the
 * turned screen came out small in a corner of the picture, until something else
 * on the phone made Android look again.
 */
final class ScreenMirror {

    /** What dumpsys calls it. Not "scrcpy", nor an app window's name: both are looked for by theirs. */
    static final String NAME = "Open Android DeX screen";

    /** One display, of one size: Android's own, or SurfaceFlinger's where Android would not make that. */
    private static final class Made {
        VirtualDisplay display;
        IBinder token;

        void release() {
            if (display != null) display.release();
            if (token != null) Refl.callStatic(control(), "destroyDisplay", new Class<?>[]{IBinder.class}, token);
        }
    }

    /** Which way it goes on this phone has been said once: every picture goes the same. */
    private static boolean told;

    private Made made;

    /** Drawn into {@code surface} from now on, {@code w}x{@code h}: the whole screen, as {@code screen} is held. */
    synchronized void show(PhoneScreen screen, Surface surface, int w, int h) {
        if (surface == null) {
            hide();
            return;
        }
        Made before = made;
        made = make(screen, surface, w, h);
        // After the new one is there, so there is always a picture on its way.
        if (before != null) before.release();
    }

    /**
     * Draw the phone's screen through SurfaceFlinger, fitted into {@code dest}
     * inside the {@code w}x{@code h} surface. Used by the Z50U external mirror
     * mode, where the phone's portrait picture must stay in proportion on a
     * landscape TV instead of being stretched to the whole panel. Always takes
     * the SurfaceFlinger path: Android 13 has no DisplayManager mirror overload,
     * and a VirtualDisplay would fill the surface edge to edge regardless.
     */
    synchronized void showFitted(PhoneScreen screen, Surface surface, int w, int h, Rect dest) {
        if (surface == null) {
            hide();
            return;
        }
        Made before = made;
        Made m = new Made();
        try {
            boolean secure = Build.VERSION.SDK_INT < 31;
            m.token = (IBinder) Refl.callStatic(control(), "createDisplay", new Class<?>[]{String.class, boolean.class}, NAME, secure);
            project(m.token, screen, surface, w, h, dest);
            made = m;
        } catch (Refl.WmError e) {
            m.release();
            throw new Refl.WmError("mirror display refused: " + e.getMessage());
        }
        if (before != null) before.release();
    }

    /** Nothing is drawn, until the next {@link #show}. */
    synchronized void hide() {
        if (made != null) made.release();
        made = null;
    }

    private static Made make(PhoneScreen screen, Surface surface, int w, int h) {
        Made m = new Made();
        Refl.WmError refused;
        try {
            m.display = (VirtualDisplay) Refl.callStatic(DisplayManager.class, "createVirtualDisplay",
                    new Class<?>[]{String.class, int.class, int.class, int.class, Surface.class},
                    NAME, w, h, Display.DEFAULT_DISPLAY, surface);
            if (m.display != null) return m;
            refused = new Refl.WmError("no display made");
        } catch (Refl.WmError e) {
            refused = e;
        }
        try {
            // Since Android 12 the shell may not make a secure one.
            boolean secure = Build.VERSION.SDK_INT < 31;
            m.token = (IBinder) Refl.callStatic(control(), "createDisplay", new Class<?>[]{String.class, boolean.class}, NAME, secure);
            project(m.token, screen, surface, w, h);
            if (!told) AppServer.log("the phone's screen is mirrored through SurfaceFlinger (" + refused.getMessage() + ")");
            told = true;
            return m;
        } catch (Refl.WmError e) {
            m.release();
            throw new Refl.WmError("the phone does not let its screen be mirrored: " + refused.getMessage() + "; " + e.getMessage());
        }
    }

    /** SurfaceFlinger's display shows the screen's layers, the whole of them, fitted to our size. */
    private static void project(IBinder token, PhoneScreen screen, Surface surface, int w, int h) {
        project(token, screen, surface, w, h, new Rect(0, 0, w, h));
    }

    /** As above, with the destination rectangle the picture is fitted into. */
    private static void project(IBinder token, PhoneScreen screen, Surface surface, int w, int h, Rect dest) {
        Class<?> control = control();
        Refl.callStatic(control, "openTransaction", new Class<?>[]{});
        try {
            Refl.callStatic(control, "setDisplaySurface", new Class<?>[]{IBinder.class, Surface.class}, token, surface);
            Refl.callStatic(control, "setDisplayProjection", new Class<?>[]{IBinder.class, int.class, Rect.class, Rect.class},
                    token, 0, new Rect(0, 0, screen.width, screen.height), dest);
            Refl.callStatic(control, "setDisplayLayerStack", new Class<?>[]{IBinder.class, int.class}, token, screen.layerStack);
        } finally {
            Refl.callStatic(control, "closeTransaction", new Class<?>[]{});
        }
    }

    private static Class<?> control() {
        return Refl.cls("android.view.SurfaceControl");
    }
}
