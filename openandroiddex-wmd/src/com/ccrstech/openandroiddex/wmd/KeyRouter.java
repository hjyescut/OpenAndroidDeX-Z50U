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
