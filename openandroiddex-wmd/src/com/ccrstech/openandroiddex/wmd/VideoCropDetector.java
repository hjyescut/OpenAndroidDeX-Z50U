package com.ccrstech.openandroiddex.wmd;

import android.graphics.Rect;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Content-aware "video de-letterbox" detector.
 *
 * Captures two raw frames of the external display (screencap -d <physicalId>,
 * RGBA, at the logical display resolution) and estimates the visible video
 * rectangle by trimming only bars that are really bars:
 *   - pillarbox columns that stay pure black top to bottom and static,
 *   - letterbox rows that are pure black / uniform and static, or a flat grey
 *     UI bar (bottom navigation) that is colourless and has no variance.
 *
 * v20.7 hardening: a black bar is only accepted when its pixels are really
 * black (luminance < 20: letterbox padding is #000, while app chrome such as
 * Douyin's #161823 tab row is ~25) and the row/column is static; dark film
 * scenes, grey-scale video with detail, and big floating widgets therefore no
 * longer get eaten as "bars". The result is in logical display coordinates;
 * DisplayMirror decides whether the proportional maximum fit is a real gain
 * (and never stretches or crops the video content).
 */
final class VideoCropDetector {
    private static final int STEP = 2;

    private VideoCropDetector() {}

    /** Pure-black letterbox padding (#000, luminance ~11) for the TV-mode desktop. */
    static final int DARK_LIMIT = 20;

    /**
     * v20.11: mirror mode letterboxes with the app's own dark background, not #000.
     * Douyin's landscape fullscreen player fills the pillarbox with #141C28
     * (20,28,40 — luminance ~27); the phone's dark theme (#161823) is ~25. The
     * mirror-mode pass therefore accepts anything below this limit as a bar while
     * the TV-mode pass keeps the strict {@link #DARK_LIMIT}.
     */
    static final int DARK_LIMIT_MIRROR = 32;

    /** Returns null when the frame is already full-screen or detection fails. */
    static Rect detect(long physicalDisplayId, int expectW, int expectH) {
        return detect(physicalDisplayId, expectW, expectH, DARK_LIMIT);
    }

    /** v20.11: as above with an explicit "dark bar" luminance limit (mirror mode passes 32). */
    static Rect detect(long physicalDisplayId, int expectW, int expectH, int darkLimit) {
        try {
            byte[] raw1 = capture(physicalDisplayId, expectW, expectH);
            if (raw1 == null) return null;
            try { Thread.sleep(320L); } catch (InterruptedException ignored) {}
            byte[] raw2 = capture(physicalDisplayId, expectW, expectH);
            if (raw2 == null) return null;
            return detectFrames(raw1, raw2, expectW, expectH, darkLimit);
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

    private static Rect detectFrames(byte[] d1, byte[] d2, int expectW, int expectH, int darkLimit) {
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
        short[] colKey = new short[n]; // v20.11: 3-bit/channel colour key for flat-bar test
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
                colKey[gi] = (short) (((r >> 5) << 6) | ((g >> 5) << 3) | (b >> 5));
                int o2 = row2 + x * 4;
                int r2 = d2[o2] & 255, g2 = d2[o2 + 1] & 255, b2 = d2[o2 + 2] & 255;
                lum2[gi] = (byte) ((77 * r2 + 150 * g2 + 29 * b2) >> 8);
            }
        }

        // Per-sample masks.
        boolean[] dark = new boolean[n];
        boolean[] gray = new boolean[n];
        boolean[] color = new boolean[n];
        boolean[] motion = new boolean[n];
        for (int gy = 0, gi = 0; gy < gh; gy++) {
            for (int gx = 0; gx < gw; gx++, gi++) {
                int l = lum1[gi] & 255;
                int c = chroma[gi] & 255;
                int gr = 0;
                if (gx + 1 < gw) gr = Math.max(gr, Math.abs(l - (lum1[gi + 1] & 255)));
                if (gy + 1 < gh) gr = Math.max(gr, Math.abs(l - (lum1[gi + gw] & 255)));
                // v20.7: "black" means pure black (#000 letterbox padding, luminance ~11);
                // app chrome (#161823 ~ 25) and dark film frames are NOT black bars.
                dark[gi] = l < darkLimit;
                gray[gi] = l >= 55 && l <= 190 && c < 26 && gr < 8;
                color[gi] = c > 24;
                motion[gi] = Math.abs(l - (lum2[gi] & 255)) > 14;
            }
        }

        // v20.11: In mirror mode the phone pillarbox is not pure #000 but a flat dim tint
        // (#140C0C / #141C28, luma 19-27) that a dark film frame can also reach. A real bar
        // column is uniform: nearly all of its dark pixels share 1-3 quantized colours.
        // Dark columns with many colours are picture content and must not be trimmed.
        boolean[] uniformCol = null;
        if (darkLimit == DARK_LIMIT_MIRROR) {
            uniformCol = new boolean[gw];
            int[] hist = new int[512];
            for (int gx = 0; gx < gw; gx++) {
                java.util.Arrays.fill(hist, 0);
                int cnt = 0;
                for (int gy = 0; gy < gh; gy++) {
                    int gi = gy * gw + gx;
                    if (dark[gi]) { hist[colKey[gi] & 511]++; cnt++; }
                }
                if (cnt == 0) continue;
                int m1 = 0, m2 = 0, m3 = 0;
                for (int k = 0; k < 512; k++) {
                    int v = hist[k];
                    if (v > m1) { m3 = m2; m2 = m1; m1 = v; }
                    else if (v > m2) { m3 = m2; m2 = v; }
                    else if (v > m3) { m3 = v; }
                }
                uniformCol[gx] = (m1 + m2 + m3) >= 0.88f * gh;
            }
        }

        // 1) Pillarbox trim: columns that stay pure black top to bottom. Wide smoothing
        //    bridges small UI marks inside a bar; the raw pass then lands on the edge.
        //    Moving dark pictures are protected by colMot (real video is never static).
        float[] colDark = new float[gw];
        float[] colMot = new float[gw];
        for (int gx = 0; gx < gw; gx++) {
            int dk = 0, mv = 0;
            for (int gy = 0; gy < gh; gy++) {
                int gi = gy * gw + gx;
                if (dark[gi]) dk++;
                if (motion[gi]) mv++;
            }
            colDark[gx] = dk / (float) gh;
            colMot[gx] = mv / (float) gh;
        }
        if (uniformCol != null) for (int gx = 0; gx < gw; gx++) if (!uniformCol[gx]) colDark[gx] = 0f;
        float[] colDarkS = smooth(colDark, 31);
        int x0 = 0, x1 = gw - 1;
        while (x0 < gw * 0.46f && colDarkS[x0] > 0.82f
                && (colMot[x0] < 0.02f || colDark[x0] > 0.95f)) x0++;
        while (x0 < gw * 0.46f && colDark[x0] > 0.82f
                && (colMot[x0] < 0.02f || colDark[x0] > 0.95f)) x0++;
        while (x1 > gw * 0.54f && colDarkS[x1] > 0.82f
                && (colMot[x1] < 0.02f || colDark[x1] > 0.95f)) x1--;
        while (x1 > gw * 0.54f && colDark[x1] > 0.82f
                && (colMot[x1] < 0.02f || colDark[x1] > 0.95f)) x1--;
        boolean blackTrim = avg(colDark, 0, x0) > 0.70f || avg(colDark, x1 + 1, gw) > 0.70f;
        int leftBlack = x0, rightBlack = gw - 1 - x1;

        // 2) Letterbox trim inside x0..x1: pure-black uniform rows or flat grey UI bars.
        //    Per-row statistics: dark fraction, grey fraction, motion, colour fraction,
        //    luminance mean and standard deviation (uniformity).
        int[] rowD = new int[gh], rowG = new int[gh], rowMot = new int[gh], rowCol = new int[gh];
        long[] rowLum = new long[gh], rowLum2 = new long[gh];
        for (int gy = 0; gy < gh; gy++) {
            int base = gy * gw;
            int dk = 0, gr = 0, mv = 0, co = 0;
            long ls = 0, ls2 = 0;
            for (int gx = x0; gx <= x1; gx++) {
                int gi = base + gx;
                if (dark[gi]) dk++;
                if (gray[gi]) gr++;
                if (motion[gi]) mv++;
                if (color[gi]) co++;
                int l = lum1[gi] & 255;
                ls += l;
                ls2 += (long) l * l;
            }
            rowD[gy] = dk; rowG[gy] = gr; rowMot[gy] = mv; rowCol[gy] = co;
            rowLum[gy] = ls; rowLum2[gy] = ls2;
        }
        int cols = Math.max(1, x1 - x0 + 1);
        float[] rowBar = new float[gh];
        for (int gy = 0; gy < gh; gy++) {
            rowBar[gy] = isBarRow(gy, rowD, rowG, rowMot, rowCol, rowLum, rowLum2, cols) ? 1f : 0f;
        }
        float[] rowBarS = smooth(rowBar, 11);
        int y0 = 0, y1 = gh - 1;
        while (y0 < gh * 0.46f && rowBarS[y0] > 0.62f) y0++;
        while (y0 < gh * 0.46f && isBarRow(y0, rowD, rowG, rowMot, rowCol, rowLum, rowLum2, cols)) y0++;
        while (y1 > gh * 0.54f && rowBarS[y1] > 0.62f) y1--;
        while (y1 > gh * 0.54f && isBarRow(y1, rowD, rowG, rowMot, rowCol, rowLum, rowLum2, cols)) y1--;
        if (y0 > gh * 0.02f && avgInt(rowD, 0, y0) / (float) cols > 0.75f) blackTrim = true;
        if (y1 < gh * 0.98f && avgInt(rowD, y1 + 1, gh) / (float) cols > 0.75f) blackTrim = true;

        // 3) Refine pillarbox trim after row trim (only the video's own rows).
        int y0s = Math.max(0, y0), y1s = Math.min(gh - 1, y1);
        if (y1s > y0s + 8) {
            for (int gx = 0; gx < gw; gx++) {
                int dk = 0, mv = 0;
                for (int gy = 0; gy < gh; gy++) {
                    int gi = gy * gw + gx;
                    if (motion[gi]) mv++;
                    if (gy >= y0s && gy <= y1s && dark[gi]) dk++;
                }
                colDark[gx] = dk / (float) (y1s - y0s + 1);
                colMot[gx] = mv / (float) gh;
            }
            if (uniformCol != null) {
                // v20.11 mirror: the phone's pillarbox is a flat dim backdrop whose tint
                // follows the video (luma 19-40+ measured), so a luma limit cannot find it.
                // Flatness (rows within +-8 of column median) is tint-independent; picture columns vary.
                for (int gx = 0; gx < gw; gx++) {
                    int[] histC = new int[256];
                    for (int gy = y0s; gy <= y1s; gy++) histC[lum1[gy * gw + gx] & 255]++;
                    int cnt2 = y1s - y0s + 1, half = (cnt2 + 1) / 2, acc = 0, med = 0;
                    for (int k = 0; k < 256; k++) { acc += histC[k]; if (acc >= half) { med = k; break; } }
                    int near = 0;
                    for (int k = Math.max(0, med - 8); k <= Math.min(255, med + 8); k++) near += histC[k];
                    // >=60% of rows within +-8 of the column median: dark scenes sit around
                    // 0.10-0.38, bar columns stay >=0.68 under the cast tab (14% of rows) and
                    // the Douyin landscape controls' gradients.
                    boolean flat = near >= 0.60f * cnt2 && med < 64;
                    colDark[gx] = flat ? 1f : 0f;
                }
            }
            colDarkS = smooth(colDark, 31);
            while (x0 < gw * 0.46f && colDarkS[x0] > 0.82f
                    && (colMot[x0] < 0.02f || colDark[x0] > 0.95f)) x0++;
            while (x0 < gw * 0.46f && colDark[x0] > 0.82f
                    && (colMot[x0] < 0.02f || colDark[x0] > 0.95f)) x0++;
            while (x1 > gw * 0.54f && colDarkS[x1] > 0.82f
                    && (colMot[x1] < 0.02f || colDark[x1] > 0.95f)) x1--;
            while (x1 > gw * 0.54f && colDark[x1] > 0.82f
                    && (colMot[x1] < 0.02f || colDark[x1] > 0.95f)) x1--;
            if (x0 > leftBlack + 2 || (gw - 1 - x1) > rightBlack + 2) {
                if (avg(colDark, 0, x0) > 0.70f || avg(colDark, x1 + 1, gw) > 0.70f) blackTrim = true;
            }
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
        double aspect = r.width() / (double) r.height();
        if (aspect < 0.2 || aspect > 5.0) {
            log("smart crop: rejected implausible aspect " + r.toShortString()
                    + " aspect=" + String.format(java.util.Locale.ROOT, "%.2f", aspect));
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

    /**
     * A row is a bar only when it is static and uniform:
     *  - pure black letterbox row: >= 93% pure-black pixels, low deviation;
     *  - near-black uniform row (encoding noise);
     *  - flat grey UI bar: >= 72% flat grey, colourless, no motion, low deviation.
     * Anything with motion or texture (dark scenes, grey-scale footage) is content.
     */
    private static boolean isBarRow(int y, int[] rd, int[] rg, int[] rmot,
                                    int[] rcol, long[] rlum, long[] rlum2, int cols) {
        float d = rd[y] / (float) cols;
        float mo = rmot[y] / (float) cols;
        if (mo > 0.02f) return false;
        double mean = rlum[y] / (double) cols;
        double var = rlum2[y] / (double) cols - mean * mean;
        double std = Math.sqrt(Math.max(0.0, var));
        if (d >= 0.93f && std < 14.0) return true;
        if (d >= 0.86f && std < 8.0) return true;
        float g = rg[y] / (float) cols;
        float col = rcol[y] / (float) cols;
        return g >= 0.72f && col < 0.06f && mean >= 60 && mean <= 190 && std < 12.0;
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
