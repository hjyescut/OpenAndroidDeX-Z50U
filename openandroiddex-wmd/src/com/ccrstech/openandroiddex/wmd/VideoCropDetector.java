package com.ccrstech.openandroiddex.wmd;

import android.graphics.Rect;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Content-aware "video de-letterbox" detector.
 *
 * Captures two raw frames of the external display (screencap -d <physicalId>,
 * RGBA, at the logical display resolution) and estimates the visible video
 * rectangle by trimming:
 *   - pillarbox columns that stay black across the middle band of the frame,
 *   - letterbox rows that are black/monochrome (text on black) or flat UI grey
 *     (bottom navigation bars), while motion protects dark video content.
 *
 * The result is in logical display coordinates and is applied by
 * DisplayMirror through SurfaceControl.setDisplayProjection(): the video rect
 * is mapped to the physical panel, preserving aspect (or centre-cropping up to
 * 20% when the detected rect is already close to the panel aspect).
 */
final class VideoCropDetector {
    private static final int STEP = 2;

    private VideoCropDetector() {}

    /** Returns null when the frame is already full-screen or detection fails. */
    static Rect detect(long physicalDisplayId, int expectW, int expectH) {
        try {
            byte[] raw1 = capture(physicalDisplayId, expectW, expectH);
            if (raw1 == null) return null;
            try { Thread.sleep(320L); } catch (InterruptedException ignored) {}
            byte[] raw2 = capture(physicalDisplayId, expectW, expectH);
            if (raw2 == null) return null;
            return detectFrames(raw1, raw2, expectW, expectH);
        } catch (Throwable t) {
            log("detect failed: " + t);
            return null;
        }
    }

    private static byte[] capture(long physicalDisplayId, int expectW, int expectH) {
        // wmd runs as uid 2000 in Magisk's SELinux domain, where screencap may be
        // denied; fall back to `su -c screencap` (the same root context oadctl uses).
        byte[] direct = captureCmd(new String[]{"screencap", "-d", String.valueOf(physicalDisplayId)},
                expectW, expectH, false);
        if (direct != null) return direct;
        return captureCmd(new String[]{"su", "-c", "screencap -d " + physicalDisplayId},
                expectW, expectH, true);
    }

    private static byte[] captureCmd(String[] cmd, int expectW, int expectH, boolean viaSu) {
        Process p = null;
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectErrorStream(false);
            p = pb.start();
            ByteArrayOutputStream bos = new ByteArrayOutputStream(expectW * expectH * 4 + 64);
            byte[] buf = new byte[1 << 16];
            InputStream in = p.getInputStream();
            final InputStream err = p.getErrorStream();
            final ByteArrayOutputStream ebs = new ByteArrayOutputStream();
            Thread et = new Thread(() -> {
                try {
                    byte[] eb = new byte[1024];
                    int k;
                    while ((k = err.read(eb)) > 0) ebs.write(eb, 0, k);
                } catch (Throwable ignored) {}
            });
            et.setDaemon(true);
            et.start();
            int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            if (!p.waitFor(4, java.util.concurrent.TimeUnit.SECONDS)) {
                p.destroy();
                log("screencap timeout viaSu=" + viaSu);
                return null;
            }
            int rc = p.exitValue();
            byte[] data = bos.toByteArray();
            if (rc != 0 || data.length < 32) {
                String errStr = "";
                try { errStr = ebs.toString("UTF-8").trim(); } catch (Throwable ignored) {}
                log("screencap fail rc=" + rc + " len=" + data.length + " viaSu=" + viaSu
                        + (errStr.isEmpty() ? "" : " err=" + errStr.replace('\n', ' ')));
                return null;
            }
            return data;
        } catch (Throwable t) {
            if (p != null) try { p.destroy(); } catch (Throwable ignored) {}
            log("screencap error viaSu=" + viaSu + ": " + t);
            return null;
        }
    }

    private static Rect detectFrames(byte[] d1, byte[] d2, int expectW, int expectH) {
        if (d1.length < 32 || d2.length < 32) return null;
        int w = leInt(d1, 0), h = leInt(d1, 4);
        int header1 = d1.length - w * h * 4;
        int w2 = leInt(d2, 0), h2 = leInt(d2, 4);
        int header2 = d2.length - w2 * h2 * 4;
        if (w <= 0 || h <= 0 || w2 != w || h2 != h) {
            log("frame size mismatch " + w + "x" + h + " / " + w2 + "x" + h2);
            return null;
        }
        if (header1 != 16 && header1 != 12) {
            log("unexpected raw header len=" + header1);
            return null;
        }
        if (header2 != 16 && header2 != 12) return null;
        if (expectW > 0 && Math.abs(w - expectW) > 4) {
            log("frame w=" + w + " expect=" + expectW + " (projection active?)");
            return null;
        }

        int gw = (w + STEP - 1) / STEP;
        int gh = (h + STEP - 1) / STEP;
        int n = gw * gh;
        byte[] lum1 = new byte[n];
        byte[] lum2 = new byte[n];
        byte[] chroma = new byte[n];
        for (int gy = 0, y = 0; gy < gh; gy++, y += STEP) {
            int row = header1 + y * w * 4;
            int row2 = header2 + y * w2 * 4;
            int gi = gy * gw;
            for (int gx = 0, x = 0; gx < gw; gx++, x += STEP, gi++) {
                int o = row + x * 4;
                int r = d1[o] & 255, g = d1[o + 1] & 255, b = d1[o + 2] & 255;
                int mx = Math.max(r, Math.max(g, b));
                int mn = Math.min(r, Math.min(g, b));
                lum1[gi] = (byte) ((77 * r + 150 * g + 29 * b) >> 8);
                chroma[gi] = (byte) Math.min(255, mx - mn);
                int o2 = row2 + x * 4;
                int r2 = d2[o2] & 255, g2 = d2[o2 + 1] & 255, b2 = d2[o2 + 2] & 255;
                lum2[gi] = (byte) ((77 * r2 + 150 * g2 + 29 * b2) >> 8);
            }
        }

        // Per-sample masks.
        boolean[] dark = new boolean[n];
        boolean[] gray = new boolean[n];
        boolean[] mono = new boolean[n];
        boolean[] motion = new boolean[n];
        for (int gy = 0, gi = 0; gy < gh; gy++) {
            for (int gx = 0; gx < gw; gx++, gi++) {
                int l = lum1[gi] & 255;
                int c = chroma[gi] & 255;
                int gr = 0;
                if (gx + 1 < gw) gr = Math.max(gr, Math.abs(l - (lum1[gi + 1] & 255)));
                if (gy + 1 < gh) gr = Math.max(gr, Math.abs(l - (lum1[gi + gw] & 255)));
                dark[gi] = l < 26;
                mono[gi] = c < 22;
                gray[gi] = l > 45 && l < 170 && c < 25 && gr < 10;
                motion[gi] = Math.abs(l - (lum2[gi] & 255)) > 14;
            }
        }

        // 1) Pillarbox trim: columns that are dark through the middle 40% and static.
        int yb0 = Math.max(1, (int) (gh * 0.30));
        int yb1 = Math.min(gh - 1, (int) (gh * 0.70));
        float[] colDark = new float[gw];
        float[] colMot = new float[gw];
        for (int gx = 0; gx < gw; gx++) {
            int dk = 0, mv = 0;
            for (int gy = 0; gy < gh; gy++) {
                int gi = gy * gw + gx;
                if (motion[gi]) mv++;
                if (gy >= yb0 && gy < yb1 && dark[gi]) dk++;
            }
            colDark[gx] = dk / (float) Math.max(1, yb1 - yb0);
            colMot[gx] = mv / (float) gh;
        }
        float[] colDarkS = smooth(colDark, 31);
        int x0 = 0, x1 = gw - 1;
        // Wide smoothing jumps over icons / labels drawn inside a black bar; the
        // raw refine pass then lands exactly on the picture edge.
        while (x0 < gw * 0.46f && colDarkS[x0] > 0.72f
                && (colMot[x0] < 0.06f || colDark[x0] > 0.90f)) x0++;
        while (x0 < gw * 0.46f && colDark[x0] > 0.72f
                && (colMot[x0] < 0.06f || colDark[x0] > 0.90f)) x0++;
        while (x1 > gw * 0.54f && colDarkS[x1] > 0.72f
                && (colMot[x1] < 0.06f || colDark[x1] > 0.90f)) x1--;
        while (x1 > gw * 0.54f && colDark[x1] > 0.72f
                && (colMot[x1] < 0.06f || colDark[x1] > 0.90f)) x1--;
        boolean blackTrim = avg(colDark, 0, x0) > 0.55f || avg(colDark, x1 + 1, gw) > 0.55f;
        int leftBlack = x0, rightBlack = gw - 1 - x1;

        // 2) Letterbox trim inside x0..x1: black/text rows or flat grey UI bars.
        int[] rowD = new int[gh], rowG = new int[gh], rowM = new int[gh], rowMot = new int[gh];
        int[] rowCol = new int[gh];
        long[] rowLum = new long[gh];
        for (int gy = 0; gy < gh; gy++) {
            int base = gy * gw;
            int dk = 0, gr = 0, mo = 0, mv = 0, co = 0;
            long ls = 0;
            for (int gx = x0; gx <= x1; gx++) {
                int gi = base + gx;
                if (dark[gi]) dk++;
                if (gray[gi]) gr++;
                if (mono[gi]) mo++;
                if (motion[gi]) mv++;
                if ((chroma[gi] & 255) > 24) co++;
                ls += (lum1[gi] & 255);
            }
            rowD[gy] = dk; rowG[gy] = gr; rowM[gy] = mo; rowMot[gy] = mv;
            rowCol[gy] = co; rowLum[gy] = ls;
        }
        int cols = Math.max(1, x1 - x0 + 1);
        int y0 = 0, y1 = gh - 1;
        float[] rowBar = new float[gh];
        for (int gy = 0; gy < gh; gy++) {
            rowBar[gy] = isBarRow(gy, rowD, rowG, rowM, rowMot, rowCol, rowLum, cols) ? 1f : 0f;
        }
        float[] rowBarS = smooth(rowBar, 31);
        while (y0 < gh * 0.46f && rowBarS[y0] > 0.68f) y0++;
        while (y0 < gh * 0.46f && isBarRow(y0, rowD, rowG, rowM, rowMot, rowCol, rowLum, cols)) y0++;
        while (y1 > gh * 0.54f && rowBarS[y1] > 0.68f) y1--;
        while (y1 > gh * 0.54f && isBarRow(y1, rowD, rowG, rowM, rowMot, rowCol, rowLum, cols)) y1--;
        if (y0 > gh * 0.02f && avgInt(rowD, 0, y0) / (float) cols > 0.55f) blackTrim = true;
        if (y1 < gh * 0.98f && avgInt(rowD, y1 + 1, gh) / (float) cols > 0.55f) blackTrim = true;

        // 3) Refine pillarbox trim after row trim.
        int y0s = Math.max(0, y0), y1s = Math.min(gh - 1, y1);
        for (int gx = 0; gx < gw; gx++) {
            int dk = 0, mv = 0;
            for (int gy = 0; gy < gh; gy++) {
                int gi = gy * gw + gx;
                if (motion[gi]) mv++;
                if (gy >= y0s && gy <= y1s && dark[gi]) dk++;
            }
            colDark[gx] = dk / (float) Math.max(1, y1s - y0s + 1);
            colMot[gx] = mv / (float) gh;
        }
        // re-smooth into a fresh array (wide pass + raw refine, same as pass 1)
        float[] colDark2 = smooth(colDark, 31);
        while (x0 < gw * 0.46f && colDark2[x0] > 0.72f
                && (colMot[x0] < 0.06f || colDark[x0] > 0.90f)) x0++;
        while (x0 < gw * 0.46f && colDark[x0] > 0.72f
                && (colMot[x0] < 0.06f || colDark[x0] > 0.90f)) x0++;
        while (x1 > gw * 0.54f && colDark2[x1] > 0.72f
                && (colMot[x1] < 0.06f || colDark[x1] > 0.90f)) x1--;
        while (x1 > gw * 0.54f && colDark[x1] > 0.72f
                && (colMot[x1] < 0.06f || colDark[x1] > 0.90f)) x1--;
        if (x0 > leftBlack + 2 || (gw - 1 - x1) > rightBlack + 2) {
            if (avg(colDark, 0, x0) > 0.55f || avg(colDark, x1 + 1, gw) > 0.55f) blackTrim = true;
        }

        if (!blackTrim) {
            // Only flat grey UI bars (e.g. bottom navigation) were found. They sit on
            // top of a full-bleed video; cropping them does not enlarge the picture.
            log("smart crop: no black borders (only flat UI bars), keep full frame");
            return null;
        }

        if (x1 <= x0 + 8 || y1 <= y0 + 8) return null;
        Rect r = new Rect(x0 * STEP, y0 * STEP,
                Math.min(w, (x1 + 1) * STEP), Math.min(h, (y1 + 1) * STEP));
        int area = r.width() * r.height();
        double frac = area / (double) (w * h);
        if (frac > 0.985) {
            log("smart crop: no black bars, full frame " + w + "x" + h);
            return null;
        }
        if (frac < 0.15) {
            log("smart crop: rejected tiny candidate " + r.toShortString() + " frac=" + frac);
            return null;
        }
        log("smart crop: " + w + "x" + h + " -> " + r.toShortString()
                + " (" + r.width() + "x" + r.height() + ", " + Math.round(frac * 100) + "%)");
        return r;
    }

    private static float avg(float[] v, int from, int to) {
        if (to <= from) return 0f;
        float s = 0;
        for (int i = from; i < to; i++) s += v[i];
        return s / (to - from);
    }

    private static float avgInt(int[] v, int from, int to) {
        if (to <= from) return 0f;
        float s = 0;
        for (int i = from; i < to; i++) s += v[i];
        return s / (to - from);
    }

    private static boolean isBarRow(int y, int[] rd, int[] rg, int[] rm, int[] rmot,
                                    int[] rcol, long[] rlum, int cols) {
        float d = rd[y] / (float) cols;
        float g = rg[y] / (float) cols;
        float m = rm[y] / (float) cols;
        if (rmot[y] > cols * 0.06f && d < 0.90f) return false;
        if (d > 0.90f || (d > 0.62f && m > 0.90f) || d > 0.78f || g > 0.66f) return true;
        // Flat grey navigation bars with icons/text: not every pixel is flat grey,
        // but the row has almost no colour, low motion and a neutral grey level.
        int lum = (int) (rlum[y] / cols);
        float colorFrac = rcol[y] / (float) cols;
        return colorFrac < 0.08f && lum >= 80 && lum <= 180;
    }

    private static float[] smooth(float[] v, int k) {
        int n = v.length;
        float[] out = new float[n];
        int half = k / 2;
        for (int i = 0; i < n; i++) {
            float s = 0;
            int c = 0;
            for (int j = i - half; j <= i + half; j++) {
                int jj = j < 0 ? 0 : (j >= n ? n - 1 : j);
                s += v[jj];
                c++;
            }
            out[i] = s / c;
        }
        return out;
    }

    private static int leInt(byte[] d, int off) {
        return ByteBuffer.wrap(d, off, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    private static void log(String s) {
        System.out.println(s);
    }
}
