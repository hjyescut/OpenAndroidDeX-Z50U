package com.ccrstech.openandroiddex.wmd;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Rect;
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
    /** Scale applied by the video overscan ("去黑边") toggle. 112/128 ≈ 0.875. */
    private static final int FIT_NUM = 112;
    private static final int FIT_DEN = 128;

    private static final class Ext {
        int id, w, h, pw, ph, density, layerStack, rotation;

        @Override
        public String toString() {
            return id + ":" + w + "x" + h + "@" + density + " stack=" + layerStack + " phys=" + pw + "x" + ph;
        }
    }

    private static String mode = "tv";
    private static boolean fit;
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
        final Rect bounds = new Rect();
        int windowingMode;
    }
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
            if (best == null || (long) e.w * e.h > (long) best.w * best.h) best = e;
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
            b.append(" dest=").append(dest.left).append(',').append(dest.top).append(',')
                    .append(dest.right).append(',').append(dest.bottom);
            b.append(" dstate=").append(stateName(dispState))
                    .append(" dgen=").append(dispGen)
                    .append(" dseq=").append(dispSeq)
                    .append(" did=").append(readyDisplayId);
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
        SurfaceControl l = new SurfaceControl.Builder()
                .setName("OAD screen mirror")
                .setBufferSize(d.pw, d.ph)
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
        layerW = d.pw;
        layerH = d.ph;
        layerStack = d.layerStack;
        shown = false;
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

    private static void startPicture(Ext d, PhoneScreen ps) {
        if (layer == null || layerW != d.pw || layerH != d.ph || layerStack != d.layerStack) {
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
                return "ERR no external display; mode=" + mode;
            }
            if (dispState != DS_READY || readyDisplayId != d.id) {
                return "ERR app_start_timeout: display_not_ready id=" + d.id
                        + " state=" + stateName(dispState);
            }
            if ("mirror".equals(want)) {
                AppKeepAlive.releaseAll("mirror_mode");
                ensureLauncher(d);
                PhoneScreen ps = PhoneScreen.now();
                startPicture(d, ps);
                activeExt = d;
                mode = "mirror";
                WmDaemon.sh("am start --user 0 --display " + d.id + " -n "
                        + WmDaemon.LAUNCHER + "/" + WmDaemon.LAUNCHER + ".MirrorInputActivity");
                return stateLine();
            }
            // TV: reveal the desktop we already keep behind the mirror layer.
            stopPicture();
            mode = "tv";
            activeExt = d;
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
        snapshotExternalApps(d.id);
        int w = baseW, h = baseH;
        if (w <= 0 || h <= 0) {
            WmDaemon.sh("wm size reset -d " + d.id);
            return;
        }
        if (fit) {
            w = Math.max(320, w * FIT_NUM / FIT_DEN);
            h = Math.max(240, h * FIT_NUM / FIT_DEN);
            // Keep even numbers: some HDMI sinks reject odd modes.
            w &= ~1;
            h &= ~1;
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
            snapshotExternalApps(d.id);
            if (dpi <= 0) {
                WmDaemon.sh("wm density reset -d " + d.id);
            } else {
                if (dpi < 72 || dpi > 640) return "ERR dpi out of range";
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
                // Remember the display's current logical size as the base so
                // turning overscan off can restore it.
                baseW = d.w;
                baseH = d.h;
            }
            applyLogicalSize(d);
            WindowChrome.armTvReflow(on);
            markLayoutPendingLocked("tvfit");
            return stateLine();
        }
    }

    // ── touch / keys coming from the external overlay ───────────────────────

    static String touch(int want, int ex, int ey) {
        synchronized (LOCK) {
            if (!"mirror".equals(mode)) return "ERR not mirror";
            Ext d = activeExt != null ? activeExt : external();
            if (d == null || dest.isEmpty()) return "ERR no mirror picture";
            // The overlay reports coordinates in the display's logical space.
            float nx = clamp((ex + 0.5f) / Math.max(1, d.w), 0f, 1f) * layerW;
            float ny = clamp((ey + 0.5f) / Math.max(1, d.h), 0f, 1f) * layerH;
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

    private static void snapshotExternalApps(int displayId) {
        collectExternalApps(displayId, savedApps);
        savedUntil = SystemClock.uptimeMillis() + 20000;
        if (!savedApps.isEmpty()) {
            System.out.println("tv save apps=" + savedApps.size() + " on display " + displayId);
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
                if (t.taskId == s.taskId) {
                    found = t;
                    break;
                }
            }
            if (found != null && found.displayId == d.id) {
                // Bounds may have been reset when the task was moved back from the
                // phone after a display rebuild; re-apply the pre-unplug rectangle once.
                if (!s.boundsApplied && found.windowingMode == 5
                        && s.bounds.width() > 0 && s.bounds.height() > 0
                        && !found.bounds.equals(s.bounds)) {
                    try {
                        Object wct = Wm.newTransaction();
                        Wm.setBounds(wct, found.token, s.bounds);
                        Wm.applyTransaction(wct);
                        System.out.println("tv restore bounds task=" + found.taskId + " " + s.bounds);
                        s.boundsApplied = true;
                        moved = true;
                        continue;
                    } catch (Throwable t) {
                        System.out.println("tv restore bounds task=" + found.taskId + ": " + t);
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
                    MouseRouter.stop();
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
                    dispState = DS_NONE;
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
                if (ready) {
                    recoverSavedApps(d);
                    restoreDesktopIfNeeded(d);
                }
                // While the display is alive keep a fresh snapshot for the next unplug.
                refreshRolling(d.id);
                if (ready && !"mirror".equals(mode)) AppKeepAlive.tick(d.id);
                if (!ready) return;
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
                if (!"mirror".equals(mode)) return;
                if (mirrorStartedForId != d.id) {
                    mirrorStartedForId = d.id;
                    // Mirror touch/key overlay is an activity on the external display;
                    // the rebuilt display needs a fresh one.
                    WmDaemon.sh("am start --user 0 --display " + d.id + " -n "
                            + WmDaemon.LAUNCHER + "/" + WmDaemon.LAUNCHER + ".MirrorInputActivity");
                }
                PhoneScreen ps = PhoneScreen.now();
                boolean need = layer == null || layerW != d.pw || layerH != d.ph
                        || layerStack != d.layerStack
                        || ps.width != phoneW || ps.height != phoneH || ps.rot != phoneRot
                        || !shown;
                if (need) startPicture(d, ps);
                else {
                    Rect want = fitRect(ps.width, ps.height, layerW, layerH);
                    if (!want.equals(dest)) startPicture(d, ps);
                }
            }
        } catch (Throwable t) {
            System.out.println("mirror tick: " + t);
        }
    }
}