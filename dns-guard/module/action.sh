#!/system/bin/sh
MODDIR=$(cd "$(dirname "$0")" && pwd -P) || exit 1
. "$MODDIR/guard-lib.sh" || exit 1
echo "=== WG Kernel Split-DNS Guard ==="
if [ -e "$MODDIR/disable" ] || [ -e "$MODDIR/remove" ]; then
    echo "Module disabled or pending removal"
elif [ ! -x "$BIN" ]; then
    echo "Daemon not executable. Reinstall the current module."
elif pid=$(guard_pid) && guard_ready "$pid"; then
    echo "Daemon: RUNNING (PID $pid)"
    cat "$STATUS"
else
    echo "Daemon: NOT READY"
    if [ -s "$ERROR_FILE" ]; then cat "$ERROR_FILE"; fi
fi
