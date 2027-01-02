package com.ccrstech.openandroiddex.wmd;

import android.os.SystemClock;

import java.util.TreeMap;

/**
 * v20.26: external touchscreen remap for rotated external displays.
 *
 * <p>Android 13's InputReader viewport for an external HDMI display keeps
 * orientation 0 and a letterboxed physicalFrame when wm user-rotation is used
 * (DisplayDeviceInfo has no FLAG_ROTATES_WITH_CONTENT), so real touches outside
 * the fitted rectangle are dropped and the rest arrive in unrotated raw
 * coordinates. The root helper {@code oad-touch} grabs the external direct
 * touchscreen and streams slot snapshots ("XTS n slot:nx:ny ...", nx/ny
 * 0..10000); this class maps the physical panel point through the active display
 * rotation into logical display pixels and injects them into the external
 * display through {@link AppInput} (INJECT_EVENTS), bypassing the broken
 * InputReader viewport. Only active while the external display rotation is
 * non-zero; at rotation 0 the native touch stack is left alone.
 */
final class TouchRouter {
    private static final String BIN = "/data/local/tmp/z50u_openandroiddex/oad-touch";
    private static final String LOG = "/data/local/tmp/z50u_openandroiddex/oad-touch.log";

    private static Process proc;
    private static boolean active;
    private static int display = -1;
    private static int physW, physH, logicalW, logicalH, rotation;
    private static AppInput input;
    private static final TreeMap<Integer, int[]> fingers = new TreeMap<>();

    /**
     * v20.29: 触控辅助 (touch click-assist). When on, the helper also owns the
     * external touchscreen at rotation 0: a single-finger tap that lands just
     * OUTSIDE every clickable node but within ~22dp of a SMALL clickable node
     * (from CaptionService's accessibility tree) is moved to that node's centre
     * before injection. Taps inside any clickable node, drags, long-presses and
     * multi-touch pass through unchanged; display resolution/DPI are untouched.
     */
    private static volatile boolean assist;
    private static int targetsDisplay = -1;
    private static int[][] targets = new int[0][];
    private static boolean gestureMoved;
    private static long gestureDownAt;
    private static int gestureDownX, gestureDownY;
    private static boolean snapLogged;

    private TouchRouter() {
    }

    static synchronized void setAssist(boolean on) {
        if (assist == on) return;
        assist = on;
        log("assist " + (on ? "on" : "off"));
        if (!on && rotation == 0) stopLocked("assist off");
    }

    static synchronized void setTargets(int displayId, java.util.List<int[]> rects) {
        int n = rects == null ? 0 : rects.size();
        int cand = 0;
        if (rects != null) {
            for (int[] r : rects) {
                if (r != null && r.length > 4 && r[4] == 0) continue;
                cand++;
            }
        }
        if (n != targets.length || displayId != targetsDisplay) {
            log("targets " + cand + "/" + n + " (candidate/absorb) on display " + displayId);
        }
        targetsDisplay = displayId;
        targets = rects == null ? new int[0][] : rects.toArray(new int[0][]);
    }

    private static void log(String msg) {
        System.out.println("touch router: " + msg);
        System.out.flush();
    }

    /**
     * Called from DisplayMirror.tick with the live external display geometry.
     * rotation 0 (or no display) stops the helper and restores native touch.
     */
    static synchronized void update(int displayId, int pw, int ph, int lw, int lh, int rot) {
        rot &= 3;
        if (displayId <= 0 || pw <= 0 || ph <= 0 || lw <= 0 || lh <= 0
                || (rot == 0 && !assist)) {
            stopLocked("rotation " + rot + (assist ? " assist" : ""));
            return;
        }
        boolean changed = display != displayId || physW != pw || physH != ph
                || logicalW != lw || logicalH != lh || rotation != rot;
        if (changed) {
            if (input != null && !fingers.isEmpty()) {
                try {
                    input.cancelFingers();
                } catch (Throwable ignored) {
                }
            }
            fingers.clear();
            if (input == null || display != displayId) {
                input = new AppInput(displayId, null);
            }
            display = displayId;
            physW = pw;
            physH = ph;
            logicalW = lw;
            logicalH = lh;
            rotation = rot;
            log("configured display=" + displayId + " phys=" + pw + "x" + ph
                    + " logical=" + lw + "x" + lh + " rot=" + rot);
        }
        if (!active) startLocked();
    }

    /** Kill stale root helpers: wmd is uid 2000, so pkill must run through su. */
    private static void killHelpersRoot() {
        try {
            Process k = new ProcessBuilder("su", "-c", "pkill -TERM -x oad-touch 2>/dev/null")
                    .redirectErrorStream(true).start();
            k.waitFor();
        } catch (Throwable ignored) {
        }
    }

    private static void startLocked() {
        try {
            killHelpersRoot();
            proc = new ProcessBuilder("su", "-c",
                    "exec " + BIN + " 7191 >>" + LOG + " 2>&1")
                    .redirectErrorStream(true).start();
            active = true;
            log("helper started (display " + display + " rot " + rotation + ")");
        } catch (Throwable t) {
            active = false;
            proc = null;
            log("helper start failed: " + t);
        }
    }

    static synchronized void stop(String why) {
        stopLocked(why);
    }

    private static void stopLocked(String why) {
        boolean had = active || proc != null || input != null || !fingers.isEmpty();
        if (input != null && !fingers.isEmpty()) {
            try {
                input.cancelFingers();
            } catch (Throwable ignored) {
            }
        }
        fingers.clear();
        gestureMoved = false;
        snapLogged = false;
        targetsDisplay = -1;
        targets = new int[0][];
        active = false;
        display = -1;
        physW = physH = logicalW = logicalH = 0;
        rotation = 0;
        input = null;
        Process p = proc;
        proc = null;
        if (p != null) {
            try {
                p.destroy();
            } catch (Throwable ignored) {
            }
        }
        if (had) {
            killHelpersRoot();
            log("stopped (" + why + ")");
        }
    }

    /** "XTS <n> <slotkey>:<nx>:<ny> ..." from oad-touch. */
    static synchronized void snapshot(String[] a) {
        if (display <= 0 || input == null || a == null || a.length < 2) return;
        TreeMap<Integer, int[]> want = new TreeMap<>();
        for (int i = 2; i < a.length; i++) {
            String tok = a[i];
            int c1 = tok.indexOf(':');
            int c2 = c1 < 0 ? -1 : tok.indexOf(':', c1 + 1);
            if (c1 <= 0 || c2 <= c1) continue;
            try {
                int slot = Integer.parseInt(tok.substring(0, c1));
                float nx = Integer.parseInt(tok.substring(c1 + 1, c2)) / 10000f;
                float ny = Integer.parseInt(tok.substring(c2 + 1)) / 10000f;
                nx = clamp01(nx);
                ny = clamp01(ny);
                // Normalized native panel point -> logical display point using the
                // same rotation direction as InputDispatcher's ROT_270 display transform
                // at Surface.ROTATION_90: rot1 = (y, 1-x), rot2 = (1-x, 1-y),
                // rot3 = (1-y, x).
                float fx, fy;
                switch (rotation) {
                    case 1:
                        fx = ny;
                        fy = 1f - nx;
                        break;
                    case 2:
                        fx = 1f - nx;
                        fy = 1f - ny;
                        break;
                    case 3:
                        fx = 1f - ny;
                        fy = nx;
                        break;
                    default:
                        fx = nx;
                        fy = ny;
                        break;
                }
                int ix = clamp(Math.round(fx * (logicalW - 1)), 0, logicalW - 1);
                int iy = clamp(Math.round(fy * (logicalH - 1)), 0, logicalH - 1);
                want.put(slot, new int[]{ix, iy});
            } catch (Throwable ignored) {
            }
        }
        if (want.isEmpty()) {
            gestureMoved = false;
            snapLogged = false;
        } else if (assist && targetsDisplay == display && targets.length > 0) {
            long now = SystemClock.uptimeMillis();
            if (fingers.isEmpty()) {
                int[] p0 = want.values().iterator().next();
                gestureDownAt = now;
                gestureDownX = p0[0];
                gestureDownY = p0[1];
                gestureMoved = false;
                snapLogged = false;
            }
            if (want.size() > 1) {
                gestureMoved = true;
            } else {
                int[] p = want.values().iterator().next();
                float slop = Math.max(18f, 16f * WindowChrome.densityPx());
                if (Math.hypot(p[0] - gestureDownX, p[1] - gestureDownY) > slop
                        || now - gestureDownAt > 650L) {
                    gestureMoved = true;
                }
                if (!gestureMoved) {
                    int[] snapped = snapPoint(p[0], p[1]);
                    if (snapped[0] != p[0] || snapped[1] != p[1]) {
                        Integer key = want.firstKey();
                        want.put(key, snapped);
                        if (!snapLogged) {
                            snapLogged = true;
                            log("assist snap (" + p[0] + "," + p[1] + ") -> ("
                                    + snapped[0] + "," + snapped[1] + ")");
                        }
                    }
                }
            }
        }
        if (want.equals(fingers)) return;
        try {
            input.fingersTo(want);
        } catch (Throwable t) {
            log("inject failed: " + t);
        }
        fingers.clear();
        fingers.putAll(want);
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    /**
     * v20.29: click-assist snap. If (x,y) is already inside ANY clickable node, or not
     * within ~22dp of a SMALL clickable node (min side <= 64dp), return it unchanged;
     * otherwise return the centre of the nearest small clickable node.
     */
    private static int[] snapPoint(int x, int y) {
        int[][] ts = targets;
        if (ts == null || ts.length == 0) return new int[]{x, y};
        // Absorb-only rects (our own taskbar/title bars, system overlays) always win:
        // a tap on them is never redirected.
        for (int[] r : ts) {
            if (r.length > 4 && r[4] == 0
                    && x >= r[0] && x <= r[2] && y >= r[1] && y <= r[3]) {
                return new int[]{x, y};
            }
        }
        float dens = WindowChrome.densityPx();
        float radius = 22f * dens;
        float smallMax = 64f * dens;
        // A tap already inside a SMALL clickable control is left alone. Big containers
        // (a whole feed/video surface or toolbar that is clickable=true) do NOT block
        // assistance: almost every app marks its content root clickable, which would
        // otherwise disable the assist everywhere.
        for (int[] r : ts) {
            if (r.length > 4 && r[4] == 0) continue;
            int w = r[2] - r[0], h = r[3] - r[1];
            if (w <= 0 || h <= 0 || Math.min(w, h) > smallMax) continue;
            if (x >= r[0] && x <= r[2] && y >= r[1] && y <= r[3]) return new int[]{x, y};
        }
        int best = -1;
        float bestDist = Float.MAX_VALUE;
        for (int i = 0; i < ts.length; i++) {
            int[] r = ts[i];
            if (r.length > 4 && r[4] == 0) continue;   // absorb-only, not a snap destination
            int w = r[2] - r[0], h = r[3] - r[1];
            if (w <= 0 || h <= 0) continue;
            if (Math.min(w, h) > smallMax) continue;
            int dx = x < r[0] ? r[0] - x : (x > r[2] ? x - r[2] : 0);
            int dy = y < r[1] ? r[1] - y : (y > r[3] ? y - r[3] : 0);
            float dist = (float) Math.hypot(dx, dy);
            if (dist <= radius && dist < bestDist) {
                bestDist = dist;
                best = i;
            }
        }
        if (best < 0) return new int[]{x, y};
        int[] r = ts[best];
        int cx = (r[0] + r[2]) / 2;
        int cy = (r[1] + r[3]) / 2;
        return new int[]{clamp(cx, 0, logicalW - 1), clamp(cy, 0, logicalH - 1)};
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
