package com.ccrstech.openandroiddex.launcher;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;

/**
 * v20.27: phone-side guard for the OAD process, switched by the quick-settings tile / the
 * OAD phone home and reflected by the tile's ACTIVE state.
 *
 * <p>What it does while enabled (every few seconds, on the main handler):
 * <ul>
 *   <li>keeps a foreground notification so MyOS does not treat the launcher process as a
 *       disposable background app (it also gives the user a permanent way back to the OAD
 *       phone panel);</li>
 *   <li>re-enables the accessibility service that hosts the phone 投屏条 if MyOS cleared it
 *       (WRITE_SECURE_SETTINGS is granted to this app by the Magisk bridge);</li>
 *   <li>asks wmd's OADENSURE verb to relaunch the OAD desktop on the external display if it
 *       went missing. If this whole process is force-stopped, the module's oadctl watcher
 *       restores the desktop and the app's LauncherActivity.onCreate/onStart brings this
 *       service back because the guard preference persists.</li>
 * </ul>
 */
public class OadGuardService extends Service {
    private static final String CHANNEL = "oad_guard";
    private static final int NOTIF_ID = 20771;

    private final Handler main = new Handler(Looper.getMainLooper());
    private WmClient wm;
    private boolean ensuring;

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!OadGuard.isEnabled(OadGuardService.this)) {
                stopSelf();
                return;
            }
            ensureCastBarHost();
            ensureDesktop();
            main.postDelayed(this, 3500L);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        try {
            startForeground(NOTIF_ID, buildNotification());
        } catch (Throwable t) {
            DexLog.warn("guard", "startForeground failed", t);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (!OadGuard.isEnabled(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        main.removeCallbacks(tick);
        main.post(tick);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(tick);
        if (wm != null) {
            wm.shutdown();
            wm = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createChannel() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "OAD 守护",
                        NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("保持 OpenAndroidDeX 投屏条与桌面在线");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        } catch (Throwable ignored) {
        }
    }

    private Notification buildNotification() {
        PendingIntent pi = null;
        try {
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
            pi = PendingIntent.getActivity(this, 0,
                    new Intent(this, OadPhoneActivity.class)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    flags);
        } catch (Throwable ignored) {
        }
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_oad_tile)
                .setContentTitle("OpenAndroidDeX 守护中")
                .setContentText("投屏条与 OAD 桌面在线 · 点开手机控制中心")
                .setOngoing(true);
        if (pi != null) b.setContentIntent(pi);
        return b.build();
    }

    /** Keep CaptionService (which owns the phone 投屏条) listed & enabled in Accessibility. */
    private void ensureCastBarHost() {
        try {
            ComponentName cn = new ComponentName(this, CaptionService.class);
            String want = cn.flattenToString();
            String cur = Settings.Secure.getString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (cur != null && cur.contains(want)) return;
            String next = (cur == null || cur.isEmpty() || "null".equals(cur))
                    ? want : cur + ":" + want;
            Settings.Secure.putString(getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, next);
            Settings.Secure.putInt(getContentResolver(),
                    Settings.Secure.ACCESSIBILITY_ENABLED, 1);
            DexLog.step("guard", "accessibility service was missing — restored " + want);
        } catch (Throwable t) {
            // SecurityException if WRITE_SECURE_SETTINGS was revoked; the root watcher still
            // repairs it via settings put, so this is not worth a toast.
        }
    }

    /** Ask wmd to bring the desktop back on the external display if it is gone. */
    private void ensureDesktop() {
        if (ensuring) return;
        ensuring = true;
        if (wm == null) wm = new WmClient();
        final WmClient client = wm;
        client.post(() -> {
            try {
                String r = client.oadEnsure();
                if (r != null) {
                    // OK already running / OK just relaunched; quiet.
                }
            } catch (Throwable ignored) {
            } finally {
                main.post(() -> ensuring = false);
            }
        });
    }
}
