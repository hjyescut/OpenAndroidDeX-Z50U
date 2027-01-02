package com.ccrstech.openandroiddex.wmd;

import android.util.Base64;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * v20.27: Wi-Fi network picker backend for the OAD taskbar's 网络 entry.
 *
 * <p>The launcher (uid 10534) cannot scan or connect: even {@code cmd wifi connect-network}
 * refuses the shell uid on MyOS 13 ("Uid 2000 does not have access"), while the same
 * command works as root. Every action therefore runs through {@code su -c} from this
 * daemon — exactly how oad-mouse / oad-kbd / oad-touch helpers are launched already.
 *
 * <p>Wire protocol (single-line and END-terminated forms; SSIDs/passphrases are base64
 * UTF-8 so spaces, quotes and CJK survive the ASCII line protocol):
 *
 * <pre>
 *   WIFI STATUS                          -> OK &lt;enabled 0|1&gt; &lt;b64ssid&gt; &lt;b64ip&gt;
 *   WIFI ON | OFF                        -> OK | ERR ...
 *   WIFI SCAN                            -> OK | ERR ...   (starts a scan; results via LIST)
 *   WIFI LIST                            -> WIFI &lt;b64ssid&gt; &lt;rssi&gt; &lt;freq&gt; &lt;sec&gt; &lt;saved&gt; &lt;connected&gt; ...
 *                                           END
 *   WIFI CONNECT &lt;b64ssid&gt; &lt;sec&gt; &lt;pass|-&gt; -> OK | ERR ...
 *   WIFI FORGET &lt;b64ssid&gt;              -> OK | ERR ...
 * </pre>
 *
 * sec is one of open|owe|wpa2|wpa3 (what {@code cmd wifi connect-network} takes).
 */
final class Wifi {

    private static final Object LOCK = new Object();
    private static final long CMD_TIMEOUT_MS = 12000L;

    private Wifi() {
    }

    static String b64(String s) {
        if (s == null) s = "";
        return Base64.encodeToString(s.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
    }

    static String unb64(String s) {
        if (s == null || s.isEmpty() || "-".equals(s)) return "";
        try {
            return new String(Base64.decode(s, Base64.NO_WRAP), StandardCharsets.UTF_8);
        } catch (Throwable t) {
            return s;
        }
    }

    /** Shell-quote one argument for /system/bin/sh. */
    private static String q(String s) {
        if (s == null) s = "";
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** Run one command as root (the daemon itself is uid 2000, like adb shell). */
    private static String root(String cmd) {
        Process p = null;
        try {
            p = new ProcessBuilder("su", "-c", cmd)
                    .redirectErrorStream(true).start();
            final Process proc = p;
            final StringBuilder out = new StringBuilder();
            Thread reader = new Thread(() -> {
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(proc.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) out.append(line).append('\n');
                } catch (Throwable ignored) {
                }
            }, "wifi-read");
            reader.setDaemon(true);
            reader.start();
            boolean done = proc.waitFor(CMD_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            if (!done) {
                try {
                    proc.destroyForcibly();
                } catch (Throwable ignored) {
                }
                return "ERR timeout";
            }
            reader.join(500L);
            return out.toString().trim();
        } catch (Throwable t) {
            if (p != null) {
                try {
                    p.destroyForcibly();
                } catch (Throwable ignored) {
                }
            }
            return "ERR " + t;
        }
    }

    private static final Pattern CONNECTED_SSID =
            Pattern.compile("Wifi is connected to \"(.*)\"\\s*$", Pattern.MULTILINE);
    private static final Pattern IP_FIELD =
            Pattern.compile("IP: /?([^,\\s]+)");
    private static final Pattern SCAN_ROW = Pattern.compile(
            "^\\s*[0-9a-fA-F:]{17}\\s+(\\d+)\\s+(-?\\d+)\\([^)]*\\)\\s+([0-9.]+)\\s+(.*?)\\s*(\\[[^\\n]*\\])\\s*$");
    private static final Pattern SAVED_ROW = Pattern.compile(
            "^\\s*(\\d+)\\s+(.+?)\\s+(open|owe|wpa2?-psk|wpa3-sae\\^?|wpa-psk|wpa3-sae|wpa2?-sae|sae|wpa2?|wpa3)\\s*$",
            Pattern.CASE_INSENSITIVE);

    static String statusLine() {
        synchronized (LOCK) {
            String out = root("cmd wifi status");
            if (out.startsWith("ERR")) return out;
            boolean enabled = out.contains("Wifi is enabled");
            String ssid = "";
            Matcher m = CONNECTED_SSID.matcher(out);
            if (m.find()) ssid = m.group(1).trim();
            String ip = "";
            if (!ssid.isEmpty()) {
                Matcher im = IP_FIELD.matcher(out);
                if (im.find()) ip = im.group(1).trim();
            }
            return "OK " + (enabled ? 1 : 0) + " " + b64(ssid) + " " + b64(ip);
        }
    }

    static String setEnabled(boolean on) {
        synchronized (LOCK) {
            String out = root("cmd wifi set-wifi-enabled " + (on ? "enabled" : "disabled"));
            if (out.startsWith("ERR")) return out;
            if (out.contains("Exception") || out.toLowerCase().contains("invalid")) {
                return "ERR " + oneLine(out);
            }
            return "OK";
        }
    }

    static String startScan() {
        synchronized (LOCK) {
            String out = root("cmd wifi start-scan");
            if (out.startsWith("ERR")) return out;
            if (out.contains("Exception") || out.toLowerCase().contains("invalid")) {
                return "ERR " + oneLine(out);
            }
            return "OK";
        }
    }

    private static final class Net {
        String ssid = "";
        int rssi = -127;
        int freq = 0;
        String sec = "open";
        boolean saved;
        boolean connected;
    }

    /** Merged scan + saved + connected list, one WIFI line per SSID, topmost-useful first. */
    static List<String> listLines() {
        synchronized (LOCK) {
            List<String> lines = new ArrayList<>();
            String statusOut = root("cmd wifi status");
            String scanOut = root("cmd wifi list-scan-results");
            String savedOut = root("cmd wifi list-networks");
            String connected = "";
            Matcher cm = CONNECTED_SSID.matcher(statusOut);
            if (cm.find()) connected = cm.group(1).trim();

            Map<String, String> savedSec = new HashMap<>();
            String savedTrim = savedOut == null ? "" : savedOut;
            for (String raw : savedTrim.split("\\r?\\n")) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("Network Id")) continue;
                Matcher sm = SAVED_ROW.matcher(raw);
                if (!sm.find()) continue;
                String ssid = sm.group(2).trim();
                String secRaw = sm.group(3).toLowerCase();
                if (ssid.isEmpty()) continue;
                savedSec.put(ssid, secRaw);
            }

            LinkedHashMap<String, Net> bySsid = new LinkedHashMap<>();
            for (String raw : (scanOut == null ? "" : scanOut).split("\\r?\\n")) {
                Matcher m = SCAN_ROW.matcher(raw);
                if (!m.find()) continue;
                String freq = m.group(1);
                int rssi;
                try {
                    rssi = Integer.parseInt(m.group(2));
                } catch (Throwable t) {
                    rssi = -127;
                }
                String ssid = m.group(4) == null ? "" : m.group(4).trim();
                if (ssid.isEmpty()) continue;
                String flags = m.group(5) == null ? "" : m.group(5);
                Net n = bySsid.get(ssid);
                if (n == null) {
                    n = new Net();
                    n.ssid = ssid;
                    bySsid.put(ssid, n);
                }
                if (rssi > n.rssi) {
                    n.rssi = rssi;
                    try {
                        n.freq = Integer.parseInt(freq);
                    } catch (Throwable ignored) {
                    }
                    n.sec = securityOf(flags, savedSec.get(ssid));
                }
                n.saved = savedSec.containsKey(ssid);
                n.connected = ssid.equals(connected);
            }
            // Saved networks that the latest scan did not surface (out of range / hidden):
            // still listed so the user can see them and reconnect after entering the password.
            for (Map.Entry<String, String> e : savedSec.entrySet()) {
                if (bySsid.containsKey(e.getKey())) continue;
                Net n = new Net();
                n.ssid = e.getKey();
                n.saved = true;
                n.connected = e.getKey().equals(connected);
                n.sec = securityOf("", e.getValue());
                bySsid.put(n.ssid, n);
            }
            List<Net> nets = new ArrayList<>(bySsid.values());
            nets.sort((a, b) -> {
                if (a.connected != b.connected) return a.connected ? -1 : 1;
                if (a.saved != b.saved) return a.saved ? -1 : 1;
                if (a.rssi != b.rssi) return Integer.compare(b.rssi, a.rssi);
                return a.ssid.compareToIgnoreCase(b.ssid);
            });
            int count = 0;
            for (Net n : nets) {
                if (count++ >= 60) break;
                lines.add("WIFI " + b64(n.ssid) + " " + n.rssi + " " + n.freq + " "
                        + n.sec + " " + (n.saved ? 1 : 0) + " " + (n.connected ? 1 : 0));
            }
            lines.add("END");
            return lines;
        }
    }

    /** Pick the connect-network security keyword from scan flags (and saved security). */
    private static String securityOf(String flags, String savedSec) {
        String f = flags == null ? "" : flags.toUpperCase();
        String s = savedSec == null ? "" : savedSec.toLowerCase();
        if (s.contains("wpa3") && !f.contains("WPA-PSK") && !f.contains("RSN-PSK")) {
            // saved as WPA3 only; a scan showing SAE-only agrees
            if (f.isEmpty() || f.contains("SAE")) return "wpa3";
        }
        if (f.contains("OWE") || s.startsWith("owe")) return "owe";
        if (f.contains("SAE") && !f.contains("-PSK")) return "wpa3";
        if (s.contains("wpa3") && !s.contains("wpa2") && !f.contains("PSK")) return "wpa3";
        if (f.contains("PSK") || f.contains("WPA") || f.contains("RSN")) return "wpa2";
        if (s.contains("wpa2") || s.contains("wpa-") || s.contains("sae")) return "wpa2";
        if (s.contains("wpa3")) return "wpa3";
        return "open";
    }

    static String connect(String b64Ssid, String secRaw, String b64Pass) {
        synchronized (LOCK) {
            String ssid = unb64(b64Ssid);
            String pass = unb64(b64Pass);
            if (ssid.isEmpty()) return "ERR empty ssid";
            String sec = secRaw == null ? "open" : secRaw.toLowerCase();
            if (!sec.equals("open") && !sec.equals("owe") && !sec.equals("wpa2")
                    && !sec.equals("wpa3")) {
                return "ERR bad security";
            }
            StringBuilder cmd = new StringBuilder("cmd wifi connect-network ")
                    .append(q(ssid)).append(' ').append(sec);
            if ((sec.equals("wpa2") || sec.equals("wpa3"))) {
                if (pass.isEmpty()) return "ERR passphrase required";
                cmd.append(' ').append(q(pass));
            }
            String out = root(cmd.toString());
            if (out.startsWith("ERR")) return out;
            String low = out.toLowerCase();
            if (out.contains("Exception") || low.contains("invalid") || low.contains("failed")
                    || low.contains("error")) {
                return "ERR " + oneLine(out);
            }
            return "OK " + b64Ssid;
        }
    }

    static String forget(String b64Ssid) {
        synchronized (LOCK) {
            String ssid = unb64(b64Ssid);
            if (ssid.isEmpty()) return "ERR empty ssid";
            String savedOut = root("cmd wifi list-networks");
            String id = null;
            for (String raw : (savedOut == null ? "" : savedOut).split("\\r?\\n")) {
                Matcher sm = SAVED_ROW.matcher(raw);
                if (!sm.find()) continue;
                if (ssid.equals(sm.group(2).trim())) {
                    id = sm.group(1);
                    break;
                }
            }
            if (id == null) return "ERR not saved";
            String out = root("cmd wifi forget-network " + id);
            if (out.startsWith("ERR")) return out;
            if (out.contains("Exception") || out.toLowerCase().contains("invalid")) {
                return "ERR " + oneLine(out);
            }
            return "OK";
        }
    }

    private static String oneLine(String s) {
        if (s == null) return "";
        String[] parts = s.trim().split("\\s+");
        StringBuilder b = new StringBuilder();
        for (String p : parts) {
            if (b.length() > 0) b.append(' ');
            b.append(p);
            if (b.length() > 120) break;
        }
        return b.toString();
    }
}
