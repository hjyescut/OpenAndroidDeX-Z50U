package com.ccrstech.openandroiddex.launcher;

import android.app.PendingIntent;
import android.content.Context;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Z50U: keep a notification's app on the external desktop even when the
 * notification's content intent is not a plain activity PendingIntent.
 *
 * <p>Normal notifications carry an activity PendingIntent; sending it with
 * {@link LauncherActivity#notificationLaunchOptions(String)} stamps the desktop
 * display and freeform bounds, and the app opens where the desktop is. Some
 * notifications instead use a broadcast or service PendingIntent as a
 * trampoline (Vector's "已加载" notice is one: its content intent is an
 * {@code android broadcastIntent} which starts the manager itself). Activity
 * options do not exist for a broadcast, so that manager starts on the default
 * display — the phone's screen behind the user — while the external display
 * shows nothing. The same thing happens when the target activity's task was
 * already alive on the phone and the trampoline simply brings it forward.
 *
 * <p>This guard lets the PendingIntent fire exactly as posted, then watches the
 * phone display briefly for the task it produced and asks the window daemon to
 * move that task to the desktop display. It only looks at visible tasks that
 * did not exist before the click (or a changed top task that is not the phone
 * launcher/SystemUI), so a normal desktop launch — where nothing new appears
 * on the phone — is left completely alone.
 */
final class NotificationLaunchGuard {
    private static final long FIRST_POLL_MS = 120L;
    private static final long POLL_MS = 100L;
    private static final long WAIT_MS = 3000L;

    private NotificationLaunchGuard() {
    }

    /**
     * Send {@code intent} and, if the send starts something on the phone,
     * move that task onto {@code desktopDisplay}. Returns immediately; the
     * send and rescue happen on a daemon thread so the desktop click never
     * blocks on the socket or on the app's cold start.
     */
    static boolean send(Context ctx, PendingIntent intent, String pkg, String what,
                        Bundle options, int desktopDisplay, Rect bounds) {
        if (ctx == null || intent == null) return false;
        Thread t = new Thread(() -> {
            WmClient wm = new WmClient();
            try {
                List<WmClient.Task> before = desktopDisplay > 0 ? wm.list(0) : null;
                Set<Integer> beforeIds = new HashSet<>();
                int beforeTop = -1;
                if (before != null) {
                    if (!before.isEmpty()) beforeTop = before.get(0).taskId;
                    for (WmClient.Task b : before) beforeIds.add(b.taskId);
                }
                try {
                    intent.send(ctx, 0, null, null, null, null, options);
                } catch (PendingIntent.CanceledException e) {
                    DexLog.warn("notifications", "already cancelled: " + pkg + " (" + what + ")", e);
                    return;
                } catch (Exception e) {
                    DexLog.warn("notifications", "cannot open " + pkg + " (" + what + ")", e);
                    return;
                }
                DexLog.step("notifications", "opened " + pkg + " (" + what + ") on the desktop (guarded)");
                if (desktopDisplay <= 0 || before == null) return;
                long deadline = SystemClock.uptimeMillis() + WAIT_MS;
                SystemClock.sleep(FIRST_POLL_MS);
                while (SystemClock.uptimeMillis() < deadline) {
                    List<WmClient.Task> now = wm.list(0);
                    WmClient.Task stray = now == null ? null : pick(now, beforeIds, beforeTop);
                    if (stray != null) {
                        boolean moved = wm.moveDisplay(stray.taskId, desktopDisplay);
                        boolean shaped = false;
                        if (moved && bounds != null) {
                            // MOVEDISPLAY preserves the phone's full-screen bounds; put the
                            // rescued task back into the freeform rect the desktop would
                            // have given it, retrying briefly while the move settles.
                            for (int attempt = 0; attempt < 4 && !shaped; attempt++) {
                                SystemClock.sleep(200);
                                shaped = wm.bounds(desktopDisplay, stray.taskId,
                                        bounds.left, bounds.top, bounds.right, bounds.bottom);
                            }
                        }
                        DexLog.step("notifications", "trampoline opened " + stray.pkg + "/"
                                + stray.activity + " on the phone (task " + stray.taskId + ") — "
                                + (moved ? "moved to display " + desktopDisplay
                                        + (bounds == null ? "" : shaped ? " in its window bounds" : " (bounds not applied)")
                                        : "move failed"));
                        if (moved) return;
                    }
                    SystemClock.sleep(POLL_MS);
                }
            } finally {
                wm.shutdown();
            }
        }, "notif-launch-guard");
        t.setDaemon(true);
        t.start();
        return true;
    }

    private static WmClient.Task pick(List<WmClient.Task> tasks, Set<Integer> beforeIds, int beforeTop) {
        // Topmost first: prefer a task that simply did not exist before the click.
        // Do not require it to be visible yet: a broadcast trampoline can create the
        // task on the phone before it is brought forward (background-start limits can
        // even leave it behind the home screen), and moving it to the desktop is
        // exactly what makes it visible to the user.
        for (WmClient.Task t : tasks) {
            if (isShellSurface(t) || isPlaceholder(t)) continue;
            if (!beforeIds.contains(t.taskId)) return t;
        }
        // A pre-existing phone task brought to the front by the same trampoline.
        if (!tasks.isEmpty()) {
            WmClient.Task top = tasks.get(0);
            if (top.visible && top.taskId != beforeTop && !isShellSurface(top) && !isPlaceholder(top)) {
                return top;
            }
        }
        return null;
    }

    private static boolean isPlaceholder(WmClient.Task t) {
        return t.pkg == null || t.pkg.isEmpty() || "?".equals(t.pkg);
    }

    /** The phone's own home/SystemUI and OAD's desktop are never notification targets to move. */
    private static boolean isShellSurface(WmClient.Task t) {
        String p = t.pkg == null ? "" : t.pkg;
        if ("com.ccrstech.openandroiddex.launcher".equals(p)) return true;
        if ("com.android.systemui".equals(p)) return true;
        if (p.contains("launcher") && (t.activity == null || t.activity.contains("Launcher"))) return true;
        return false;
    }
}
