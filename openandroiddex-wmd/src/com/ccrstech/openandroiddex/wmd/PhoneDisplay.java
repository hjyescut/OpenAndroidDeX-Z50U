package com.ccrstech.openandroiddex.wmd;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.nio.file.Files;

/**
 * Temporary logical resolution / density override of the phone's own display (display 0),
 * used by mirror mode's "phone picture adaptation" options.
 *
 * <p>The phone's physical panel stays as it is; {@code wm size WxH -d 0} and
 * {@code wm density N -d 0} only change what Android lays out on display 0. That makes the
 * mirrored picture render at e.g. 1920x1080 or 1080x1920 at a chosen density, so a
 * portrait-oriented external monitor can receive a 1:1 full-screen mirror after a physical
 * 90-degree rotation. The original overrides (normally none) are snapshotted to a marker
 * file before the first change and put back whenever mirror mode ends, the external display
 * disappears, the phone panel is turned back on, or wmd restarts after a crash.
 */
final class PhoneDisplay {

    private static final String MARK = "/data/local/tmp/oadx-phone-display-orig";

    private static boolean loaded;
    private static String origSize = "none";
    private static String origDpi = "none";
    private static boolean sizeDirty;
    private static boolean dpiDirty;

    private PhoneDisplay() {
    }

    static synchronized boolean active() {
        return new File(MARK).exists();
    }

    static synchronized void recover() {
        if (!new File(MARK).exists()) return;
        System.out.println("phone display: restoring overrides left by an earlier wmd");
        System.out.flush();
        restoreAll();
    }

    /** Read the current overrides once, before our first change. */
    private static synchronized void snapshot() {
        if (loaded) return;
        loaded = true;
        File f = new File(MARK);
        if (f.exists()) {
            origSize = "none";
            origDpi = "none";
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.startsWith("size=")) origSize = line.substring(5).trim();
                    else if (line.startsWith("dpi=")) origDpi = line.substring(4).trim();
                }
            } catch (Throwable t) {
                System.out.println("phone display: marker read failed " + t);
            }
            sizeDirty = !"none".equals(origSize);
            dpiDirty = !"none".equals(origDpi);
            return;
        }
        origSize = currentOverride("wm size -d 0", "Override size:");
        origDpi = currentOverride("wm density -d 0", "Override density:");
        String text = "size=" + origSize + "\n" + "dpi=" + origDpi + "\n";
        try {
            Files.write(f.toPath(), text.getBytes("UTF-8"));
        } catch (Throwable t) {
            System.out.println("phone display: marker write failed " + t);
        }
        sizeDirty = false;
        dpiDirty = false;
        System.out.println("phone display: original overrides size=" + origSize + " dpi=" + origDpi);
        System.out.flush();
    }

    private static String currentOverride(String cmd, String prefix) {
        String out = WmDaemon.sh(cmd);
        if (out == null) return "none";
        for (String line : out.split("\n")) {
            int p = line.indexOf(prefix);
            if (p >= 0) {
                String v = line.substring(p + prefix.length()).trim();
                if (!v.isEmpty()) return v;
            }
        }
        return "none";
    }

    /** Set or restore (w/h <= 0) the phone's logical size override. */
    static synchronized String setSize(int w, int h) {
        if (w <= 0 || h <= 0) {
            snapshot();
            sizeDirty = false;
            String r = applyOriginalSize();
            cleanupIfClean();
            return r;
        }
        if (w < 320 || h < 240 || w > 7680 || h > 4320) return "ERR resolution out of range";
        snapshot();
        String out = WmDaemon.sh("wm size " + w + "x" + h + " -d 0");
        sizeDirty = true;
        System.out.println("phone display: size " + w + "x" + h + " -> " + out.replace('\n', ' '));
        System.out.flush();
        return out.contains("Error") || out.contains("Exception") ? "ERR " + out.replace('\n', ' ') : "OK";
    }

    /** Set or restore (dpi <= 0) the phone's logical density override. */
    static synchronized String setDpi(int dpi) {
        if (dpi <= 0) {
            snapshot();
            dpiDirty = false;
            String r = applyOriginalDpi();
            cleanupIfClean();
            return r;
        }
        if (dpi < 72 || dpi > 640) return "ERR dpi out of range";
        snapshot();
        String out = WmDaemon.sh("wm density " + dpi + " -d 0");
        dpiDirty = true;
        System.out.println("phone display: dpi " + dpi + " -> " + out.replace('\n', ' '));
        System.out.flush();
        return out.contains("Error") || out.contains("Exception") ? "ERR " + out.replace('\n', ' ') : "OK";
    }

    /** Put both original overrides back and forget the marker. */
    static synchronized String restoreAll() {
        if (!loaded && !new File(MARK).exists()) return "OK";
        snapshot();
        String a = applyOriginalSize();
        String b = applyOriginalDpi();
        sizeDirty = false;
        dpiDirty = false;
        loaded = false;
        try {
            new File(MARK).delete();
        } catch (Throwable ignored) {
        }
        System.out.println("phone display: restored size=" + origSize + " dpi=" + origDpi
                + " (" + a + ", " + b + ")");
        System.out.flush();
        return a.startsWith("ERR") ? a : b;
    }

    private static void cleanupIfClean() {
        if (sizeDirty || dpiDirty) return;
        loaded = false;
        try {
            new File(MARK).delete();
        } catch (Throwable ignored) {
        }
    }

    private static String applyOriginalSize() {
        String out;
        if ("none".equals(origSize)) out = WmDaemon.sh("wm size reset -d 0");
        else out = WmDaemon.sh("wm size " + origSize + " -d 0");
        return out.contains("Error") || out.contains("Exception") ? "ERR " + out.replace('\n', ' ') : "OK";
    }

    private static String applyOriginalDpi() {
        String out;
        if ("none".equals(origDpi)) out = WmDaemon.sh("wm density reset -d 0");
        else out = WmDaemon.sh("wm density " + origDpi + " -d 0");
        return out.contains("Error") || out.contains("Exception") ? "ERR " + out.replace('\n', ' ') : "OK";
    }
}
