package com.ccrstech.openandroiddex.launcher;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

/**
 * Transport to the shell-uid daemon (openandroiddex-wmd) over loopback TCP.
 *
 * Pure mechanism: socket lifecycle and line I/O, nothing else. All policy lives in the
 * caller. Every call blocks, so nothing here may run on the UI thread — use
 * {@link #post} for that.
 *
 * Requires android.permission.INTERNET: without it an app cannot create any socket,
 * including one to 127.0.0.1.
 */
final class WmClient {

    private static final String HOST = "127.0.0.1";
    private static final int PORT = 7191;
    private static final int CONNECT_TIMEOUT_MS = 400;
    private static final int READ_TIMEOUT_MS = 1500;

    /** One root task as reported by the daemon's LIST, topmost first. */
    static final class Task {
        int index;
        int taskId;
        int displayId;
        int windowingMode;
        boolean visible;
        int left, top, right, bottom;
        int appLeft, appTop, appRight, appBottom;
        String pkg = "";
        String activity = "";
        /**
         * What the window manager holds this task to, as the daemon read it off TaskInfo:
         * the task's own minimum in pixels (its root activity's manifest, applied as is at
         * any density) or -1 for none, and the display's default in dp. All -1 from a
         * daemon that does not send them.
         */
        int minWidth = -1;
        int minHeight = -1;
        int defaultMinDp = -1;

        boolean isFreeform() {
            return windowingMode == 5;
        }

        /**
         * True when the reserved strip is exactly {@code px} tall AND still aligned to the
         * task.
         *
         * Checking only {@code appTop > top} is not enough: the app-bounds override is set
         * once and does NOT follow the task when it moves, so a dragged window keeps a
         * stale override and its content ends up offset from its own frame. Comparing the
         * full rect makes a moved task look un-stripped, so the reconcile re-applies it.
         */
        boolean hasStrip(int px) {
            return appLeft == left && appRight == right && appBottom == bottom
                    && appTop == top + px;
        }
    }

    private final HandlerThread thread = new HandlerThread("wm-client");
    private final Handler io;
    private Socket socket;
    private BufferedReader in;
    private PrintWriter out;

    WmClient() {
        thread.start();
        io = new Handler(thread.getLooper());
    }

    void post(Runnable r) {
        io.post(r);
    }

    void postDelayed(Runnable r, long delayMs) {
        io.postDelayed(r, delayMs);
    }

    void shutdown() {
        io.post(this::close);
        thread.quitSafely();
    }

    /** @return true if the daemon answered PING. Cheap enough to call on a poll. */
    boolean isUp() {
        String reply = request("PING");
        return reply != null && reply.startsWith("OK");
    }

    /**
     * The dead-man switch as the PC last armed it: {@code {ttlSeconds, settings chain}},
     * or null — not armed, or the daemon could not be reached.
     */
    String[] armed() {
        String reply = request("ARMED");
        if (reply == null || !reply.startsWith("OK ")) return null;
        String[] parts = reply.substring(3).split(" ", 2);
        return parts.length == 2 ? parts : null;
    }

    /**
     * Display id of the live desktop, or -1.
     *
     * Asked of the daemon rather than derived from accessibility windows: a freshly
     * created virtual display is not reliably enumerated there, and dead scrcpy sessions
     * leave virtual displays behind that look identical to the live one.
     */
    int desktopDisplay() {
        String reply = request("DESKTOP " + "com.ccrstech.openandroiddex.launcher");
        if (reply == null || !reply.startsWith("OK ")) return -1;
        try {
            return Integer.parseInt(reply.substring(3).trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * The phone's own panel, on or off. False if the daemon could not be reached.
     *
     * Not the desktop's display: scrcpy gives that one a power state of its own, so it
     * keeps running at full speed while the panel is dark. The call belongs on the other
     * end of this socket because SurfaceControl takes a power mode only from the shell's
     * uid, which this app will never have — see the daemon's Screen.
     */
    boolean screen(boolean on) {
        return ok(request("SCREEN " + (on ? 1 : 0)));
    }

    /**
     * Root tasks on {@code displayId}, topmost first — or null if the daemon could not be
     * reached or the reply was truncated.
     *
     * Null and empty mean very different things and callers must not conflate them: empty
     * is "the display really has no tasks", null is "no information this time". A dropped
     * socket read as "nothing is open" would tear down every caption and un-pin every
     * minimised window, on a poll that runs several times a second.
     */
    List<Task> list(int displayId) {
        synchronized (this) {
            // request()'s single retry, for the same reason: a connection to a daemon that
            // has since restarted looks open until it is used, and then reads EOF at once.
            // Without it, the first list after every restart came back null — the taskbar's
            // ◁ then fell back to a Back for the whole display (Galaxy A13, 2026-11-17). Only
            // when a connection was there to go stale: with none, the daemon is just down.
            boolean had = socket != null;
            List<Task> tasks = listOnce(displayId);
            if (tasks == null && had) tasks = listOnce(displayId);
            return tasks;
        }
    }

    /** One LIST on the connection as it is, or a new one; null if that fails. Under the lock. */
    private List<Task> listOnce(int displayId) {
        List<Task> tasks = new ArrayList<>();
        if (!connect()) return null;
        try {
            out.println("LIST " + displayId);
            String line;
            boolean sawEnd = false;
            while ((line = in.readLine()) != null) {
                if ("END".equals(line)) { sawEnd = true; break; }
                if (line.startsWith("ERR")) break;
                Task t = parse(line);
                if (t != null) tasks.add(t);
            }
            if (!sawEnd) {
                close();              // EOF mid-list: the daemon went away
                return null;
            }
        } catch (Exception e) {
            close();
            return null;
        }
        return tasks;
    }

    /**
     * <pre>
     * idx  0     1  2  3       4    5       6   7 8 9 10  11 12 13 14  15  16       17   18   19
     *      TASK  ix id display mode actType vis l t r b   al at ar ab  pkg activity minW minH defMinDp
     * </pre>
     * 17 tokens, or 20 from a daemon that sends the task's minimum size (older ones do
     * not: the three stay -1). Getting this off by one is silent and looks like nonsense
     * data — the window title renders as the app-bounds bottom coordinate.
     */
    private static Task parse(String line) {
        String[] p = line.split("\\s+");
        if (p.length < 17 || !"TASK".equals(p[0])) return null;
        try {
            Task t = new Task();
            t.index = Integer.parseInt(p[1]);
            t.taskId = Integer.parseInt(p[2]);
            t.displayId = Integer.parseInt(p[3]);
            t.windowingMode = Integer.parseInt(p[4]);
            t.visible = "1".equals(p[6]);
            t.left = Integer.parseInt(p[7]);
            t.top = Integer.parseInt(p[8]);
            t.right = Integer.parseInt(p[9]);
            t.bottom = Integer.parseInt(p[10]);
            t.appLeft = Integer.parseInt(p[11]);
            t.appTop = Integer.parseInt(p[12]);
            t.appRight = Integer.parseInt(p[13]);
            t.appBottom = Integer.parseInt(p[14]);
            t.pkg = p[15];
            t.activity = p[16];
            if (p.length >= 20) {
                t.minWidth = Integer.parseInt(p[17]);
                t.minHeight = Integer.parseInt(p[18]);
                t.defaultMinDp = Integer.parseInt(p[19]);
            }
            return t;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Z50U / MyOS 13 (Android 13) fallback chrome. Below API 34 the accessibility caption
     * path is off; wmd draws shell-uid status-bar-panel title bars and resize edges instead.
     */
    boolean chrome(int displayId) {
        return ok(request("CHROME " + displayId));
    }

    boolean chromeOff() {
        return ok(request("CHROME OFF"));
    }

    /**
     * Next chrome action queued by wmd: "" when none, e.g. "MIN 313" for a title-bar
     * minimise press, or null when the daemon could not be reached.
     */
    String chromeEvent() {
        String reply = request("CHROME_EVENTS");
        if (reply == null || !reply.startsWith("OK")) return null;
        String s = reply.length() > 3 ? reply.substring(3).trim() : "";
        return "NONE".equals(s) ? "" : s;
    }

    boolean strip(int displayId, int taskId, int px) {
        return ok(request("STRIP " + displayId + " " + taskId + " " + px));
    }

    boolean unstrip(int displayId, int taskId) {
        return ok(request("UNSTRIP " + displayId + " " + taskId));
    }

    boolean move(int displayId, int taskId, int x, int y) {
        return ok(request("MOVE " + displayId + " " + taskId + " " + x + " " + y));
    }

    boolean bounds(int displayId, int taskId, int l, int t, int r, int b) {
        return ok(request("BOUNDS " + displayId + " " + taskId + " "
                + l + " " + t + " " + r + " " + b));
    }

    /**
     * One-shot maximise / restore / snap: set the task rect AND re-inset the caption strip
     * ({@code px} tall) in a single animated transition. Smoother than {@link #bounds} for a
     * user-driven resize, which BOUNDS leaves to jump and then re-strips a pass later.
     */
    boolean resize(int displayId, int taskId, int l, int t, int r, int b, int px) {
        return ok(request("RESIZE " + displayId + " " + taskId + " "
                + l + " " + t + " " + r + " " + b + " " + px));
    }

    /**
     * One frame of a resize by a window's edge (ResizeEdges): the task rect and its caption
     * strip ({@code px} tall) together, applied at once with no transition, so it can be
     * sent per frame. The drag ends with {@link #resize}, which commits it.
     */
    boolean size(int displayId, int taskId, int l, int t, int r, int b, int px) {
        return ok(request("SIZE " + displayId + " " + taskId + " "
                + l + " " + t + " " + r + " " + b + " " + px));
    }

    /**
     * What the pointer should look like over {@code displayId} now, by its CSS name
     * ("default", "ew-resize", …): the computer draws its own cursor over the desktop and
     * cannot see a window's edge, so the daemon passes this on to it. Lasts as long as this
     * connection; the daemon goes back to "default" when it ends.
     */
    boolean shape(int displayId, String name) {
        return ok(request("SHAPE " + displayId + " " + name));
    }

    boolean front(int displayId, int taskId) {
        return ok(request("FRONT " + displayId + " " + taskId));
    }


    /** v20: snapshot / restore the visible app stack around an overlay desktop popup or drawer. */
    boolean stackSave(int displayId) {
        return ok(request("STACK SAVE " + displayId));
    }

    boolean stackRestore(int displayId, boolean keepNew) {
        return ok(request("STACK RESTORE " + displayId + (keepNew ? " NEW" : "")));
    }

    /** v20: tile or cascade all tracked app windows (cols / rows / grid / cascade). */
    boolean tile(int displayId, String mode) {
        return ok(request("TILE " + displayId + " " + mode));
    }

    /** Restack to the bottom. Not a minimise — see {@link #hide}. */
    boolean sendToBack(int displayId, int taskId) {
        return ok(request("BACK " + displayId + " " + taskId));
    }

    /**
     * Minimise: the task stays attached to the display, just not visible, so it can be
     * restored. Distinct from BACK, which only restacks — the fullscreen launcher then
     * occludes the task and the window manager stops it, which looks like a close.
     */
    boolean hide(int displayId, int taskId) {
        return ok(request("HIDE " + displayId + " " + taskId));
    }

    /** Un-minimise and raise. */
    boolean show(int displayId, int taskId) {
        return ok(request("SHOW " + displayId + " " + taskId));
    }

    boolean close(int taskId) {
        return ok(request("CLOSE " + taskId));
    }

    /** v20.5.3: toggle maximize / restore (standalone wmd chrome, no PC needed). */
    boolean toggleMax(int taskId) {
        return ok(request("TOGGLEMAX " + taskId));
    }

    /** v20.5.5: external keyboard ESC leaves an active OAD fullscreen window. */
    boolean exitFull() {
        return ok(request("EXITFULL"));
    }

    /**
     * Hand a launcher -> PC request to the daemon, under the id RequestProvider already
     * gave it.
     *
     * The same row is queued in RequestProvider too. That is deliberate: this is the fast
     * channel and that is the one that still works with no daemon, and the PC reads both.
     * Passing ITS id rather than minting one is what keeps the PC's "skip anything at or
     * below the watermark" rule able to tell the two copies apart — otherwise every
     * taskbar press would execute twice.
     *
     * Blocking socket I/O: never call this from the main thread.
     */
    boolean reqPut(long id, String cmd, String arg) {
        return ok(request("REQPUT " + id + " " + cmd + " " + arg));
    }

    /**
     * Processor jiffies as {busy, total}, or null when the daemon is not there.
     *
     * Asked of the daemon rather than read directly because /proc/stat is
     * labelled proc_stat, which untrusted_app has not been allowed to read
     * since Android 9 — the daemon is shell (uid 2000) and can. Blocking
     * socket I/O: never call this from the main thread.
     */
    long[] cpuStat() {
        String reply = request("CPUSTAT");
        if (!ok(reply)) return null;
        String[] parts = reply.trim().split("\s+");
        if (parts.length < 3) return null;
        try {
            return new long[]{Long.parseLong(parts[1]), Long.parseLong(parts[2])};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * The frames per second the desktop on {@code display} streamed over the last second,
     * as its scrcpy server told the daemon; -1 when nothing has lately (no computer, or a
     * daemon or server from before the readout). Blocking socket I/O: never call this
     * from the main thread.
     */
    int desktopFps(int display) {
        String reply = request("FPS " + display);
        if (!ok(reply)) return -1;
        String[] parts = reply.trim().split(" +");
        if (parts.length < 2) return -1;
        try {
            return Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** One app's cost: resident bytes and cumulative processor jiffies. */
    static final class ProcCost {
        long rssBytes;
        long jiffies;
    }

    /**
     * Per-app cost for the packages named, plus the system's total jiffies
     * under the key {@link #TOTAL_KEY} so a percentage can be worked out
     * against the SAME scan. Null when the daemon is not there.
     *
     * Asked of the daemon because an app cannot enumerate other processes —
     * getRunningAppProcesses has returned only the caller's own since Android
     * 8. Blocking socket I/O: never call this from the main thread.
     */
    static final String TOTAL_KEY = " total";

    java.util.Map<String, ProcCost> procs(java.util.Collection<String> packages) {
        if (packages == null || packages.isEmpty()) return null;
        StringBuilder cmd = new StringBuilder("PROCS");
        for (String p : packages) cmd.append(' ').append(p);
        java.util.Map<String, ProcCost> costs = new java.util.HashMap<>();
        synchronized (this) {
            if (!connect()) return null;
            try {
                out.println(cmd.toString());
                String line;
                boolean sawEnd = false;
                while ((line = in.readLine()) != null) {
                    if ("END".equals(line)) { sawEnd = true; break; }
                    if (line.startsWith("ERR")) break;
                    String[] f = line.trim().split("\\s+");
                    try {
                        if (f.length >= 3 && "TOTAL".equals(f[0])) {
                            ProcCost total = new ProcCost();
                            total.jiffies = Long.parseLong(f[2]); // total, not busy
                            costs.put(TOTAL_KEY, total);
                        } else if (f.length >= 4 && "PROC".equals(f[0])) {
                            ProcCost c = new ProcCost();
                            c.rssBytes = Long.parseLong(f[2]) * 1024L;
                            c.jiffies = Long.parseLong(f[3]);
                            costs.put(f[1], c);
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
                if (!sawEnd) {
                    close();              // EOF mid-list: the daemon went away
                    return null;
                }
            } catch (Exception e) {
                close();
                return null;
            }
        }
        return costs;
    }

    /**
     * Route the phone's MEDIA audio to one of its own outputs — speaker, a
     * paired headset — addressed by AudioDeviceInfo type and address, the two
     * fields that name the same device in every process. An empty address is
     * sent as "-" so the line protocol keeps its token count.
     *
     * Only the daemon can do this: selecting a route is MODIFY_AUDIO_ROUTING,
     * which shell (uid 2000) holds and an app never will. False means the
     * daemon is gone, too old to know the verb, or the framework refused —
     * the caller falls back to opening the platform's own picker.
     */
    boolean audioRoute(int type, String address) {
        return ok(request("AUDIOROUTE SET " + type + " "
                + (address == null || address.isEmpty() ? "-" : address)));
    }

    /** Give the media route back to the framework's own choice. */
    boolean audioRouteClear() {
        return ok(request("AUDIOROUTE CLEAR"));
    }

    /**
     * Open an app on the desktop display, from a uid that is allowed to.
     *
     * The launcher's own {@code startActivity} is refused on an untrusted display —
     * see the daemon's LAUNCH case — and this is the way through. Called only after
     * that refusal, so a phone whose display is trusted never pays for it.
     */
    boolean launch(int displayId, String component) {
        return ok(request("LAUNCH " + displayId + " " + component));
    }

    /**
     * Kill a package everywhere before a fresh desktop launch. Needed for singleTask apps
     * already running on the phone: otherwise MULTIPLE_TASK is ignored, their phone task is
     * dragged to this display, and some (e.g. Douyin) leave a full-screen Presentation on
     * top that swallows every touch meant for the app window.
     */
    boolean forceStop(String pkg) {
        return ok(request("FORCESTOP " + pkg));
    }

    /**
     * v20.9: 系统加速 — ask wmd to let ActivityManager end every background process
     * (am kill-all). The daemon answers at once and does the work on its own thread.
     */
    boolean boost() {
        return ok(request("BOOST"));
    }

    /**
     * Take a window that opened on the phone and put it on the desktop.
     *
     * The other half of a start this display refused to be named in: the activity is
     * allowed to land wherever the platform puts it, and the daemon then moves the task
     * across. Only MANAGE_ACTIVITY_TASKS is needed for that, which is why it works on
     * screens of ours that nothing is allowed to START on this display.
     *
     * Returns the id of the task it moved, 0 when there was nothing to move — the window
     * was already on the desktop, or never turned up — and -1 when the daemon did not
     * answer. "OK none" is an OK, so a yes/no here could not tell the first two apart.
     */
    int reclaim(int displayId, String component) {
        String reply = request("RECLAIM " + displayId + " " + component);
        if (!ok(reply)) return -1;
        try {
            return Integer.parseInt(reply.substring(2).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Z50U: move a task that opened on the phone (e.g. a notification trampoline) to another display. */
    boolean moveDisplay(int taskId, int displayId) {
        return ok(request("MOVEDISPLAY " + taskId + " " + displayId));
    }

    // ── the phone's screen as the desktop's touchpad — see DesktopPointer ──

    /**
     * The touchpad's pointer is at ({@code x}, {@code y}) in {@code displayId}'s pixels
     * with {@code buttons} (MotionEvent.BUTTON_*) held; none held is a hover. The daemon
     * turns this into the events a real mouse makes.
     */
    boolean mouse(int displayId, int x, int y, int buttons) {
        return ok(request("MOUSE " + displayId + " " + x + " " + y + " " + buttons));
    }

    /** The wheel at (x, y), in notches — fractions of one, from a touchpad. Up and right are positive. */
    boolean wheel(int displayId, int x, int y, float h, float v) {
        return ok(request("WHEEL " + displayId + " " + x + " " + y + " "
                + notches(h) + " " + notches(v)));
    }

    /** The pointer has gone: anything it held is let go, and nothing shows as hovered. */
    boolean leave(int displayId) {
        return ok(request("LEAVE " + displayId));
    }

    /**
     * Have the daemon draw the pointer: {@code png} (base64) with its hot spot at
     * ({@code hotX}, {@code hotY}), shown with that spot at ({@code x}, {@code y}) and moved
     * by each {@link #mouse} after. For as long as this connection lasts — see
     * {@link #connections}.
     */
    boolean cursor(int displayId, int x, int y, int hotX, int hotY, String png) {
        return ok(request("CURSOR " + displayId + " " + x + " " + y + " "
                + hotX + " " + hotY + " " + png));
    }

    /** The daemon stops drawing the pointer. */
    boolean cursorGone(int displayId) {
        return ok(request("CURSOR " + displayId + " -"));
    }

    /**
     * How many times this client has connected. What the daemon keeps for a connection —
     * the pointer it draws, the shape the computer's cursor takes — ends with it, so a new
     * number means it must be sent again. Never waits on a request: safe on the main thread.
     */
    int connections() {
        return connections;
    }

    /** One key, pressed and let go, for whatever on {@code displayId} has the keyboard. */
    boolean key(int displayId, int keyCode) {
        return ok(request("KEY " + displayId + " " + keyCode));
    }

    /**
     * One key for one window, {@code taskId} on {@code displayId}: given the keyboard first,
     * as a click on it would, and the key sent only once it has it. A title bar's Back, and
     * its menu's Copy and Paste ({@code meta}: KeyEvent.META_CTRL_ON with its left half).
     *
     * @return the daemon's answer ("OK &lt;ms waited&gt;" or "ERR &lt;why&gt;"), or null when it
     *         did not answer
     */
    String taskKey(int displayId, int taskId, int keyCode, int meta) {
        return request("TASKKEY " + displayId + " " + taskId + " " + keyCode + " " + meta);
    }

    /** Hand {@code displayId} the keyboard back, if the phone's own screen has taken it. */
    boolean focus(int displayId) {
        return ok(request("FOCUS " + displayId));
    }

    /** v9: focus either the phone screen (0) or the external display from the phone menu. */
    boolean focusAny(int displayId) {
        return ok(request("FOCUSANY " + displayId));
    }

    /** v9: move the top app on the external display back to the phone screen. */
    String pullExtApp() {
        String r = requestLong("PULLAPP");
        return r != null && r.startsWith("OK") ? r : null;
    }

    /** v9: tell wmd the caption/title-bar height in dp. */
    String captionBar(int dp) {
        String r = requestLong("BARS " + dp);
        return r != null && r.startsWith("OK") ? r : null;
    }

    /** v20.6: bottom touch title bar (true) or top keyboard/mouse bar (false). */
    String captionBottom(boolean bottom) {
        String r = requestLong("BARBOTTOM " + (bottom ? 1 : 0));
        return r != null && r.startsWith("OK") ? r : null;
    }

    /** v20.6: TNT-inspired window display strategy (0 reset, 1 phone, 2 scaled, 3 landscape, 4 full). */
    boolean windowMode(int taskId, int mode) {
        return ok(request("WINDOWMODE " + taskId + " " + mode));
    }

    /** v20.7 (TNT): pin/unpin a window above the other app windows. */
    boolean pin(int taskId, boolean on) {
        return ok(request("PIN " + taskId + " " + (on ? 1 : 0)));
    }

    /** v20.7: task ids currently pinned ("OK [id ...]"). */
    String pins() {
        return request("PINS");
    }

    /** v20.7 (TNT): close every other app window on the desktop, keeping keepTaskId. */
    String closeOthers(int keepTaskId) {
        return request("CLOSEOTHERS " + keepTaskId);
    }

    /** v20.25: mirror auto-rotate policy (follow the phone's gravity) and rotation lock. */
    String rotAuto(boolean on) {
        String r = requestLong("ROTAUTO " + (on ? 1 : 0));
        return r != null && r.startsWith("OK") ? r : null;
    }

    String rotLock(boolean on) {
        String r = requestLong("ROTLOCK " + (on ? 1 : 0));
        return r != null && r.startsWith("OK") ? r : null;
    }

    /** v20.25: mirror-mode phone picture logical size/density override (<=0 restores). */
    String phoneSize(int w, int h) {
        String r = requestLong("PHONESIZE " + w + " " + h);
        return r != null && r.startsWith("OK") ? r : null;
    }

    String phoneDpi(int dpi) {
        String r = requestLong("PHONEDPI " + dpi);
        return r != null && r.startsWith("OK") ? r : null;
    }

    String phoneReset() {
        String r = requestLong("PHONERESET");
        return r != null && r.startsWith("OK") ? r : null;
    }

    /** v10: tell wmd which screen edge the desktop taskbar docks to. */
    String taskbarDock(String edge) {
        String r = requestLong("TASKBAR " + edge);
        return r != null && r.startsWith("OK") ? r : null;
    }

    /**
     * The task in front of {@code displayId}, as {@code {taskId, package}} — taskId -1 for
     * none — or null when the daemon did not answer. What the touchpad watches the phone's
     * own screen by.
     */
    String[] top(int displayId) {
        String reply = request("TOP " + displayId);
        if (!ok(reply)) return null;
        String[] p = reply.trim().split("\\s+");
        return p.length >= 3 ? new String[]{p[1], p[2]} : null;
    }

    // ---- Z50U TV / mirror / audio control (v8) -------------------------
    String castState() {
        String r = request("CASTSTATE");
        return r != null && r.startsWith("OK ") ? r : null;
    }

    String castMode(String mode) {
        String r = requestLong("CASTMODE " + mode);
        return r != null && r.startsWith("OK ") ? r : null;
    }

    String castApp(String pkg) {
        String r = requestLong("CASTAPP " + pkg);
        return r != null && r.startsWith("OK ") ? r : null;
    }

    String tvSize(int w, int h) {
        String r = requestLong("TVSIZE " + w + " " + h);
        return r != null && r.startsWith("OK ") ? r : null;
    }

    String tvDpi(int dpi) {
        String r = requestLong("TVDPI " + dpi);
        return r != null && r.startsWith("OK ") ? r : null;
    }

    String tvFit(boolean on) {
        String r = requestLong("TVFIT " + (on ? 1 : 0));
        return r != null && r.startsWith("OK ") ? r : null;
    }


    /** v20.14: whole external display rotation (0/90/180/270 degrees). */
    String tvRot(int deg) {
        String r = requestLong("TVROT " + deg);
        return r != null && r.startsWith("OK ") ? r : null;
    }

    /** v20.25: show/clear a bitmap on wmd's external mirror-bar root layer (slot 0 tab, 1 panel, 2 all). */
    String mirrorBar(int slot, int x, int y, int w, int h, String base64) {
        String r = requestLong("MIRRORBAR " + slot + " " + x + " " + y + " " + w + " " + h
                + " " + (base64 == null ? "-" : base64));
        return r != null && r.startsWith("OK") ? r : null;
    }

    boolean mirrorTouch(int want, int x, int y) {
        return ok(request("MIRRORTOUCH " + want + " " + x + " " + y));
    }

    boolean mirrorKey(boolean down, int code, int meta) {
        return ok(request("MIRRORKEY " + (down ? 1 : 0) + " " + code + " " + meta));
    }

    /** AUDIOOUT returns "OK <forceUse> <playingTypes>" or null. */
    String audioOut(String what) {
        String r = request("AUDIOOUT " + what);
        return r != null && r.startsWith("OK") ? r : null;
    }

    // ---- v20.27: 网络 picker / phone-side app switch / OAD guard -----------------

    /** v20.27: Wi-Fi state as {enabled, ssid, ip} or null. */
    static final class WifiStatus {
        boolean enabled;
        String ssid = "";
        String ip = "";
    }

    WifiStatus wifiStatus() {
        String r = requestLongTimeout("WIFI STATUS", 9000);
        if (r == null || !r.startsWith("OK ")) return null;
        String[] p = r.trim().split("\\s+");
        if (p.length < 4) return null;
        WifiStatus st = new WifiStatus();
        st.enabled = "1".equals(p[1]);
        st.ssid = unb64(p[2]);
        st.ip = unb64(p[3]);
        return st;
    }

    boolean wifiEnabled(boolean on) {
        String r = requestLongTimeout("WIFI " + (on ? "ON" : "OFF"), 12000);
        return r != null && r.startsWith("OK");
    }

    boolean wifiScan() {
        String r = requestLongTimeout("WIFI SCAN", 12000);
        return r != null && r.startsWith("OK");
    }

    static final class WifiNet {
        String ssid = "";
        int rssi = -127;
        int freq = 0;
        String security = "open";
        boolean saved;
        boolean connected;
    }

    /** Merged scanned + saved networks (topmost useful first); null when wmd is absent. */
    List<WifiNet> wifiList() {
        List<WifiNet> nets = new ArrayList<>();
        synchronized (this) {
            if (!connectSlow(15000)) return null;
            try {
                out.println("WIFI LIST");
                String line;
                boolean sawEnd = false;
                while ((line = in.readLine()) != null) {
                    if ("END".equals(line)) {
                        sawEnd = true;
                        break;
                    }
                    if (line.startsWith("ERR")) {
                        close();
                        return null;
                    }
                    if (!line.startsWith("WIFI ")) continue;
                    String[] p = line.trim().split("\\s+");
                    if (p.length < 7) continue;
                    WifiNet n = new WifiNet();
                    n.ssid = unb64(p[1]);
                    try {
                        n.rssi = Integer.parseInt(p[2]);
                        n.freq = Integer.parseInt(p[3]);
                    } catch (NumberFormatException ignored) {
                    }
                    n.security = p[4];
                    n.saved = "1".equals(p[5]);
                    n.connected = "1".equals(p[6]);
                    nets.add(n);
                }
                if (!sawEnd) {
                    close();
                    return null;
                }
                restoreTimeout();
            } catch (Exception e) {
                close();
                return null;
            }
        }
        return nets;
    }

    String wifiConnect(String ssid, String security, String passphrase) {
        String sec = security == null || security.isEmpty() ? "open" : security;
        String pass = (passphrase == null || passphrase.isEmpty())
                ? "-" : b64(passphrase);
        String r = requestLongTimeout("WIFI CONNECT " + b64(ssid) + " " + sec + " " + pass,
                16000);
        return r == null ? "ERR wmd 未响应" : r;
    }

    boolean wifiForget(String ssid) {
        String r = requestLongTimeout("WIFI FORGET " + b64(ssid), 10000);
        return r != null && r.startsWith("OK");
    }

    static final class PhoneApp {
        int taskId;
        String pkg = "";
    }

    /** v20.27: distinct app tasks on the phone display (background-running apps). */
    List<PhoneApp> phoneApps() {
        synchronized (this) {
            boolean had = socket != null;
            List<PhoneApp> once = phoneAppsOnce();
            if (once == null && had) once = phoneAppsOnce();
            return once == null ? null : once;
        }
    }

    private List<PhoneApp> phoneAppsOnce() {
        List<PhoneApp> apps = new ArrayList<>();
        if (!connect()) return null;
        try {
            out.println("PHONEAPPS");
            String line;
            boolean sawEnd = false;
            while ((line = in.readLine()) != null) {
                if ("END".equals(line)) {
                    sawEnd = true;
                    break;
                }
                if (line.startsWith("ERR")) break;
                if (!line.startsWith("APP ")) continue;
                String[] p = line.trim().split("\\s+");
                if (p.length < 3) continue;
                PhoneApp a = new PhoneApp();
                try {
                    a.taskId = Integer.parseInt(p[1]);
                } catch (NumberFormatException ignored) {
                    continue;
                }
                a.pkg = p[2];
                apps.add(a);
            }
            if (!sawEnd) {
                close();
                return null;
            }
        } catch (Exception e) {
            close();
            return null;
        }
        return apps;
    }

    /** v20.27: move one named app's external task back to the phone screen; null/ERR otherwise. */
    String pullPkg(String pkg) {
        String r = requestLongTimeout("PULLPKG " + pkg, 7000);
        return r != null && r.startsWith("OK") ? r : null;
    }

    /** v20.27: raise the app's task on the phone screen. */
    boolean focusPhone(String pkg) {
        String r = requestLongTimeout("FOCUSPHONE " + pkg, 3000);
        return r != null && r.startsWith("OK");
    }

    /** v20.27: ensure the OAD desktop is up on the external display (phone QS guard/tile). */
    String oadEnsure() {
        String r = requestLongTimeout("OADENSURE", 9000);
        return r != null && r.startsWith("OK") ? r : null;
    }

    /** v20.29: enable/disable touch click-assist snapping in wmd (external touchscreen). */
    boolean touchAssist(boolean on) {
        String r = requestLongTimeout("TOUCHASSIST " + (on ? 1 : 0), 3000);
        return r != null && r.startsWith("OK");
    }

    /** v20.29: clickable node bounds for touch-assist target snapping (logical display px). */
    boolean hitTargets(int displayId, java.util.List<int[]> rects) {
        StringBuilder b = new StringBuilder("HITTARGETS ").append(displayId);
        if (rects != null) {
            for (int[] r : rects) {
                if (r == null || r.length < 4) continue;
                b.append(' ').append(r[0]).append(',').append(r[1]).append(',')
                        .append(r[2]).append(',').append(r[3]);
                if (r.length > 4) b.append(',').append(r[4]);
            }
        }
        String r = requestLongTimeout(b.toString(), 3000);
        return r != null && r.startsWith("OK");
    }

    /** v20.30: floating phone-screen mirror window on the external desktop. */
    boolean mirrorWindow(boolean on) {
        String r = requestLongTimeout("MIRRORWIN " + (on ? 1 : 0), 3000);
        return r != null && r.startsWith("OK");
    }

    /** v20.30: input-method focus follow — temporarily hand focus to a display. */
    boolean tempFocus(int display) {
        String r = requestLongTimeout("TEMPFOCUS " + display, 4500);
        return r != null && r.startsWith("OK");
    }

    /** As above; when focus had to be switched, wmd taps this point so the IME re-opens. */
    boolean tempFocusTap(int display, int x, int y) {
        String r = requestLongTimeout("TEMPFOCUS " + display + " " + x + " " + y, 4500);
        return r != null && r.startsWith("OK");
    }

    /** v20.30: input finished — restore the previous 键鼠焦点 setting. */
    boolean tempFocusOff() {
        String r = requestLongTimeout("TEMPFOCUS off", 4500);
        return r != null && r.startsWith("OK");
    }

    /** v20.30: on-screen keyboard visible on display: 1 yes, 0 no, -1 wmd unavailable. */
    int imeVisible(int display) {
        String r = requestLongTimeout("IMEVIS " + display, 2500);
        if (r == null) return -1;
        r = r.trim();
        if (r.equals("OK 1")) return 1;
        if (r.equals("OK 0")) return 0;
        return -1;
    }

    private static String b64(String s) {
        try {
            return android.util.Base64.encodeToString(
                    (s == null ? "" : s).getBytes(java.nio.charset.StandardCharsets.UTF_8),
                    android.util.Base64.NO_WRAP);
        } catch (Throwable t) {
            return "";
        }
    }

    private static String unb64(String s) {
        if (s == null || s.isEmpty() || "-".equals(s)) return "";
        try {
            return new String(android.util.Base64.decode(s, android.util.Base64.NO_WRAP),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return s;
        }
    }

    private synchronized boolean connectSlow(int timeoutMs) {
        if (!connect()) return false;
        try {
            if (socket != null) socket.setSoTimeout(timeoutMs);
            return true;
        } catch (Exception e) {
            close();
            return false;
        }
    }

    private synchronized void restoreTimeout() {
        try {
            if (socket != null) socket.setSoTimeout(READ_TIMEOUT_MS);
        } catch (Exception ignored) {
        }
    }

    private synchronized String requestLong(String command) {
        return requestLongTimeout(command, 6000);
    }

    private synchronized String requestLongTimeout(String command, int timeoutMs) {
        if (!connect()) return null;
        try {
            if (socket != null) socket.setSoTimeout(timeoutMs);
        } catch (Exception ignored) {
        }
        String reply = attempt(command);
        if (reply == null) {
            close();
            reply = attempt(command);
        }
        restoreTimeout();
        return reply;
    }

    /**
     * "0.1250", never "0,1250": the daemon reads it with Float.parseFloat, and this
     * process formats in whatever language the desktop is set to (see DexLocale).
     */
    private static String notches(float v) {
        return String.format(java.util.Locale.ROOT, "%.4f", v);
    }

    private static boolean ok(String reply) {
        return reply != null && reply.startsWith("OK");
    }

    /**
     * One request, one reply, with a single reconnect retry.
     *
     * The retry is not belt-and-braces: Socket#isConnected() stays true for the life of
     * the object once it has ever connected, so a socket whose peer has gone away still
     * looks healthy. Writes then succeed into the void and readLine() returns null at
     * EOF rather than throwing — so without treating null as a dead connection, a daemon
     * restart wedges the client permanently.
     */
    private synchronized String request(String command) {
        String reply = attempt(command);
        if (reply != null) return reply;
        close();
        return attempt(command);
    }

    private String attempt(String command) {
        if (!connect()) return null;
        try {
            out.println(command);
            if (out.checkError()) {
                close();
                return null;
            }
            String reply = in.readLine();
            if (reply == null) close();     // EOF: peer is gone
            return reply;
        } catch (Exception e) {
            close();
            return null;
        }
    }

    /** Lazily (re)connects. A dead daemon just means every call returns null. */
    private boolean connect() {
        if (socket != null && socket.isConnected() && !socket.isClosed()) return true;
        close();
        try {
            Socket s = new Socket();
            s.connect(new InetSocketAddress(HOST, PORT), CONNECT_TIMEOUT_MS);
            s.setSoTimeout(READ_TIMEOUT_MS);
            s.setTcpNoDelay(true);
            socket = s;
            in = new BufferedReader(new InputStreamReader(s.getInputStream()));
            out = new PrintWriter(s.getOutputStream(), true);
            connections++;
            if (!everConnected) {
                everConnected = true;
                DexLog.step("wmd", "connected to the window daemon on " + HOST + ":" + PORT);
            }
            return true;
        } catch (Exception e) {
            close();
            // Once per outage, not once per call: a missing daemon means no
            // window chrome at all, and that is worth one line — but this runs
            // on every window operation.
            if (everConnected || !reportedFailure) {
                reportedFailure = true;
                everConnected = false;
                DexLog.warn("wmd", "window daemon unreachable on " + HOST + ":" + PORT
                        + " — no titlebars, no window control (" + e + ")");
            }
            return false;
        }
    }

    /** Whether the last connect attempt got through, so outages are logged once. */
    private boolean everConnected;
    private boolean reportedFailure;
    /**
     * Connections made so far. Written only under this, as everything request() touches
     * is; volatile so {@link #connections} can read it without waiting for a request.
     */
    private volatile int connections;

    private void close() {
        try {
            if (socket != null) socket.close();
        } catch (Exception ignored) {
        }
        socket = null;
        in = null;
        out = null;
    }

    static boolean onMainThread() {
        return Looper.myLooper() == Looper.getMainLooper();
    }
}
