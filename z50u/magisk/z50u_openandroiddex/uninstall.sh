#!/system/bin/sh
# Cleanup when the module is removed. Does not uninstall the launcher app,
# and does not remove the OpenAndroidDeX wmd/watcher files outside its state dir.

STATE=/data/adb/z50u_openandroiddex
RUN=/data/local/tmp/z50u_openandroiddex
if [ -f "$STATE/daemon.pid" ]; then
    kill "$(cat "$STATE/daemon.pid" 2>/dev/null)" 2>/dev/null
fi
for pid in $(pidof app_process 2>/dev/null); do
    cmd=$(tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null)
    case "$cmd" in
        *openandroiddex.wmd.WmDaemon*) kill "$pid" 2>/dev/null ;;
    esac
done
rm -rf "$STATE" "$RUN"
exit 0