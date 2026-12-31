package com.ccrstech.openandroiddex.launcher;

import android.os.Handler;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * Persistent loopback listener for wmd's TaskbarShield touch stream.
 *
 * The shield is a transparent TYPE_STATUS_BAR_PANEL window over the taskbar strip.
 * wmd sends D/M/U/C + local coordinates here; the launcher turns them back into
 * MotionEvents and dispatches them straight into its taskbar view, so no tap ever
 * needs to raise the full-screen desktop task over the open freeform apps.
 */
final class TaskbarInputClient {
    interface Listener {
        void onShieldEvent(char kind, float x, float y, int buttons);
    }

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 7191;

    private final Handler main;
    private final Listener listener;
    private volatile boolean running;
    private Socket socket;
    private Thread thread;

    TaskbarInputClient(Handler main, Listener listener) {
        this.main = main;
        this.listener = listener;
    }

    void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::loop, "taskbar-input");
        thread.setDaemon(true);
        thread.start();
    }

    void stop() {
        running = false;
        Socket s = socket;
        socket = null;
        if (s != null) {
            try { s.close(); } catch (Throwable ignored) {}
        }
        if (thread != null) thread.interrupt();
    }

    private void loop() {
        while (running) {
            Socket s = null;
            try {
                s = new Socket();
                s.connect(new InetSocketAddress(HOST, PORT), 500);
                s.setTcpNoDelay(true);
                socket = s;
                PrintWriter out = new PrintWriter(s.getOutputStream(), true);
                BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
                out.println("TASKBAR_INPUT");
                String hello = in.readLine();
                if (hello == null || !hello.startsWith("OK")) throw new java.io.IOException("refused");
                String line;
                while (running && (line = in.readLine()) != null) {
                    String[] p = line.trim().split("\\s+");
                    if (p.length < 3) continue;
                    char kind = p[0].charAt(0);
                    if (kind != 'D' && kind != 'M' && kind != 'U' && kind != 'C') continue;
                    try {
                        float x = Float.parseFloat(p[1]);
                        float y = Float.parseFloat(p[2]);
                        int buttons = 0;
                        if (p.length > 4) {
                            try {
                                buttons = Integer.parseInt(p[4]);
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        final int b = buttons;
                        main.post(() -> {
                            if (running) listener.onShieldEvent(kind, x, y, b);
                        });
                    } catch (NumberFormatException ignored) {
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (socket == s) socket = null;
                if (s != null) {
                    try { s.close(); } catch (Throwable ignored) {}
                }
            }
            if (!running) break;
            try { Thread.sleep(600); } catch (InterruptedException e) { break; }
        }
    }
}
