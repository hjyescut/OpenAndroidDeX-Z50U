#!/system/bin/sh
# Magisk app Action button: show status and launch the desktop on an external
# display right now (same code path as the boot watcher).

MODDIR=${0%/*}
MODDIR="$MODDIR" sh "$MODDIR/bin/oadctl.sh" action