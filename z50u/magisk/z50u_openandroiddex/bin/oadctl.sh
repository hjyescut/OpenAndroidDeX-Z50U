#!/system/bin/sh
# OpenAndroidDeX Z50U standalone controller (GPL-3.0-or-later).
# Runs as root from the Magisk module; starts the window daemon as uid 2000
# (shell), applies the permissions OpenAndroidDeX expects a PC to apply, and
# launches the desktop on an external display when one appears.

MODDIR=${MODDIR:-$(cd "$(dirname "$0")/.." 2>/dev/null && pwd)}
STATE=${OAD_STATE:-/data/adb/z50u_openandroiddex}
PKG=com.ccrstech.openandroiddex.launcher
ACTIVITY="$PKG/.LauncherActivity"
A11Y="$PKG/$PKG.CaptionService"
NOTIF="$PKG/$PKG.DexNotifications"
DAEMON_CLASS=com.ccrstech.openandroiddex.wmd.WmDaemon
DEX="$STATE/openandroiddex-wmd.dex"
PORT=7191

mkdir -p "$STATE"
chmod 755 "$STATE" 2>/dev/null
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
    touch "$STATE/wmd.log" 2>/dev/null
    chmod 666 "$STATE/wmd.log" 2>/dev/null
    log "starting wmd as uid 2000"
    su 2000 -c "cd /data/local/tmp && CLASSPATH=$DEX nohup /system/bin/app_process /system/bin $DAEMON_CLASS </dev/null >>$STATE/wmd.log 2>&1 &" >>"$STATE/oad.log" 2>&1
    n=0
    while [ "$n" -lt 5 ]; do
        sleep 1
        if is_wmd; then
            log "wmd started OK"
            return 0
        fi
        n=$((n + 1))
    done
    log "ERROR: wmd failed to start; see $STATE/wmd.log"
    return 1
}

stop_wmd() {
    killed=""
    for pid in $(pidof app_process 2>/dev/null); do
        cmd=$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null)
        case "$cmd" in
            *openandroiddex.wmd.WmDaemon*)
                kill "$pid" 2>/dev/null && killed="$killed $pid"
                ;;
        esac
    done
    if [ -n "$killed" ]; then
        log "wmd stopped (pids:$killed)"
    else
        log "wmd not running"
    fi
}

setup_permissions() {
    # 1. Hidden API policy: freeform window shaping calls setLaunchWindowingMode.
    settings put global hidden_api_policy 1 >/dev/null 2>&1 \
        && log "hidden_api_policy=1" || log "WARN: could not set hidden_api_policy"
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
    am start --user 0 --display "$display_id" \
        -a android.intent.action.MAIN -c android.intent.category.HOME \
        -n "$ACTIVITY" >>"$STATE/am.log" 2>&1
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
        for pair in $(list_displays); do
            id=${pair%% *}
            type=${pair#* }
            wanted_type "$type" || continue
            cur="$cur $id"
            case " $seen " in
                *" $id "*) ;;
                *)
                    log "display $id ($type) appeared"
                    setup_permissions
                    launch_display "$id"
                    ;;
            esac
        done
        # keep only displays still present, so a reconnect triggers a fresh launch
        new_seen=""
        for id in $seen; do
            case " $cur " in
                *" $id "*) new_seen="$new_seen $id" ;;
            esac
        done
        seen="$new_seen"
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
        found=0
        for pair in $(list_displays); do
            id=${pair%% *}
            type=${pair#* }
            if wanted_type "$type"; then
                launch_display "$id"
                found=1
                break
            fi
        done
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
