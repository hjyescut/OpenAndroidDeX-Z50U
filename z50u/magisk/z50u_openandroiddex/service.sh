#!/system/bin/sh
# Magisk late_start service: wait for Android, then start the OAD bridge.
# GPL-3.0-or-later (see module README / fork LICENSE).

MODDIR=${0%/*}
STATE=/data/adb/z50u_openandroiddex

mkdir -p "$STATE"
chmod 755 "$STATE" 2>/dev/null

# Z50 Ultra / MyOS only; harmless no-op on other phones if the zip is sideloaded.
case "$(getprop ro.build.display.id 2>/dev/null)" in
    *MyOS*) ;;
    *)
        echo "$(date '+%Y-%m-%d %H:%M:%S') not MyOS ($(getprop ro.build.display.id 2>/dev/null)), skipping" >> "$STATE/service.log"
        exit 0
        ;;
esac

# Wait for boot to complete before touching Settings/ActivityManager.
tries=0
while [ "$(getprop sys.boot_completed 2>/dev/null)" != "1" ] && [ "$tries" -lt 120 ]; do
    sleep 2
    tries=$((tries + 1))
done
# Let MyOS settle package manager / accessibility / display manager.
sleep 8

if [ -f "$STATE/daemon.pid" ]; then
    old=$(cat "$STATE/daemon.pid" 2>/dev/null)
    [ -n "$old" ] && kill "$old" 2>/dev/null
fi
( 
    while true; do
        MODDIR="$MODDIR" sh "$MODDIR/bin/oadctl.sh" daemon
        echo "$(date '+%Y-%m-%d %H:%M:%S') oadctl daemon exited — restarting in 3s"
        sleep 3
    done
) >> "$STATE/service.log" 2>&1 </dev/null &
echo $! > "$STATE/daemon.pid"
exit 0
