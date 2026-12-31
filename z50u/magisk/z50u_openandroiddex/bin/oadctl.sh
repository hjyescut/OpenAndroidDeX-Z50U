#!/system/bin/sh
# OpenAndroidDeX Z50U standalone controller (GPL-3.0-or-later).
# Runs as root from the Magisk module; starts the window daemon as uid 2000
# (shell), applies the permissions OpenAndroidDeX expects a PC to apply, and
# launches the desktop on an external display when one appears.

MODDIR=${MODDIR:-$(cd "$(dirname "$0")/.." 2>/dev/null && pwd)}
STATE=${OAD_STATE:-/data/adb/z50u_openandroiddex}
RUN=${OAD_RUN:-/data/local/tmp/z50u_openandroiddex}
PKG=com.ccrstech.openandroiddex.launcher
ACTIVITY="$PKG/.LauncherActivity"
A11Y="$PKG/$PKG.CaptionService"
NOTIF="$PKG/$PKG.DexNotifications"
DAEMON_CLASS=com.ccrstech.openandroiddex.wmd.WmDaemon
DEX="$RUN/openandroiddex-wmd.dex"
WMDLOG="$RUN/wmd.log"
PORT=7191

mkdir -p "$STATE" "$RUN"
chmod 755 "$STATE" "$RUN" 2>/dev/null
if [ -f "$STATE/oad.log" ] && [ "$(wc -c < "$STATE/oad.log" 2>/dev/null || echo 0)" -gt 524288 ]; then
    mv -f "$STATE/oad.log" "$STATE/oad.log.1" 2>/dev/null
fi

log() {
    echo "$(date '+%Y-%m-%d %H:%M:%S') $*"
}

load_config() {
    if [ ! -f "$STATE/config" ]; then
        cat > "$STATE/config" <<'EOF'
# Displays to auto-launch OpenAndroidDeX on. Android display types:
# EXTERNAL = HDMI / DisplayPort / USB-C monitor; WIFI = Miracast/cast;
# OVERLAY = developer overlay display (for testing); VIRTUAL = scrcpy/Olyvexis style.
WATCH_TYPES="EXTERNAL WIFI"
WATCH_POLL=2
EOF
    fi
    . "$STATE/config"
    case "$WATCH_TYPES" in "") WATCH_TYPES="EXTERNAL WIFI" ;; esac
    case "$WATCH_POLL" in ""|*[!0-9]*) WATCH_POLL=2 ;; esac
}

is_wmd() {
    # TCP probe instead of parsing ps: MyOS 13's toybox ps can abort on a
    # process with a very long argv (FORTIFY vsprintf), and PING also proves
    # the daemon is actually serving and running at uid 2000 (shell).
    printf 'PING\n' | toybox nc -w 1 127.0.0.1 "$PORT" 2>/dev/null | grep -q '^OK 2000'
}

start_wmd() {
    if is_wmd; then
        log "wmd already running (uid 2000)"
        return 0
    fi
    if [ -f "$MODDIR/openandroiddex-wmd.dex" ]; then
        cp -f "$MODDIR/openandroiddex-wmd.dex" "$DEX" 2>/dev/null
    fi
    if [ ! -f "$DEX" ]; then
        log "ERROR: wmd dex missing at $DEX (module package incomplete)"
        return 1
    fi
    chmod 644 "$DEX" 2>/dev/null
    # v11: root mouse-capture helper (dynamic PIE, built from z50u/mouse/oad-mouse.c).
    # wmd launches it only while keyboard/mouse focus is on the phone screen; copying
    # it on every start keeps the runtime copy in step with the module after updates.
    if [ -f "$MODDIR/bin/oad-mouse" ]; then
        cp -f "$MODDIR/bin/oad-mouse" "$RUN/oad-mouse" 2>/dev/null
        chmod 755 "$RUN/oad-mouse" 2>/dev/null
    fi
    # v20.5.5: root keyboard ESC watcher (non-grabbing; reports KEY_ESC to wmd).
    if [ -f "$MODDIR/bin/oad-kbd" ]; then
        cp -f "$MODDIR/bin/oad-kbd" "$RUN/oad-kbd" 2>/dev/null
        chmod 755 "$RUN/oad-kbd" 2>/dev/null
    fi
    touch "$WMDLOG" 2>/dev/null
    chmod 666 "$WMDLOG" 2>/dev/null
    log "starting wmd as uid 2000"
    su 2000 -c "cd /data/local/tmp && CLASSPATH=$DEX nohup /system/bin/app_process /system/bin $DAEMON_CLASS </dev/null >>$WMDLOG 2>&1 &" >>"$STATE/oad.log" 2>&1
    n=0
    while [ "$n" -lt 5 ]; do
        sleep 1
        if is_wmd; then
            log "wmd started OK"
            return 0
        fi
        n=$((n + 1))
    done
    log "ERROR: wmd failed to start; see $WMDLOG"
    return 1
}

stop_wmd() {
    # v20.2: do not read /proc/<pid>/cmdline through `tr '\0'`. On MyOS 13 toybox
    # tr can spin forever on NUL-separated proc cmdline (observed burning >80% CPU
    # and hanging stop-wmd). pgrep/pkill -f match the class name directly.
    killed=$(pgrep -f 'app_process.*openandroiddex.wmd.WmDaemon' 2>/dev/null | tr '\n' ' ')
    pkill -TERM -f 'app_process.*openandroiddex.wmd.WmDaemon' 2>/dev/null
    n=0
    while [ "$n" -lt 15 ] && pgrep -f 'app_process.*openandroiddex.wmd.WmDaemon' >/dev/null 2>&1; do
        sleep 0.2
        n=$((n + 1))
    done
    still=$(pgrep -f 'app_process.*openandroiddex.wmd.WmDaemon' 2>/dev/null | tr '\n' ' ')
    if [ -n "$still" ]; then
        pkill -KILL -f 'app_process.*openandroiddex.wmd.WmDaemon' 2>/dev/null
    fi
    if [ -n "$killed$still" ]; then
        log "wmd stopped (pids: $killed$still)"
    else
        log "wmd not running"
    fi
}

setup_permissions() {
    # 1. Hidden API policy: freeform window shaping calls setLaunchWindowingMode.
    settings put global hidden_api_policy 1 >/dev/null 2>&1 \
        && log "hidden_api_policy=1" || log "WARN: could not set hidden_api_policy"
    # 1b. Z50U: freeform windows on a secondary display ARE the system desktop
    #     mode. With this 0 the external display only supports fullscreen tasks:
    #     ActivityOptions.setLaunchWindowingMode(FREEFORM) is silently ignored,
    #     apps (Douyin / X浏览器 / our own cast) go fullscreen and portrait apps
    #     rotate the TV. Keep it 1. The 54 px framework DecorCaptionView that
    #     desktop mode wraps around our own desktop task is removed in-app by
    #     Z50UCompat.hideFreeformCaption(), so the taskbar stays flush at the
    #     bottom with no system nav bar inset (v8).
    settings put global force_desktop_mode_on_external_displays 1 >/dev/null 2>&1 \
        && log "force_desktop_mode_on_external_displays=1" \
        || log "WARN: could not set force_desktop_mode_on_external_displays"
    # 2. Draw over other apps (taskbar / app drawer overlays); MyOS 13 accepts the
    #    android: prefixed op name.
    if appops set "$PKG" android:system_alert_window allow >/dev/null 2>&1; then
        log "SYSTEM_ALERT_WINDOW allowed"
    elif appops set "$PKG" SYSTEM_ALERT_WINDOW allow >/dev/null 2>&1; then
        log "SYSTEM_ALERT_WINDOW allowed (fallback)"
    else
        log "WARN: could not grant SYSTEM_ALERT_WINDOW"
    fi
    # 3. Let the app repair hidden_api_policy itself on later launches.
    pm grant "$PKG" android.permission.WRITE_SECURE_SETTINGS >/dev/null 2>&1 \
        && log "WRITE_SECURE_SETTINGS granted" || log "WARN: WRITE_SECURE_SETTINGS not granted"
    pm grant "$PKG" android.permission.POST_NOTIFICATIONS >/dev/null 2>&1 || true
    dumpsys deviceidle whitelist +"$PKG" >/dev/null 2>&1 || true
    # 4. Accessibility service: on Android 13 it cannot draw custom captions
    #    (needs API 34) but it tracks windows so the taskbar Home button can
    #    minimise/restore windows.
    current=$(settings get secure enabled_accessibility_services 2>/dev/null)
    [ "$current" = "null" ] && current=""
    case ":$current:" in
        *":$A11Y:"*) ;;
        *)
            if [ -z "$current" ]; then new="$A11Y"; else new="$current:$A11Y"; fi
            settings put secure enabled_accessibility_services "$new" >/dev/null 2>&1 \
                && log "accessibility service enabled" || log "WARN: accessibility service not enabled"
            ;;
    esac
    settings put secure accessibility_enabled 1 >/dev/null 2>&1 || true
    # 5. Notification listener (desktop notification panel / media controls).
    cmd notification allow_listener "$NOTIF" >/dev/null 2>&1 \
        && log "notification listener allowed" || log "WARN: notification listener not allowed"
}

# MyOS 13 quirk: once a package was force-stopped (or its process died hard),
# writing enabled_accessibility_services while it is stopped does not bind the
# service when the activity is later started. Without CaptionService bound the
# taskbar falls back to an in-activity bar (MyOS hides app overlays on the
# secondary display). If the setting is present but the service is not in
# dumpsys accessibility's Bound services, toggle just our component once the
# app process is up; CaptionService.onServiceConnected then re-seats the bar.
ensure_a11y_bound() {
    enabled=$(settings get secure enabled_accessibility_services 2>/dev/null)
    [ "$enabled" = "null" ] && enabled=""
    case ":$enabled:" in
        *":$A11Y:"*) ;;
        *) return 0 ;;
    esac
    if dumpsys accessibility 2>/dev/null | grep -q 'label=Open Android DeX'; then
        return 0
    fi
    log "accessibility service enabled but not bound — rebinding"
    rest=$(printf '%s' "$enabled" | sed -e "s|$A11Y||" -e 's|::*|:|g' -e 's|^:||' -e 's|:$||')
    if [ -z "$rest" ]; then
        settings delete secure enabled_accessibility_services >/dev/null 2>&1
    else
        settings put secure enabled_accessibility_services "$rest" >/dev/null 2>&1
    fi
    settings put secure accessibility_enabled 0 >/dev/null 2>&1
    sleep 1
    settings put secure enabled_accessibility_services "$enabled" >/dev/null 2>&1
    settings put secure accessibility_enabled 1 >/dev/null 2>&1
    sleep 1
}

list_displays() {
    dumpsys display 2>/dev/null | grep 'mBaseDisplayInfo=DisplayInfo{' | while IFS= read -r line; do
        id=$(printf '%s\n' "$line" | sed -n 's/.*displayId \([0-9][0-9]*\).*/\1/p')
        type=$(printf '%s\n' "$line" | sed -n 's/.* type \([A-Za-z_]*\).*/\1/p')
        [ -n "$id" ] || continue
        [ "$id" -gt 0 ] 2>/dev/null || continue
        echo "$id $type"
    done
}

wanted_type() {
    for t in $WATCH_TYPES; do
        [ "$1" = "$t" ] && return 0
    done
    return 1
}

launch_display() {
    display_id="$1"
    log "launching $ACTIVITY on display $display_id"
    # Z50U/MyOS 13: `-a MAIN -c HOME` makes the singleTask launcher land on
    # display 0 instead of the requested secondary display; a plain explicit
    # component start lands on --display as expected.
    #
    # Do NOT append `>>$STATE/am.log` here: redirecting am's output straight
    # to a file under /data/adb on MyOS 13 makes the binder call fail with
    # "Failed transaction (2147483646)" (rc=2), while /dev/null, a pipe, or
    # /data/local/tmp work. Also tie stdin to /dev/null: called from the
    # `while read ... < displays.tmp` loops, am otherwise inherits that
    # regular file as stdin and fails the same way. Capture the output and
    # write a one-line summary.
    out=$(am start --user 0 --display "$display_id" -n "$ACTIVITY" </dev/null 2>&1)
    rc=$?
    summary=$(printf '%s\n' "$out" | tr '\n' ' ' | cut -c1-240)
    log "am start rc=$rc: $summary"
    sleep 2
    ensure_a11y_bound </dev/null
    return $rc
}

wmd_ping() {
    printf 'PING\n' | toybox nc -w 1 127.0.0.1 "$PORT" 2>/dev/null | head -n 1
}

status() {
    load_config
    echo "== OpenAndroidDeX Z50U status =="
    echo "package: $PKG"
    pm path "$PKG" >/dev/null 2>&1 && echo "installed: yes ($(dumpsys package "$PKG" | sed -n 's/.*versionName=//p' | head -n 1))" || echo "installed: NO"
    echo "hidden_api_policy: $(settings get global hidden_api_policy 2>/dev/null)"
    echo "overlay: $(appops get "$PKG" | grep -i 'SYSTEM_ALERT_WINDOW' | head -n 1)"
    echo "accessibility: $(settings get secure enabled_accessibility_services 2>/dev/null | tr ':' '\n' | grep -F "$A11Y" || echo 'not enabled')"
    echo "wmd: $(wmd_ping || echo 'not answering')"
    echo "watch_types: $WATCH_TYPES"
    echo "displays (id type):"
    list_displays
}

watch_loop() {
    seen=""
    log "watcher started (WATCH_TYPES=$WATCH_TYPES, poll=${WATCH_POLL}s)"
    while true; do
        cur=""
        # Read one `id type` pair per line. `for pair in $(list_displays)`
        # loses the line boundary and turns "2 OVERLAY" into two bogus pairs
        # ("2", "OVERLAY"), which made the watcher pass "OVERLAY" to
        # `am start --display` and fail every poll.
        list_displays > "$STATE/displays.tmp"
        while read -r id type; do
            [ -n "$id" ] || continue
            wanted_type "$type" || continue
            cur="$cur $id"
            case " $seen " in
                *" $id "*) ;;
                *)
                    log "display $id ($type) appeared"
                    # MyOS's settings/appops/pm wrappers also misbehave when
                    # they inherit the displays.tmp regular file as stdin.
                    setup_permissions </dev/null
                    launch_display "$id" </dev/null
                    ;;
            esac
        done < "$STATE/displays.tmp"
        # Every display still present stays known; one that vanished drops out
        # of `cur`, so a later reconnect triggers a fresh launch. (The old
        # prev-only filter never added new ids and relaunched every poll.)
        seen="$cur"
        sleep "$WATCH_POLL"
    done
}

case "$1" in
    daemon)
        load_config
        log "---- daemon start ----"
        setup_permissions
        start_wmd
        watch_loop
        ;;
    start-wmd) load_config; start_wmd ;;
    stop-wmd) stop_wmd ;;
    status) status ;;
    action)
        load_config
        status
        # An `am force-stop` (or a crash) clears enabled_accessibility_services
        # on MyOS 13; re-apply before launching so CaptionService hosts the
        # taskbar as an accessibility overlay.
        setup_permissions </dev/null
        found=0
        list_displays > "$STATE/displays.tmp"
        while read -r id type; do
            [ -n "$id" ] || continue
            if wanted_type "$type"; then
                launch_display "$id" </dev/null
                found=1
                break
            fi
        done < "$STATE/displays.tmp"
        if [ "$found" = "0" ]; then
            echo "no display of type [$WATCH_TYPES] found; edit $STATE/config to include OVERLAY for a test display"
        fi
        ;;
    setup) load_config; setup_permissions ;;
    *)
        echo "usage: $0 {daemon|status|action|setup|start-wmd|stop-wmd}"
        exit 2
        ;;
esac
