package com.ccrstech.openandroiddex.wmd;

/**
 * v20.5.5: keeps the root-only oad-kbd helper running so a physical keyboard's
 * ESC key can leave an OAD fullscreen window even when MyOS routes key events
 * only through the external display's input chain (where the accessibility
 * key-event filter is never installed).
 *
 * The helper never grabs the keyboard: it only reads /dev/input/event* and
 * reports ESC presses over the existing localhost control socket ("KEY 1").
 * Normal typing is untouched, and the helper dies with wmd when the control
 * socket closes.
 */
final class KeyRouter {
    private static final String BIN = "/data/local/tmp/z50u_openandroiddex/oad-kbd";
    private static final String LOG = "/data/local/tmp/z50u_openandroiddex/oad-kbd.log";
    private static final Object OWNER = new Object();
    private static Thread thread;

    private KeyRouter() {
    }

    private static void log(String s) {
        System.out.println("kbd: " + s);
        System.out.flush();
    }

    static void start() {
        synchronized (OWNER) {
            if (thread != null) return;
            // v20.9: helpers left behind by an earlier wmd — a restart, a crash, a kill —
            // do not go away by themselves. oad-kbd's poll loop reads the closed control
            // socket as "readable" (recv() returns 0 for ever, poll reports POLLIN again)
            // and never reaches its done: each stale helper spins a core at ~70%. Measured
            // on the Z50U: ten of them from the day's restarts took the SoC to 99%, and the
            // tray's processor gauge was reading that correctly. Kill them before this
            // session's helper starts (wmd runs as shell, so su is needed to kill root
            // helpers — the same su the helper itself is started with).
            try {
                Process stale = new ProcessBuilder("su", "-c", "pkill -x oad-kbd")
                        .redirectErrorStream(true).start();
                stale.waitFor();
            } catch (Throwable t) {
                log("stale helper cleanup failed: " + t);
            }
            thread = new Thread(KeyRouter::loop, "wmd-key-helper");
            thread.setDaemon(true);
            thread.start();
        }
    }

    private static void loop() {
        while (true) {
            try {
                Process p = new ProcessBuilder("su", "-c",
                        "exec " + BIN + " 7191 >>" + LOG + " 2>&1")
                        .redirectErrorStream(true).start();
                int code = p.waitFor();
                log("helper exited code=" + code + ", restarting");
            } catch (Throwable t) {
                log("helper failed: " + t);
            }
            try {
                Thread.sleep(3000L);
            } catch (InterruptedException e) {
                return;
            }
        }
    }
}
