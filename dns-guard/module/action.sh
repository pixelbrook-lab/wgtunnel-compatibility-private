#!/system/bin/sh
# KernelSU Manager Action button: show live status
STATUS="/data/adb/wg-dns-guard/status.json"
PID_FILE="/data/adb/wg-dns-guard/daemon.pid"
echo "=== WG Kernel Split-DNS Guard ==="
if [ -f "$PID_FILE" ] && kill -0 "$(cat "$PID_FILE" 2>/dev/null)" 2>/dev/null; then
    echo "Daemon: RUNNING (PID $(cat "$PID_FILE"))"
else
    echo "Daemon: STOPPED"
fi
[ -f "$STATUS" ] && cat "$STATUS" || echo "No status.json yet"
