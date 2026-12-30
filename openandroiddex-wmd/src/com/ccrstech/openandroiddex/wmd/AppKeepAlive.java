package com.ccrstech.openandroiddex.wmd;

import android.os.SystemClock;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v17 (P0-3): temporary keep-alive leases for apps currently displayed on the wired TV.
 *
 * When a TV app is playing while the phone panel is dark/locked, MyOS freezes or
 * restricts its process and network. As long as the app owns a task on the external
 * display in TV mode we give it a bounded, fully reversible set of exemptions:
 *
 *   am set-standby-bucket &lt;pkg&gt; active          (original bucket recorded and restored)
 *   am set-inactive --user 0 &lt;pkg&gt; false         (original inactive flag recorded)
 *   cmd deviceidle tempwhitelist -u 0 -d 6h &lt;pkg&gt; (auto-expires; refreshed every 2h)
 *   cmd netpolicy add restrict-background-whitelist &lt;uid&gt; (removed on release)
 *
 * Leases are acquired and released by the watchdog tick, so closing the app, pulling it
 * to the phone, leaving TV/mirror mode, or unplugging HDMI revokes them. A small state
 * file in /data/local/tmp lets a later wmd start remove a netpolicy entry left behind
 * by a kill -9. AppOps are deliberately untouched (no persistent permission rewrite).
 */
final class AppKeepAlive {

    private static final long TEMP_WHITELIST_MS = 6L * 3600L * 1000L;
    private static final long REFRESH_AFTER_MS = 2L * 3600L * 1000L;
    private static final long RELEASE_GRACE_MS = 1500L;
    private static final String STATE_FILE = "/data/local/tmp/oad_keepalive.state";
    private static final Pattern UID_RE = Pattern.compile("uid:(\\d+)");

    private static final class Lease {
        String pkg;
        int uid = -1;
        int origBucket = -1;
        boolean origInactive;
        boolean addedTemp;
        boolean addedNet;
        long acquiredAt;
        long lastSeen;
        long lastRefresh;
        long missingSince;
    }

    private static final Object LOCK = new Object();
    private static final LinkedHashMap<String, Lease> leases = new LinkedHashMap<>();

    private AppKeepAlive() {
    }

    /** Called once at wmd startup: undo leases left behind by an unclean exit. */
    static void init() {
        try {
            File f = new File(STATE_FILE);
            if (!f.exists()) return;
            List<String> lines = new ArrayList<>();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    if (!line.trim().isEmpty()) lines.add(line.trim());
                }
            }
            for (String line : lines) {
                // pkg \t uid \t origBucket \t origInactive \t addedTemp \t addedNet
                String[] p = line.split("\t");
                if (p.length < 6 || !WmDaemon.PACKAGE.matcher(p[0]).matches()) continue;
                String pkg = p[0];
                int uid, origBucket;
                try {
                    uid = Integer.parseInt(p[1]);
                    origBucket = Integer.parseInt(p[2]);
                } catch (NumberFormatException e) {
                    continue;
                }
                boolean origInactive = Boolean.parseBoolean(p[3]);
                boolean addedTemp = "1".equals(p[4]);
                boolean addedNet = "1".equals(p[5]);
                StringBuilder cmd = new StringBuilder();
                String bucket = bucketName(origBucket);
                if (bucket != null) {
                    cmd.append("am set-standby-bucket ").append(pkg).append(' ')
                            .append(bucket).append("; ");
                }
                cmd.append("am set-inactive --user 0 ").append(pkg).append(' ')
                        .append(origInactive).append("; ");
                if (addedTemp) {
                    cmd.append("cmd deviceidle tempwhitelist -u 0 -r ").append(pkg).append("; ");
                }
                if (addedNet) {
                    cmd.append("cmd netpolicy remove restrict-background-whitelist ")
                            .append(uid).append("; ");
                }
                WmDaemon.sh(cmd.toString());
                System.out.println("keepalive: cleaned stale pkg=" + pkg + " uid=" + uid
                        + " origBucket=" + origBucket + " temp=" + addedTemp + " net=" + addedNet);
            }
            f.delete();
        } catch (Throwable t) {
            System.out.println("keepalive init: " + t);
        }
    }

    /** Watchdog tick (TV mode only): reconcile leases against the tasks on the TV. */
    static void tick(int extDisplayId) {
        Map<String, Wm.TaskRec> active = new LinkedHashMap<>();
        try {
            List<Wm.TaskRec> tasks = Wm.tasksOnDisplay(extDisplayId);
            if (tasks == null) return;
            for (Wm.TaskRec t : tasks) {
                if (t == null || t.pkg == null || t.pkg.isEmpty()) continue;
                if (WmDaemon.LAUNCHER.equals(t.pkg)) continue;
                if (t.activityType == 2 || t.activityType == 3) continue; // home / recents
                if (t.activity != null && t.activity.endsWith("MirrorInputActivity")) continue;
                if (!active.containsKey(t.pkg)) active.put(t.pkg, t);
            }
        } catch (Throwable t) {
            return;
        }
        synchronized (LOCK) {
            long now = SystemClock.uptimeMillis();
            // Release leases whose app left the TV (after a short grace for transitions).
            for (Lease l : new ArrayList<>(leases.values())) {
                if (active.containsKey(l.pkg)) {
                    l.lastSeen = now;
                    l.missingSince = 0;
                    if (l.addedTemp && now - l.lastRefresh >= REFRESH_AFTER_MS) {
                        WmDaemon.sh("cmd deviceidle tempwhitelist -u 0 -d "
                                + TEMP_WHITELIST_MS + " " + l.pkg);
                        l.lastRefresh = now;
                        System.out.println("keepalive refresh pkg=" + l.pkg);
                    }
                } else {
                    if (l.missingSince == 0) l.missingSince = now;
                    if (now - l.missingSince >= RELEASE_GRACE_MS) {
                        releaseLocked(l, "left_tv");
                    }
                }
            }
            // Acquire new leases for apps that just appeared on the TV.
            for (String pkg : active.keySet()) {
                if (!leases.containsKey(pkg)) acquireLocked(pkg);
            }
        }
    }

    /** TV/mirror mode ended or display gone: revoke every lease immediately. */
    static void releaseAll(String reason) {
        synchronized (LOCK) {
            if (leases.isEmpty()) return;
            for (Lease l : new ArrayList<>(leases.values())) releaseLocked(l, reason);
        }
    }

    static String describe() {
        synchronized (LOCK) {
            long now = SystemClock.uptimeMillis();
            StringBuilder b = new StringBuilder("OK leases=").append(leases.size());
            for (Lease l : leases.values()) {
                b.append("\nLEASE pkg=").append(l.pkg)
                        .append(" uid=").append(l.uid)
                        .append(" origBucket=").append(l.origBucket)
                        .append(" origInactive=").append(l.origInactive)
                        .append(" temp=").append(l.addedTemp ? 1 : 0)
                        .append(" net=").append(l.addedNet ? 1 : 0)
                        .append(" ageMs=").append(now - l.acquiredAt);
            }
            b.append("\nEND");
            return b.toString();
        }
    }

    private static void acquireLocked(String pkg) {
        long now = SystemClock.uptimeMillis();
        if (!WmDaemon.PACKAGE.matcher(pkg).matches()) return;
        int uid = lookupUid(pkg);
        if (uid < 0) {
            System.out.println("keepalive skip pkg=" + pkg + " uid unavailable");
            return;
        }
        int origBucket = parseBucket(WmDaemon.sh("am get-standby-bucket " + pkg));
        boolean origInactive = WmDaemon.sh("am get-inactive " + pkg).contains("Idle=true");
        boolean tempAlready = tempWhitelisted(uid);
        boolean netAlready = netWhitelisted(uid);
        Lease l = new Lease();
        l.pkg = pkg;
        l.uid = uid;
        l.origBucket = origBucket;
        l.origInactive = origInactive;
        l.addedTemp = !tempAlready;
        l.addedNet = !netAlready;
        l.acquiredAt = now;
        l.lastSeen = now;
        l.lastRefresh = now;
        StringBuilder cmd = new StringBuilder();
        cmd.append("am set-standby-bucket ").append(pkg).append(" active; ");
        cmd.append("am set-inactive --user 0 ").append(pkg).append(" false; ");
        if (l.addedTemp) {
            cmd.append("cmd deviceidle tempwhitelist -u 0 -d ")
                    .append(TEMP_WHITELIST_MS).append(' ').append(pkg).append("; ");
        }
        if (l.addedNet) {
            cmd.append("cmd netpolicy add restrict-background-whitelist ").append(uid).append("; ");
        }
        WmDaemon.sh(cmd.toString());
        leases.put(pkg, l);
        saveStateLocked();
        System.out.println("keepalive acquire pkg=" + pkg + " uid=" + uid
                + " origBucket=" + origBucket + " origInactive=" + origInactive
                + " tempAdded=" + (l.addedTemp ? 1 : 0) + " netAdded=" + (l.addedNet ? 1 : 0));
    }

    private static void releaseLocked(Lease l, String reason) {
        StringBuilder cmd = new StringBuilder();
        String bucket = bucketName(l.origBucket);
        if (bucket != null) {
            cmd.append("am set-standby-bucket ").append(l.pkg).append(' ').append(bucket).append("; ");
        }
        cmd.append("am set-inactive --user 0 ").append(l.pkg).append(' ')
                .append(l.origInactive).append("; ");
        if (l.addedTemp) {
            cmd.append("cmd deviceidle tempwhitelist -u 0 -r ").append(l.pkg).append("; ");
        }
        if (l.addedNet) {
            cmd.append("cmd netpolicy remove restrict-background-whitelist ").append(l.uid).append("; ");
        }
        WmDaemon.sh(cmd.toString());
        leases.remove(l.pkg);
        saveStateLocked();
        System.out.println("keepalive release pkg=" + l.pkg + " uid=" + l.uid
                + " reason=" + reason + " origBucket=" + l.origBucket
                + " tempRemoved=" + (l.addedTemp ? 1 : 0) + " netRemoved=" + (l.addedNet ? 1 : 0));
    }

    private static int lookupUid(String pkg) {
        String out = WmDaemon.sh("cmd package list packages -U " + pkg);
        Matcher m = UID_RE.matcher(out);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    private static boolean tempWhitelisted(int uid) {
        return WmDaemon.sh("cmd deviceidle tempwhitelist").contains("UID=" + uid + ":");
    }

    private static boolean netWhitelisted(int uid) {
        String out = WmDaemon.sh("cmd netpolicy list restrict-background-whitelist");
        for (String tok : out.split("[^0-9]+")) {
            if (tok.isEmpty()) continue;
            try {
                if (Integer.parseInt(tok) == uid) return true;
            } catch (NumberFormatException ignored) {
            }
        }
        return false;
    }

    private static int parseBucket(String out) {
        Matcher m = Pattern.compile("\\b(10|20|30|40|45|50)\\b").matcher(out);
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    private static String bucketName(int bucket) {
        switch (bucket) {
            case 10: return "active";
            case 20: return "working_set";
            case 30: return "frequent";
            case 40: return "rare";
            case 45: return "restricted";
            default: return null;
        }
    }

    private static void saveStateLocked() {
        StringBuilder b = new StringBuilder();
        for (Lease l : leases.values()) {
            b.append(l.pkg).append('\t').append(l.uid).append('\t').append(l.origBucket)
                    .append('\t').append(l.origInactive).append('\t')
                    .append(l.addedTemp ? '1' : '0').append('\t')
                    .append(l.addedNet ? '1' : '0').append('\n');
        }
        try {
            if (b.length() == 0) {
                new File(STATE_FILE).delete();
                return;
            }
            try (FileOutputStream fos = new FileOutputStream(STATE_FILE, false);
                 OutputStreamWriter w = new OutputStreamWriter(fos, StandardCharsets.UTF_8)) {
                w.write(b.toString());
            }
        } catch (Throwable t) {
            System.out.println("keepalive state save: " + t);
        }
    }
}
