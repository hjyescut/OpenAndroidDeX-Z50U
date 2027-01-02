package com.ccrstech.openandroiddex.wmd;

import android.graphics.Rect;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;

/**
 * The privileged half of the desktop, as a resident socket server.
 *
 * The launcher runs at uid 10534 and can never hold MANAGE_ACTIVITY_TASKS. This process
 * runs at uid 2000 and does. It holds no policy and draws nothing of its own — it is a
 * mechanism the launcher drives. (The one picture it shows is the launcher's: the phone
 * touchpad's arrow, where no window of the launcher's will do — see PadPointer.)
 *
 * Transport is loopback TCP rather than a LocalSocket because SELinux policy between
 * untrusted_app and a shell-domain abstract socket is not dependable, whereas
 * app -> 127.0.0.1 is. The cost is that the launcher must declare INTERNET.
 *
 * Loopback TCP takes anyone on the phone, so each connection is put to the kernel
 * first (Peers): the shell uid — the PC's `adb forward`, or adb shell itself — and root
 * may use every verb, the launcher every verb but the PC's own (PC_ONLY), and any
 * other app is answered "ERR not allowed" and hung up on.
 *
 * Line-oriented ASCII so it can be driven by hand with `nc` during diagnosis:
 *
 *   PING                                      -> OK <uid>
 *   LIST <display>                            -> TASK <ix> <id> … (topmost first) / END
 *                                                (… pkg activity minW minH defaultMinDp)
 *   STRIP <display> <task> <px>               -> OK          reserve a caption inset
 *   UNSTRIP <display> <task>                  -> OK          release it
 *   MOVE <display> <task> <x> <y>             -> OK <l> <t> <r> <b>
 *   BOUNDS <display> <task> <l> <t> <r> <b>   -> OK          instant, per-frame drag
 *   SIZE <display> <task> <l> <t> <r> <b> <px> -> OK         instant, per-frame resize + strip
 *   RESIZE <display> <task> <l> <t> <r> <b> <px> -> OK       animated one-shot + re-strip
 *   FRONT <display> <task>                    -> OK
 *   FOCUSABLE <display> <task> <0|1>          -> OK
 *   ALWAYSONTOP <display> <task> <0|1>        -> OK
 *   CLOSE <task>                              -> OK
 *   WINMODE <task> <mode>                     -> OK          windowing mode, Android 10/11 (PC)
 *   TOFRONT <task>                            -> OK          in front as Recents does it, Android 10/11 (PC)
 *   SCREEN [0|1]                              -> OK [<0|1>]  the phone's own panel
 *   CPUSTAT                                   -> OK <busy> <total>  processor jiffies
 *   PROCS <pkg…>                              -> TOTAL <busy> <total> /
 *                                                PROC <pkg> <rssKb> <jiffies> … / END
 *   MOVEDISPLAY <task> <display>              -> OK          take a claimed window back
 *   AUDIOROUTE SET <type> <address|->         -> OK          pin media to a phone output
 *   AUDIOROUTE CLEAR                          -> OK          back to the phone's own policy
 *   ARM <ttlSeconds> <settings chain…>        -> OK          refresh the dead-man switch
 *   ARMED                                     -> OK <ttlSeconds> <settings chain…> / NONE
 *   REQPUT <id> <cmd> <arg…>                  -> OK          launcher raises a PC request
 *   REQGET                                    -> REQ <id> <cmd> <arg…> … / END
 *   REQACK <id>                               -> OK          drop rows with id <= N
 *   MOUSE <display> <x> <y> <buttons>         -> OK          the phone touchpad's pointer
 *   WHEEL <display> <x> <y> <h> <v>           -> OK          …its wheel, in notches
 *   LEAVE <display>                           -> OK          …gone: let go, stop hovering
 *   CURSOR <display> <x> <y> <hx> <hy> <png>  -> OK          …drawn here (base64 PNG, hot spot)
 *   CURSOR <display> -                        -> OK          …and no longer
 *   KEY <display> <keycode>                   -> OK          one key, to what has the keyboard
 *   TASKKEY <display> <task> <keycode> [meta] -> OK <ms>     one key, to that window, once it has the keyboard
 *   FOCUS <display>                           -> OK [<task>] the keyboard back to <display>
 *   MIRRORWIN 0|1                             -> OK 0|1    floating phone-screen mirror window
 *   TOP <display>                             -> OK <task> <pkg> | OK -1 -   what is in front
 *   SHAPE <display> <name>                    -> OK <seq>    the pointer's shape there (CSS name)
 *   SHAPEWAIT <display> <seq> <ms>            -> OK <seq> <name>  …once it is not <seq> (PC)
 *   CHROME <display>                          -> OK <display> Z50U Android-13 title bars/resize
 *   CHROME OFF                                -> OK          tear chrome down, release strips
 *   CHROME_EVENTS                             -> OK NONE | OK MIN <task>  queued chrome actions
 *   BYE                                       -> (closes)
 *   ERR <reason>                              on any failure
 *
 * MOVE uses applyTransaction, not a transition: measured 2.49 ms on SM-S938B, and
 * critically it does not enter the transition queue, so it can be issued per drag frame.
 * See doc/custom-titlebar-v2.md §0.
 */
public final class WmDaemon {

    static final int PORT = 7191;

    static final String LAUNCHER = "com.ccrstech.openandroiddex.launcher";
    static final String CAPTION_SERVICE = LAUNCHER + "/" + LAUNCHER + ".CaptionService";

    /**
     * How long RECLAIM waits for an activity that is still starting.
     *
     * Under the launcher's WmClient.READ_TIMEOUT_MS (1500) on purpose. When there is
     * nothing to take back — the usual answer: the app opened where it was asked to —
     * the whole wait runs out, and a reply that lands after the client has hung up
     * makes it send the request again and wait all over.
     */
    static final long RECLAIM_WAIT_MS = 1200L;

    /**
     * Launcher -> PC requests, waiting for the PC to drain them.
     *
     * The launcher cannot close another app's task or flip a system toggle; the PC can,
     * over adb. That channel used to be a ContentProvider the PC read with
     * `content query`, which costs a whole app_process VM per read — measured at 537 ms
     * on a Redmi Note 7 against 73 ms for a bare adb shell round trip. Polling it at
     * 150 ms meant booting a JVM roughly every 0.7 s for the entire session, which is
     * most of what made an idle desktop warm, and it put 150 ms of poll wait plus 537 ms
     * of query in front of every taskbar press.
     *
     * Same rows, same ack discipline, over the socket that is already open. See
     * RequestProvider, which still carries the payload when this daemon is not up.
     *
     * Bounded because the PC can go away (cable out, app killed) while the launcher keeps
     * queueing: past the cap the OLDEST row is dropped, so a stale backlog can never
     * stop the newest press from being seen.
     */
    private static final java.util.ArrayDeque<String[]> REQUESTS = new java.util.ArrayDeque<>();
    private static final int REQUESTS_MAX = 256;

    /** Per display: the frames per second its scrcpy server last reported, and when. */
    private static final java.util.Map<Integer, long[]> FPS = new java.util.HashMap<>();
    /** Reports come once a second; past three missed, the stream is gone. */
    private static final long FPS_FRESH_MS = 3000L;
    /** v20.9: one 系统加速 (BOOST) at a time; the am process runs on its own thread. */
    private static final java.util.concurrent.atomic.AtomicBoolean boostBusy =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /** A component name and nothing else: the LAUNCH verb's only input check. */
    static final java.util.regex.Pattern COMPONENT =
            java.util.regex.Pattern.compile("[A-Za-z0-9_.$]+/[A-Za-z0-9_.$]+");

    /** A package name, safe to hand to the shell on a FORCESTOP line. */
    static final java.util.regex.Pattern PACKAGE =
            java.util.regex.Pattern.compile("[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)*");

    public static void main(String[] args) {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : PORT;
        // The main thread must own a Looper for the Android-13 WindowChrome overlays
        // (WindowManager views are bound to the calling thread's Looper). The socket
        // accept loop runs on its own daemon thread; every connected client already gets
        // a fresh thread, so no handler changes there.
        Looper.prepareMainLooper();
        WindowChrome.init();
        AppKeepAlive.init();
        Screen.recoverManual();
        PhoneDisplay.recover();   // v20.25: restore a phone display size/dpi left by mirror adaptation
        MirrorOrientation.start(DisplayMirror::onPhoneGravityQuarter);
        try {
            ServerSocket server = new ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"));
            System.out.println("wmd listening on 127.0.0.1:" + port + " uid=" + Wm.uid());
            System.out.flush();
            Thread watchdog = new Thread(WmDaemon::watchdog, "wmd-watchdog");
            watchdog.setDaemon(true);
            watchdog.start();
            Thread accept = new Thread(() -> {
                try {
                    while (true) {
                        Socket client = server.accept();
                        client.setTcpNoDelay(true);   // a drag is many tiny writes; Nagle would batch them
                        new Thread(() -> serve(client), "wmd-client").start();
                    }
                } catch (Throwable t) {
                    System.out.println("FATAL accept " + t);
                    t.printStackTrace(System.out);
                    System.exit(1);
                }
            }, "wmd-accept");
            accept.setDaemon(true);
            accept.start();
            KeyRouter.start();
            Looper.loop();
        } catch (Throwable t) {
            System.out.println("FATAL " + t);
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }

    private static void serve(Socket socket) {
        PrintWriter[] writerRef = new PrintWriter[1];
        try (Socket s = socket;
             BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
             PrintWriter out = new PrintWriter(s.getOutputStream(), true)) {
            writerRef[0] = out;
            Caller caller = callerOf(s);
            if (caller == null) {
                out.println("ERR not allowed");
                return;
            }
            String line;
            while ((line = in.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty()) continue;
                if ("BYE".equalsIgnoreCase(line)) return;
                try {
                    handle(line.split("\\s+"), out, caller, socket);
                } catch (Throwable t) {
                    out.println("ERR " + t.getMessage());
                }
            }
        } catch (IOException ignored) {
            // client went away mid-command; per-connection state dies with it
        } finally {
            TaskbarShield.clearSink(writerRef[0]);
            PadPointer.dropOwnedBy(socket);
            Shapes.dropOwnedBy(socket);
        }
    }

    // ── who may connect ─────────────────────────────────────────────────────

    /** What a connection may do. A caller that is neither is refused outright. */
    private enum Caller {
        /** uid 2000 or 0: the PC through `adb forward`, or adb shell itself. Everything. */
        PC,
        /** The launcher app, in any of its processes, Linux included. All but PC_ONLY. */
        LAUNCHER
    }

    /**
     * Verbs only the PC sends, closed to the launcher's uid as well as to strangers.
     *
     * ARM is the reason. Its argument is a shell command this process runs as uid 2000
     * once the PC has gone quiet; the launcher only ever READS it (ARMED), and its uid
     * is shared with the Linux guest, where any program the user installs runs. REQGET
     * and REQACK drain the launcher's own requests to the PC, so the launcher has no use
     * for them, and a guest that could ack would make taskbar presses vanish. SHAPEWAIT
     * is the PC's half of SHAPE, and holds a connection open while it waits. WINMODE and
     * TOFRONT are the PC's enforcer's, and act on any task, not only the desktop's.
     */
    private static final java.util.Set<String> PC_ONLY = new java.util.HashSet<>(
            java.util.Arrays.asList("ARM", "REQGET", "REQACK", "SHAPEWAIT", "WINMODE", "TOFRONT"));

    /** The launcher's app id, once looked up; -1 before that. See isLauncher. */
    private static volatile int launcherAppId = -1;
    private static long launcherLookedUpAt = 0L;

    /**
     * Least time between two lookups of the launcher's uid. A reinstall gives it a new
     * one — the PC uninstalls and reinstalls when the signature differs, with this
     * process still running — so an unknown app uid asks again; but every such
     * connection forks `cmd`, and an app knocking in a loop must not turn that into a
     * fork loop.
     */
    private static final long LAUNCHER_LOOKUP_GAP_MS = 2000L;

    private static volatile boolean unreadableSaid = false;
    private static final java.util.Map<Integer, Long> refusalSaid = new java.util.HashMap<>();

    private static Caller callerOf(Socket s) {
        int uid = Peers.uidOf(s.getPort(), s.getLocalPort());
        if (uid == Peers.UNREADABLE) {
            // No phone measured so far denies shell these tables. One that did would
            // have the daemon as open as it always was, rather than a desktop with no
            // window chrome at all, and the log says which it is.
            if (!unreadableSaid) {
                unreadableSaid = true;
                log("peers: /proc/net/tcp cannot be read — every caller is let in, as before");
            }
            return Caller.PC;
        }
        if (uid == Peers.ROOT_UID || uid == Peers.SHELL_UID) return Caller.PC;
        if (uid >= 0 && isLauncher(uid)) return Caller.LAUNCHER;
        synchronized (refusalSaid) {
            long now = System.currentTimeMillis();
            Long last = refusalSaid.get(uid);
            if (last == null || now - last > 10_000L) {
                refusalSaid.put(uid, now);
                log("peers: refused " + (uid == Peers.UNKNOWN
                        ? "a caller with no live socket (port " + s.getPort() + ")"
                        : "uid " + uid));
            }
        }
        return null;
    }

    private static boolean isLauncher(int uid) {
        if (Peers.sameApp(uid, launcherAppId)) return true;
        if (uid % Peers.PER_USER_RANGE < Peers.FIRST_APPLICATION_UID) return false;
        synchronized (WmDaemon.class) {
            long now = System.currentTimeMillis();
            if (launcherAppId < 0 || now - launcherLookedUpAt >= LAUNCHER_LOOKUP_GAP_MS) {
                launcherLookedUpAt = now;
                int id = Peers.appIdFromList(
                        sh("cmd package list packages -U --user 0 " + LAUNCHER), LAUNCHER);
                if (id < 0) id = Peers.appIdFromDump(sh("dumpsys package " + LAUNCHER));
                if (id != launcherAppId) log("peers: the launcher is app id " + id);
                launcherAppId = id;
            }
        }
        return Peers.sameApp(uid, launcherAppId);
    }

    /** {@code conn}: the connection the line came on, for what lasts only as long as it. */
    private static void handle(String[] a, PrintWriter out, Caller caller, Socket conn) {
        String verb = a[0].toUpperCase();
        if (caller != Caller.PC && PC_ONLY.contains(verb)) {
            out.println("ERR not allowed: " + verb);
            return;
        }
        switch (verb) {
            case "PING":
                out.println("OK " + Wm.uid());
                return;

            case "CHROME": {
                if (a.length > 1 && "OFF".equalsIgnoreCase(a[1])) {
                    WindowChrome.stop();
                    out.println("OK");
                    return;
                }
                int cd = a.length > 1 ? i(a, 1) : -1;
                if (cd < 0) {
                    out.println("ERR usage: CHROME <display> | CHROME OFF");
                    return;
                }
                out.println(WindowChrome.enable(cd)
                        ? "OK " + cd
                        : "ERR chrome unavailable: " + WindowChrome.initError());
                return;
            }

            case "CHROME_EVENTS": {
                String ev = WindowChrome.nextEvent();
                out.println(ev == null ? "OK NONE" : "OK " + ev);
                return;
            }

            // v20: persistent touch stream from the taskbar shield (one connection per launcher).
            case "TASKBAR_INPUT": {
                TaskbarShield.setSink(out);
                out.println("OK");
                return;
            }

            // v20: overlay desktop popup/drawer stack preservation.
            case "STACK": {
                int d = i(a, 2);
                if (a.length > 1 && "SAVE".equalsIgnoreCase(a[1])) {
                    out.println(WindowChrome.saveAppStack(d));
                } else if (a.length > 1 && "RESTORE".equalsIgnoreCase(a[1])) {
                    boolean keepNew = a.length > 3 && "NEW".equalsIgnoreCase(a[3]);
                    out.println(WindowChrome.restoreAppStack(d, keepNew));
                } else {
                    out.println("ERR usage: STACK SAVE|RESTORE <display> [NEW]");
                }
                return;
            }

            // v20: taskbar layout menu (cols / rows / grid / cascade).
            case "TILE": {
                String mode = a.length > 2 ? a[2] : "cols";
                WindowChrome.tile(mode);
                out.println("OK");
                return;
            }

            case "DESKTOP": {
                // Which display is the desktop? Answered from the task tree, not from
                // accessibility: dead scrcpy sessions leave their virtual displays
                // behind, and only the live one is running our launcher.
                out.println("OK " + Wm.displayHosting(a.length > 1 ? a[1] : LAUNCHER));
                return;
            }

            case "FORCESTOP": {
                // "FORCESTOP <pkg>" — kill a package everywhere before the launcher opens a
                // fresh window for it. Needed for singleTask apps that already have a task on
                // the phone: MULTIPLE_TASK cannot mint a second task for them, so a plain
                // launch drags the phone task over (and can leave a full-screen Presentation
                // on top that swallows all input). uid 2000 may run am force-stop.
                String pkg = a.length > 1 ? a[1] : "";
                if (!PACKAGE.matcher(pkg).matches()) {
                    out.println("ERR bad package: " + pkg);
                    return;
                }
                String r = sh("am force-stop " + pkg);
                boolean failed = r.contains("Error") || r.contains("Exception");
                out.println(failed ? "ERR " + r.replace('\n', ' ') : "OK");
                return;
            }

            case "LAUNCH": {
                // "LAUNCH <displayId> <pkg/cls>" — put an activity on a display the
                // launcher itself is not allowed to put one on.
                //
                // An UNTRUSTED virtual display refuses a launch from an app uid:
                // ActivityTaskManager logs "Permission Denial: … with launchDisplayId=N"
                // and the tap dies there, whatever the ActivityOptions say. Only a
                // system-level caller may do it, which is exactly what this process is.
                // Every virtual display before Android 11 is untrusted — there was no
                // such thing as a trusted one — and a manufacturer may withhold it
                // after. On a phone whose display IS trusted the launcher never asks.
                //
                // `am` rather than a reflected startActivityAsUser: that signature
                // gained and lost parameters across the releases this daemon runs on,
                // and the cost of a fork — once, on a click a human made and is already
                // waiting on — buys immunity from all of it. Nothing else in here can
                // afford this and nothing else does it.
                int display = i(a, 1);
                String comp = a.length > 2 ? a[2] : "";
                // The launcher's uid is also the Linux guest's, where anything the user
                // installs runs, so the component is held to the character set of a real
                // one before it goes near a shell. No quote can get through, so the
                // quoting below cannot be escaped out of.
                if (!COMPONENT.matcher(comp).matches()) {
                    out.println("ERR not a component: " + comp);
                    return;
                }
                String gate = DisplayMirror.waitReady(display, (int) DisplayMirror.READY_WAIT_MS, "launch");
                if (!gate.startsWith("OK ")) {
                    out.println(gate);
                    return;
                }
                String reply = sh("am start --display " + display + " -n '" + comp + "'");
                // `am` reports a refusal on stdout and still exits 0, so the text is the
                // only answer there is.
                boolean failed = reply.contains("Error") || reply.contains("Exception");
                if (failed) {
                    out.println("ERR " + reply.replace('\n', ' '));
                    return;
                }
                String verified = DisplayMirror.noteStartResult("launch",
                        DisplayMirror.replyDisplay(gate), DisplayMirror.replyGen(gate));
                out.println(verified.startsWith("OK") ? "OK" : verified);
                return;
            }

            case "HOME": {
                // "HOME [displayId]" — raise the desktop's own launcher over whatever is
                // covering it. THE WAY OUT, and the reason it exists twice:
                //
                // FRONT is the right verb and cannot be used on an old phone. It reorders
                // through getAllRootTaskInfosOnDisplay (Android 12) and a
                // WindowContainerTransaction (Android 11), neither of which exists on 10 —
                // and 10 is exactly where this matters, because a phone that cannot make a
                // trusted display gets no freeform, so every app opens fullscreen over the
                // launcher and takes the taskbar with it. There is then nothing left on
                // screen to press.
                //
                // `am start` on the launcher does the same job with an API that has been
                // there since the beginning. It is a no-op on a launcher already in front.
                int d = a.length > 1 ? i(a, 1) : displayFromDump(LAUNCHER);
                if (d < 0) {
                    out.println("ERR no desktop display");
                    return;
                }
                String r = sh("am start --display " + d
                        + " -n " + LAUNCHER + "/" + LAUNCHER + ".LauncherActivity");
                out.println(r.contains("Error") || r.contains("Exception")
                        ? "ERR " + r.replace('\n', ' ') : "OK " + d);
                return;
            }

            case "CLOSETOP": {
                // "CLOSETOP [displayId]" — close the front-most app window, launcher
                // excepted: it is the desktop itself, and removing it leaves a black
                // display with no way to bring anything back.
                //
                // removeTask is old enough to work everywhere (verified answering OK on
                // Android 10); only FINDING the task needed the 12+ API, and the dump
                // gives the same answer on every version.
                int d = a.length > 1 ? i(a, 1) : displayFromDump(LAUNCHER);
                if (d < 0) {
                    out.println("ERR no desktop display");
                    return;
                }
                int task = topTaskFromDump(sh("dumpsys activity activities"), d, LAUNCHER);
                if (task < 0) {
                    out.println("OK none");     // an empty desktop is not a failure
                    return;
                }
                closeAppTask(task);
                out.println("OK " + task);
                return;
            }

            case "RECLAIM": {
                // "RECLAIM <displayId> <pkg/cls>" — take a window the phone kept and put
                // it on the desktop.
                //
                // Our own screens cannot be started onto an untrusted display by anyone.
                // The launcher may not name the display (an app uid is refused), and
                // unnamed the platform puts the activity on the DEFAULT display instead
                // of the caller's. This process may not start them either — they are not
                // exported, and "not exported from uid 10225" applies to uid 2000 like
                // anyone else.
                //
                // So the activity is allowed to open wherever it lands, and then MOVED,
                // which needs only MANAGE_ACTIVITY_TASKS and no cooperation from the
                // activity at all. It is the same reclaim the PC already does for windows
                // the phone steals back mid-session.
                //
                // POLLED, because the caller asks the instant it starts the activity and
                // the task does not exist yet — a few hundred milliseconds of nothing is
                // the normal case, not a failure.
                int want = i(a, 1);
                String comp = a.length > 2 ? a[2] : "";
                if (want < 0 || !COMPONENT.matcher(comp).matches()) {
                    out.println("ERR bad arguments");
                    return;
                }
                String gate = null;
                if (want > 0) {
                    gate = DisplayMirror.waitReady(want, (int) DisplayMirror.READY_WAIT_MS, "reclaim");
                    if (!gate.startsWith("OK ")) {
                        out.println(gate);
                        return;
                    }
                }
                long deadline = System.currentTimeMillis() + RECLAIM_WAIT_MS;
                int[] found = null;
                while (found == null && System.currentTimeMillis() < deadline) {
                    found = strayTask(sh("dumpsys activity activities"), comp, want);
                    if (found == null) sleep(120);
                }
                if (found == null) {
                    out.println("OK none");     // never appeared, or already where it belongs
                    return;
                }
                // moveStackToDisplay (below Android 12) wants the STACK, its replacement
                // wants the task. On the releases where they overlap the two ids are the
                // same number; where they are not, this is the difference between moving
                // the window and moving nothing.
                Wm.moveTaskToDisplay(Wm.hasRootTaskMove() ? found[0] : found[1], want);
                if (gate != null) {
                    String verified = DisplayMirror.noteStartResult("reclaim",
                            DisplayMirror.replyDisplay(gate), DisplayMirror.replyGen(gate));
                    if (!verified.startsWith("OK")) {
                        out.println(verified);
                        return;
                    }
                }
                out.println("OK " + found[0]);
                return;
            }

            case "KEYBACK": {
                // "KEYBACK <displayId>" — the Back KEY (the verb BACK is taken: it sends a
                // task behind the others). Aimed at a display rather than at, aimed at a display rather than at
                // whatever the phone thinks is focused.
                //
                // An app cannot do this: INJECT_EVENTS is a system permission and the
                // launcher does not have it. This process does, which is the only reason
                // the desktop's own Back button can exist at all.
                int d = i(a, 1);
                if (d < 0) {
                    out.println("ERR no display");
                    return;
                }
                String r = sh("input -d " + d + " keyevent 4 2>&1");
                out.println(r.contains("Exception") ? "ERR " + r.replace('\n', ' ') : "OK");
                return;
            }

            case "REQPUT": {
                // "REQPUT <id> <cmd> <arg…>". The id is the LAUNCHER'S, not ours, and
                // that is the whole point: the same request is also queued in
                // RequestProvider, so the PC sees each press on both channels and its
                // existing "skip anything at or below the watermark" rule is what stops
                // it running twice. Two id spaces here would mean every taskbar press
                // executing twice — once per channel.
                //
                // The arg is the rest of the line, spaces and all (a package name never
                // has one, a config value can), so it is re-joined rather than read as a
                // single token. Same reason as ARM.
                if (a.length < 3) {
                    out.println("ERR no command");
                    return;
                }
                StringBuilder arg = new StringBuilder();
                for (int i = 3; i < a.length; i++) {
                    if (arg.length() > 0) arg.append(' ');
                    arg.append(a[i]);
                }
                try {
                    Long.parseLong(a[1]);
                } catch (Exception e) {
                    out.println("ERR bad id");
                    return;
                }
                synchronized (REQUESTS) {
                    REQUESTS.add(new String[]{a[1], a[2], arg.toString()});
                    while (REQUESTS.size() > REQUESTS_MAX) REQUESTS.poll();
                }
                out.println("OK");
                return;
            }

            case "REQGET": {
                // Read WITHOUT clearing, exactly as the v2 ContentProvider does: the PC
                // acks only once a request has actually been executed, so a PC that dies
                // between reading and acting delays the press by one poll instead of
                // eating it.
                synchronized (REQUESTS) {
                    for (String[] r : REQUESTS) {
                        out.println("REQ " + r[0] + " " + r[1] + " " + r[2]);
                    }
                }
                out.println("END");
                return;
            }

            case "REQACK": {
                long upto;
                try {
                    upto = Long.parseLong(a[1]);
                } catch (Exception e) {
                    out.println("ERR bad id");
                    return;
                }
                synchronized (REQUESTS) {
                    for (java.util.Iterator<String[]> it = REQUESTS.iterator(); it.hasNext(); ) {
                        if (Long.parseLong(it.next()[0]) <= upto) it.remove();
                    }
                }
                out.println("OK");
                return;
            }

            case "ARM": {
                // "ARM <ttlSeconds> <settings chain…>". The rest of the line is a shell
                // command, spaces and all, so it is re-joined rather than read as one arg.
                //
                // This doubles as the heartbeat: the PC re-sends it every few seconds, and
                // it is the ONLY thing that refreshes the timer. The launcher talks to this
                // socket too, and treating its traffic as proof of life would keep the
                // switch armed forever after the cable was pulled.
                ttlMs = Long.parseLong(a[1]) * 1000L;
                StringBuilder sb = new StringBuilder();
                for (int ix = 2; ix < a.length; ix++) {
                    if (sb.length() > 0) sb.append(' ');
                    sb.append(a[ix]);
                }
                undoGlobals = sb.toString();
                lastArmMs = System.currentTimeMillis();
                out.println("OK");
                return;
            }

            case "ARMED": {
                // The launcher's copy of the switch. adbd takes this process down
                // with it whenever it restarts — on the S25 Ultra, three seconds
                // after every unplug — and the launcher, an app process, outlives
                // that and does the settings half of the undo itself (see
                // CaptionService's unplug watch). Reading it is not proof of life.
                String g = undoGlobals;
                out.println(g == null ? "NONE" : "OK " + (ttlMs / 1000L) + " " + g);
                return;
            }

            case "LIST": {
                List<Wm.TaskRec> tasks = Wm.tasksOnDisplay(i(a, 1));
                for (int ix = 0; ix < tasks.size(); ix++) out.println(tasks.get(ix).line(ix));
                out.println("END");
                return;
            }

            case "STRIP": {
                Wm.TaskRec t = Wm.taskById(i(a, 1), i(a, 2));
                int px = i(a, 3);
                Rect caption = new Rect(t.bounds.left, t.bounds.top, t.bounds.right,
                        t.bounds.top + px);
                Rect app = new Rect(t.bounds);
                app.top += px;
                Object wct = Wm.newTransaction();
                Wm.setAppBounds(wct, t.token, app);
                // Publishing a captionBar inset source is what makes One UI's
                // DesktopModeWindowDecoration draw ITS caption into the strip — inside the
                // task's Decor container at z=30000, which is above the app window and
                // therefore above ours. Reserving the space via app bounds alone gets the
                // layout we want without waking the platform's decoration.
                // Pass "inset" as a 5th arg to opt back in for comparison.
                if (a.length > 4 && "inset".equals(a[4])) {
                    Wm.addCaptionInset(wct, t.token, caption);
                }
                Wm.applyTransaction(wct);
                out.println("OK " + caption.left + " " + caption.top + " "
                        + caption.right + " " + caption.bottom);
                return;
            }

            case "UNSTRIP": {
                Wm.TaskRec t = Wm.taskById(i(a, 1), i(a, 2));
                Object wct = Wm.newTransaction();
                // The app-bounds override outlives the inset source, so clear it
                // explicitly — owner-binder death alone does not restore it.
                Wm.setAppBounds(wct, t.token, new Rect(t.bounds));
                Wm.removeCaptionInset(wct, t.token);
                Wm.applyTransaction(wct);
                out.println("OK");
                return;
            }

            case "MOVE": {
                Wm.TaskRec t = Wm.taskById(i(a, 1), i(a, 2));
                Rect want = new Rect(t.bounds);
                want.offsetTo(i(a, 3), i(a, 4));
                Object wct = Wm.newTransaction();
                Wm.setBounds(wct, t.token, want);
                Wm.applyTransaction(wct);
                out.println("OK " + want.left + " " + want.top + " " + want.right + " " + want.bottom);
                return;
            }

            case "BOUNDS": {
                Wm.TaskRec t = Wm.taskById(i(a, 1), i(a, 2));
                Rect want = new Rect(i(a, 3), i(a, 4), i(a, 5), i(a, 6));
                if (want.isEmpty()) {
                    // A cleared/empty bounds makes matchParentBounds() true, which drives
                    // every task below to VISIBLE_BEHIND_TRANSLUCENT or INVISIBLE — i.e.
                    // pauses or stops every other app on the display. Never allow it.
                    out.println("ERR empty bounds rejected");
                    return;
                }
                Object wct = Wm.newTransaction();
                Wm.setBounds(wct, t.token, want);
                Wm.applyTransaction(wct);
                out.println("OK");
                return;
            }

            case "SIZE": {
                // One frame of a resize by a window's edge (the launcher's ResizeEdges):
                // bounds AND caption strip in one applyTransaction, so the app relayouts
                // once per frame rather than twice, and with no transition, so it can be
                // sent every frame — what AOSP's FluidResizeTaskPositioner does. The drag
                // ends with RESIZE, whose transition re-crops the window on a shell that
                // did not follow.
                Wm.TaskRec t = Wm.taskById(i(a, 1), i(a, 2));
                Rect want = new Rect(i(a, 3), i(a, 4), i(a, 5), i(a, 6));
                if (want.isEmpty()) {
                    out.println("ERR empty bounds rejected");   // see BOUNDS
                    return;
                }
                int px = a.length > 7 ? i(a, 7) : 0;
                Rect app = new Rect(want);
                if (px > 0) app.top += px;
                Object wct = Wm.newTransaction();
                Wm.setBounds(wct, t.token, want);
                Wm.setAppBounds(wct, t.token, app);
                Wm.applyTransaction(wct);
                out.println("OK");
                return;
            }

            case "SHAPE": {
                // "SHAPE <display> <name>" — the pointer's shape over <display>, a CSS
                // cursor name: the launcher says so as it moves over a window's resize
                // edge and off it again. Held until the connection that set it closes
                // (Shapes). Open to the launcher's uid, guest included: the worst a guest
                // can do with it is change the computer's cursor.
                if (a.length < 3) {
                    out.println("ERR no shape");
                    return;
                }
                try {
                    out.println("OK " + Shapes.set(i(a, 1), a[2], conn));
                } catch (IllegalArgumentException e) {
                    out.println("ERR " + e.getMessage());
                }
                return;
            }

            case "SHAPEWAIT": {
                // "SHAPEWAIT <display> <seq> <ms>" — the PC's half: the shape once it is no
                // longer number <seq>, or what it still is after <ms> (at most
                // Shapes.WAIT_MAX_MS). One thread per connection, so a wait here holds
                // only its own.
                long seen;
                try {
                    seen = Long.parseLong(a[2]);
                } catch (Exception e) {
                    out.println("ERR bad seq");
                    return;
                }
                long ms = a.length > 3 ? i(a, 3) : 0L;
                try {
                    String[] now = Shapes.await(i(a, 1), seen, ms);
                    out.println("OK " + now[0] + " " + now[1]);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    out.println("ERR interrupted");
                }
                return;
            }

            case "RESIZE": {
                // One-shot geometry: maximise / restore / snap. Two things make the plain
                // BOUNDS path flicker for these, and this case fixes both:
                //
                //  1. It sets the task bounds AND re-insets the caption strip (app bounds) in
                //     ONE transaction, so the app never relayouts twice — BOUNDS then a
                //     separate STRIP a reconcile pass later is what leaves the content jumping
                //     under a momentarily-stale strip.
                //  2. It moves the pixels through a transition, so the platform animates the
                //     resize, instead of applyTransaction's unanimated jump. (applyTransaction
                //     stays the right tool for per-frame drag, where a transition cannot be
                //     issued every frame — see MOVE.)
                Wm.TaskRec t = Wm.taskById(i(a, 1), i(a, 2));
                Rect want = new Rect(i(a, 3), i(a, 4), i(a, 5), i(a, 6));
                if (want.isEmpty()) {
                    out.println("ERR empty bounds rejected");
                    return;
                }
                int px = a.length > 7 ? i(a, 7) : 0;
                Rect app = new Rect(want);
                if (px > 0) app.top += px;
                Object wct = Wm.newTransaction();
                Wm.setBounds(wct, t.token, want);
                Wm.setAppBounds(wct, t.token, app);
                Wm.transition(wct);
                out.println("OK");
                return;
            }

            case "FRONT": {
                int d = i(a, 1);
                Wm.TaskRec t = Wm.taskById(d, i(a, 2));
                Object wct = Wm.newTransaction();
                Wm.reorder(wct, t.token, true);
                Wm.transition(wct);   // a raise should animate
                // Without a transition the raise may not have happened (Wm.transition).
                boolean raised = Wm.hasStartNewTransition() || Wm.depth(d, t.taskId) == 0;
                out.println(raised ? "OK" : "ERR not raised");
                return;
            }

            case "BACK": {
                // Just a restack. NOT a minimise: the fullscreen launcher occludes whatever
                // lands at the bottom, so the window manager stops the task and it looks
                // closed. Use HIDE for minimise.
                int d = i(a, 1);
                Wm.TaskRec t = Wm.taskById(d, i(a, 2));
                int before = Wm.depth(d, t.taskId);
                Object wct = Wm.newTransaction();
                Wm.reorder(wct, t.token, false);
                Wm.transition(wct);
                // As FRONT: a restack that did not happen is said so.
                boolean lowered = Wm.hasStartNewTransition()
                        || Wm.depth(d, t.taskId) > before
                        || before == Wm.tasksOnDisplay(d).size() - 1;
                out.println(lowered ? "OK" : "ERR not lowered");
                return;
            }

            case "HIDE": {
                Wm.TaskRec t = Wm.taskById(i(a, 1), i(a, 2));
                Object wct = Wm.newTransaction();
                Wm.setHidden(wct, t.token, true);
                Wm.transition(wct);   // minimising should animate
                out.println("OK");
                return;
            }

            case "SHOW": {
                Wm.TaskRec t = Wm.taskById(i(a, 1), i(a, 2));
                Object wct = Wm.newTransaction();
                Wm.setHidden(wct, t.token, false);
                Wm.reorder(wct, t.token, true);    // restore to the front, like a real WM
                Wm.transition(wct);
                out.println("OK");
                return;
            }

            case "FOCUSABLE": {
                Wm.TaskRec t = Wm.taskById(i(a, 1), i(a, 2));
                Object wct = Wm.newTransaction();
                Wm.setFocusable(wct, t.token, i(a, 3) != 0);
                Wm.applyTransaction(wct);
                out.println("OK");
                return;
            }

            case "ALWAYSONTOP": {
                Wm.TaskRec t = Wm.taskById(i(a, 1), i(a, 2));
                Object wct = Wm.newTransaction();
                Wm.setAlwaysOnTop(wct, t.token, i(a, 3) != 0);
                Wm.applyTransaction(wct);
                out.println("OK");
                return;
            }

            case "TOGGLEMAX": {
                WindowChrome.toggleMaximizeTask(i(a, 1));
                out.println("OK");
                return;
            }

            case "PIN": {
                // v20.7 (TNT): PIN <task> [1|0] — pin a window above the other app windows.
                if (a.length < 2) { out.println("ERR usage: PIN <task> [1|0]"); return; }
                boolean on = a.length < 3 || !"0".equals(a[2]);
                WindowChrome.setPinnedTask(i(a, 1), on);
                out.println("OK");
                return;
            }

            case "PINS": {
                out.println(WindowChrome.pinnedList());
                return;
            }

            case "CLOSEOTHERS": {
                // v20.7 (TNT): CLOSEOTHERS [keepTask] — close every other freeform app window.
                int ext = DisplayMirror.externalId();
                int keep = a.length > 1 ? i(a, 1) : -1;
                if (ext < 0) { out.println("ERR no external display"); return; }
                out.println(WindowChrome.closeOtherTasks(ext, keep));
                return;
            }

            case "WINDOWMODE": {
                // v20.6: WINDOWMODE <task> <0 reset|1 phone|2 scaled|3 landscape|4 full|5 wide>
                // v20.19: mode 6 = 竖屏全屏（全屏观看）: the task becomes a real fullscreen
                // root task on the external display; WMS letterboxes the portrait app to a
                // phone-proportioned window and Douyin draws its 「全屏观看」 entry (a freeform
                // window hides it). Exit pill / ESC restore the freeform window.
                if (a.length < 3) { out.println("ERR usage: WINDOWMODE <task> <mode>"); return; }
                WindowChrome.setWindowModeTask(i(a, 1), i(a, 2));
                out.println("OK");
                return;
            }

            case "EXITFULL": {
                // v20.5.5: external keyboard ESC routed here by CaptionService's key filter.
                WindowChrome.exitFullscreenActive();
                out.println("OK");
                return;
            }

            case "ESCKEY": {
                // v20.5.5: "ESCKEY 1" from the root oad-kbd helper (ESC down). The ROM's
                // multi-display InputDispatcher skips the default-display key filter
                // chain, so the helper is the reliable path for a physical keyboard.
                if (a.length > 1 && "1".equals(a[1])) {
                    WindowChrome.exitFullscreenActive();
                }
                out.println("OK");
                return;
            }

            case "CLOSE":
                closeAppTask(i(a, 1));
                out.println("OK");
                return;

            case "WINMODE":
                // "WINMODE <task> <mode>" — the old way to make a window of a full-screen
                // task (5 = freeform), for Android 10 and 11 (Wm.setTaskWindowingMode).
                out.println(Wm.setTaskWindowingMode(i(a, 1), i(a, 2)) ? "OK" : "ERR not changed");
                return;

            case "TOFRONT":
                // "TOFRONT <task>" — in front the way Recents brings it (Wm.moveTaskToFront): on
                // Android 10 and 11, where a clicked window could stay drawn under the one
                // before, and for the window the taskbar's menu maximises or restores.
                out.println(Wm.moveTaskToFront(i(a, 1)) ? "OK" : "ERR not moved");
                return;

            // The phone's own panel, which is not the desktop's display: the desktop
            // has a power state of its own and keeps running while this is dark. No
            // argument reads back what we last set, since nothing else reports it — the
            // framework still believes a panel we blanked this way is lit.
            case "SCREEN": {
                if (a.length < 2) {
                    out.println("OK " + (Screen.isOff() ? "0" : "1"));
                    return;
                }
                boolean on = !"0".equals(a[1]);
                Screen.power(on);
                Screen.manualOff(!on);
                // v20.25: lighting the phone panel means using the phone again — put its
                // normal logical size/density back if mirror adaptation changed them.
                if (on) PhoneDisplay.restoreAll();
                out.println("OK");
                return;
            }

            // The desktop's refresh rate. SurfaceFlinger paces the desktop off the phone's
            // own panel, so this holds that panel: "HZ <rate>" at its mode nearest the rate
            // (at or below it, within the phone's own ceiling), "HZ 0" back to the phone's
            // choice. Answers "OK <held>", the rate actually held, 0 for none — which a
            // ceiling below every rate also gives; "ERR" when the phone's policy could not
            // be put back. A bare "HZ" adds the panel's rates at its size, fastest first.
            // See Refresh.
            case "HZ": {
                if (a.length < 2) {
                    out.println("OK " + Refresh.status());
                    return;
                }
                int hz;
                try {
                    hz = Integer.parseInt(a[1]);
                } catch (NumberFormatException e) {
                    out.println("ERR bad rate");
                    return;
                }
                out.println("OK " + Refresh.hold(hz));
                return;
            }

            // The desktop's frames per second, for the launcher's gauge. "FPS <display>
            // <fps>" is the desktop's scrcpy server reporting, once a second
            // (desktop-fps.patch); "FPS <display>" reads it back: "OK <fps>", or "OK -1"
            // when nothing has reported for that display lately — no computer, nothing
            // streamed. Only a shell-uid caller reports: the launcher's uid is the
            // Linux guest's too, and the gauge should show what was streamed.
            case "FPS": {
                int display = i(a, 1);
                if (a.length >= 3) {
                    if (caller != Caller.PC) {
                        out.println("ERR not allowed: FPS");
                        return;
                    }
                    long fps = Long.parseLong(a[2]);
                    synchronized (FPS) {
                        FPS.put(display, new long[]{fps, System.currentTimeMillis()});
                    }
                    out.println("OK");
                    return;
                }
                long[] seen;
                synchronized (FPS) {
                    seen = FPS.get(display);
                }
                boolean fresh = seen != null && System.currentTimeMillis() - seen[1] <= FPS_FRESH_MS;
                out.println("OK " + (fresh ? seen[0] : -1));
                return;
            }

            // Raw processor jiffies for the taskbar's performance gauge, as
            // "OK <busy> <total>". It lives here for one reason: /proc/stat is
            // labelled proc_stat, which untrusted_app has not been allowed to
            // read since Android 9, while this daemon runs as shell (uid 2000)
            // and can. The arithmetic stays on the app side — a percentage is a
            // difference between two readings, and the daemon is stateless.
            case "CPUSTAT": {
                long[] cpu = readCpuJiffies();
                if (cpu == null) {
                    out.println("ERR no-proc-stat");
                    return;
                }
                out.println("OK " + cpu[0] + " " + cpu[1]);
                return;
            }

            // "PROCS <pkg…>" -> TOTAL <busy> <total> / PROC <pkg> <rssKb> <jiffies> … / END
            //
            // Per-app cost, for the Task Manager's list. Only this side can
            // answer it: an app has not been able to enumerate other processes
            // since Android 8, while this daemon is shell (uid 2000), a member
            // of the readproc group, and can read /proc/<pid> for anyone.
            //
            // Bounded by the caller's package list rather than dumping all
            // ~1000 processes: the reply stays small and the scan does one
            // cheap cmdline read per pid.
            //
            // MEASURED on SM-S938B as shell: cmdline, statm and stat all read
            // fine; smaps_rollup does NOT (permission denied), so this reports
            // RESIDENT memory and cannot report PSS. RSS counts shared pages —
            // the zygote's, mostly — in full for every process, so these
            // figures over-count and must never be presented as a share of
            // system memory.
            case "PROCS": {
                long[] cpu = readCpuJiffies();
                out.println("TOTAL " + (cpu == null ? "0 0" : cpu[0] + " " + cpu[1]));
                java.util.Set<String> wanted = new java.util.HashSet<>();
                for (int ix = 1; ix < a.length; ix++) wanted.add(a[ix]);
                if (wanted.isEmpty()) {
                    out.println("END");
                    return;
                }
                java.util.Map<String, long[]> totals = new java.util.HashMap<>();
                String[] pids = new java.io.File("/proc").list();
                if (pids != null) {
                    for (String pid : pids) {
                        if (pid.isEmpty() || pid.charAt(0) < '0' || pid.charAt(0) > '9') continue;
                        String pkg = processName(pid);
                        // An app's extra processes are named "pkg:something";
                        // they are the same app and their cost belongs to it.
                        if (pkg == null) continue;
                        int colon = pkg.indexOf(':');
                        if (colon > 0) pkg = pkg.substring(0, colon);
                        if (!wanted.contains(pkg)) continue;
                        long[] acc = totals.get(pkg);
                        if (acc == null) totals.put(pkg, acc = new long[2]);
                        acc[0] += rssKb(pid);
                        acc[1] += procJiffies(pid);
                    }
                }
                for (java.util.Map.Entry<String, long[]> e : totals.entrySet()) {
                    out.println("PROC " + e.getKey() + " " + e.getValue()[0]
                            + " " + e.getValue()[1]);
                }
                out.println("END");
                return;
            }

            // "BOOST" — v20.9 系统加速 (the performance gauge's menu): let ActivityManager
            // end every background process — the same `am kill-all` a phone manager's
            // one-tap boost does. Answered at once: `am` boots an app_process VM
            // (~1 s, past the launcher's 1.5 s read timeout), so the work runs on its
            // own thread and the launcher reads memory again afterwards.
            case "BOOST": {
                if (boostBusy.compareAndSet(false, true)) {
                    new Thread(() -> {
                        try {
                            String r = sh("/system/bin/am kill-all");
                            log("boost: am kill-all -> " + (r.isEmpty() ? "(done)" : r));
                        } catch (Throwable t) {
                            log("boost: " + t);
                        } finally {
                            boostBusy.set(false);
                        }
                    }, "wmd-boost").start();
                }
                out.println("OK");
                return;
            }

            // "AUDIOROUTE SET <type> <address|->" / "AUDIOROUTE CLEAR" — pin the
            // phone's MEDIA to one of its own outputs, or hand the choice back.
            // The one verb here that is not about windows: it lives on this
            // socket because selecting a route is MODIFY_AUDIO_ROUTING, held by
            // this uid and by no app. See Audio for the mechanism; any failure
            // (an OEM that moved the API, a refused permission) comes back as
            // ERR and the launcher opens the platform's own picker instead.
            case "AUDIOROUTE": {
                if (a.length < 2) {
                    out.println("ERR audioroute needs SET or CLEAR");
                    return;
                }
                switch (a[1].toUpperCase()) {
                    case "SET":
                        Audio.route(i(a, 2), a.length > 3 && !"-".equals(a[3]) ? a[3] : "");
                        out.println("OK");
                        return;
                    case "CLEAR":
                        Audio.clear();
                        out.println("OK");
                        return;
                    default:
                        out.println("ERR unknown audioroute " + a[1]);
                        return;
                }
            }

            // ── Z50U external TV / mirror controls ──────────────────────────
            case "DISPLAYSTATE": {
                out.println(DisplayMirror.displayStateLine());
                return;
            }

            case "DISPLAYEVENTS": {
                long after = 0;
                if (a.length > 1) {
                    try {
                        after = Long.parseLong(a[1]);
                    } catch (Throwable ignored) {
                    }
                }
                out.println(DisplayMirror.displayEvents(after));
                return;
            }

            case "KEEPALIVE": {
                out.println(AppKeepAlive.describe());
                return;
            }

            case "CASTSTATE": {
                out.println(DisplayMirror.stateLine() + castInputState() + PhoneMirrorWindow.castState());
                return;
            }

            case "MIRRORWIN": {
                // v20.30: MIRRORWIN 0|1 — toggle the floating phone-screen mirror window
                // on the external desktop (PhoneMirrorWindow; visible state in CASTSTATE).
                if (a.length < 2 || (!"0".equals(a[1]) && !"1".equals(a[1]))) {
                    out.println("ERR usage: MIRRORWIN 0|1");
                    return;
                }
                out.println(PhoneMirrorWindow.setEnabled("1".equals(a[1])));
                return;
            }

            case "TEMPFOCUS": {
                // v20.30: input-method focus follow. TEMPFOCUS <display> temporarily hands the
                // keyboard/mouse focus to the display the user tapped an input field on;
                // TEMPFOCUS off hands it back to whatever the 键鼠焦点 setting was before.
                if (a.length < 2) {
                    out.println("ERR usage: TEMPFOCUS <display|off>");
                    return;
                }
                if ("off".equalsIgnoreCase(a[1]) || "-1".equals(a[1])) {
                    tempFocusEnd("ime");
                    out.println("OK off focus=" + AppTasks.focusedDisplay());
                    return;
                }
                int d = i(a, 1);
                int ext = DisplayMirror.externalId();
                if (d != 0 && d != ext) {
                    out.println("ERR no such display " + d);
                    return;
                }
                int px = a.length > 3 ? i(a, 2) : -1;
                int py = a.length > 3 ? i(a, 3) : -1;
                int before = AppTasks.focusedDisplay();
                tempFocusBegin("ime", d);
                if (AppTasks.focusedDisplay() == d && px >= 0 && py >= 0) {
                    // The field's showSoftInput ran while the OTHER display owned focus; after
                    // the focus handoff taps the field once on THIS display so the keyboard
                    // actually comes up (tap goes through display input, not accessibility).
                    sleep(120);
                    if (!imeShown(d)) {
                        tapFinger(d, px, py);
                    }
                }
                out.println("OK " + d + " focus=" + AppTasks.focusedDisplay());
                return;
            }

            case "IMEVIS": {
                // v20.30: IMEVIS [display] — is the on-screen keyboard currently shown on
                // that display (hidden IMM API; window height > 0 when shown).
                int d = a.length > 1 ? i(a, 1) : 0;
                out.println("OK " + (imeShown(d) ? 1 : 0));
                return;
            }

            case "FOCUSANY": {
                // FOCUSANY 0|ext — phone-side cast menu: deliberately hand keyboard/pointer
                // focus to the phone screen or back to the external display.
                if (a.length < 2) {
                    out.println("ERR usage: FOCUSANY <display>");
                    return;
                }
                int d = i(a, 1);
                synchronized (FOCUS_LOCK) {
                    int ext = DisplayMirror.externalId();
                    if (d != 0 && d != ext) {
                        out.println("ERR no such display " + d);
                        return;
                    }
                    if (d == 0) {
                        // Before Android 14 setFocusedTask only raises a task inside its own
                        // display; a cancelled touch on the phone's screen is what makes
                        // display 0 the top focused display and moves the keyboard/pointer
                        // there (AppInput.pressTakenBack). The press is cancelled, so it
                        // cannot click whatever is under the centre of the screen.
                        int task = -1;
                        int nowFocus = AppTasks.focusedDisplay();
                        try {
                            AppInput in0 = padInput(0);
                            for (int attempt = 0; attempt < 2 && nowFocus != 0; attempt++) {
                                PhoneScreen ps = PhoneScreen.now();
                                boolean sent = in0.pressTakenBack(ps.width / 2, ps.height / 2);
                                if (!sent) {
                                    // A held or stale virtual-mouse button makes pressTakenBack
                                    // refuse; let go of it and try the handoff once more.
                                    in0.releaseAll();
                                    sleep(20);
                                    sent = in0.pressTakenBack(ps.width / 2, ps.height / 2);
                                }
                                log("focusany: phone press=" + sent + " attempt=" + attempt);
                                if (sent) sleep(140);
                                task = focusTopTask(0);
                                nowFocus = AppTasks.focusedDisplay();
                                if (nowFocus == 0) break;
                                sleep(80);
                            }
                        } catch (Throwable t) {
                            log("focusany phone press: " + t);
                        }
                        if (task < 0) task = focusTopTask(0);
                        nowFocus = AppTasks.focusedDisplay();
                        if (nowFocus == 0) {
                            // v11: the ROM binds physical mice to the external display; take
                            // the hardware pointer over only once the phone really owns focus.
                            MouseRouter.start(ext);
                            out.println("OK " + task + " focus=" + nowFocus);
                        } else {
                            // Never leave the physical mouse grabbed for a display that did not
                            // take focus (that was the intermittent "switch did nothing" case).
                            if (MouseRouter.active()) MouseRouter.stop();
                            out.println("ERR focus-not-phone focus=" + nowFocus + " task=" + task);
                        }
                        return;
                    }
                    // Give the physical mouse back to the ROM's native external pointer first.
                    MouseRouter.stop();
                    int task = -1;
                    int nowFocus = AppTasks.focusedDisplay();
                    try {
                        for (int attempt = 0; attempt < 2 && nowFocus != d; attempt++) {
                            if (AppTasks.focusedDisplay() == 0) {
                                try {
                                    AppTasks.Task top = AppTasks.topApp(ext, LAUNCHER);
                                    if (top != null) {
                                        Rect b = Wm.taskById(ext, top.id).bounds;
                                        // bounds are already on the external display;
                                        // padInput uses the same pixel space as its view.
                                        boolean sent;
                                        PhoneMirrorWindow.setTouchSuspended(true);
                                        try {
                                            sent = padInput(ext).pressTakenBack(b.centerX(), b.centerY());
                                        } finally {
                                            PhoneMirrorWindow.setTouchSuspended(false);
                                        }
                                        log("focusany: ext press=" + sent + " task=" + top.id
                                                + " attempt=" + attempt);
                                        if (sent) sleep(140);
                                    }
                                } catch (Throwable t) {
                                    log("focusany ext press: " + t);
                                }
                            }
                            task = giveKeyboard(d);
                            nowFocus = AppTasks.focusedDisplay();
                            if (nowFocus == d) break;
                            sleep(80);
                        }
                    } catch (Throwable t) {
                        log("focusany ext: " + t);
                    }
                    nowFocus = AppTasks.focusedDisplay();
                    if (nowFocus == d) {
                        out.println("OK " + task + " focus=" + nowFocus);
                    } else {
                        // Focus stayed on the phone: restore capture so its cursor keeps working.
                        if (nowFocus == 0) MouseRouter.start(ext);
                        out.println("ERR focus-not-ext focus=" + nowFocus + " task=" + task);
                    }
                    return;
                }
            }

            case "PULLAPP": {
                // Move the top app on the external display back to the phone screen.
                int ext = DisplayMirror.externalId();
                if (ext < 0) {
                    out.println("ERR no external display");
                    return;
                }
                AppTasks.Task app = AppTasks.topApp(ext, LAUNCHER);
                if (app == null) {
                    out.println("ERR no app on external display");
                    return;
                }
                pullTaskToPhone(app.id, app.pkg);
                out.println("OK " + app.pkg + " " + app.id);
                return;
            }

            case "PULLPKG": {
                // v20.27: move one named app (not just whatever is on top) from the
                // external display back to the phone screen, leaving it fullscreen there.
                if (a.length < 2 || !PACKAGE.matcher(a[1]).matches()) {
                    out.println("ERR bad package");
                    return;
                }
                int ext = DisplayMirror.externalId();
                if (ext < 0) {
                    out.println("ERR no external display");
                    return;
                }
                String pkg = a[1];
                Wm.TaskRec pick = null;
                try {
                    for (Wm.TaskRec t : Wm.tasksOnDisplay(ext)) {
                        if (!t.visible || t.pkg == null || !t.pkg.equals(pkg)) continue;
                        if (LAUNCHER.equals(t.pkg)) continue;
                        pick = t;
                        break;
                    }
                } catch (Throwable t) {
                    log("pullpkg: list failed: " + t);
                }
                if (pick == null) {
                    out.println("ERR no app on external display");
                    return;
                }
                pullTaskToPhone(pick.taskId, pkg);
                out.println("OK " + pkg + " " + pick.taskId);
                return;
            }

            case "FOCUSPHONE": {
                // v20.27: bring an app's task on the phone display to the front (the
                // taskbar's phone-side icons / "在手机屏幕显示" menu entry).
                if (a.length < 2 || !PACKAGE.matcher(a[1]).matches()) {
                    out.println("ERR bad package");
                    return;
                }
                String pkg = a[1];
                Wm.TaskRec pick = null;
                try {
                    for (Wm.TaskRec t : Wm.runningTasks()) {
                        if (t.displayId != 0) continue;
                        if (pkg.equals(t.pkg)) {
                            pick = t;
                            break;
                        }
                    }
                } catch (Throwable t) {
                    log("focusphone: list failed: " + t);
                }
                if (pick == null) {
                    // No task on the phone (e.g. a background/push-only process): start the
                    // app's launcher activity on the phone display instead.
                    try {
                        String line = "";
                        for (String l : WmDaemon.sh("cmd package resolve-activity --brief "
                                + pkg).split("\\r?\\n")) {
                            l = l.trim();
                            if (!l.isEmpty()) line = l;
                        }
                        int slash = line.indexOf('/');
                        if (slash > 0 && line.startsWith(pkg)) {
                            String r = WmDaemon.sh("am start --user 0 --display 0 -n "
                                    + line + " </dev/null");
                            if (!r.contains("Error") && !r.contains("Exception")) {
                                out.println("OK started " + pkg + " on display 0");
                                return;
                            }
                            out.println("ERR start: " + r.trim());
                            return;
                        }
                    } catch (Throwable t) {
                        log("focusphone launch: " + t);
                    }
                    out.println("ERR app not on phone");
                    return;
                }
                try {
                    AppTasks.focus(pick.taskId);
                    out.println("OK " + pick.taskId);
                } catch (Throwable t) {
                    out.println("ERR focus: " + t);
                }
                return;
            }

            case "PHONEAPPS": {
                // v20.27: apps running on the phone side, for the taskbar's phone-background
                // icons: first the tasks on display 0 (from getTasks, which carries the real
                // topActivity), then app processes from /proc so push-only / background
                // processes that currently hold no task still show up. Launcher filters to
                // user apps with a launcher icon.
                java.util.LinkedHashSet<String> seen = new java.util.LinkedHashSet<>();
                try {
                    for (Wm.TaskRec t : Wm.runningTasks()) {
                        if (t.displayId != 0) continue;
                        String p = t.pkg == null ? "" : t.pkg;
                        if (p.isEmpty() || "?".equals(p)) continue;
                        if (LAUNCHER.equals(p) || "com.android.systemui".equals(p)
                                || "com.zte.mifavor.launcher".equals(p)) continue;
                        if (!seen.add(p)) continue;
                        out.println("APP " + t.taskId + " " + p);
                    }
                } catch (Throwable t) {
                    log("phoneapps tasks: " + t);
                }
                try {
                    // wmd runs as uid 2000 without the readproc group, so /proc/<pid>/cmdline
                    // of other uids comes back empty here (PROCS only sees its own); the root
                    // `ps` through su sees every app process on the phone.
                    String ps = sh("su -c 'ps -A -o USER,NAME'");
                    java.util.regex.Pattern appUid =
                            java.util.regex.Pattern.compile("^u\\d+_a\\d+$");
                    for (String raw : ps.split("\\r?\\n")) {
                        String line = raw.trim();
                        if (line.isEmpty() || line.startsWith("USER") || line.startsWith("[")) {
                            continue;
                        }
                        String[] cols = line.split("\\s+");
                        if (cols.length < 2) continue;
                        // Only real app uids (u0_aNNN / u10_aNNN); native HAL services also have
                        // dotted names but run as root/system and are never launchable apps.
                        if (!appUid.matcher(cols[0]).matches()) continue;
                        String p = cols[cols.length - 1];
                        if (p.isEmpty() || p.indexOf('/') >= 0 || p.indexOf('.') < 0) continue;
                        int colon = p.indexOf(':');
                        if (colon > 0) p = p.substring(0, colon);
                        if (p.isEmpty() || p.indexOf('.') < 0) continue;
                        if (LAUNCHER.equals(p) || "com.android.systemui".equals(p)
                                || "com.zte.mifavor.launcher".equals(p)
                                || "android".equals(p)) continue;
                        if (!seen.add(p)) continue;
                        out.println("APP 0 " + p);
                        if (seen.size() >= 200) break;
                    }
                } catch (Throwable t) {
                    log("phoneapps procs: " + t);
                }
                out.println("END");
                return;
            }

            case "OADENSURE": {
                // v20.27: phone-side guard / QS tile asks for the OAD desktop on the
                // external display (TV mode). If it is already there this is a quick OK.
                String gate = DisplayMirror.waitReady(0, (int) DisplayMirror.READY_WAIT_MS,
                        "oadensure");
                if (!gate.startsWith("OK ")) {
                    out.println(gate);
                    return;
                }
                String reply;
                try {
                    reply = DisplayMirror.ensureDesktop();
                } catch (Throwable t) {
                    reply = "ERR " + t;
                }
                out.println(reply);
                return;
            }

            case "WIFI": {
                // v20.27: taskbar 网络 picker backend (root `cmd wifi` through su).
                if (a.length < 2) {
                    out.println("ERR usage: WIFI STATUS|ON|OFF|SCAN|LIST|CONNECT|FORGET");
                    return;
                }
                switch (a[1].toUpperCase()) {
                    case "STATUS":
                        out.println(Wifi.statusLine());
                        return;
                    case "ON":
                        out.println(Wifi.setEnabled(true));
                        return;
                    case "OFF":
                        out.println(Wifi.setEnabled(false));
                        return;
                    case "SCAN":
                        out.println(Wifi.startScan());
                        return;
                    case "LIST": {
                        for (String line : Wifi.listLines()) out.println(line);
                        return;
                    }
                    case "CONNECT": {
                        if (a.length < 5) {
                            out.println("ERR usage: WIFI CONNECT <b64ssid> <sec> <b64pass|->");
                            return;
                        }
                        out.println(Wifi.connect(a[2], a[3], a[4]));
                        return;
                    }
                    case "FORGET": {
                        if (a.length < 3) {
                            out.println("ERR usage: WIFI FORGET <b64ssid>");
                            return;
                        }
                        out.println(Wifi.forget(a[2]));
                        return;
                    }
                    default:
                        out.println("ERR unknown wifi " + a[1]);
                        return;
                }
            }

            case "BARS": {
                // BARS <captionDp> — title-bar height in dp from the launcher Settings.
                if (a.length < 2) {
                    out.println("ERR usage: BARS <dp>");
                    return;
                }
                WindowChrome.setCaptionDp(i(a, 1));
                out.println("OK " + i(a, 1));
                return;
            }

            case "BARBOTTOM": {
                // v20.6: BARBOTTOM 1|0 — bottom touch title bar instead of top keyboard/mouse bar.
                WindowChrome.setBarBottom(a.length > 1 && !"0".equals(a[1]));
                out.println("OK");
                return;
            }

            case "TASKBAR": {
                // TASKBAR bottom|top|left|right|none [dock] — desktop taskbar dock edge (v10).
                // v20.24: while collapsed ("none") an optional dock edge remembers where
                // the tucked-away bar sat so the reveal handle follows its corner/edge.
                if (a.length < 2) {
                    out.println("ERR usage: TASKBAR bottom|top|left|right|none [dock]");
                    return;
                }
                WindowChrome.setTaskbarEdge(a[1], a.length > 2 ? a[2] : null);
                out.println("OK " + a[1]);
                return;
            }

            case "CASTMODE": {
                // CASTMODE TV | MIRROR
                if (a.length < 2) {
                    out.println("ERR usage: CASTMODE TV|MIRROR");
                    return;
                }
                String gate = DisplayMirror.waitReady(0, (int) DisplayMirror.READY_WAIT_MS, "castmode");
                if (!gate.startsWith("OK ")) {
                    out.println(gate);
                    return;
                }
                String reply;
                try {
                    reply = DisplayMirror.setMode(a[1]);
                } catch (Throwable t) {
                    reply = "ERR " + t;
                }
                out.println(reply);
                return;
            }

            case "CASTAPP": {
                // CASTAPP <pkg> — TV mode, desktop up on the external display,
                // maximised cast done by the launcher when it gets the OK.
                if (a.length < 2 || !PACKAGE.matcher(a[1]).matches()) {
                    out.println("ERR bad package");
                    return;
                }
                String gate = DisplayMirror.waitReady(0, (int) DisplayMirror.READY_WAIT_MS, "cast");
                if (!gate.startsWith("OK ")) {
                    out.println(gate);
                    return;
                }
                String reply;
                try {
                    reply = DisplayMirror.castApp(a[1]);
                } catch (Throwable t) {
                    reply = "ERR " + t;
                }
                if (reply.startsWith("OK ")) {
                    String verified = DisplayMirror.noteStartResult("cast",
                            DisplayMirror.replyDisplay(gate), DisplayMirror.replyGen(gate));
                    if (!verified.startsWith("OK")) reply = verified;
                }
                out.println(reply);
                return;
            }

            case "TVSIZE": {
                // TVSIZE <w> <h> | TVSIZE 0 0 (reset to panel's own size)
                if (a.length < 3) {
                    out.println("ERR usage: TVSIZE <w> <h>");
                    return;
                }
                String gate = DisplayMirror.waitReady(0, (int) DisplayMirror.READY_WAIT_MS, "tvsize");
                if (!gate.startsWith("OK ")) {
                    out.println(gate);
                    return;
                }
                String reply;
                try {
                    reply = DisplayMirror.size(i(a, 1), i(a, 2));
                } catch (Throwable t) {
                    reply = "ERR " + t;
                }
                out.println(reply);
                return;
            }

            case "TVDPI": {
                // TVDPI <dpi> | TVDPI 0 (reset)
                if (a.length < 2) {
                    out.println("ERR usage: TVDPI <dpi>");
                    return;
                }
                String gate = DisplayMirror.waitReady(0, (int) DisplayMirror.READY_WAIT_MS, "tvdpi");
                if (!gate.startsWith("OK ")) {
                    out.println(gate);
                    return;
                }
                String reply;
                try {
                    reply = DisplayMirror.dpi(i(a, 1));
                } catch (Throwable t) {
                    reply = "ERR " + t;
                }
                out.println(reply);
                return;
            }

            case "TVFIT": {
                // TVFIT 0|1 — over-scan zoom used by the video "去黑边" toggle.
                if (a.length < 2) {
                    out.println("ERR usage: TVFIT 0|1");
                    return;
                }
                String gate = DisplayMirror.waitReady(0, (int) DisplayMirror.READY_WAIT_MS, "tvfit");
                if (!gate.startsWith("OK ")) {
                    out.println(gate);
                    return;
                }
                String reply;
                try {
                    reply = DisplayMirror.setFit("1".equals(a[1]) || "on".equalsIgnoreCase(a[1]));
                } catch (Throwable t) {
                    reply = "ERR " + t;
                }
                out.println(reply);
                return;
            }

            case "TVROT": {
                // v20.14: TVROT <0|90|180|270|free> — whole external display rotation
                // (wm user-rotation -d <ext> lock N). Display-level, not per window.
                if (a.length < 2) { out.println("ERR usage: TVROT <0|90|180|270|free>"); return; }
                int trotExt = DisplayMirror.externalId();
                if (trotExt < 0) { out.println("ERR no external display"); return; }
                String tv = a[1].toLowerCase();
                DisplayMirror.noteManualTvRot();   // v20.25: a manual angle stops auto-follow
                if ("free".equals(tv)) {
                    DisplayMirror.saveTvRot(-1);
                    WmDaemon.sh("wm user-rotation -d " + trotExt + " free");
                    out.println("OK free");
                } else {
                    int deg;
                    try { deg = Integer.parseInt(tv); } catch (Throwable t) { out.println("ERR bad degree"); return; }
                    int rot = ((deg / 90) % 4 + 4) % 4;
                    // v20.23: persist BEFORE the command — the rotation itself fires
                    // display_changed/display_ready, whose re-apply reads this value.
                    DisplayMirror.saveTvRot(rot);
                    WmDaemon.sh("wm user-rotation -d " + trotExt + " lock " + rot);
                    out.println("OK " + (rot * 90));
                }
                return;
            }

            case "ROTAUTO": {
                if (a.length < 2) { out.println("ERR usage: ROTAUTO 0|1"); return; }
                DisplayMirror.setTvRotAuto(!"0".equals(a[1]));
                out.println("OK auto=" + (DisplayMirror.isTvRotAuto() ? 1 : 0)
                        + " lock=" + (DisplayMirror.isTvRotLock() ? 1 : 0));
                return;
            }

            case "ROTLOCK": {
                if (a.length < 2) { out.println("ERR usage: ROTLOCK 0|1"); return; }
                DisplayMirror.setTvRotLock(!"0".equals(a[1]));
                out.println("OK auto=" + (DisplayMirror.isTvRotAuto() ? 1 : 0)
                        + " lock=" + (DisplayMirror.isTvRotLock() ? 1 : 0));
                return;
            }

            case "PHONESIZE": {
                // v20.25: PHONESIZE <w> <h> (<=0 restores the original phone display size)
                if (a.length < 3) { out.println("ERR usage: PHONESIZE <w> <h>"); return; }
                out.println(PhoneDisplay.setSize(i(a, 1), i(a, 2)));
                return;
            }

            case "PHONEDPI": {
                // v20.25: PHONEDPI <dpi> (<=0 restores the original phone display density)
                if (a.length < 2) { out.println("ERR usage: PHONEDPI <dpi>"); return; }
                out.println(PhoneDisplay.setDpi(i(a, 1)));
                return;
            }

            case "PHONERESET": {
                out.println(PhoneDisplay.restoreAll());
                return;
            }

            case "ORIENT": {
                // debug/test hook: feed a gravity angle to the mirror auto-rotate policy
                if (a.length < 2) { out.println("ERR usage: ORIENT <0|90|180|270>"); return; }
                MirrorOrientation.injectDegrees(i(a, 1));
                out.println("OK");
                return;
            }

            case "MIRRORBAR": {
                // MIRRORBAR <slot 0 tab|1 panel|2 all> <x> <y> <w> <h> <base64 png|" -">
                if (a.length < 2) { out.println("ERR usage: MIRRORBAR <slot> ..."); return; }
                int slot = i(a, 1);
                if (slot == 2) {
                    out.println(DisplayMirror.setMirrorBarImage(2, 0, 0, 0, 0, null));
                    return;
                }
                if (a.length < 7) {
                    // slot 0/1 with 0 0 0 0 - still clears via b64 "-"
                    if (a.length == 6 && "-".equals(a[5])) {
                        out.println(DisplayMirror.setMirrorBarImage(slot, 0, 0, 0, 0, "-"));
                    } else {
                        out.println("ERR usage: MIRRORBAR <slot> <x> <y> <w> <h> <png|->");
                    }
                    return;
                }
                out.println(DisplayMirror.setMirrorBarImage(slot, i(a, 2), i(a, 3),
                        i(a, 4), i(a, 5), a[6]));
                return;
            }

            case "MIRRORTOUCH": {
                // MIRRORTOUCH <want 0|1> <extX> <extY>
                if (a.length < 4) {
                    out.println("ERR usage: MIRRORTOUCH <want> <x> <y>");
                    return;
                }
                out.println(DisplayMirror.touch(i(a, 1), i(a, 2), i(a, 3)));
                return;
            }

            case "MIRRORKEY": {
                // MIRRORKEY <down 0|1> <keycode> [meta]
                if (a.length < 3) {
                    out.println("ERR usage: MIRRORKEY <down> <code> [meta]");
                    return;
                }
                out.println(DisplayMirror.key(i(a, 1) != 0, i(a, 2), a.length > 3 ? i(a, 3) : 0));
                return;
            }

            case "AUDIOOUT": {
                // AUDIOOUT STATUS | SPEAKER | HDMI | AUTO
                String what = a.length > 1 ? a[1].toUpperCase() : "STATUS";
                try {
                    if ("SPEAKER".equals(what)) Audio.setForceUse(1);
                    else if ("HDMI".equals(what) || "AUTO".equals(what)) Audio.setForceUse(0);
                    else if (!"STATUS".equals(what)) {
                        out.println("ERR usage: AUDIOOUT STATUS|SPEAKER|HDMI");
                        return;
                    }
                    int force = Audio.forceUse();
                    StringBuilder types = new StringBuilder();
                    try {
                        for (int t : Audio.playingTypes()) {
                            if (types.length() > 0) types.append(',');
                            types.append(t);
                        }
                    } catch (Throwable ignored) {
                    }
                    out.println("OK " + force + " " + types);
                } catch (Throwable t) {
                    out.println("ERR audioout: " + t);
                }
                return;
            }

            case "MOVEDISPLAY": {
                // Take a task back. Deliberately addressed by task id and NOT routed
                // through taskById: the whole point is that the task is no longer on the
                // display it belongs to, so a display-scoped lookup would fail.
                //
                // TRANSLATED FIRST on anything below Android 12, where the call behind
                // this is moveStackToDisplay and wants the STACK. A task id handed to it
                // is not rejected — it is a different window's stack, or nobody's, so the
                // move silently does nothing or moves the wrong thing. Caught on a Redmi
                // on Android 10, where "reclaim this window" moved the desktop's own
                // launcher onto the phone.
                int target = i(a, 1);
                int targetDisplay = i(a, 2);
                String gate = null;
                if (targetDisplay > 0) {
                    gate = DisplayMirror.waitReady(targetDisplay,
                            (int) DisplayMirror.READY_WAIT_MS, "move");
                    if (!gate.startsWith("OK ")) {
                        out.println(gate);
                        return;
                    }
                }
                if (!Wm.hasRootTaskMove()) {
                    int stack = stackForTask(target);
                    if (stack >= 0) target = stack;
                }
                Wm.moveTaskToDisplay(target, targetDisplay);
                if (gate != null) {
                    String verified = DisplayMirror.noteStartResult("move",
                            DisplayMirror.replyDisplay(gate), DisplayMirror.replyGen(gate));
                    if (!verified.startsWith("OK")) {
                        out.println(verified);
                        return;
                    }
                }
                out.println("OK");
                return;
            }

            // ── the phone's own screen as the desktop's touchpad (doc/phone-touchpad.md) ──
            //
            // The launcher's touchpad turns fingers on the phone into a pointer and says
            // where it is; these put it into the desktop as a mouse — hover, buttons, a
            // wheel — through AppInput, the injector the computer's own app windows use. An
            // app cannot do this: INJECT_EVENTS is this uid's, and never the launcher's.
            //
            // The launcher's uid is also the Linux guest's (see PC_ONLY), so for it each of
            // these is held to the desktop's own display (padDisplay): never the phone's
            // screen, where the lock screen and every permission dialog are.

            case "MOUSE": {
                // "MOUSE <display> <x> <y> <buttons>" — the pointer is here, with these
                // MotionEvent.BUTTON_* held. None held is a hover.
                int d = padDisplay(a, caller, out);
                if (d < 0) return;
                PadPointer.moveTo(d, i(a, 2), i(a, 3));
                padInput(d).pointer(i(a, 2), i(a, 3), i(a, 4), 0);
                out.println("OK");
                return;
            }

            case "HID": {
                // "HID dx dy buttons wheel hwheel" — v11 physical mouse capture
                // helper (root, localhost): relative motion to the phone display.
                if (a.length < 6) {
                    out.println("ERR usage: HID dx dy buttons wheel hwheel");
                    return;
                }
                out.println(MouseRouter.hid(i(a, 1), i(a, 2), i(a, 3), i(a, 4), i(a, 5)));
                return;
            }

            case "MICE": {
                // "MICE <n>" — v20.24: oad-mouse reports how many physical mice it owns
                // (0 = none/unplugged); wmd hides the virtual phone arrow so it never
                // stays frozen when the mouse goes away.
                if (a.length < 2) {
                    out.println("ERR usage: MICE <count>");
                    return;
                }
                MouseRouter.mice(i(a, 1));
                out.println("OK");
                return;
            }

            case "XTS": {
                // "XTS <n> <slotkey>:<nx>:<ny> ..." — v20.26 root touch helper
                // (oad-touch) streaming multitouch slot snapshots. No reply: it is
                // a one-way high-rate stream.
                TouchRouter.snapshot(a);
                return;
            }

            case "TOUCHASSIST": {
                // v20.29: TOUCHASSIST 0|1 — enable click-assist snapping for the
                // external touchscreen (small accessible targets get a ~22dp halo).
                if (a.length < 2) {
                    out.println("ERR usage: TOUCHASSIST 0|1");
                    return;
                }
                TouchRouter.setAssist(!"0".equals(a[1]));
                out.println("OK " + (!"0".equals(a[1]) ? 1 : 0));
                return;
            }

            case "HITTARGETS": {
                // v20.29: HITTARGETS <display> <l,t,r,b[,candidate]> ... — clickable bounds
                // from CaptionService's accessibility tree for touch-assist snapping.
                // candidate=1 (default): snap target for a tap landing just outside it.
                // candidate=0: absorb-only (our own launcher controls / system overlays):
                // a tap inside it is left untouched and never snapped elsewhere.
                if (a.length < 2) {
                    out.println("ERR usage: HITTARGETS <display> [l,t,r,b ...]");
                    return;
                }
                int d = i(a, 1);
                java.util.List<int[]> rects = new java.util.ArrayList<>();
                for (int k = 2; k < a.length && rects.size() < 300; k++) {
                    String[] f = a[k].split(",");
                    if (f.length < 4) continue;
                    try {
                        int mode = f.length > 4 ? Integer.parseInt(f[4]) : 1;
                        rects.add(new int[]{Integer.parseInt(f[0]), Integer.parseInt(f[1]),
                                Integer.parseInt(f[2]), Integer.parseInt(f[3]), mode});
                    } catch (Throwable ignored) {
                    }
                }
                TouchRouter.setTargets(d, rects);
                out.println("OK " + rects.size());
                return;
            }

            case "WHEEL": {
                // "WHEEL <display> <x> <y> <h> <v>" — the wheel, in notches, which a
                // touchpad sends in fractions. Up and right are positive.
                int d = padDisplay(a, caller, out);
                if (d < 0) return;
                float h = f(a, 4);
                float v = f(a, 5);
                // Float.parseFloat takes "NaN" and "Infinity" too, and an app handed either
                // as a scroll amount is anyone's guess.
                if (!Float.isFinite(h) || !Float.isFinite(v)
                        || Math.abs(h) > WHEEL_MAX || Math.abs(v) > WHEEL_MAX) {
                    out.println("ERR no such scroll");
                    return;
                }
                padInput(d).scroll(i(a, 2), i(a, 3), h, v, 0);
                out.println("OK");
                return;
            }

            case "LEAVE": {
                // "LEAVE <display>" — the pointer has gone. A drag it was holding is let
                // go, and what was under it stops showing itself hovered.
                int d = padDisplay(a, caller, out);
                if (d < 0) return;
                AppInput in = padInput(d);
                in.releaseAll();
                in.left();
                PadPointer.hide(d);
                out.println("OK");
                return;
            }

            case "CURSOR": {
                // "CURSOR <display> <x> <y> <hotX> <hotY> <png>" — draw the pointer here: a
                // base64 PNG, its hot spot, shown with that spot at x, y and moved by every
                // MOUSE after. "CURSOR <display> -" takes it away. The launcher asks only
                // where no window of its own will do (PadPointer), and what is drawn lasts
                // only as long as the connection that asked.
                int d = padDisplay(a, caller, out);
                if (d < 0) return;
                if (a.length == 3 && "-".equals(a[2])) {
                    PadPointer.remove(d);
                    out.println("OK");
                    return;
                }
                if (a.length < 7 || a[6].length() > PadPointer.MAX_BASE64) {
                    out.println("ERR no such pointer");
                    return;
                }
                byte[] png = android.util.Base64.decode(a[6], android.util.Base64.DEFAULT);
                PadPointer.set(conn, d, i(a, 2), i(a, 3), i(a, 4), i(a, 5), png);
                out.println("OK");
                return;
            }

            case "KEY": {
                // "KEY <display> <keycode>" — one key, pressed and let go, for whatever has
                // the keyboard there: the touchpad's Back. In-process, where
                // KEYBACK forks `input` and waits for a VM to boot. The keyboard is handed
                // to the display first, or the key would wait for a focused window that
                // is not coming (see giveKeyboard).
                int d = padDisplay(a, caller, out);
                if (d < 0) return;
                int code = i(a, 2);
                if (code <= 0 || code > android.view.KeyEvent.getMaxKeyCode()) {
                    out.println("ERR no such key " + code);
                    return;
                }
                giveKeyboard(d);
                padInput(d).tap(code);
                out.println("OK");
                return;
            }

            case "TASKKEY": {
                // "TASKKEY <display> <task> <keycode> [meta]" — one key for ONE window: its
                // title bar's Back, and its menu's Copy and Paste (meta: Ctrl). The window
                // whose bar was pressed is given the keyboard first, as a click on it would
                // give it, and the key waits until it has it. Sent at once, it would land in
                // whichever window had the keyboard before — and Back there closes something
                // nobody asked to close. So a window that never gets the keyboard gets no key
                // either: ERR, and nothing sent. Answers how long it waited, in ms.
                int d = padDisplay(a, caller, out);
                if (d < 0) return;
                int task = i(a, 2);
                int code = i(a, 3);
                int meta = a.length > 4 ? i(a, 4) & TASK_KEY_META : 0;
                if (code <= 0 || code > android.view.KeyEvent.getMaxKeyCode()) {
                    out.println("ERR no such key " + code);
                    return;
                }
                long waited = giveKeyboardTo(d, task);
                if (waited == NOT_ON_DISPLAY) {
                    out.println("ERR no such window " + task);
                    return;
                }
                if (waited < 0) {
                    log("taskkey: task " + task + " on " + d + " never got the keyboard; key "
                            + code + " not sent");
                    out.println("ERR not focused");
                    return;
                }
                AppInput in = padInput(d);
                in.key(true, code, 0, meta);
                in.key(false, code, 0, meta);
                out.println("OK " + waited);
                return;
            }

            case "FOCUS": {
                // "FOCUS <display>" — the keyboard back to <display>, when the phone's own
                // screen has taken it. The touchpad asks as each touch begins, so that the
                // computer's keyboard types where it was typing before the phone was
                // picked up. Answers the task it focused, or plain OK when it had nothing
                // to do — the usual case, and one binder call.
                int d = padDisplay(a, caller, out);
                if (d < 0) return;
                int task = giveKeyboard(d);
                if (d > 0 && d == DisplayMirror.externalId()
                        && AppTasks.focusedDisplay() == d && MouseRouter.active()) {
                    // Keep capture and keyboard focus consistent: FOCUS moved the keyboard
                    // back to HDMI, so the hardware mouse must not stay grabbed for display 0.
                    MouseRouter.stop();
                }
                out.println(task > 0 ? "OK " + task : "OK");
                return;
            }

            case "TOP": {
                // "TOP <display>" — the task in front of a display and its package, or
                // "OK -1 -" for none. The touchpad lies over the phone's own screen and
                // asks this twice a second while it is up: Home, a call answered, an app
                // opened from the shade all put a new task in front there, underneath it,
                // and that is its cue to get out of the way. Read-only, as LIST is — and
                // unlike LIST it answers on Android 11 too (AppTasks.onDisplay).
                int d = i(a, 1);
                for (AppTasks.Task t : AppTasks.onDisplay(d)) {
                    if (!t.visible) continue;
                    out.println("OK " + t.id + " " + (t.pkg.isEmpty() ? "-" : t.pkg));
                    return;
                }
                out.println("OK -1 -");
                return;
            }

            default:
                out.println("ERR unknown " + a[0]);
        }
    }

    // ── the touchpad's helpers ─────────────────────────────────────────────

    /** One injector per display, so each keeps its own idea of what is held. */
    private static final java.util.Map<Integer, AppInput> PAD_INPUT = new java.util.HashMap<>();

    /** Serializes FOCUSANY handoffs (press → verify → capture start/stop must not interleave). */
    private static final Object FOCUS_LOCK = new Object();

    /** v20.30: on-screen keyboard visible on {@code display} now (parsed from dumpsys input_method). */
    static boolean imeShown(int display) {
        try {
            String out = sh("dumpsys input_method | grep -E 'mInputShown=|mCurTokenDisplayId='");
            if (out == null || out.isEmpty()) return false;
            boolean shown = false;
            int tokenDisplay = -1;
            for (String line : out.split("\n")) {
                line = line.trim();
                if (line.contains("mInputShown=")) {
                    shown = line.contains("mInputShown=true");
                } else if (line.startsWith("mCurTokenDisplayId=")) {
                    try {
                        tokenDisplay = Integer.parseInt(line.substring("mCurTokenDisplayId=".length()).trim());
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (!shown) return false;
            if (display >= 0 && tokenDisplay >= 0) return tokenDisplay == display;
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    // v20.30: temporary keyboard/mouse focus held while an input field is being typed in
    // (CaptionService owner "ime") or while the mirror window forwards a phone touch
    // (PhoneMirrorWindow owner "mirror"). The first hold remembers the focus display and
    // mouse capture state; the last release restores them.
    private static final java.util.HashSet<String> tempFocusOwners = new java.util.HashSet<>();
    private static volatile int tempFocusDisplay = -1;
    private static int tempFocusRestore = -1;
    private static boolean tempFocusRestoreMouse;
    private static int tempFocusRestoreExt = -1;
    private static long tempFocusLastTouch;

    static void tempFocusBegin(String owner, int display) {
        synchronized (FOCUS_LOCK) {
            tempFocusLastTouch = android.os.SystemClock.uptimeMillis();
            int ext = DisplayMirror.externalId();
            if (display != 0 && display != ext) return;
            boolean already = tempFocusOwners.contains(owner) && tempFocusDisplay == display;
            if (!already) {
                if (tempFocusOwners.isEmpty()) {
                    tempFocusRestore = AppTasks.focusedDisplay();
                    tempFocusRestoreMouse = MouseRouter.active();
                    tempFocusRestoreExt = ext;
                }
                tempFocusOwners.add(owner);
                tempFocusDisplay = display;
            }
            if (AppTasks.focusedDisplay() != display) {
                if (display == 0) {
                    focusPhoneForTemp();
                } else {
                    if (MouseRouter.active()) MouseRouter.stop();
                    focusExtForTemp(ext);
                }
            }
            if (!already) {
                log("tempfocus begin owner=" + owner + " display=" + display
                        + " restore=" + tempFocusRestore + " now=" + AppTasks.focusedDisplay());
            }
        }
    }

    static void tempFocusEnd(String owner) {
        synchronized (FOCUS_LOCK) {
            tempFocusOwners.remove(owner);
            tempFocusReleaseIfEmptyLocked(owner);
        }
    }

    /** Release stale holds (e.g. the launcher was killed by an APK update mid-input). */
    private static void tempFocusWatchdog() {
        synchronized (FOCUS_LOCK) {
            if (tempFocusOwners.isEmpty()) return;
            long idle = android.os.SystemClock.uptimeMillis() - tempFocusLastTouch;
            if (idle < 9000L) return;
            log("tempfocus stale owners=" + tempFocusOwners + " idle=" + idle);
            tempFocusOwners.clear();
            tempFocusReleaseIfEmptyLocked("stale");
        }
    }

    private static void tempFocusReleaseIfEmptyLocked(String owner) {
        {
            if (!tempFocusOwners.isEmpty()) return;
            int restore = tempFocusRestore;
            boolean restoreMouse = tempFocusRestoreMouse;
            int restoreExt = tempFocusRestoreExt;
            tempFocusDisplay = -1;
            tempFocusRestore = -1;
            tempFocusRestoreMouse = false;
            tempFocusRestoreExt = -1;
            int now = AppTasks.focusedDisplay();
            log("tempfocus end owner=" + owner + " restore=" + restore + " now=" + now);
            if (restore < 0 || restore == now) {
                if (restore == 0 && restoreMouse) {
                    int ext = DisplayMirror.externalId();
                    if (ext > 0 && !MouseRouter.active()) MouseRouter.start(ext);
                }
                return;
            }
            if (restore == 0) {
                focusPhoneForTemp();
                if (restoreMouse) {
                    int ext = DisplayMirror.externalId();
                    if (ext > 0) MouseRouter.start(ext);
                }
            } else if (restore == restoreExt && restoreExt > 0) {
                if (MouseRouter.active()) MouseRouter.stop();
                focusExtForTemp(restoreExt);
            }
        }
    }

    /** Hand the top focused display to the phone screen (like FOCUSANY 0, without mouse capture). */
    /** A finger tap on {@code display} at (x,y) via AppInput (used to re-show the IME). */
    private static void tapFinger(int display, int x, int y) {
        try {
            AppInput in = padInput(display);
            synchronized (in) {
                java.util.TreeMap<Integer, int[]> at = new java.util.TreeMap<>();
                at.put(90, new int[]{Math.max(0, x), Math.max(0, y)});
                in.fingersTo(at);
            }
            sleep(60);
            synchronized (in) {
                in.fingersTo(new java.util.TreeMap<>());
            }
            log("tempfocus tap display=" + display + " at " + x + "," + y);
        } catch (Throwable t) {
            log("tempfocus tap: " + t);
        }
    }

    private static void focusPhoneForTemp() {
        if (AppTasks.focusedDisplay() == 0) return;
        try {
            AppInput in0 = padInput(0);
            for (int attempt = 0; attempt < 2 && AppTasks.focusedDisplay() != 0; attempt++) {
                PhoneScreen ps = PhoneScreen.now();
                boolean sent = in0.pressTakenBack(ps.width / 2, ps.height / 2);
                if (!sent) {
                    in0.releaseAll();
                    sleep(20);
                    sent = in0.pressTakenBack(ps.width / 2, ps.height / 2);
                }
                if (sent) sleep(140);
                focusTopTask(0);
                if (AppTasks.focusedDisplay() == 0) break;
                sleep(60);
            }
            if (AppTasks.focusedDisplay() != 0) focusTopTask(0);
            log("tempfocus phone -> " + AppTasks.focusedDisplay());
        } catch (Throwable t) {
            log("tempfocus phone: " + t);
        }
    }

    /** Hand the top focused display back to the external desktop (FOCUSANY ext logic). */
    private static void focusExtForTemp(int ext) {
        if (ext <= 0 || AppTasks.focusedDisplay() == ext) return;
        try {
            for (int attempt = 0; attempt < 2 && AppTasks.focusedDisplay() != ext; attempt++) {
                if (AppTasks.focusedDisplay() == 0) {
                    try {
                        AppTasks.Task top = AppTasks.topApp(ext, LAUNCHER);
                        if (top != null) {
                            Rect b = Wm.taskById(ext, top.id).bounds;
                            boolean sent;
                            PhoneMirrorWindow.setTouchSuspended(true);
                            try {
                                sent = padInput(ext).pressTakenBack(b.centerX(), b.centerY());
                            } finally {
                                PhoneMirrorWindow.setTouchSuspended(false);
                            }
                            if (sent) sleep(140);
                        }
                    } catch (Throwable t) {
                        log("tempfocus ext press: " + t);
                    }
                }
                giveKeyboard(ext);
                if (AppTasks.focusedDisplay() == ext) break;
                sleep(60);
            }
            log("tempfocus ext -> " + AppTasks.focusedDisplay());
        } catch (Throwable t) {
            log("tempfocus ext: " + t);
        }
    }

    /** Notches in one WHEEL line, at most: a flick sends a few, never this many. */
    private static final float WHEEL_MAX = 100f;

    static AppInput padInput(int displayId) {
        synchronized (PAD_INPUT) {
            AppInput in = PAD_INPUT.get(displayId);
            if (in == null) {
                // No clipboard: the pad sends no text, only the pointer and its Back key.
                in = new AppInput(displayId, null);
                PAD_INPUT.put(displayId, in);
            }
            return in;
        }
    }

    /**
     * Least time between two lookups of the desktop's display for the launcher. The pad
     * sends sixty MOUSE lines a second, and the lookup asks for every task on the phone.
     */
    private static final long PAD_LOOKUP_GAP_MS = 2000L;
    private static volatile int padDesktop = -1;
    private static long padDesktopAt;

    /**
     * The display a touchpad verb names, or -1 having answered why not.
     *
     * The PC may aim anywhere, as with every other verb. The launcher may aim only at the
     * display its desktop is on — the one LauncherActivity is running on, which is never
     * the phone's own (0). A display the cached answer does not match is looked up again,
     * at most every PAD_LOOKUP_GAP_MS: a reconnect makes a new desktop display, and the
     * first line after it must not be refused for long.
     */
    private static int padDisplay(String[] a, Caller caller, PrintWriter out) {
        int d = i(a, 1);
        if (caller == Caller.PC) return d;
        if (d > 0 && (d == padDesktop || d == lookUpPadDesktop())) return d;
        out.println("ERR not the desktop's display: " + d);
        return -1;
    }

    private static synchronized int lookUpPadDesktop() {
        long now = System.currentTimeMillis();
        if (now - padDesktopAt < PAD_LOOKUP_GAP_MS) return padDesktop;
        padDesktopAt = now;
        int found = -1;
        try {
            for (Wm.TaskRec t : Wm.runningTasks()) {
                // Highest wins: ids only grow, and a session's corpse may still be listed
                // beside the live one for a moment after a reconnect.
                if (t.displayId > 0 && LAUNCHER.equals(t.pkg)
                        && (LAUNCHER + ".LauncherActivity").equals(t.activity)) {
                    found = Math.max(found, t.displayId);
                }
            }
        } catch (Refl.WmError e) {
            log("touchpad: cannot find the desktop (" + e.getMessage() + ")");
        }
        padDesktop = found;
        return found;
    }

    /**
     * Give {@code displayId} the keyboard if another display has it: the task it handed it
     * to, 0 when it already had it, -1 when there was nothing there to hand it to.
     *
     * Before Android 14 only the topmost display has a focused window at all (see
     * AppTasks.focus), and touching the phone's screen makes the phone's display the
     * topmost — so a key aimed at the desktop afterwards waits for a window that is never
     * focused, holding every key behind it, until it times out. Its top task is the one
     * given focus: on a desktop that is the window in front, or the desktop itself.
     */
    /** v9: focused display + external top app, appended to CASTSTATE. */
    private static String castInputState() {
        int ext = DisplayMirror.externalId();
        if (ext <= 0 && MouseRouter.active()) MouseRouter.stop();
        int focus = AppTasks.focusedDisplay();
        String pkg = "-";
        int task = -1;
        if (ext > 0) {
            try {
                AppTasks.Task t = AppTasks.topApp(ext, LAUNCHER);
                if (t != null) {
                    pkg = t.pkg;
                    task = t.id;
                }
            } catch (Throwable ignored) {
            }
        }
        int tempFocus;
        synchronized (FOCUS_LOCK) {
            tempFocus = tempFocusOwners.isEmpty() ? -1 : tempFocusDisplay;
        }
        return " focus=" + focus + " extPkg=" + pkg + " extTask=" + task
                + " mouse=" + (MouseRouter.active() ? 1 : 0)
                + " panel=" + (Screen.isOff() ? 0 : 1)
                + " tempFocus=" + tempFocus;
    }

    /** Raise the top visible task of a display even if ATM already calls it focused. */
    private static int focusTopTask(int displayId) {
        for (AppTasks.Task t : AppTasks.onDisplay(displayId)) {
            if (!t.visible || t.pkg == null || t.pkg.isEmpty()) continue;
            int id = t.leafId > 0 ? t.leafId : t.id;
            AppTasks.focus(id);
            log("focusTopTask display=" + displayId + " task=" + id + " pkg=" + t.pkg
                    + " -> atmFocus=" + AppTasks.focusedDisplay());
            return id;
        }
        return -1;
    }

    private static int giveKeyboard(int displayId) {
        if (AppTasks.focusedDisplay() == displayId) return 0;
        for (AppTasks.Task t : AppTasks.onDisplay(displayId)) {
            if (!t.visible) continue;
            int id = t.leafId > 0 ? t.leafId : t.id;
            AppTasks.focus(id);
            int now = AppTasks.focusedDisplay();
            log("giveKeyboard display=" + displayId + " task=" + id + " pkg=" + t.pkg + " -> focus=" + now);
            if (now == displayId) return id;
        }
        return -1;
    }

    /** The modifiers a TASKKEY may hold: Ctrl, Alt and Shift, as AppInput makes them. */
    private static final int TASK_KEY_META = android.view.KeyEvent.META_CTRL_MASK
            | android.view.KeyEvent.META_ALT_MASK | android.view.KeyEvent.META_SHIFT_MASK;

    /** Longest TASKKEY waits for its window to have the keyboard. */
    private static final long TASK_FOCUS_WAIT_MS = 400L;

    /**
     * After the window manager has moved the focus: the frame or two the input side takes to
     * follow it. The focus request rides the next SurfaceFlinger transaction to the input
     * dispatcher, and a key injected before it lands goes to the window that had it.
     */
    private static final long TASK_FOCUS_SETTLE_MS = 50L;

    /**
     * How long setFocusedTask is given to bring the keyboard over from another display
     * before a press does it (giveKeyboardTo). Where it can, it has by then: it answers in
     * a frame or two.
     */
    private static final long TASK_FOCUS_PRESS_AFTER_MS = 100L;

    /** giveKeyboardTo: the task is not a visible window on that display. */
    private static final long NOT_ON_DISPLAY = -2L;
    /** giveKeyboardTo: the task did not get the keyboard in TASK_FOCUS_WAIT_MS. */
    private static final long NEVER_FOCUSED = -1L;

    /**
     * Give {@code taskId}, a window on {@code displayId}, the keyboard: raised and focused,
     * as a click on it does (ActivityTaskManager#setFocusedTask, the call a tap on a window
     * ends in). Returns the ms it waited, 0 when the window already had it, or
     * NOT_ON_DISPLAY / NEVER_FOCUSED.
     *
     * When the keyboard is still on another display after that, the phone's own screen
     * most often (used last, or a call came in), the window is pressed and the press taken
     * back: before Android 14 nothing else moves the keyboard to another display
     * (AppInput#pressTakenBack). The press is in the middle of the window, so if anything
     * covers that spot it is what gets the keyboard, and setFocusedTask then moves it
     * over within the display, as it can.
     *
     * Held to the display: a task id from anywhere else — the phone's own screen — is not
     * focused at all, so a connection that may only reach the desktop cannot bring another
     * app to the front of the phone with it.
     */
    private static long giveKeyboardTo(int displayId, int taskId) {
        boolean there = false;
        for (AppTasks.Task t : AppTasks.onDisplay(displayId)) {
            if (t.id == taskId) {
                there = t.visible;
                break;
            }
        }
        if (!there) return NOT_ON_DISPLAY;
        if (AppTasks.focusOn(displayId, taskId) == AppTasks.FOCUS_HERE) return 0;
        long start = android.os.SystemClock.uptimeMillis();
        long deadline = TASK_FOCUS_WAIT_MS;
        boolean pressed = false;
        AppTasks.focus(taskId);
        while (true) {
            long waited = android.os.SystemClock.uptimeMillis() - start;
            int focus = AppTasks.focusOn(displayId, taskId);
            if (focus == AppTasks.FOCUS_HERE || focus == AppTasks.FOCUS_UNKNOWN) {
                // Where the platform will not say, the settle alone is all there is to go on.
                sleep(focus == AppTasks.FOCUS_HERE ? TASK_FOCUS_SETTLE_MS : TASK_FOCUS_SETTLE_MS * 2);
                return android.os.SystemClock.uptimeMillis() - start;
            }
            if (!pressed && waited >= TASK_FOCUS_PRESS_AFTER_MS) {
                int on = AppTasks.focusedDisplay();
                if (on != displayId) {
                    pressed = true;
                    if (pressToFocus(displayId, taskId, on)) {
                        AppTasks.focus(taskId);
                        deadline = waited + TASK_FOCUS_WAIT_MS;
                    }
                }
            }
            if (waited >= deadline) return NEVER_FOCUSED;
            sleep(10);
        }
    }

    /** giveKeyboardTo's press, taken back, in the middle of the window: true if it was sent. */
    private static boolean pressToFocus(int displayId, int taskId, int keyboardOn) {
        Rect b;
        try {
            b = Wm.taskById(displayId, taskId).bounds;
        } catch (Refl.WmError e) {
            return false;
        }
        if (b.isEmpty()) return false;
        boolean sent = padInput(displayId).pressTakenBack(b.centerX(), b.centerY());
        log("taskkey: the keyboard was on display " + keyboardOn + "; "
                + (sent ? "a press taken back on task " + taskId + " at " + b.centerX() + "," + b.centerY()
                        + " to bring it to display " + displayId
                        : "no press to bring it to display " + displayId + " (one is under way there)"));
        return sent;
    }

    private static float f(String[] a, int ix) {
        if (a.length <= ix) throw new IllegalArgumentException("missing arg " + ix);
        return Float.parseFloat(a[ix]);
    }

    // ── /proc readers ─────────────────────────────────────────────────────
    // All of these are here rather than in the launcher for one reason: the
    // launcher is untrusted_app, which has not been allowed to read /proc/stat
    // since Android 9 and cannot see other processes' /proc at all. This runs
    // as shell (uid 2000), in the readproc group.

    /** {busy, total} jiffies from /proc/stat, or null if it cannot be read. */
    private static long[] readCpuJiffies() {
        String line = null;
        try (BufferedReader r = new BufferedReader(new java.io.FileReader("/proc/stat"))) {
            line = r.readLine();
        } catch (Throwable ignored) {
        }
        if (line == null || !line.startsWith("cpu ")) return null;
        long total = 0;
        long idle = 0;
        String[] f = line.trim().split("\\s+");
        for (int ix = 1; ix < f.length; ix++) {
            long v;
            try {
                v = Long.parseLong(f[ix]);
            } catch (NumberFormatException e) {
                continue;
            }
            total += v;
            // idle + iowait: waiting on storage is not the CPU working
            if (ix == 4 || ix == 5) idle += v;
        }
        return new long[]{total - idle, total};
    }

    /** An Android process is named for its package; "" and null mean not one. */
    private static String processName(String pid) {
        byte[] buf = readSmall("/proc/" + pid + "/cmdline");
        if (buf == null) return null;
        int end = 0;
        while (end < buf.length && buf[end] != 0) end++;
        if (end == 0) return null;
        String name = new String(buf, 0, end, java.nio.charset.StandardCharsets.UTF_8);
        // Native processes are paths ("/system/bin/…"); apps are package names.
        if (name.indexOf('/') >= 0 || name.indexOf('.') < 0) return null;
        return name;
    }

    /** Resident set size in KiB. NOT PSS — smaps_rollup is denied to shell. */
    private static long rssKb(String pid) {
        byte[] buf = readSmall("/proc/" + pid + "/statm");
        if (buf == null) return 0;
        String[] f = new String(buf, java.nio.charset.StandardCharsets.UTF_8).trim().split("\\s+");
        if (f.length < 2) return 0;
        try {
            // field 2 is resident pages; 4 KiB pages on every device we target
            return Long.parseLong(f[1]) * 4;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** utime + stime for a process, in jiffies. */
    private static long procJiffies(String pid) {
        byte[] buf = readSmall("/proc/" + pid + "/stat");
        if (buf == null) return 0;
        String line = new String(buf, java.nio.charset.StandardCharsets.UTF_8);
        // The comm field is parenthesised and may contain spaces, so fields are
        // counted from the LAST ')' rather than from the start of the line.
        int close = line.lastIndexOf(')');
        if (close < 0) return 0;
        String[] f = line.substring(close + 1).trim().split("\\s+");
        // after comm and state: utime is field 11, stime 12 (0-based here)
        if (f.length < 13) return 0;
        try {
            return Long.parseLong(f[11]) + Long.parseLong(f[12]);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private static byte[] readSmall(String path) {
        try (java.io.FileInputStream in = new java.io.FileInputStream(path)) {
            byte[] buf = new byte[512];
            int n = in.read(buf);
            if (n <= 0) return null;
            byte[] out = new byte[n];
            System.arraycopy(buf, 0, out, 0, n);
            return out;
        } catch (Throwable t) {
            return null; // process died mid-scan, or not ours to read
        }
    }

    private static int i(String[] a, int ix) {
        if (a.length <= ix) throw new IllegalArgumentException("missing arg " + ix);
        return Integer.parseInt(a[ix]);
    }

    // ── dead-man switch ────────────────────────────────────────────────────────────
    //
    // Ending a session normally is the PC's job: it kills scrcpy and undoes, over adb,
    // everything the launch turned on. Pull the cable and none of that can run — the
    // desktop vanishes but the phone keeps freeform windowing, a relaxed hidden-API
    // policy, our accessibility service, a granted overlay app-op, and this process.
    //
    // This one runs at uid 2000 — the same authority the PC's `adb shell` had — so it
    // does the undo itself. `setsid` does NOT make it outlive the cable everywhere:
    // when adbd restarts, init kills adbd's whole cgroup, and this process is in it.
    // The S25 Ultra restarts adbd three seconds after every unplug. So the launcher
    // keeps a copy of the undo (ARMED) and, holding WRITE_SECURE_SETTINGS for the
    // session, puts the settings back itself once this process is gone; the app-ops,
    // the widget whitelist and the pointer speed wait for the PC.

    /** Last ARM from the PC. Only ARM refreshes it; see the verb for why. */
    private static volatile long lastArmMs = 0L;
    /** How long silence has to last before the PC counts as gone. */
    private static volatile long ttlMs = 0L;
    /** The one part of the undo only the PC can know. Null until armed. */
    private static volatile String undoGlobals = null;
    /** Why the watchdog is holding back, said once per stretch of it; null when it is not. */
    private static String holding = null;

    /** A line in wmd.log, with the time: the log is read after the fact, against the PC's. */
    private static void log(String line) {
        System.out.println(new java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.ROOT)
                .format(new java.util.Date()) + " " + line);
        System.out.flush();
    }

    /** Packages that must never be force-stopped when their window is closed. */
    private static final java.util.HashSet<String> CLOSE_PROTECTED = new java.util.HashSet<>(
            java.util.Arrays.asList(LAUNCHER, "android", "com.android.systemui",
                    "com.android.phone", "com.qti.phone", "com.android.server.telecom",
                    "com.android.dialer", "com.qti.confuridialer", "com.android.incallui",
                    "com.zte.mifavor.launcher"));

    private static boolean protectedFromCloseStop(String pkg) {
        if (pkg == null || pkg.isEmpty() || "?".equals(pkg)) return true;
        if (CLOSE_PROTECTED.contains(pkg)) return true;
        try {
            String ime = sh("settings get secure default_input_method");
            if (ime != null && ime.startsWith(pkg + "/")) return true;
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * v20.23: close a task and, if that was the package's LAST task, force-stop the package
     * too. Wm.removeTask() alone leaves the app's process and any background audio/media
     * service running with no window (and no task in either task list) — closing Douyin
     * left its sound playing while the open-apps popup and phone recents showed nothing.
     * Force-stopping only when no other task of the package remains keeps a second copy
     * on the phone/other display alive. Protected system packages and our launcher are
     * never force-stopped; their task is removed as before.
     */
    static void closeAppTask(int taskId) {
        String pkg = null;
        int others = 0;
        try {
            List<Wm.TaskRec> all = Wm.allTasks();
            for (Wm.TaskRec t : all) {
                if (t.taskId == taskId) {
                    pkg = t.pkg;
                    break;
                }
            }
            if (pkg != null && PACKAGE.matcher(pkg).matches()) {
                for (Wm.TaskRec t : all) {
                    if (t.taskId != taskId && pkg.equals(t.pkg)) others++;
                }
            } else {
                pkg = null;
            }
        } catch (Throwable t) {
            pkg = null;
        }
        try {
            Wm.removeTask(taskId);
        } catch (Throwable t) {
            log("close task=" + taskId + ": " + t);
        }
        if (pkg != null && others == 0 && !protectedFromCloseStop(pkg)) {
            log("close task=" + taskId + " pkg=" + pkg + " — force-stop to stop audio/services");
            final String dead = pkg;
            new Thread(() -> {
                try {
                    String r = sh("am force-stop " + dead);
                    log("close force-stop " + dead + " -> "
                            + (r == null || r.trim().isEmpty() ? "done" : r.trim().replace('\n', ' ')));
                } catch (Throwable t) {
                    log("close force-stop " + dead + ": " + t);
                }
            }, "oad-close-stop").start();
        } else {
            log("close task=" + taskId + (pkg == null ? "" : " pkg=" + pkg)
                    + (others > 0 ? " (other task remains, task removed only)" : ""));
        }
    }

    /**
     * v20.9: the system's own “熄屏显示” — smartcast's 正在投屏 pill on the phone's screen,
     * 熄屏显示 in its menu — is PowerManager.goToSleep(): the whole device dozes.
     * InputReader stops then, so the external touchscreen answers nothing, and the
     * HDMI desktop goes into DOZE with the phone panel: the opposite of what this
     * desktop wants. SCREEN 0 already leaves the device interactive with only the
     * built-in panel dark, so when the device is found asleep while our desktop is
     * up (and the sleep was not a power-button press — that one is the user asking
     * for a dark phone) wake it with KEYCODE_WAKEUP and blank the built-in panel the
     * way SCREEN 0 does. The smartcast toggle keeps its own state and is left alone.
     */
    private static void sleepGuard() {
        if (Screen.isOff()) return;                     // already the state this would reach
        try {
            if (AppServer.phoneAwake()) return;         // the ordinary, awake tick
            if (Wm.displayHosting(LAUNCHER) <= 0) return;   // no desktop: an ordinary sleep
            if (AppServer.sleptByButton()) return;      // power button: a dark phone was wanted
            log("sleep guard: device asleep with the desktop up — waking it, then SCREEN 0");
            new AppInput(android.view.Display.DEFAULT_DISPLAY, null)
                    .tap(android.view.KeyEvent.KEYCODE_WAKEUP);
            long until = android.os.SystemClock.uptimeMillis() + 2500L;
            while (!AppServer.phoneAwake() && android.os.SystemClock.uptimeMillis() < until) {
                Thread.sleep(20L);
            }
            if (!AppServer.phoneAwake()) {
                log("sleep guard: it did not wake within 2.5 s");
                return;
            }
            Screen.power(false);
            Screen.manualOff(true);
            log("sleep guard: awake again; built-in panel dark (SCREEN 0 state), desktop interactive");
        } catch (Throwable t) {
            log("sleep guard: " + t);
        }
    }

    private static void watchdog() {
        while (true) {
            try {
                // Every second: the PC's TTL is ten seconds now (WATCHDOG_TTL_SECS),
                // and a five-second tick would make that anything up to fifteen.
                Thread.sleep(1000L);
            } catch (InterruptedException e) {
                return;
            }
            // Keep the Z50U mirror overlay in step with hot-plug, rotation and
            // resolution changes (also re-creates the SF layer after an HDMI reset).
            DisplayMirror.tick();
            try { tempFocusWatchdog(); } catch (Throwable ignoredTf) {}
            // v20.24: physical mouse capture belongs to the phone display only. Focus can
            // move back to the external desktop without a FOCUS command (touchscreen tap,
            // keyboard handoff, an activity taking focus), which used to leave oad-mouse
            // grabbing the mouse: the ROM's external cursor froze and MouseRouter's arrow
            // stayed visible on the phone. Release as soon as focus is no longer display 0.
            try {
                if (MouseRouter.active()) {
                    int fx = AppTasks.focusedDisplay();
                    if (DisplayMirror.externalId() <= 0 || fx != 0) {
                        MouseRouter.stop();
                        log("mouse: focus left phone (display=" + fx + ") - capture released");
                    }
                }
            } catch (Throwable ignored2) {
            }
            // v20.9: the system's own "熄屏显示" (smartcast's 正在投屏 pill → 熄屏显示)
            // is PowerManager.goToSleep(): the whole device dozes, InputReader stops (the
            // external touchscreen answers nothing) and the HDMI desktop goes DOZE too.
            // See sleepGuard: wake it again and blank only the built-in panel.
            sleepGuard();
            // A panel we blanked must not outlive the desktop that asked for it, and
            // this tick is the only thing that can notice: a shutdown hook was tried and
            // does not fire — ART leaves SIGTERM to the kernel, so `pkill` takes this
            // process with the panel still dark. Ahead of the ARM guard because a session
            // that never armed can still have blanked the phone, and the task-tree read
            // costs nothing while the panel is lit.
            // A held refresh rate is the desktop's too, and goes with it for the same
            // reason: nothing else here would end it while this process lives.
            if (Screen.isOff() || Refresh.isHeld()) {
                boolean desktopGone = false;
                try {
                    desktopGone = Wm.displayHosting(LAUNCHER) <= 0;
                } catch (Throwable t) {
                    // A framework hiccup is not evidence that anything went away.
                }
                if (desktopGone && Screen.isOff()) {
                    log("watchdog: desktop gone with the panel dark — restoring it");
                    Screen.restore();
                }
                if (desktopGone && Refresh.isHeld()) {
                    log("watchdog: desktop gone with its refresh rate held — giving it back");
                    Refresh.release();   // one that fails stays held, and is tried next tick
                }
            }

            String globals = undoGlobals;
            if (globals == null) continue;                                  // never armed
            long silent = System.currentTimeMillis() - lastArmMs;
            if (silent < ttlMs) {                                           // PC still there
                holding = null;
                continue;
            }

            // Silence alone is not enough. The PC also goes quiet for a few seconds
            // whenever it cycles the session itself — the Settings window's "restart
            // desktop" — and cleaning up under a desktop that is coming right back would
            // be worse than not cleaning up at all. The display having gone too is what
            // separates "restarting" from "gone".
            int display;
            try {
                display = Wm.displayHosting(LAUNCHER);
            } catch (Throwable t) {
                // A framework hiccup is not evidence of anything. Wait for a clean read.
                log("watchdog: cannot read the task tree (" + t + ") — holding");
                continue;
            }
            if (display > 0) {
                holding = null;
                continue;
            }

            // Still on a computer's USB port: the cable never came out — the PC
            // app restarting — or it is already back in, and the PC re-arms in a
            // moment and sets the desktop up again around whatever is here.
            // Undoing the session under that would race it: measured on the S25
            // Ultra, a cable put back nine seconds after it was pulled met this
            // undo half way through the PC's reconnect. Wall chargers say AC.
            if (sh("dumpsys battery").contains("USB powered: true")) {
                if (holding == null) {
                    holding = "usb";
                    log("watchdog: no PC for " + (silent / 1000) + "s, but on a computer's USB port — holding");
                }
                continue;
            }

            log("watchdog: no PC for " + (silent / 1000)
                    + "s and no desktop display — undoing the session");
            AppKeepAlive.releaseAll("watchdog_exit");
            cleanup(globals);
            log("watchdog: done, exiting");
            System.out.flush();
            System.exit(0);
        }
    }

    /**
     * The same undo the PC would have run, minus the parts that only make sense with a
     * cable attached. Ordered so this process is the last thing standing.
     */
    private static void cleanup(String globals) {
        // Before anything else: the undo below ends in force-stopping the launcher, and a
        // dark phone with no desktop left to turn it back on is the worst state to leave.
        Screen.restore();
        Refresh.release();

        // The media-route pin is desktop policy set with this process's authority
        // (AUDIOROUTE SET), and this process is about to exit — left behind it would
        // quietly overrule the phone's own output switcher. The PC clears it on a
        // normal exit (restore_phone); this is the cable-pulled twin. Best effort:
        // with nothing pinned the framework answers an error, which is the same
        // outcome spelled differently.
        try {
            Audio.clear();
        } catch (Throwable t) {
            log("watchdog: no media-output pin to clear (" + t.getMessage() + ")");
        }

        sh(globals);

        // Read the accessibility list NOW rather than taking it from the ARM: a session
        // can be hours long, and anything the user switched on in the meantime — a
        // screen reader, a password manager — is in this same list. Writing back a
        // reading from session start would silently turn it off.
        String rest = withoutCaptionService(sh("settings get secure enabled_accessibility_services"));
        sh(rest.isEmpty()
                ? "settings delete secure enabled_accessibility_services; "
                        + "settings put secure accessibility_enabled 0"
                : "settings put secure enabled_accessibility_services '" + rest + "'");

        // App-ops and the widget-bind whitelist the PC granted over adb without
        // the user ever seeing a prompt. Widgets already on the desktop stay
        // bound; this only closes the door on silent NEW binds. No-op (an error
        // string, swallowed) before Android 12, which has no `cmd appwidget`.
        // WRITE_SECURE_SETTINGS goes the same way: the PC grants it for the session
        // so the launcher can do this undo when this process cannot. A development
        // permission, so taking it back does not kill the app, Linux included.
        // Not while the launcher still needs it for Samsung's background slowdown
        // switch, though — the rule restore_phone follows on a normal exit
        // (launcher_keeps_secure_settings in adb.rs).
        boolean keep = launcherKeepsSecureSettings();
        sh("appops set " + LAUNCHER + " SYSTEM_ALERT_WINDOW default; "
                + "appops set " + LAUNCHER + " ACCESS_RESTRICTED_SETTINGS default; "
                + "cmd appwidget revokebind --package " + LAUNCHER + " --user 0"
                + (keep ? "" : "; pm revoke " + LAUNCHER + " android.permission.WRITE_SECURE_SETTINGS"));
        if (keep) log("watchdog: the launcher keeps WRITE_SECURE_SETTINGS for Samsung's slowdown switch");

        // The launcher's own Linux, when it is running, is somebody's session: a
        // computer's desktop window carries on over Wi-Fi once the cable is out,
        // and Remote access serves SSH from it. DeX's own windows went with its
        // display — scrcpy destroys a display's content along with it — so there
        // is nothing of DeX left in the launcher to stop, and a force-stop would
        // end that session as well. The PC, plugged back in, sets DeX up again
        // around the running launcher (adb_start_launcher's `resume`).
        if (!sh("pidof " + LAUNCHER + ":linux").trim().isEmpty()) {
            log("watchdog: the launcher's Linux is running — leaving the launcher be");
            return;
        }

        sh("am force-stop " + LAUNCHER);

        // The force-stop took Linux's remote access down with everything else,
        // and on a phone whose user left it on, the broadcast right behind it is
        // what brings it back — restore_phone in adb.rs sends the same one after
        // its own force-stop; this is the cable-pulled twin. Without it a phone
        // unplugged mid-session stayed unreachable over SSH and the desktop
        // window until something else restarted the app. The receiver does
        // nothing for a phone that has remote access off. 0x20 is
        // FLAG_INCLUDE_STOPPED_PACKAGES (a force-stopped package is skipped by
        // broadcasts otherwise), 0x10000000 FLAG_RECEIVER_FOREGROUND.
        sh("am broadcast -n " + LAUNCHER + "/.RemoteResumeReceiver -a " + REMOTE_RESUME
                + " -f 0x10000020 >/dev/null 2>&1");
    }

    /** RemoteResumeReceiver's action: "bring Remote access back if it was on". */
    private static final String REMOTE_RESUME = LAUNCHER + ".remote.RESUME";

    /**
     * Drop our caption service from a colon-separated accessibility list, leaving every
     * other entry untouched. Mirrors {@code without_caption_service} in adb.rs — the PC
     * does this when it can reach the phone, this side when it cannot.
     */
    static String withoutCaptionService(String list) {
        if (list == null) return "";
        String s = list.trim();
        // `settings get` prints the literal string "null" for an unset key.
        if (s.isEmpty() || "null".equals(s)) return "";
        StringBuilder out = new StringBuilder();
        for (String part : s.split(":")) {
            String p = part.trim();
            if (p.isEmpty() || CAPTION_SERVICE.equals(p)) continue;
            if (out.length() > 0) out.append(':');
            out.append(p);
        }
        return out.toString();
    }



    /**
     * The stack a task belongs to, or -1 — the id moveStackToDisplay wants when the
     * platform is too old to take a task id.
     */
    private static int stackForTask(int taskId) {
        for (String raw : sh("dumpsys activity activities").split("\n")) {
            String line = raw.trim();
            if (!isTaskLine(line) || intAfter(line, " #") != taskId) continue;
            return intAfter(line, "StackId=");
        }
        return -1;
    }

    /**
     * A task running {@code component} on some display other than {@code want}.
     *
     * Returns {task id, stack id} or null. Read from {@code dump} — `dumpsys activity
     * activities` — rather than the task API for the reason spelled out on
     * displayFromDump: the API is Android 12, and the phones that need any of this are
     * older.
     *
     * Null as well when the app already has a window on {@code want}: the launch landed
     * where it was asked to, and a second window of the same app on the phone is the
     * phone's own. Taking that one too is "I opened YouTube on the desktop and the
     * YouTube I was watching on the phone vanished".
     *
     * Matched by package except for our own package — see matches — and only on the
     * activities' own lines, see isHistLine.
     */
    static int[] strayTask(String dump, String component, int want) {
        int display = -1;
        int task = -1;
        int stack = -1;
        int[] stray = null;
        for (String raw : dump.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("Display #")) {
                display = intAfter(line, "Display #");
                task = -1;
                continue;
            }
            if (isTaskLine(line) && line.startsWith("* ")) {
                task = intAfter(line, " #");
                stack = intAfter(line, "StackId=");
                continue;
            }
            // The activity lives on the Hist line under its task, so the ids above are
            // still the ones this line belongs to.
            if (task < 0 || display < 0 || !isHistLine(line) || !matches(line, component)) {
                continue;
            }
            if (display == want) return null;
            if (stray == null) stray = new int[]{task, stack >= 0 ? stack : task};
        }
        return stray;
    }

    /** Uninterruptible enough for a poll; a spurious wake just polls again. */
    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
    /**
     * Which display is hosting {@code pkg}, read from `dumpsys activity activities`.
     *
     * The task-API twin of this (Wm.displayHosting) needs getAllRootTaskInfos, which
     * arrived in Android 12. The dump has said the same thing since long before that
     * and says it on every version, which is the whole point: this path is only ever
     * taken by phones too old for the other one.
     */
    private static int displayFromDump(String pkg) {
        int display = -1;
        for (String raw : sh("dumpsys activity activities").split("\n")) {
            String line = raw.trim();
            if (line.startsWith("Display #")) {
                display = intAfter(line, "Display #");
            } else if (display >= 0 && isTaskLine(line) && line.contains(pkg)) {
                return display;
            }
        }
        return -1;
    }

    /**
     * Task id of the front-most task on {@code displayId} that is not {@code skipPkg},
     * or -1. The dump prints each display's tasks top to bottom, so the first match is
     * the window a person would call the one in front.
     *
     * Found through its activity (isHistLine) rather than its task line. After the last
     * display the dump lists every display's tasks again, under headers that are not
     * "Display #" — so a desktop holding nothing but the launcher, printed last, used to
     * run on into that listing and answer with a task of the PHONE's, which CLOSETOP
     * then closed.
     */
    static int topTaskFromDump(String dump, int displayId, String skipPkg) {
        boolean here = false;
        int task = -1;
        for (String raw : dump.split("\n")) {
            String line = raw.trim();
            if (line.startsWith("Display #")) {
                here = intAfter(line, "Display #") == displayId;
                task = -1;
                continue;
            }
            if (!here) continue;
            if (isTaskLine(line) && line.startsWith("* ")) {
                task = intAfter(line, " #");
                continue;
            }
            if (task >= 0 && isHistLine(line) && !line.contains(skipPkg)) return task;
        }
        return -1;
    }

    /**
     * Whether a trimmed dump line is an activity's own entry under its task:
     * "* Hist #0: ActivityRecord{…}", or "* Hist  #0:" as Android 15 pads it.
     *
     * The only lines that may be read as "this activity lives in the task above". The
     * dump names activities in a dozen other places — mLastPausedActivity, printed
     * before its own task's line; ResumedActivity and mFocusedApp, printed after the
     * last display — and with the display and task still set from the section parsed
     * last, each of those reads as an activity of the phone's bottom-most task. That is
     * how opening YouTube on a Galaxy A13's desktop moved Google's voice search onto it,
     * and opening Clock moved Settings.
     */
    private static boolean isHistLine(String line) {
        return line.startsWith("* Hist")
                && line.substring("* Hist".length()).trim().startsWith("#")
                && line.contains("ActivityRecord{");
    }

    /**
     * Whether an ActivityRecord line belongs to the app we are reclaiming.
     *
     * BY PACKAGE, not by the exact activity: an app rarely lands on the activity that
     * was asked for. Chrome answers a launch with its first-run screen, and plenty of
     * apps answer with a trampoline — the task is the app's either way, and the task is
     * what moves.
     *
     * OUR OWN package is the exception and must match in full. The desktop's launcher
     * carries the same package as its Settings and Task Manager, and a package match
     * would move the desktop itself onto the desktop, which ends with an empty display.
     */
    private static boolean matches(String line, String component) {
        int slash = component.indexOf('/');
        String pkg = slash > 0 ? component.substring(0, slash) : component;
        if (LAUNCHER.equals(pkg)) return line.contains(component);
        return line.contains(pkg + "/");
    }

    /** Both spellings: Android 10 prints TaskRecord{…}, later versions Task{…}. */
    private static boolean isTaskLine(String line) {
        return line.contains("TaskRecord{") || line.contains("Task{");
    }

    /** The run of digits following {@code marker}, or -1. */
    private static int intAfter(String line, String marker) {
        int at = line.indexOf(marker);
        if (at < 0) return -1;
        int i = at + marker.length();
        int start = i;
        while (i < line.length() && Character.isDigit(line.charAt(i))) i++;
        try {
            return i > start ? Integer.parseInt(line.substring(start, i)) : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
    /**
     * The launcher still needs WRITE_SECURE_SETTINGS: remote access is on, or
     * Samsung's background slowdown is still its to switch back on — or the
     * launcher could not be asked, which counts as both, as in restore_phone.
     * Asked the way the PC asks, `content call` as the shell.
     */
    private static boolean launcherKeepsSecureSettings() {
        try {
            String out = sh("content call --uri content://" + LAUNCHER + ".remote --method status");
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("result=([A-Za-z0-9_-]+)").matcher(out);
            if (!m.find()) return true;
            org.json.JSONObject st = new org.json.JSONObject(new String(android.util.Base64.decode(m.group(1),
                    android.util.Base64.URL_SAFE | android.util.Base64.NO_PADDING | android.util.Base64.NO_WRAP),
                    java.nio.charset.StandardCharsets.UTF_8));
            if (!st.optBoolean("ok")) return true;
            return st.optBoolean("enabled") || st.optBoolean("slowdownOurs");
        } catch (Throwable t) {
            log("watchdog: could not ask the launcher about remote access (" + t + ") — it keeps its permission");
            return true;
        }
    }

    /** Run a shell command with this process's own authority, stdout back. */
    /**
     * v20.27: hand one task from the external display back to the phone screen: the same
     * move+reshape+focus PULLAPP always did, shared so PULLPKG can target a named app.
     */
    private static void pullTaskToPhone(int taskId, String pkg) {
        Wm.moveTaskToDisplay(taskId, 0);
        // v12: moving an external freeform root task to the phone leaves its
        // bounds at the external display's logical geometry (e.g. 2560x1371 on
        // the 1116x2480 phone), so the app renders as a clipped landscape slab
        // at the top of the screen. Reset the task to the full phone bounds.
        try {
            PhoneScreen ps = PhoneScreen.now();
            sleep(350);
            Wm.TaskRec moved = Wm.taskById(0, taskId);
            Rect full = new Rect(0, 0, ps.width, ps.height);
            Object wct = Wm.newTransaction();
            // v20.4: returning from an external freeform task must also leave
            // freeform windowing mode. Bounds alone made apps such as Douyin render
            // as a full-screen freeform slab on the phone: status bar missing,
            // content inset by the freeform caption metrics and bottom tabs clipped.
            Wm.setWindowingMode(wct, moved.token, 1 /* WINDOWING_MODE_FULLSCREEN */);
            Wm.setBounds(wct, moved.token, full);
            Wm.setAppBounds(wct, moved.token, full);
            Wm.transition(wct);
            sleep(250);
            try {
                Wm.TaskRec check = Wm.taskById(0, taskId);
                log("pullapp: " + taskId + " (" + pkg + ") -> display 0 bounds=" + full
                        + " mode=" + check.windowingMode + " actual=" + check.bounds.toShortString());
            } catch (Throwable ignored) {
                log("pullapp: " + taskId + " (" + pkg + ") -> display 0 bounds=" + full);
            }
        } catch (Throwable t) {
            log("pullapp resize: " + t);
        }
        try {
            AppTasks.focus(taskId);
        } catch (Throwable t) {
            log("pullapp focus: " + t);
        }
    }

    static String sh(String cmd) {
        if (cmd == null || cmd.trim().isEmpty()) return "";
        try {
            // Absolute: this process is exec'd by app_process, not by a login shell, and
            // is not owed a usable PATH.
            Process p = new ProcessBuilder("/system/bin/sh", "-c", cmd)
                    .redirectErrorStream(true)
                    .start();
            StringBuilder out = new StringBuilder();
            try (BufferedReader r =
                         new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String line;
                while ((line = r.readLine()) != null) out.append(line).append('\n');
            }
            p.waitFor();
            return out.toString().trim();
        } catch (Throwable t) {
            System.out.println("watchdog: `" + cmd + "` failed: " + t);
            return "";
        }
    }
}
