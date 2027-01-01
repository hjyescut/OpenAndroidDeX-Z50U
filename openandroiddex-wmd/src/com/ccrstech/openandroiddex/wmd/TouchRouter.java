package com.ccrstech.openandroiddex.wmd;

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

    private TouchRouter() {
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
        if (displayId <= 0 || pw <= 0 || ph <= 0 || lw <= 0 || lh <= 0 || rot == 0) {
            stopLocked("rotation " + rot);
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

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}
