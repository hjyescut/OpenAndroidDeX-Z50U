package com.ccrstech.openandroiddex.wmd;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.Display;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceControl;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Z50U TV / mirror control for the wired external display.
 *
 * TV mode is the desktop on the external display (what OAD already draws).
 * Mirror mode reproduces the phone's own display on the external panel through
 * SurfaceFlinger (the same mechanism scrcpy uses on Android 13), centred and
 * kept in proportion; touch, mouse clicks and keys received on the external
 * display are injected back to display 0 through {@link ScreenInput}.
 *
 * All state is in this process (uid 2000), which holds the SurfaceFlinger and
 * input authorities the launcher cannot. The launcher only sends verbs.
 */
final class DisplayMirror {

    private static final Object LOCK = new Object();
    private static final int MIRROR_LAYER_Z = 100_000;

    private static final class Ext {
        int id, w, h, pw, ph, density, layerStack, rotation;
        long physId;

        @Override
        public String toString() {
            return id + ":" + w + "x" + h + "@" + density + " stack=" + layerStack + " phys=" + pw + "x" + ph;
        }
    }

    private static String mode = "tv";
    private static boolean fit;                 // user wants smart video de-letterbox
    private static boolean videoCropActive;     // SurfaceFlinger projection is currently cropped
    private static final Rect videoCrop = new Rect();   // source rect in logical layerStack pixels
    private static final Rect videoDest = new Rect();   // destination rect in physical panel pixels
    private static volatile Rect videoCropView;          // lock-free copy for WindowChrome overlays
    private static long videoCropSeq;
    private static long videoCropDoneSeq = -1;
    private static volatile boolean cropWantDetect;
    private static volatile boolean hasFullscreenHint;
    private static final Object CROP_LOCK = new Object();
    private static boolean cropWorkerStarted;
    private static boolean cropWake;
    private static volatile long cropEventSeq;
    private static volatile long lastCropMotionAt;
    private static volatile long cropAppliedAt;
    private static volatile int cropFullTaskId = -1;
    private static int cropNullRetries;
    private static long cropRetryAt;
    private static boolean inputWatchStarted;
    private static int lastProjectionResetFor = -1;
    /** v20.26: throttle relaunching MirrorInputActivity while in mirror mode. */
    private static long mirrorInputStartAt;
    /** v20.7: minimum enlargement a projection crop must give to be applied (5%). */
    private static final double MIN_CROP_GAIN = 1.05;
    /** v20.7: geometry key of the last mirror-mode base projection. */
    private static String mirrorProjKey = "";
    private static int baseW, baseH;             // 0 = display's own size
    private static Ext activeExt;
    private static SurfaceControl layer;
    private static Surface surface;
    private static final ScreenMirror mirror = new ScreenMirror();
    private static ScreenInput input;
    private static int phoneW, phoneH, phoneRot;
    private static int layerW, layerH, layerStack;
    private static final Rect dest = new Rect();
    private static boolean shown;
    // After TVSIZE / TVDPI / TVFIT the display gets a new logical size, but the OAD
    // Launcher task is a freeform task with old explicit bounds. The app normally
    // repairs itself in onConfigurationChanged/onDisplayChanged, yet those callbacks
    // are not delivered while the phone menu/IME holds focus and the ext activity is
    // paused. The daemon's once-a-second tick is a safety net: wait until the display
    // reports the requested size, then stretch the Launcher task to fill it.
    private static boolean pendingDesktopFit;
    private static int pendingDesktopW, pendingDesktopH;
    // v9: a TV size / density / overscan change on MyOS can make the OEM
    // external-display service tear the old logical display down and recreate it
    // with a new id. Apps that lived on the old display are then dumped onto the
    // phone display (0), which looked like "the video turned into a window / went
    // back to the phone" after switching TV resolution. Snapshot the apps that
    // were on the TV right before the command and move them back afterwards.
    private static final class SavedApp {
        int taskId;
        String pkg;
        String activity;
        int tries;
        boolean relaunched;
        boolean boundsApplied;
        boolean fullscreen;
        final Rect bounds = new Rect();
        int windowingMode;
        long until;
    }

    /** v20.7: tasks relaunched after a display rebuild; their new task id is looked up by pkg. */
    private static final ArrayList<SavedApp> pendingRestore = new ArrayList<>();
    private static final ArrayList<SavedApp> savedApps = new ArrayList<>();
    private static long savedUntil;
    // v11: rolling snapshot of what currently lives on the TV. A physical HDMI unplug
    // makes DisplayMirror.external() return null before the new display (often a brand
    // new id) shows up, so there is no command to hook a snapshot onto. Keeping this
    // list fresh every tick lets tick() promote it to savedApps on unplug / id change,
    // and recoverSavedApps() moves or relaunches the apps on the rebuilt display.
    private static final ArrayList<SavedApp> rolling = new ArrayList<>();
    private static int lastExtId = -1;
    private static long launcherWatchUntil;
    private static long lastLauncherStartAt;
    private static int mirrorStartedForId = -1;
    private static int lastExtW, lastExtH, lastExtDpi;

    // v17 (P0-2): explicit display state machine + bounded event ring. A display is only
    // "ready" after its id/size/density/layerStack/physical mode stay stable for a full
    // watchdog interval (1s). Launch/migrate requests wait for ready and fail with an
    // explicit app_start_timeout / app_start_cancelled instead of silently doing nothing.
    static final int DS_NONE = 0;
    static final int DS_CONNECTED = 1;
    static final int DS_WAIT_READY = 2;
    static final int DS_READY = 3;
    static final int DS_ERROR = 4;
    static final long READY_WAIT_MS = 3000L;
    private static final long READY_STABLE_MS = 950L;
    private static final long READY_ERROR_MS = 6000L;
    private static final int EVENTS_MAX = 96;
    private static int dispState = DS_NONE;
    private static int dispGen;
    private static long dispSeq;
    private static long dispStateSince;
    private static long connectedAt;
    private static int readyDisplayId = -1;
    private static String candidateSig = "";
    private static String readySig = "";
    private static long candidateSince;
    private static String lastDisplayError = "";
    private static final ArrayDeque<String> events = new ArrayDeque<>();

    private DisplayMirror() {
    }

    // ── display discovery ───────────────────────────────────────────────────

    private static Object global() {
        return Refl.callStatic(Refl.cls("android.hardware.display.DisplayManagerGlobal"),
                "getInstance", new Class<?>[]{});
    }

    private static Object infoOf(int id) {
        try {
            return Refl.callSig(global(), "getDisplayInfo", new Class<?>[]{int.class}, id);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int[] displayIds() {
        try {
            Object g = global();
            if (Refl.hasMethod(g.getClass(), "getDisplayIds")) {
                return (int[]) Refl.callSig(g, "getDisplayIds", new Class<?>[]{});
            }
        } catch (Throwable ignored) {
        }
        return new int[]{0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31};
    }

    /** The wired external display, or null. Picks the largest active non-internal display. */
    /** v9: id of the external display, or -1. */
    static int externalId() {
        Ext d = external();
        return d == null ? -1 : d.id;
    }

    static Ext external() {
        Ext best = null;
        for (int id : displayIds()) {
            if (id == Display.DEFAULT_DISPLAY) continue;
            Object info = infoOf(id);
            if (info == null) continue;
            int type, flags, state, w, h, density, stack;
            try {
                type = (Integer) Refl.field(info, "type");
                flags = (Integer) Refl.field(info, "flags");
                state = (Integer) Refl.field(info, "state");
                w = (Integer) Refl.field(info, "logicalWidth");
                h = (Integer) Refl.field(info, "logicalHeight");
                density = (Integer) Refl.field(info, "logicalDensityDpi");
                stack = (Integer) Refl.field(info, "layerStack");
            } catch (Throwable t) {
                continue;
            }
            if (state != Display.STATE_ON || w <= 0 || h <= 0) continue;
            boolean presentation = (flags & Display.FLAG_PRESENTATION) != 0;
            // DisplayInfo type: 2 = EXTERNAL, 3 = WIFI. FLAG_PRESENTATION also covers OEM HDMI.
            if (type != 2 && type != 3 && !presentation) continue;
            Ext e = new Ext();
            e.id = id;
            e.w = w;
            e.h = h;
            e.density = density;
            e.layerStack = stack;
            try {
                e.rotation = (Integer) Refl.field(info, "rotation");
            } catch (Throwable ignored) {
                e.rotation = 0;
            }
            e.pw = w;
            e.ph = h;
            try {
                Object m = Refl.call(info, "getMode");
                if (m != null) {
                    int mw = (Integer) Refl.call(m, "getPhysicalWidth");
                    int mh = (Integer) Refl.call(m, "getPhysicalHeight");
                    if (mw > 0 && mh > 0) {
                        e.pw = mw;
                        e.ph = mh;
                    }
                }
            } catch (Throwable ignored) {
            }
            if (best == null || (long) e.w * e.h > (long) best.w * best.h) {
                try {
                    Object uid = Refl.field(info, "uniqueId");
                    if (uid instanceof String) {
                        String s = (String) uid;
                        int p = s.lastIndexOf(':');
                        if (p >= 0) e.physId = Long.parseLong(s.substring(p + 1));
                    }
                } catch (Throwable ignored) {
                    e.physId = 0;
                }
                best = e;
            }
        }
        return best;
    }

    private static boolean supportsMode(int displayId, int w, int h) {
        Object info = infoOf(displayId);
        if (info == null) return false;
        try {
            Object[] modes = (Object[]) Refl.field(info, "supportedModes");
            if (modes != null) {
                for (Object m : modes) {
                    int mw = (Integer) Refl.call(m, "getPhysicalWidth");
                    int mh = (Integer) Refl.call(m, "getPhysicalHeight");
                    if (mw == w && mh == h) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    // ── state line ──────────────────────────────────────────────────────────

    static String stateLine() {
        synchronized (LOCK) {
            Ext d = external();
            StringBuilder b = new StringBuilder("OK mode=").append(mode)
                    .append(" fit=").append(fit ? 1 : 0)
                    .append(" baseW=").append(baseW).append(" baseH=").append(baseH);
            if (d == null) {
                b.append(" ext=-1");
            } else {
                b.append(" ext=").append(d.id)
                        .append(" extW=").append(d.w).append(" extH=").append(d.h)
                        .append(" extDpi=").append(d.density)
                        .append(" physW=").append(d.pw).append(" physH=").append(d.ph)
                        .append(" stack=").append(d.layerStack);
            }
            b.append(" rot=").append(tvRotDegrees());
            b.append(" auto=").append(isTvRotAuto() ? 1 : 0);
            b.append(" lock=").append(isTvRotLock() ? 1 : 0);
            try {
                PhoneScreen ps = PhoneScreen.now();
                b.append(" phoneW=").append(ps.width)
                        .append(" phoneH=").append(ps.height)
                        .append(" phoneDpi=").append(ps.dpi)
                        .append(" phoneRot=").append(ps.rot);
            } catch (Throwable ignored) {
            }
            b.append(" phoneOverride=").append(PhoneDisplay.active() ? 1 : 0);
            b.append(" dest=").append(dest.left).append(',').append(dest.top).append(',')
                    .append(dest.right).append(',').append(dest.bottom);
            b.append(" dstate=").append(stateName(dispState))
                    .append(" dgen=").append(dispGen)
                    .append(" dseq=").append(dispSeq)
                    .append(" did=").append(readyDisplayId)
                    .append(" cropActive=").append(videoCropActive ? 1 : 0)
                    .append(" crop=").append(videoCropActive
                            ? videoCrop.left + "," + videoCrop.top + "," + videoCrop.right + "," + videoCrop.bottom
                            : "-")
                    .append(" cropDest=").append(videoCropActive
                            ? videoDest.left + "," + videoDest.top + "," + videoDest.right + "," + videoDest.bottom
                            : "-");
            return b.toString();
        }
    }

    private static String sig(Ext d) {
        return d.w + "x" + d.h + "@" + d.density + "/" + d.layerStack
                + "/r" + d.rotation + "/" + d.pw + "x" + d.ph;
    }

    private static String stateName(int s) {
        switch (s) {
            case DS_NONE: return "none";
            case DS_CONNECTED: return "connected";
            case DS_WAIT_READY: return "waiting_ready";
            case DS_READY: return "ready";
            case DS_ERROR: return "error";
            default: return "?";
        }
    }

    /** Record a lightweight display/app-start event; caller must hold LOCK. */
    private static void eventLocked(String name, int display, String detail) {
        dispSeq++;
        String d = detail == null ? "-" : detail.replace('\n', ' ').replace('\r', ' ');
        String line = "EVT " + dispSeq + " " + SystemClock.uptimeMillis() + " " + name
                + " " + display + " " + d;
        events.addLast(line);
        while (events.size() > EVENTS_MAX) events.removeFirst();
        System.out.println("display event: " + line.substring(4));
        LOCK.notifyAll();
    }

    static String displayStateLine() {
        synchronized (LOCK) {
            long now = SystemClock.uptimeMillis();
            Ext d = activeExt != null ? activeExt : external();
            StringBuilder b = new StringBuilder("OK state=").append(stateName(dispState))
                    .append(" id=").append(readyDisplayId)
                    .append(" gen=").append(dispGen)
                    .append(" seq=").append(dispSeq)
                    .append(" stateMs=").append(now - dispStateSince)
                    .append(" stableMs=").append(dispState == DS_READY ? now - connectedAt
                            : (candidateSig.isEmpty() ? 0 : now - candidateSince))
                    .append(" sig=").append(dispState == DS_READY ? readySig
                            : (candidateSig.isEmpty() ? "-" : candidateSig));
            if (d != null) b.append(" ext=").append(d.id).append(" extW=").append(d.w)
                    .append(" extH=").append(d.h).append(" extDpi=").append(d.density)
                    .append(" stack=").append(d.layerStack);
            if (!lastDisplayError.isEmpty()) {
                b.append(" lastError=").append(lastDisplayError.replace(' ', '_'));
            }
            return b.toString();
        }
    }

    static String displayEvents(long afterSeq) {
        synchronized (LOCK) {
            StringBuilder b = new StringBuilder();
            for (String e : events) {
                String[] p = e.split(" ", 6);
                if (p.length < 2) continue;
                try {
                    long seq = Long.parseLong(p[1]);
                    if (seq > afterSeq) b.append(e).append('\n');
                } catch (Throwable ignored) {
                }
            }
            if (b.length() == 0) b.append("OK NONE\n");
            b.append("END");
            return b.toString();
        }
    }

    /**
     * v17: wait until the external display is stable/ready. Used by launch, cast and
     * display-resize verbs so an app is never started against a half-built display.
     * Returns "OK &lt;id&gt; gen=&lt;g&gt;" or an explicit ERR app_start_timeout /
     * app_start_cancelled / display_not_ready.
     */
    static String waitReady(int wantedDisplay, int timeoutMs, String verb) {
        synchronized (LOCK) {
            Ext d = external();
            if (d == null) {
                eventLocked("app_start_cancelled", wantedDisplay, verb + " no_external_display");
                return "ERR app_start_cancelled: no external display";
            }
            int startId = d.id;
            if (wantedDisplay > 0 && wantedDisplay != startId) {
                eventLocked("app_start_cancelled", startId,
                        verb + " display_id_mismatch wanted=" + wantedDisplay);
                return "ERR display_not_ready: wanted=" + wantedDisplay + " current=" + startId
                        + " state=" + stateName(dispState);
            }
            long deadline = SystemClock.uptimeMillis() + Math.max(50L, timeoutMs);
            while (true) {
                d = external();
                if (d == null) {
                    eventLocked("app_start_cancelled", startId, verb + " display_removed");
                    return "ERR app_start_cancelled: display_removed";
                }
                if (d.id != startId) {
                    eventLocked("app_start_cancelled", d.id,
                            verb + " display_replaced " + startId + "->" + d.id);
                    return "ERR app_start_cancelled: display_replaced " + startId + "->" + d.id;
                }
                // A layout change (TVSIZE/TVDPI/TVFIT) on the same display id is not a
                // cancel: keep waiting for the new geometry to stabilize. Removal or
                // replacement above is what cancels a pending launch.
                if (dispState == DS_READY && readyDisplayId == startId) {
                    return "OK " + startId + " gen=" + dispGen;
                }
                long now = SystemClock.uptimeMillis();
                if (now >= deadline) {
                    String why = "display_not_ready id=" + startId + " state="
                            + stateName(dispState) + " sig=" + sig(d)
                            + (lastDisplayError.isEmpty() ? "" : " lastError=" + lastDisplayError);
                    eventLocked("app_start_timeout", startId,
                            verb + " " + why + " waited=" + timeoutMs + "ms");
                    return "ERR app_start_timeout: " + why;
                }
                try {
                    LOCK.wait(Math.min(100L, deadline - now));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return "ERR app_start_cancelled: interrupted";
                }
            }
        }
    }

    /** Mark the current geometry unstable after a command that changes logical size/DPI/fit. */
    private static void markLayoutPendingLocked(String why) {
        if (dispState != DS_READY) return;
        Ext d = external();
        if (d == null) return;
        long now = SystemClock.uptimeMillis();
        dispState = DS_WAIT_READY;
        candidateSig = "";
        candidateSince = now;
        connectedAt = now;
        dispGen++;
        lastDisplayError = "";
        dispStateSince = now;
        eventLocked("display_changed", d.id, "issued=" + why + " gen=" + dispGen);
        LOCK.notifyAll();
    }

    static int replyGen(String reply) {
        if (reply == null) return -1;
        int i = reply.lastIndexOf("gen=");
        if (i < 0) return -1;
        try {
            return Integer.parseInt(reply.substring(i + 4).trim().split("\\s+")[0]);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    static int replyDisplay(String reply) {
        if (reply == null || !reply.startsWith("OK ")) return -1;
        try {
            return Integer.parseInt(reply.substring(3).trim().split("\\s+")[0]);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /**
     * After a launch/move shell call: confirm the display generation that authorized it
     * is still current. Returns "OK" or an explicit ERR app_start_cancelled.
     */
    static String noteStartResult(String verb, int displayId, int gen) {
        synchronized (LOCK) {
            Ext d = external();
            if (d == null) {
                eventLocked("app_start_cancelled", displayId, verb + " after_start display_removed");
                return "ERR app_start_cancelled: display_removed";
            }
            if (d.id != displayId) {
                eventLocked("app_start_cancelled", d.id,
                        verb + " after_start display_replaced " + displayId + "->" + d.id);
                return "ERR app_start_cancelled: display_replaced";
            }
            if (dispGen != gen || dispState != DS_READY) {
                eventLocked("app_start_cancelled", d.id,
                        verb + " after_start display_changed gen=" + dispGen);
                return "ERR app_start_cancelled: display_changed";
            }
            eventLocked("app_start_ok", d.id, verb);
            return "OK";
        }
    }

    // ── layer & mirror ──────────────────────────────────────────────────────

    private static void releaseLayer() {
        try {
            mirror.hide();
        } catch (Throwable ignored) {
        }
        if (surface != null) {
            try {
                surface.release();
            } catch (Throwable ignored) {
            }
            surface = null;
        }
        if (layer != null) {
            try {
                layer.release();
            } catch (Throwable ignored) {
            }
            layer = null;
        }
        layerW = 0;
        layerH = 0;
        layerStack = -1;
        shown = false;
    }

    private static void makeLayer(Ext d) {
        releaseLayer();
        // v20.7: the mirror layer lives in the display's LOGICAL layer-stack space
        // (d.w x d.h), not in physical panel pixels. At d.pw x d.ph it was oversized
        // whenever the logical size differed from the panel (e.g. TVSIZE 2240x1260 on
        // a 2160x1440 panel): the bottom and right of the mirrored phone were cut off
        // by the layer-stack edge and the desktop behind showed through.
        SurfaceControl l = new SurfaceControl.Builder()
                .setName("OAD screen mirror")
                .setBufferSize(d.w, d.h)
                .setFormat(PixelFormat.RGBA_8888)
                .setOpaque(true)
                .setHidden(true)
                .build();
        Surface s = new Surface(l);
        // Black behind the picture: the phone is portrait on a landscape TV.
        try {
            Canvas c = s.lockCanvas(null);
            if (c != null) {
                c.drawColor(Color.BLACK);
                s.unlockCanvasAndPost(c);
            }
        } catch (Throwable ignored) {
        }
        SurfaceControl.Transaction t = new SurfaceControl.Transaction();
        try {
            try {
                Refl.callSig(t, "setLayerStack",
                        new Class<?>[]{SurfaceControl.class, int.class}, l, d.layerStack);
            } catch (Throwable ignored) {
            }
            if (Refl.hasMethod(t.getClass(), "setTrustedOverlay",
                    SurfaceControl.class, boolean.class)) {
                Refl.callSig(t, "setTrustedOverlay",
                        new Class<?>[]{SurfaceControl.class, boolean.class}, l, true);
            }
            t.setLayer(l, MIRROR_LAYER_Z);
            t.setPosition(l, 0, 0);
            t.apply();
        } catch (Throwable e) {
            try {
                s.release();
            } catch (Throwable ignored) {
            }
            try {
                l.release();
            } catch (Throwable ignored) {
            }
            throw new Refl.WmError("mirror layer refused: " + e);
        }
        layer = l;
        surface = s;
        layerW = d.w;
        layerH = d.h;
        layerStack = d.layerStack;
        shown = false;
    }

    /** v20.25: launcher-rendered cast bar images above the mirror layer (see MirrorBarOverlay). */
    static String setMirrorBarImage(int slot, int x, int y, int w, int h, String b64) {
        if (slot == 2) {
            MirrorBarOverlay.clear();
            return "OK";
        }
        Ext d = external();
        if (d == null) return "ERR no external display";
        return MirrorBarOverlay.set(slot, d.layerStack, x, y, w, h, b64);
    }

    private static void setLayerVisible(boolean on) {
        if (layer == null || shown == on) return;
        SurfaceControl.Transaction t = new SurfaceControl.Transaction();
        t.setVisibility(layer, on);
        t.apply();
        shown = on;
    }

    private static Rect fitRect(int sw, int sh, int dw, int dh) {
        if (sw <= 0 || sh <= 0 || dw <= 0 || dh <= 0) return new Rect(0, 0, dw, dh);
        if ((long) sw * dh > (long) dw * sh) {
            // Source wider: pillarbox? (phone portrait on TV is tall → below branch)
            int w = dw;
            int h = Math.max(1, Math.round((float) dw * sh / sw));
            int top = (dh - h) / 2;
            return new Rect(0, top, w, top + h);
        } else {
            int h = dh;
            int w = Math.max(1, Math.round((float) dh * sw / sh));
            int left = (dw - w) / 2;
            return new Rect(left, 0, left + w, h);
        }
    }

    private static ScreenInput ensureInput() {
        if (input == null) input = new ScreenInput(null);
        return input;
    }

    // v20.30: touch forwarding for the floating phone-screen mirror window
    // (PhoneMirrorWindow) into display 0. Same ScreenInput as mirror mode's touch.
    static void phoneScreenDims(int w, int h) {
        synchronized (LOCK) {
            ensureInput().screen(w, h);
        }
    }

    static void phoneMirrorPointer(boolean down, int px, int py) {
        synchronized (LOCK) {
            ensureInput().pointer(px, py, down ? MotionEvent.BUTTON_PRIMARY : 0, 0);
        }
    }

    static void phoneMirrorCancel() {
        synchronized (LOCK) {
            ensureInput().cancel();
        }
    }

    /** External display's logical layer stack for the phone mirror window's picture layer. */
    static int externalLayerStack() {
        synchronized (LOCK) {
            Ext d = activeExt != null ? activeExt : external();
            return d != null ? d.layerStack : -1;
        }
    }

    private static void startPicture(Ext d, PhoneScreen ps) {
        if (layer == null || layerW != d.w || layerH != d.h || layerStack != d.layerStack) {
            makeLayer(d);
        }
        dest.set(fitRect(ps.width, ps.height, layerW, layerH));
        mirror.showFitted(ps, surface, layerW, layerH, dest);
        phoneW = ps.width;
        phoneH = ps.height;
        phoneRot = ps.rot;
        ensureInput().screen(ps.width, ps.height);
        setLayerVisible(true);
    }

    private static void stopPicture() {
        try {
            mirror.hide();
        } catch (Throwable ignored) {
        }
        setLayerVisible(false);
    }

    // ── verbs ───────────────────────────────────────────────────────────────

    static String setMode(String want) {
        synchronized (LOCK) {
            want = want == null ? "tv" : want.trim().toLowerCase();
            if (!"tv".equals(want) && !"mirror".equals(want) && !"pc".equals(want)) {
                return "ERR mode must be tv or mirror";
            }
            if ("pc".equals(want)) want = "tv";
            Ext d = external();
            if (d == null) {
                mode = want;
                stopPicture();
                baseW = baseH = 0;
                activeExt = null;
                PhoneDisplay.restoreAll();
                return "ERR no external display; mode=" + mode;
            }
            if (dispState != DS_READY || readyDisplayId != d.id) {
                return "ERR app_start_timeout: display_not_ready id=" + d.id
                        + " state=" + stateName(dispState);
            }
            if ("mirror".equals(want)) {
                // v20.7: always drop any video crop and install the proportional base
                // projection (the mirror layer is logical-sized now and must not be
                // stretched when the logical aspect differs from the panel).
                clearVideoCropLocked(d);
                mirrorProjKey = d.id + ":" + d.w + "x" + d.h + "@" + d.pw + "x" + d.ph
                        + "/r" + (d.rotation & 3);
                AppKeepAlive.releaseAll("mirror_mode");
                ensureLauncher(d);
                PhoneScreen ps = PhoneScreen.now();
                startPicture(d, ps);
                activeExt = d;
                mode = "mirror";
                PhoneMirrorWindow.setMirrorMode(true);
                // v20.25: if "follow phone gravity" is enabled (and not locked), pick the
                // external rotation matching the phone's attitude right away.
                applyAutoRotationLocked(false);
                WmDaemon.sh("am start --user 0 --display " + d.id + " -n "
                        + WmDaemon.LAUNCHER + "/" + WmDaemon.LAUNCHER + ".MirrorInputActivity");
                // v20.11: video去黑边 also works over the mirror picture.
                if (fit) {
                    cropWantDetect = true;
                    cropNullRetries = 0;
                    cropRetryAt = 0;
                    startCropWorkerLocked();
                    wakeCropWorker();
                }
                return stateLine();
            }
            // TV: reveal the desktop we already keep behind the mirror layer.
            stopPicture();
            MirrorBarOverlay.clear();
            // v20.11: the mirror crop is a display projection over the mirror picture; drop it.
            if (videoCropActive || !videoCrop.isEmpty()) clearVideoCropLocked(d);
            mode = "tv";
            activeExt = d;
            PhoneMirrorWindow.setMirrorMode(false);
            // v20.25: phone-display size/dpi adaptation is mirror-only; restore on leaving.
            PhoneDisplay.restoreAll();
            return stateLine();
        }
    }

    private static boolean ensureLauncher(Ext d) {
        int host = -1;
        try {
            host = Wm.displayHosting(WmDaemon.LAUNCHER);
        } catch (Throwable ignored) {
        }
        if (host == d.id) return true;
        WmDaemon.sh("am start --user 0 --display " + d.id + " -n "
                + WmDaemon.LAUNCHER + "/" + WmDaemon.LAUNCHER + ".LauncherActivity");
        long deadline = SystemClock.uptimeMillis() + 3500;
        while (SystemClock.uptimeMillis() < deadline) {
            try {
                host = Wm.displayHosting(WmDaemon.LAUNCHER);
            } catch (Throwable ignored) {
                host = -1;
            }
            if (host == d.id) {
                sleep(350);
                return true;
            }
            sleep(80);
        }
        return false;
    }

    /** v20.27: make sure the OAD desktop task is alive on the external display (any mode). */
    static String ensureDesktop() {
        synchronized (LOCK) {
            Ext d = external();
            if (d == null) return "ERR no external display";
            if (dispState != DS_READY || readyDisplayId != d.id) {
                return "ERR display_not_ready id=" + d.id + " state=" + stateName(dispState);
            }
            activeExt = d;
            if (!ensureLauncher(d)) return "ERR launcher not ready on display " + d.id;
            return "OK " + d.id;
        }
    }

    static String castApp(String pkg) {
        synchronized (LOCK) {
            Ext d = external();
            if (d == null) return "ERR no external display";
            if (dispState != DS_READY || readyDisplayId != d.id) {
                return "ERR app_start_timeout: display_not_ready id=" + d.id
                        + " state=" + stateName(dispState);
            }
            stopPicture();
            mode = "tv";
            activeExt = d;
            if (!ensureLauncher(d)) return "ERR launcher not ready on display " + d.id;
            return "OK " + d.id;
        }
    }

    static String size(int w, int h) {
        synchronized (LOCK) {
            Ext d = external();
            if (d == null) return "ERR no external display";
            if (dispState != DS_READY || readyDisplayId != d.id) {
                return "ERR app_start_timeout: display_not_ready id=" + d.id
                        + " state=" + stateName(dispState);
            }
            if (w <= 0 || h <= 0) {
                baseW = baseH = 0;
                fit = false;
                WmDaemon.sh("cmd display clear-user-preferred-display-mode " + d.id);
                WmDaemon.sh("wm size reset -d " + d.id);
                pendingDesktopW = d.pw;
                pendingDesktopH = d.ph;
                pendingDesktopFit = true;
                WindowChrome.armTvReflow(false);
                markLayoutPendingLocked("tvsize_reset");
            } else {
                if (w < 320 || h < 240 || w > 7680 || h > 4320) {
                    return "ERR resolution out of range";
                }
                baseW = w;
                baseH = h;
                WmDaemon.sh("cmd display clear-user-preferred-display-mode " + d.id);
                applyLogicalSize(d);
                WindowChrome.armTvReflow(fit);
                markLayoutPendingLocked("tvsize");
            }
            return stateLine();
        }
    }

    private static void applyLogicalSize(Ext d) {
        snapshotExternalApps(d);
        int w = baseW, h = baseH;
        if (w <= 0 || h <= 0) {
            WmDaemon.sh("wm size reset -d " + d.id);
            return;
        }
        // Video de-letterbox no longer shrinks the logical display (old fixed 12.5%
        // overscan made every app relayout and did not target the video at all).
        // It is now a SurfaceFlinger projection crop applied by the smart crop worker.
        clearVideoCropLocked(d);
        if (fit) {
            cropWantDetect = true;
            startCropWorkerLocked();
            wakeCropWorker();
        }
        // Android's wm parser wants the value BEFORE -d: `wm size WxH -d ID`.
        WmDaemon.sh("wm size " + w + "x" + h + " -d " + d.id);
        pendingDesktopW = w;
        pendingDesktopH = h;
        pendingDesktopFit = true;
    }

    static String dpi(int dpi) {
        synchronized (LOCK) {
            Ext d = external();
            if (d == null) return "ERR no external display";
            if (dispState != DS_READY || readyDisplayId != d.id) {
                return "ERR app_start_timeout: display_not_ready id=" + d.id
                        + " state=" + stateName(dispState);
            }
            snapshotExternalApps(d);
            if (dpi > 0 && (dpi < 72 || dpi > 640)) return "ERR dpi out of range";
            // v20.17: save BEFORE the wm command — the density change itself fires the
            // display state machine, whose display_ready handler re-applies the saved value.
            saveTvDpi(dpi <= 0 ? 0 : dpi);
            if (dpi <= 0) {
                WmDaemon.sh("wm density reset -d " + d.id);
            } else {
                WmDaemon.sh("wm density " + dpi + " -d " + d.id);
            }
            pendingDesktopW = d.w;
            pendingDesktopH = d.h;
            pendingDesktopFit = true;
            WindowChrome.armTvReflow(fit);
            markLayoutPendingLocked("tvdpi");
            return stateLine();
        }
    }

    /** v20.17: wm density <dpi> -d <id> is a WindowManager runtime override (lost on reboot)
     *  and nothing in Settings persists it for a secondary display. We keep the chosen TV
     *  density in a small file and re-apply it whenever the external display becomes ready
     *  (cast mode switch, HDMI re-plug, wmd restart, boot). Why: a phone-pixel window on a
     *  display at 213dpi is 838dp wide, so Douyin switches to its big-screen layout and the
     *  全屏观看 entry shrinks (id o4c 64x22 vs 144x49 at the phone); at 480dpi (phone density)
     *  it is 372dp wide again and Douyin lays out like the phone. */
    private static final String TVDPI_FILE = "/data/local/tmp/oad_tvdpi";

    private static void saveTvDpi(int dpi) {
        try {
            java.io.File f = new java.io.File(TVDPI_FILE);
            if (dpi <= 0) { f.delete(); return; }
            java.io.FileOutputStream o = new java.io.FileOutputStream(f, false);
            o.write(String.valueOf(dpi).getBytes("US-ASCII"));
            o.close();
        } catch (Throwable t) {
            System.out.println("density: save failed " + t);
        }
    }

    private static int loadTvDpi() {
        try {
            java.io.File f = new java.io.File(TVDPI_FILE);
            if (!f.exists()) return 0;
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
            String line = r.readLine();
            r.close();
            if (line == null) return 0;
            return Integer.parseInt(line.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void reapplyTvDpi(Ext d) {
        int saved = loadTvDpi();
        if (saved < 72 || saved > 640) return;
        System.out.println("density: re-applying saved dpi " + saved + " on display " + d.id);
        WmDaemon.sh("wm density " + saved + " -d " + d.id);
    }

    // v20.23: external-display rotation persistence (0/90/180/270, or "free"). wm
    // user-rotation is a runtime override, so the chosen angle is kept in a file and
    // re-applied whenever the display becomes ready (HDMI re-plug, cast switch, wmd
    // restart, boot). "free" is stored as the word; a missing file means untouched (0).
    private static final String TVROT_FILE = "/data/local/tmp/oadx-tvrot";

    static void saveTvRot(int rot) {
        try {
            java.io.File f = new java.io.File(TVROT_FILE);
            java.io.FileOutputStream o = new java.io.FileOutputStream(f, false);
            o.write((rot < 0 ? "free" : String.valueOf(rot)).getBytes("US-ASCII"));
            o.close();
            System.out.println("tvrot: saved " + (rot < 0 ? "free" : (rot * 90) + "deg"));
        } catch (Throwable t) {
            System.out.println("tvrot: save failed " + t);
        }
    }

    /** -2 = no saved value, -1 = free, 0..3 = rotation index. */
    private static int loadTvRot() {
        try {
            java.io.File f = new java.io.File(TVROT_FILE);
            if (!f.exists()) return -2;
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
            String line = r.readLine();
            r.close();
            if (line == null) return -2;
            line = line.trim();
            if ("free".equalsIgnoreCase(line)) return -1;
            int rot = Integer.parseInt(line);
            return (rot >= 0 && rot <= 3) ? rot : -2;
        } catch (Throwable t) {
            return -2;
        }
    }

    /** Current saved rotation in degrees, or -1 for free. Used by CASTSTATE. */
    static int tvRotDegrees() {
        int r = loadTvRot();
        if (r == -2) return 0;
        return r < 0 ? -1 : r * 90;
    }

    private static void reapplyTvRot(Ext d) {
        int saved = loadTvRot();
        if (saved < 0) return;
        try {
            String cur = WmDaemon.sh("wm user-rotation -d " + d.id).trim();
            if (cur.contains("lock " + saved)) return;
            System.out.println("tvrot: re-applying saved rotation " + (saved * 90)
                    + " on display " + d.id);
            WmDaemon.sh("wm user-rotation -d " + d.id + " lock " + saved);
        } catch (Throwable t) {
            System.out.println("tvrot: re-apply failed " + t);
        }
    }

    // ── v20.25: mirror-mode rotation policy (follow phone gravity / rotation lock) ──

    private static final String TVROT_PREFS_FILE = "/data/local/tmp/oadx-tvrot-prefs";
    private static boolean tvRotAuto, tvRotLock, tvRotPrefsLoaded;
    private static volatile int lastGravityQuarter = -1;

    private static synchronized void loadTvRotPrefs() {
        if (tvRotPrefsLoaded) return;
        tvRotPrefsLoaded = true;
        try {
            java.io.File f = new java.io.File(TVROT_PREFS_FILE);
            if (!f.exists()) return;
            java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
            String line = r.readLine();
            r.close();
            if (line == null) return;
            String[] p = line.trim().split("\\s+");
            if (p.length >= 1) tvRotAuto = "1".equals(p[0]);
            if (p.length >= 2) tvRotLock = "1".equals(p[1]);
            if (tvRotLock) tvRotAuto = false;
        } catch (Throwable ignored) {
        }
        System.out.println("tvrot: prefs auto=" + (tvRotAuto ? 1 : 0) + " lock=" + (tvRotLock ? 1 : 0));
        System.out.flush();
    }

    private static synchronized void saveTvRotPrefs() {
        try {
            java.io.File f = new java.io.File(TVROT_PREFS_FILE);
            java.io.FileOutputStream o = new java.io.FileOutputStream(f, false);
            o.write(((tvRotAuto ? "1" : "0") + " " + (tvRotLock ? "1" : "0")).getBytes("US-ASCII"));
            o.close();
        } catch (Throwable t) {
            System.out.println("tvrot: prefs save failed " + t);
        }
    }

    static boolean isTvRotAuto() {
        loadTvRotPrefs();
        return tvRotAuto;
    }

    static boolean isTvRotLock() {
        loadTvRotPrefs();
        return tvRotLock;
    }

    static synchronized void setTvRotAuto(boolean on) {
        loadTvRotPrefs();
        tvRotAuto = on;
        if (on) tvRotLock = false;
        saveTvRotPrefs();
        System.out.println("tvrot: auto=" + (tvRotAuto ? 1 : 0) + " lock=" + (tvRotLock ? 1 : 0));
        System.out.flush();
        if (on) applyAutoRotationLocked(true);
    }

    static synchronized void setTvRotLock(boolean on) {
        loadTvRotPrefs();
        tvRotLock = on;
        if (on) tvRotAuto = false;
        saveTvRotPrefs();
        System.out.println("tvrot: auto=" + (tvRotAuto ? 1 : 0) + " lock=" + (tvRotLock ? 1 : 0));
        System.out.flush();
    }

    /** A manual TVROT command from a UI chip: stop auto so the chosen angle sticks. */
    static synchronized void noteManualTvRot() {
        loadTvRotPrefs();
        if (!tvRotAuto) return;
        tvRotAuto = false;
        saveTvRotPrefs();
    }

    /** Map the phone's gravity quarter to an external rotation matching its orientation. */
    private static void applyAutoRotationLocked(boolean force) {
        if (!"mirror".equals(mode)) return;
        loadTvRotPrefs();
        if (!tvRotAuto || tvRotLock) return;
        int q = lastGravityQuarter;
        if (q < 0) q = MirrorOrientation.lastQuarter();
        if (q < 0) {
            try {
                q = PhoneScreen.now().rot & 3;
            } catch (Throwable ignored) {
                q = 0;
            }
        }
        int rot = (1 - (q & 3)) & 3;
        if (!force && rot == tvRotDegrees()) return;
        Ext d = external();
        int ext = d != null ? d.id : -1;
        saveTvRot(rot);
        System.out.println("mirror auto-rot: phone quarter=" + q + " -> external "
                + (rot * 90) + "deg");
        System.out.flush();
        if (ext > 0) WmDaemon.sh("wm user-rotation -d " + ext + " lock " + rot);
    }

    /** Called from the accelerometer listener thread on a stable quarter change. */
    static void onPhoneGravityQuarter(int quarter) {
        synchronized (LOCK) {
            lastGravityQuarter = quarter & 3;
            applyAutoRotationLocked(false);
        }
    }

    static String setFit(boolean on) {
        synchronized (LOCK) {
            Ext d = external();
            if (d == null) return "ERR no external display";
            if (dispState != DS_READY || readyDisplayId != d.id) {
                return "ERR app_start_timeout: display_not_ready id=" + d.id
                        + " state=" + stateName(dispState);
            }
            fit = on;
            if (baseW <= 0 || baseH <= 0) {
                baseW = d.w;
                baseH = d.h;
            }
            videoCropSeq++;
            videoCropDoneSeq = -1;
            if (!on) {
                cropWantDetect = false;
                clearVideoCropLocked(d);
                return stateLine();
            }
            // Smart crop: do not touch wm size/density. The worker captures the
            // full logical frame, finds black bars / flat UI bars, then maps the
            // video rectangle through SurfaceFlinger's display projection.
            if (videoCropActive) {
                resetProjectionLocked(d);
                clearCropStateLocked();
            }
            cropNullRetries = 0;
            cropRetryAt = 0;
            cropWantDetect = true;
            startCropWorkerLocked();
            wakeCropWorker();
            return stateLine();
        }
    }

    /** Called by WindowChrome when any OAD fullscreen video task appears/disappears or changes. */
    static void onFullscreenChanged(boolean has, int taskId) {
        boolean taskChanged = has && taskId != cropFullTaskId;
        if (hasFullscreenHint == has && !taskChanged) return;
        hasFullscreenHint = has;
        cropFullTaskId = has ? taskId : -1;
        if (has) {
            synchronized (LOCK) {
                if (fit && videoCropActive) {
                    Ext d = external();
                    if (d != null) resetProjectionLocked(d);
                    clearCropStateLocked();
                }
            }
            cropNullRetries = 0;
            cropRetryAt = 0;
            cropWantDetect = true;
        }
        cropEventSeq++;
        wakeCropWorker();
    }

    /** Backward-compatible single-arg form for older callers. */
    static void onFullscreenChanged(boolean has) {
        onFullscreenChanged(has, has ? cropFullTaskId : -1);
    }

    /** Lock-free copy of the active video crop source rect (logical pixels), or null. */
    static Rect videoCropRect() {
        Rect r = videoCropView;
        return r == null ? null : new Rect(r);
    }

    private static void clearCropStateLocked() {
        videoCropActive = false;
        videoCrop.setEmpty();
        videoDest.setEmpty();
        videoCropView = null;
    }

    private static void clearVideoCropLocked(Ext d) {
        if (d != null) resetProjectionLocked(d);
        clearCropStateLocked();
    }

    private static void resetProjectionLocked(Ext d) {
        if (d == null || d.physId == 0 || d.w <= 0 || d.h <= 0 || d.pw <= 0 || d.ph <= 0) return;
        // v20.24: honour the display rotation in SurfaceFlinger's projection. AOSP's
        // LogicalDisplay only passes displayInfo.rotation into setProjection when the
        // display device has FLAG_ROTATES_WITH_CONTENT, which an external HDMI panel
        // does not: wm user-rotation therefore leaves the physical scanout unrotated
        // and the framework only letterboxes the portrait logical frame upright in the
        // landscape panel. OAD owns this display's projection anyway (video crop uses
        // it), so set the orientation explicitly and map the logical frame across the
        // rotated panel: 90/270 fill a 1440x2160 scanout (sideways on a landscape
        // monitor, upright once it is turned portrait), like Windows/Linux rotation.
        int rot = d.rotation & 3;
        int ow = (rot == 1 || rot == 3) ? d.ph : d.pw;
        int oh = (rot == 1 || rot == 3) ? d.pw : d.ph;
        Rect fit = fitRect(d.w, d.h, ow, oh);
        System.out.println("projection: rot=" + (rot * 90) + "deg logical=" + d.w + "x" + d.h
                + " panel=" + d.pw + "x" + d.ph + " -> " + fit.toShortString());
        setDisplayProjection(d, new Rect(0, 0, d.w, d.h), fit, rot);
    }

    /** v20.7: geometry of an active crop for overlay (exit capsule) hit mapping.
     *  {cropL,cropT,cropR,cropB, destL,destT,destR,destB, logW,logH, physW,physH} or null. */
    static int[] cropViewGeom() {
        synchronized (LOCK) {
            if (!videoCropActive || videoCrop.isEmpty() || videoDest.isEmpty()) return null;
            Ext d = external();
            if (d == null) return null;
            return new int[]{videoCrop.left, videoCrop.top, videoCrop.right, videoCrop.bottom,
                    videoDest.left, videoDest.top, videoDest.right, videoDest.bottom,
                    d.w, d.h, d.pw, d.ph};
        }
    }

    private static boolean setDisplayProjection(Ext d, Rect layer, Rect display, int orientation) {
        if (d == null || d.physId == 0) return false;
        try {
            Class<?> control = Refl.cls("android.view.SurfaceControl");
            IBinder token = (IBinder) Refl.callStatic(control, "getPhysicalDisplayToken",
                    new Class<?>[]{long.class}, d.physId);
            if (token == null) {
                System.out.println("smart fit: no display token for " + d.physId);
                return false;
            }
            Refl.callStatic(control, "openTransaction", new Class<?>[]{});
            try {
                Refl.callStatic(control, "setDisplayProjection",
                        new Class<?>[]{IBinder.class, int.class, Rect.class, Rect.class},
                        token, orientation & 3, layer, display);
            } finally {
                Refl.callStatic(control, "closeTransaction", new Class<?>[]{});
            }
            return true;
        } catch (Throwable t) {
            System.out.println("smart fit: setDisplayProjection failed: " + t);
            return false;
        }
    }

    private static boolean applyVideoCropLocked(Ext d, Rect src) {
        if (d == null || d.pw <= 0 || d.ph <= 0 || d.w <= 0 || d.h <= 0) return false;
        if ((d.rotation & 3) != 0) return false;   // v20.24: crop projection is orientation 0 only
        Rect s = new Rect(src);
        if (!s.intersect(0, 0, d.w, d.h) || s.width() < 16 || s.height() < 16) return false;
        double panel = d.pw / (double) d.ph;
        double aspect = s.width() / (double) s.height();
        // v20.7: proportional maximum fit in the panel - never stretch, never centre-crop
        // the video content (the old "within 8% of panel aspect -> centre-crop" branch cut
        // up to 8% of the picture and turned a harmless letterbox into a zoomed crop).
        int dw, dh;
        if (aspect > panel) {
            dw = d.pw;
            dh = Math.max(1, Math.round((float) (d.pw / aspect)));
        } else {
            dh = d.ph;
            dw = Math.max(1, Math.round((float) (d.ph * aspect)));
        }
        // What the panel already shows for this content without a crop: the base projection
        // fits the whole logical frame into the panel. Only crop when the maximum fit is a
        // real enlargement (>= 5%); otherwise the crop would only shift / hide app UI
        // (e.g. a 16:9 feed on a 3:2 panel) for no gain.
        double baseScale = Math.min(d.pw / (double) d.w, d.ph / (double) d.h);
        double fitScale = Math.min(dw / (double) s.width(), dh / (double) s.height());
        double gain = fitScale / Math.max(1e-6, baseScale);
        if (gain < MIN_CROP_GAIN) {
            System.out.println("smart crop: " + s.toShortString() + " gain="
                    + String.format(java.util.Locale.ROOT, "%.3f", gain)
                    + " <= " + MIN_CROP_GAIN + " - keep full frame (no zoom, no crop)");
            return false;
        }
        int dx = (d.pw - dw) / 2, dy = (d.ph - dh) / 2;
        Rect dest = new Rect(dx, dy, dx + dw, dy + dh);
        if (!setDisplayProjection(d, s, dest, 0)) return false;
        videoCrop.set(s);
        videoDest.set(dest);
        videoCropActive = true;
        videoCropView = new Rect(s);
        System.out.println("smart fit applied src=" + s.toShortString() + " dest=" + dest.toShortString()
                + " gain=" + String.format(java.util.Locale.ROOT, "%.3f", gain)
                + " logical=" + d.w + "x" + d.h + " phys=" + d.pw + "x" + d.ph);
        return true;
    }

    private static void startCropWorkerLocked() {
        synchronized (CROP_LOCK) {
            if (cropWorkerStarted) return;
            cropWorkerStarted = true;
            Thread t = new Thread(DisplayMirror::cropLoop, "oad-video-crop");
            t.setDaemon(true);
            t.start();
            if (!inputWatchStarted) {
                inputWatchStarted = true;
                Thread iw = new Thread(DisplayMirror::inputWatchLoop, "oad-video-input");
                iw.setDaemon(true);
                iw.start();
            }
        }
    }

    /**
     * Watch USB/BT mouse and external touch devices for motion. A swipe in a video
     * feed (Douyin etc.) changes the video aspect while the app stays fullscreen;
     * once the gesture settles, the crop worker re-detects the new video rectangle.
     * The phone's own goodix touchscreen is deliberately excluded.
     */
    private static void inputWatchLoop() {
        while (true) {
            try {
                java.util.List<String> extPaths = new java.util.ArrayList<>();
                java.util.List<String> phonePaths = new java.util.ArrayList<>();
                java.io.BufferedReader br = new java.io.BufferedReader(
                        new java.io.FileReader("/proc/bus/input/devices"));
                String line, name = "", handlers = "";
                while (true) {
                    line = br.readLine();
                    if (line == null || line.trim().isEmpty()) {
                        String ln = name.toLowerCase();
                        boolean tntTouch = ln.contains("tnt go") && !ln.contains("keyboard");
                        if (handlers.contains("event")
                                && (ln.contains("touch") || ln.contains("mouse")
                                    || ln.contains("goodix_ts") || tntTouch)) {
                            java.util.List<String> into = ln.contains("goodix") ? phonePaths : extPaths;
                            for (String tok : handlers.split("\\s+")) {
                                if (tok.startsWith("event")) into.add("/dev/input/" + tok);
                            }
                        }
                        name = ""; handlers = "";
                        if (line == null) break;
                        continue;
                    }
                    if (line.startsWith("N: Name=")) name = line.substring(8).replace("\"", "").trim();
                    else if (line.startsWith("H: Handlers=")) handlers = line.substring(12).trim();
                }
                br.close();
                if (extPaths.isEmpty() && phonePaths.isEmpty()) {
                    Thread.sleep(2500L);
                    continue;
                }
                System.out.println("smart crop: input watcher on " + extPaths
                        + (phonePaths.isEmpty() ? "" : " + phone " + phonePaths));
                Thread et = new Thread(() -> watchInput(extPaths, false), "oad-input-ext");
                et.setDaemon(true);
                et.start();
                Thread pt = null;
                if (!phonePaths.isEmpty()) {
                    pt = new Thread(() -> watchInput(phonePaths, true), "oad-input-phone");
                    pt.setDaemon(true);
                    pt.start();
                }
                et.join();
                if (pt != null) pt.join();
            } catch (Throwable t) {
                System.out.println("smart crop: input watcher error " + t);
            }
            try { Thread.sleep(1500L); } catch (InterruptedException ignored) {}
        }
    }

    /**
     * v20.11: reads raw input_event structs (24 bytes) from the given devices. The phone's
     * own goodix touchscreen is only watched to retrigger the crop in mirror mode — there
     * the user operates the phone directly, and a swipe changes the video aspect exactly
     * like a swipe on the external touch screen does in TV mode.
     */
    private static void watchInput(java.util.List<String> paths, boolean phoneTouch) {
        try {
            StringBuilder cmd = new StringBuilder();
            for (int k = 0; k < paths.size(); k++) {
                if (k > 0) cmd.append(" & ");
                cmd.append("cat ").append(paths.get(k));
            }
            cmd.append(" & wait");
            Process p = new ProcessBuilder("su", "-c", cmd.toString())
                    .redirectErrorStream(true).start();
            java.io.InputStream in = p.getInputStream();
            byte[] buf = new byte[24 * 32];
            int carry = 0;
            while (true) {
                int n = in.read(buf, carry, buf.length - carry);
                if (n < 0) break;
                int total = carry + n;
                int off = 0;
                for (; off + 24 <= total; off += 24) {
                    int type = (buf[off + 16] & 255) | ((buf[off + 17] & 255) << 8);
                    int code = (buf[off + 18] & 255) | ((buf[off + 19] & 255) << 8);
                    int val = (buf[off + 20] & 255) | ((buf[off + 21] & 255) << 8)
                            | ((buf[off + 22] & 255) << 16) | (buf[off + 23] << 24);
                    boolean motion = (type == 2 && (code == 0 || code == 1) && val != 0)
                            || (type == 3 && (code == 0 || code == 53 || code == 54));
                    if (motion && (!phoneTouch || "mirror".equals(mode))) {
                        lastCropMotionAt = android.os.SystemClock.uptimeMillis();
                        wakeCropWorker();
                    }
                }
                carry = total - off;
                if (carry > 0) System.arraycopy(buf, off, buf, 0, carry);
            }
            try { p.waitFor(); } catch (Throwable ignored) {}
        } catch (Throwable t) {
            System.out.println("smart crop: input watcher error " + t);
        }
    }

    private static void wakeCropWorker() {
        synchronized (CROP_LOCK) {
            cropWake = true;
            CROP_LOCK.notifyAll();
        }
    }

    private static void cropLoop() {
        while (true) {
            synchronized (CROP_LOCK) {
                if (!cropWake) {
                    try {
                        CROP_LOCK.wait(250L);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
                cropWake = false;
            }
            Ext d = null;
            long physId = 0;
            int w = 0, h = 0;
            boolean need = false;
            boolean mirrorMode = false;
            synchronized (LOCK) {
                d = external();
                if (d == null || dispState != DS_READY || readyDisplayId != d.id) {
                    clearCropStateLocked();
                    continue;
                }
                // v20.24: video de-letterbox captures the logical (unrotated) frame and
                // maps it with an orientation-0 projection; with a rotated external panel
                // skip it so it cannot undo the scanout rotation.
                if ((d.rotation & 3) != 0) {
                    if (videoCropActive) clearVideoCropLocked(d);
                    continue;
                }
                // v20.11: mirror mode has no WindowChrome entries on display 23 (the
                // picture is the phone screen mirrored by a SurfaceControl layer), so
                // the TV-mode "a fullscreen task is up" hint is never set there. The
                // mirror picture is the phone's own screen; let the detector inspect
                // it whenever fit is on (the gain test still rejects anything that
                // would not get bigger).
                mirrorMode = "mirror".equals(mode);
                if (!fit || (!hasFullscreenHint && !mirrorMode)) {
                    if (videoCropActive) clearVideoCropLocked(d);
                    continue;
                }
                long nowUp = android.os.SystemClock.uptimeMillis();
                long idle = nowUp - lastCropMotionAt;
                // v20.7: after a swipe/drag settles, re-detect whether or not a crop is
                // active. The previous video may have had no crop (gain too small) while
                // the next one needs one (Douyin feed: 16:9 -> 9:16 -> 4:3 in a row).
                boolean motionRedetect = lastCropMotionAt > cropAppliedAt
                        && idle >= 450L && idle <= 1400L;
                boolean retryDue = !videoCropActive && cropRetryAt > 0L && nowUp >= cropRetryAt;
                if (!cropWantDetect && !motionRedetect && !retryDue) continue;
                if (d.physId == 0) continue;
                // If a previous crop is live, restore the base projection before capturing
                // so screencap returns the whole logical layerStack.
                if (videoCropActive) {
                    resetProjectionLocked(d);
                    clearCropStateLocked();
                }
                physId = d.physId;
                w = d.w;
                h = d.h;
                need = true;
            }
            if (!need) continue;
            System.out.println("smart crop: detecting on display phys=" + physId + " " + w + "x" + h
                    + (mirrorMode ? " (mirror)" : ""));
            Rect r = VideoCropDetector.detect(physId, w, h,
                    mirrorMode ? VideoCropDetector.DARK_LIMIT_MIRROR : VideoCropDetector.DARK_LIMIT);
            synchronized (LOCK) {
                Ext now = external();
                if (now == null || now.id != d.id || now.physId != physId) continue;
                if (!fit || (!hasFullscreenHint && !"mirror".equals(mode))
                        || dispState != DS_READY || readyDisplayId != now.id) {
                    resetProjectionLocked(now);
                    clearCropStateLocked();
                    continue;
                }
                // v20.7: the old flicker-free "inner verify" pass re-detected black bars
                // inside the already cropped picture and zoomed again (observed: 2160x1156
                // -> 1940x1120, cutting 112 px off both sides of the video and the bottom
                // subtitles). It is gone: one detection per full frame, never a second zoom.
                if (now.w != w || now.h != h) continue;
                if (videoCropActive) continue;
                videoCropDoneSeq = videoCropSeq;
                cropWantDetect = false;
                cropAppliedAt = android.os.SystemClock.uptimeMillis();
                if (r == null) {
                    resetProjectionLocked(now);
                    clearCropStateLocked();
                    if (cropNullRetries < 3) {
                        cropNullRetries++;
                        cropRetryAt = android.os.SystemClock.uptimeMillis() + 750L;
                        System.out.println("smart fit: no crop this frame, retry "
                                + cropNullRetries + "/3 in 750ms");
                    } else {
                        cropRetryAt = 0;
                        System.out.println("smart fit: frame is already full screen, no projection crop");
                    }
                    continue;
                }
                if (!applyVideoCropLocked(now, r)) {
                    // No real gain (or the projection was refused): stay on the uncropped,
                    // proportionally fitted frame and do not retry until something changes.
                    resetProjectionLocked(now);
                    clearCropStateLocked();
                    cropRetryAt = 0;
                } else {
                    cropNullRetries = 0;
                    cropRetryAt = 0;
                }
            }
        }
    }

    // ── touch / keys coming from the external overlay ───────────────────────

    static String touch(int want, int ex, int ey) {
        synchronized (LOCK) {
            if (!"mirror".equals(mode)) return "ERR not mirror";
            if (want == 2) {
                // v20.26: cancel the phone-side gesture (MirrorInputActivity ACTION_CANCEL).
                ensureInput().cancel();
                return "OK";
            }
            Ext d = activeExt != null ? activeExt : external();
            if (d == null || dest.isEmpty()) return "ERR no mirror picture";
            // The overlay reports coordinates in the display's logical space.
            float nx = clamp((ex + 0.5f) / Math.max(1, d.w), 0f, 1f) * layerW;
            float ny = clamp((ey + 0.5f) / Math.max(1, d.h), 0f, 1f) * layerH;
            // v20.11: under an active video crop the picture is drawn through the display
            // projection (videoCrop -> videoDest) while taps still arrive in plain logical
            // coordinates. Map the tap back through the projection before the mirror fit.
            if (videoCropActive && !videoCrop.isEmpty() && !videoDest.isEmpty()
                    && videoDest.width() > 0 && videoDest.height() > 0) {
                float kx = (videoCrop.width() - 1) / (float) Math.max(1, videoDest.width() - 1);
                float ky = (videoCrop.height() - 1) / (float) Math.max(1, videoDest.height() - 1);
                nx = videoCrop.left + clamp((nx - videoDest.left) * kx, 0f, videoCrop.width() - 1);
                ny = videoCrop.top + clamp((ny - videoDest.top) * ky, 0f, videoCrop.height() - 1);
            }
            float rx = clamp((nx - dest.left) / Math.max(1, dest.width()), 0f, 1f);
            float ry = clamp((ny - dest.top) / Math.max(1, dest.height()), 0f, 1f);
            int px = Math.round(rx * (phoneW - 1));
            int py = Math.round(ry * (phoneH - 1));
            ensureInput().pointer(px, py,
                    want != 0 ? MotionEvent.BUTTON_PRIMARY : 0, 0);
            return "OK";
        }
    }

    static String key(boolean down, int code, int meta) {
        synchronized (LOCK) {
            if (!"mirror".equals(mode)) return "ERR not mirror";
            ensureInput().key(down, code, 0, meta);
            return "OK";
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    // ── one-second upkeep from the watchdog ─────────────────────────────────

    private static void restoreDesktopIfNeeded(Ext d) {
        if (!pendingDesktopFit) return;
        // Wait until the framework has actually applied the requested logical size.
        if (d.w != pendingDesktopW || d.h != pendingDesktopH) return;
        try {
            for (Wm.TaskRec t : Wm.tasksOnDisplay(d.id)) {
                if (!WmDaemon.LAUNCHER.equals(t.pkg)) continue;
                if (t.activity == null || !t.activity.endsWith("LauncherActivity")) continue;
                Rect want = new Rect(0, 0, d.w, d.h);
                if (!t.bounds.equals(want)) {
                    Object wct = Wm.newTransaction();
                    Wm.setBounds(wct, t.token, want);
                    Wm.applyTransaction(wct);
                    System.out.println("desktop bounds restored to " + want + " on display " + d.id);
                }
                pendingDesktopFit = false;
                WindowChrome.armTvReflow(fit);
                return;
            }
        } catch (Throwable t) {
            System.out.println("desktop bounds restore: " + t);
        }
    }

    // ── v9: keep TV apps on the TV across a display re-create ───────────────

    private static void collectExternalApps(int displayId, ArrayList<SavedApp> out) {
        out.clear();
        try {
            for (Wm.TaskRec t : Wm.tasksOnDisplay(displayId)) {
                if (t == null || t.pkg == null) continue;
                if (WmDaemon.LAUNCHER.equals(t.pkg)) continue;
                if (t.activityType == 2 || t.activityType == 3) continue; // home / recents
                if (t.activity != null && t.activity.endsWith("MirrorInputActivity")) continue;
                SavedApp s = new SavedApp();
                s.taskId = t.taskId;
                s.pkg = t.pkg;
                s.activity = t.activity;
                s.windowingMode = t.windowingMode;
                if (t.bounds != null) s.bounds.set(t.bounds);
                out.add(s);
            }
        } catch (Throwable t) {
            System.out.println("tv collect apps: " + t);
        }
    }

    private static void refreshRolling(int displayId) {
        collectExternalApps(displayId, rolling);
    }

    private static void promoteRolling(String why, long windowMs) {
        if (rolling.isEmpty()) return;
        savedApps.clear();
        savedApps.addAll(rolling);
        // Fresh SavedApp copies: entries promoted here may already carry bounds data
        // from the rolling list; reset retry books so recovery starts clean.
        for (SavedApp s : savedApps) {
            s.tries = 0;
            s.relaunched = false;
            s.boundsApplied = false;
        }
        rolling.clear();
        savedUntil = SystemClock.uptimeMillis() + windowMs;
        System.out.println("tv hotplug " + why + ": pending apps=" + savedApps.size());
    }

    private static void snapshotExternalApps(Ext d) {
        collectExternalApps(d.id, savedApps);
        for (SavedApp s : savedApps) {
            s.fullscreen = s.bounds.left <= 0 && s.bounds.top <= 0
                    && s.bounds.right >= d.w - 2 && s.bounds.bottom >= d.h - 2;
        }
        savedUntil = SystemClock.uptimeMillis() + 20000;
        if (!savedApps.isEmpty()) {
            System.out.println("tv save apps=" + savedApps.size() + " on display " + d.id);
        }
    }

    private static void recoverSavedApps(Ext d) {
        if (savedApps.isEmpty()) return;
        long now = SystemClock.uptimeMillis();
        if (now > savedUntil) {
            savedApps.clear();
            return;
        }
        List<Wm.TaskRec> all;
        try {
            all = Wm.allTasks();
        } catch (Throwable t) {
            return;
        }
        boolean moved = false;
        for (int i = savedApps.size() - 1; i >= 0; i--) {
            SavedApp s = savedApps.get(i);
            Wm.TaskRec found = null;
            for (Wm.TaskRec t : all) {
                if (s.taskId > 0 && t.taskId == s.taskId) {
                    found = t;
                    break;
                }
                if (s.taskId <= 0 && s.pkg != null && s.pkg.equals(t.pkg) && t.displayId == d.id) {
                    found = t;
                }
            }
            if (found != null && found.displayId == d.id) {
                // Bounds may have been reset when the task was moved back from the
                // phone after a display rebuild; re-apply the pre-unplug rectangle once.
                if (!s.boundsApplied && found.windowingMode == 5
                        && s.bounds.width() > 0 && s.bounds.height() > 0) {
                    // The display may have changed logical size since the snapshot (TVFIT,
                    // TVSIZE, TVDPI): never restore the old oversized rect. A task that was
                    // fullscreen before the resize stays fullscreen on the new logical
                    // panel; other windows are clamped back inside it.
                    Rect target = restoredRect(d, s);
                    if (!found.bounds.equals(target)) {
                        try {
                            Object wct = Wm.newTransaction();
                            Wm.setBounds(wct, found.token, target);
                            if (s.fullscreen) {
                                Wm.setAppBounds(wct, found.token, new Rect(target));
                            }
                            Wm.applyTransaction(wct);
                            System.out.println("tv restore bounds task=" + found.taskId + " " + target);
                            s.boundsApplied = true;
                            moved = true;
                            continue;
                        } catch (Throwable t) {
                            System.out.println("tv restore bounds task=" + found.taskId + ": " + t);
                        }
                    }
                }
                savedApps.remove(i);
                continue;
            }
            if (found != null) {
                // The task survived but got moved to the phone display when the
                // external display was recreated. Move it back and raise it.
                if (s.tries >= 4) {
                    savedApps.remove(i);
                    continue;
                }
                s.tries++;
                try {
                    Wm.moveTaskToDisplay(found.taskId, d.id);
                    AppTasks.focus(found.taskId);
                    System.out.println("tv restore task=" + found.taskId + " " + found.pkg
                            + " from display " + found.displayId + " -> " + d.id);
                    // v20.7: moving a task back does not restore its rectangle, and a task
                    // pulled to the phone earlier is fullscreen there (v20.4 PULLAPP). Put
                    // it back into freeform with its saved, clamped bounds.
                    sleep(220);
                    Wm.TaskRec back = Wm.taskById(d.id, found.taskId);
                    if (back != null && back.token != null) {
                        Rect target = restoredRect(d, s);
                        Object wct = Wm.newTransaction();
                        if (back.windowingMode != 5) Wm.setWindowingMode(wct, back.token, 5);
                        Wm.setBounds(wct, back.token, target);
                        Wm.setAppBounds(wct, back.token, target);
                        Wm.transition(wct);
                        s.boundsApplied = true;
                        System.out.println("tv restore bounds task=" + found.taskId + " " + target);
                    }
                    moved = true;
                } catch (Throwable t) {
                    System.out.println("tv restore task=" + found.taskId + ": " + t);
                }
                continue;
            }
            // Task disappeared entirely: relaunch its component once on the TV.
            if (!s.relaunched && s.pkg != null && s.activity != null && !s.activity.equals("?")) {
                s.relaunched = true;
                try {
                    WmDaemon.sh("am start --user 0 --display " + d.id + " -n "
                            + s.pkg + "/" + s.activity);
                    System.out.println("tv relaunch " + s.pkg + "/" + s.activity + " on " + d.id);
                    // v20.7: once the relaunched task shows up, restore its old rectangle.
                    s.until = now + 9000L;
                    pendingRestore.add(s);
                    moved = true;
                } catch (Throwable t) {
                    System.out.println("tv relaunch " + s.pkg + ": " + t);
                }
                continue;
            }
            savedApps.remove(i);
        }
        if (moved) WindowChrome.armTvReflow(fit);
    }

    /** Clamp a saved rectangle into the current logical display (v20.7, shared by all restore paths). */
    private static Rect restoredRect(Ext d, SavedApp s) {
        Rect target = new Rect(s.bounds);
        if (s.fullscreen) {
            target.set(0, 0, d.w, d.h);
        } else {
            int tw = Math.min(target.width(), d.w);
            int th = Math.min(target.height(), d.h);
            int tl = Math.max(0, Math.min(target.left, d.w - tw));
            int tt = Math.max(0, Math.min(target.top, d.h - th));
            target.set(tl, tt, tl + tw, tt + th);
        }
        return target;
    }

    /** v20.7: a relaunched app task appeared on the rebuilt display - restore its rectangle. */
    private static void applyPendingRestore(Ext d) {
        if (pendingRestore.isEmpty()) return;
        long now = SystemClock.uptimeMillis();
        for (int i = pendingRestore.size() - 1; i >= 0; i--) {
            SavedApp s = pendingRestore.get(i);
            if (now > s.until) {
                pendingRestore.remove(i);
                continue;
            }
            Wm.TaskRec found = null;
            try {
                for (Wm.TaskRec t : Wm.tasksOnDisplay(d.id)) {
                    if (t.pkg != null && t.pkg.equals(s.pkg)) {
                        found = t;
                        break;
                    }
                }
            } catch (Throwable ignored) {
            }
            if (found == null || found.token == null) continue;
            try {
                Rect target = restoredRect(d, s);
                Object wct = Wm.newTransaction();
                if (found.windowingMode != 5) Wm.setWindowingMode(wct, found.token, 5);
                Wm.setBounds(wct, found.token, target);
                Wm.setAppBounds(wct, found.token, target);
                Wm.transition(wct);
                System.out.println("tv restore relaunched pkg=" + s.pkg + " task=" + found.taskId
                        + " " + target);
            } catch (Throwable t) {
                System.out.println("tv restore relaunched pkg=" + s.pkg + ": " + t);
            }
            pendingRestore.remove(i);
        }
    }

    // v20.7: persist the rolling TV snapshot so a wmd restart during an HDMI disconnect
    // still brings the session back ("断线保活 / 应用续传").
    private static final String STATE_FILE =
            "/data/local/tmp/z50u_openandroiddex/tv_state.txt";
    private static long lastStateWriteAt;
    private static String lastStateText = "";

    private static void persistRolling(Ext d) {
        long now = SystemClock.uptimeMillis();
        if (now - lastStateWriteAt < 2500L) return;
        lastStateWriteAt = now;
        StringBuilder b = new StringBuilder();
        b.append("v1 ").append(d.w).append(' ').append(d.h).append(' ').append(d.density).append('\n');
        for (SavedApp s : rolling) {
            if (s.pkg == null) continue;
            String act = s.activity == null ? "-" : s.activity;
            b.append("app ").append(s.bounds.left).append(' ').append(s.bounds.top).append(' ')
                    .append(s.bounds.right).append(' ').append(s.bounds.bottom).append(' ')
                    .append(s.fullscreen ? 1 : 0).append(' ').append(s.windowingMode).append(' ')
                    .append(s.pkg).append(' ').append(act).append('\n');
        }
        String text = b.toString();
        if (text.equals(lastStateText)) return;
        lastStateText = text;
        try {
            java.io.File f = new java.io.File(STATE_FILE);
            java.io.File tmp = new java.io.File(STATE_FILE + ".tmp");
            java.io.FileOutputStream o = new java.io.FileOutputStream(tmp);
            try { o.write(text.getBytes("UTF-8")); } finally { o.close(); }
            if (!tmp.renameTo(f)) {
                java.io.FileOutputStream o2 = new java.io.FileOutputStream(f);
                try { o2.write(text.getBytes("UTF-8")); } finally { o2.close(); }
                tmp.delete();
            }
        } catch (Throwable t) {
            // best effort: keep the in-memory snapshot working even without the file
        }
    }

    private static void loadPersistedIfNeeded(Ext d) {
        if (!savedApps.isEmpty() || !rolling.isEmpty()) return;
        // Never resurrect an old session after a reboot: only a state written shortly
        // before this display came back counts.
        if (android.os.SystemClock.elapsedRealtime() < 240000L) return;
        try {
            java.io.File f = new java.io.File(STATE_FILE);
            if (!f.exists() || f.length() == 0 || f.length() > 65536) return;
            if (System.currentTimeMillis() - f.lastModified() > 10 * 60 * 1000L) return;
            java.io.BufferedReader br = new java.io.BufferedReader(
                    new java.io.InputStreamReader(new java.io.FileInputStream(f), "UTF-8"));
            String line;
            long now = SystemClock.uptimeMillis();
            while ((line = br.readLine()) != null) {
                String[] p = line.trim().split(" ", 8);
                if (p.length < 8 || !"app".equals(p[0])) continue;
                try {
                    SavedApp s = new SavedApp();
                    s.bounds.set(Integer.parseInt(p[1]), Integer.parseInt(p[2]),
                            Integer.parseInt(p[3]), Integer.parseInt(p[4]));
                    s.fullscreen = "1".equals(p[5]);
                    s.windowingMode = Integer.parseInt(p[6]);
                    String rest = p[7];
                    int sp = rest.indexOf(' ');
                    s.pkg = sp > 0 ? rest.substring(0, sp) : rest;
                    s.activity = sp > 0 ? rest.substring(sp + 1) : null;
                    s.taskId = 0;
                    savedApps.add(s);
                } catch (Throwable ignored) {
                }
            }
            br.close();
            if (!savedApps.isEmpty()) {
                savedUntil = now + 30000L;
                System.out.println("tv restore: loaded " + savedApps.size()
                        + " persisted window(s) from " + STATE_FILE);
            }
        } catch (Throwable t) {
            System.out.println("tv restore: load " + t);
        }
    }

    static void tick() {
        try {
            synchronized (LOCK) {
                Ext d = external();
                long now = SystemClock.uptimeMillis();
                if (d == null) {
                    if (dispState != DS_NONE) {
                        int oldId = readyDisplayId >= 0 ? readyDisplayId : lastExtId;
                        eventLocked("display_removed", oldId,
                                "state=" + stateName(dispState) + " gen=" + dispGen);
                        dispState = DS_NONE;
                        dispGen++;
                        dispStateSince = now;
                        candidateSince = now;
                        readyDisplayId = -1;
                        candidateSig = "";
                        readySig = "";
                        lastDisplayError = "";
                        WindowChrome.displayInvalidated(oldId);
                        AppKeepAlive.releaseAll("display_removed");
                        LOCK.notifyAll();
                    }
                    // HDMI physically gone: freeze what was on the TV right before the
                    // display vanished. Android usually evacuates its tasks to display 0.
                    if (lastExtId > 0) {
                        promoteRolling("display " + lastExtId + " removed", 60000);
                        System.out.println("tv hotplug waiting for a rebuilt display");
                    }
                    lastExtId = -1;
                    launcherWatchUntil = 0;
                    mirrorStartedForId = -1;
                    if (layer != null) releaseLayer();
                    activeExt = null;
                    clearCropStateLocked();
                    hasFullscreenHint = false;
                    lastProjectionResetFor = -1;
                    MouseRouter.stop();
                    TouchRouter.stop("display removed");
                    PhoneDisplay.restoreAll();
                    MirrorBarOverlay.clear();
                    return;
                }
                String sd = sig(d);
                if (lastExtId > 0 && lastExtId != d.id) {
                    // The old display was replaced between two ticks (no null observation).
                    int old = lastExtId;
                    if (dispState != DS_NONE) {
                        eventLocked("display_removed", old,
                                "replaced_by=" + d.id + " state=" + stateName(dispState)
                                        + " gen=" + dispGen);
                    }
                    WindowChrome.displayInvalidated(old);
                    AppKeepAlive.releaseAll("display_replaced");
                    clearCropStateLocked();
                    hasFullscreenHint = false;
                    lastProjectionResetFor = -1;
                    dispState = DS_NONE;
                    TouchRouter.stop("display replaced");
                    PhoneDisplay.restoreAll();
                    MirrorBarOverlay.clear();
                    dispGen++;
                    dispStateSince = now;
                    readyDisplayId = -1;
                    candidateSig = "";
                    readySig = "";
                    lastDisplayError = "";
                    LOCK.notifyAll();
                }
                boolean freshDisplay = lastExtId > 0 && lastExtId != d.id;
                if (freshDisplay) {
                    promoteRolling("display " + lastExtId + " -> " + d.id, 25000);
                }
                if (lastExtId != d.id || lastExtW != d.w || lastExtH != d.h || lastExtDpi != d.density) {
                    System.out.println("tv ext display=" + d + " (was id=" + lastExtId
                            + " " + lastExtW + "x" + lastExtH + "@" + lastExtDpi + ")");
                }
                if (lastExtId != d.id) {
                    // Let oadctl/Launcher bring the desktop up on the rebuilt display;
                    // watch it here too in case the shell watcher misses the swap.
                    launcherWatchUntil = now + 15000L;
                    lastLauncherStartAt = 0;
                    mirrorStartedForId = -1;
                }

                // ── v17 state machine (P0-2) ────────────────────────────────
                if (dispState == DS_NONE) {
                    dispState = DS_CONNECTED;
                    dispGen++;
                    dispStateSince = now;
                    connectedAt = now;
                    candidateSince = now;
                    candidateSig = sd;
                    readyDisplayId = -1;
                    readySig = "";
                    lastDisplayError = "";
                    eventLocked("display_connected", d.id, sd + " gen=" + dispGen);
                } else if (dispState == DS_READY) {
                    if (!sd.equals(readySig)) {
                        dispState = DS_WAIT_READY;
                        candidateSig = sd;
                        candidateSince = now;
                        connectedAt = now;
                        dispGen++;
                        lastDisplayError = "";
                        dispStateSince = now;
                        resetProjectionLocked(d);
                        clearCropStateLocked();
                        cropNullRetries = 0;
                        cropRetryAt = 0;
                        lastProjectionResetFor = -1;
                        eventLocked("display_changed", d.id,
                                "was=" + readySig + " now=" + sd + " gen=" + dispGen);
                    }
                } else {
                    if (!sd.equals(candidateSig)) {
                        candidateSig = sd;
                        candidateSince = now;
                        connectedAt = now;
                        dispGen++;
                        dispState = DS_WAIT_READY;
                        lastDisplayError = "";
                        dispStateSince = now;
                        eventLocked("display_changed", d.id,
                                "while_waiting sig=" + sd + " gen=" + dispGen);
                    }
                }
                if (dispState == DS_CONNECTED) dispState = DS_WAIT_READY;
                if (dispState == DS_WAIT_READY || dispState == DS_ERROR) {
                    if (sd.equals(candidateSig) && now - candidateSince >= READY_STABLE_MS) {
                        dispState = DS_READY;
                        readyDisplayId = d.id;
                        readySig = sd;
                        lastDisplayError = "";
                        dispStateSince = now;
                        eventLocked("display_ready", d.id,
                                "sig=" + sd + " gen=" + dispGen
                                        + " waited=" + (now - connectedAt) + "ms");
                        WindowChrome.displayReady(d.id);
                        reapplyTvDpi(d);   // v20.17: after hotplug / reboot / wmd restart, restore the saved density
                        reapplyTvRot(d);   // v20.23: same for the saved external-screen rotation (0/90/180/270)
                    } else if (dispState != DS_ERROR && now - connectedAt >= READY_ERROR_MS) {
                        dispState = DS_ERROR;
                        dispStateSince = now;
                        lastDisplayError = "display_not_stable sig=" + sd;
                        eventLocked("display_error", d.id, lastDisplayError);
                    }
                }
                boolean ready = dispState == DS_READY && readyDisplayId == d.id;

                lastExtId = d.id;
                lastExtW = d.w;
                lastExtH = d.h;
                lastExtDpi = d.density;
                activeExt = d;
                if (ready && lastProjectionResetFor != d.id) {
                    lastProjectionResetFor = d.id;
                    resetProjectionLocked(d);
                    clearCropStateLocked();
                    cropNullRetries = 0;
                    cropRetryAt = 0;
                    if (fit) {
                        // Re-detect on the rebuilt display once a fullscreen task is seen.
                        videoCropSeq++;
                        videoCropDoneSeq = -1;
                        cropWantDetect = true;
                        startCropWorkerLocked();
                        wakeCropWorker();
                    }
                }
                if (ready) {
                    loadPersistedIfNeeded(d);
                    recoverSavedApps(d);
                    applyPendingRestore(d);
                    restoreDesktopIfNeeded(d);
                }
                // While the display is alive keep a fresh snapshot for the next unplug.
                refreshRolling(d.id);
                persistRolling(d);
                if (ready && !"mirror".equals(mode)) AppKeepAlive.tick(d.id);
                if (!ready) return;
                // v20.26: remap external touchscreen through the active rotation; at
                // rotation 0 TouchRouter stops and the native input stack owns touches.
                TouchRouter.update(d.id, d.pw, d.ph, d.w, d.h, d.rotation & 3);
                // Desktop safety net on a rebuilt display.
                if (!"mirror".equals(mode) && now < launcherWatchUntil
                        && now - lastLauncherStartAt > 3500L) {
                    lastLauncherStartAt = now;
                    int host = -1;
                    try {
                        host = Wm.displayHosting(WmDaemon.LAUNCHER);
                    } catch (Throwable ignored) {
                    }
                    if (host != d.id) {
                        System.out.println("tv hotplug relaunch desktop on display " + d.id);
                        WmDaemon.sh("am start --user 0 --display " + d.id + " -n "
                                + WmDaemon.LAUNCHER + "/" + WmDaemon.LAUNCHER + ".LauncherActivity");
                    } else {
                        launcherWatchUntil = 0;
                    }
                }
                if (!"mirror".equals(mode)) {
                    mirrorProjKey = "";
                    return;
                }
                // v20.26: touches are routed by MirrorInputActivity on the external display.
                // If it vanished (launcher package update, task killed), bring it back
                // instead of leaving the mirror without an input owner.
                boolean mirrorInput = false;
                try {
                    for (Wm.TaskRec t : Wm.tasksOnDisplay(d.id)) {
                        if (t.activity != null && t.activity.contains("MirrorInputActivity")) {
                            mirrorInput = true;
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
                if (!mirrorInput && now - mirrorInputStartAt > 2000L) {
                    mirrorInputStartAt = now;
                    System.out.println("mirror input missing on display " + d.id
                            + " — relaunching MirrorInputActivity");
                    WmDaemon.sh("am start --user 0 --display " + d.id + " -n "
                            + WmDaemon.LAUNCHER + "/" + WmDaemon.LAUNCHER + ".MirrorInputActivity");
                }
                // v20.7: keep the proportional base projection in force while mirroring;
                // a WMS layout change (TVSIZE/TVDPI) or a display rebuild resets it.
                String mpk = d.id + ":" + d.w + "x" + d.h + "@" + d.pw + "x" + d.ph
                        + "/r" + (d.rotation & 3);
                if (!mpk.equals(mirrorProjKey)) {
                    mirrorProjKey = mpk;
                    resetProjectionLocked(d);
                }
                if (mirrorStartedForId != d.id) {
                    mirrorStartedForId = d.id;
                    // Mirror touch/key overlay is an activity on the external display;
                    // the rebuilt display needs a fresh one.
                    WmDaemon.sh("am start --user 0 --display " + d.id + " -n "
                            + WmDaemon.LAUNCHER + "/" + WmDaemon.LAUNCHER + ".MirrorInputActivity");
                }
                PhoneScreen ps = PhoneScreen.now();
                boolean need = layer == null || layerW != d.w || layerH != d.h
                        || layerStack != d.layerStack
                        || ps.width != phoneW || ps.height != phoneH || ps.rot != phoneRot
                        || !shown;
                if (need) startPicture(d, ps);
                else {
                    Rect want = fitRect(ps.width, ps.height, layerW, layerH);
                    if (!want.equals(dest)) startPicture(d, ps);
                }
                if (need) {
                    // v20.11: the phone rotated (e.g. Douyin landscape fullscreen) or the
                    // picture was rebuilt: the old crop rect belongs to the old geometry.
                    if (videoCropActive) {
                        resetProjectionLocked(d);
                        clearCropStateLocked();
                    }
                    if (fit) {
                        cropWantDetect = true;
                        cropNullRetries = 0;
                        cropRetryAt = 0;
                        startCropWorkerLocked();
                        wakeCropWorker();
                    }
                }
            }
        } catch (Throwable t) {
            System.out.println("mirror tick: " + t);
        }
    }
}