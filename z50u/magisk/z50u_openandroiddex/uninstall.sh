#!/system/bin/sh
# Cleanup when the module is removed. Does not uninstall the launcher app,
# and does not remove the OpenAndroidDeX wmd/watcher files outside its state dir.

STATE=/data/adb/z50u_openandroiddex
if [ -f "$STATE/daemon.pid" ]; then
    kill "$(cat "$STATE/daemon.pid" 2>/dev/null)" 2>/dev/null
fi
pids=$(ps -A -o USER,PID,ARGS 2>/dev/null \
    | grep 'openandroiddex.wmd.WmDaemon' | grep -v 'grep' | awk '$1 == "shell" { print $2 }')
[ -n "$pids" ] && kill $pids 2>/dev/null
rm -rf "$STATE"
exit 0