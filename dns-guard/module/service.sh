#!/system/bin/sh
# WG Kernel Split-DNS Guard - boot & watchdog launcher
MODDIR=${0%/*}
BIN="$MODDIR/bin/wg-dnsproxyd"
DATA_DIR="/data/adb/wg-dns-guard"
PID_FILE="$DATA_DIR/daemon.pid"
mkdir -p "$DATA_DIR"
chmod 700 "$DATA_DIR"

# Install default example config on first run (never overwrites user config)
if [ ! -f "$DATA_DIR/config.conf" ] && [ -f "$MODDIR/config.conf.example" ]; then
    cp "$MODDIR/config.conf.example" "$DATA_DIR/config.conf"
    chmod 600 "$DATA_DIR/config.conf"
fi

restore_native_socket() {
    if [ -S /dev/socket/.wgdns_priv/dnsproxyd_orig ]; then
        rm -f /dev/socket/.wgdns_stage
        ln /dev/socket/.wgdns_priv/dnsproxyd_orig /dev/socket/.wgdns_stage 2>/dev/null && \
            mv -f /dev/socket/.wgdns_stage /dev/socket/dnsproxyd 2>/dev/null || true
    fi
}

# Wait for netd dnsproxyd to appear on boot
(
    tries=0
    while [ ! -S /dev/socket/dnsproxyd ] && [ "$tries" -lt 60 ]; do
        sleep 1
        tries=$((tries + 1))
    done
    [ -S /dev/socket/dnsproxyd ] || exit 1

    # Ensure SELinux policy is active (for live hot-start as well as boot)
    if [ -x /data/adb/ksu/bin/ksud ] && [ -f "$MODDIR/sepolicy.rule" ]; then
        /data/adb/ksu/bin/ksud sepolicy apply "$MODDIR/sepolicy.rule" >/dev/null 2>&1 || true
    fi

    # Stop any prior instance cleanly
    if [ -f "$PID_FILE" ]; then
        old_pid=$(cat "$PID_FILE" 2>/dev/null)
        if [ -n "$old_pid" ] && kill -0 "$old_pid" 2>/dev/null; then
            kill -TERM "$old_pid" 2>/dev/null || true
            sleep 1
        fi
    fi

    # Watchdog loop: guarantees native /dev/socket/dnsproxyd is restored immediately on unexpected crash
    # Close inherited FDs > 2 so manual/ADB invocation returns immediately
    exec </dev/null >/dev/null 2>&1
    while [ ! -f "$MODDIR/disable" ] && [ ! -f "$MODDIR/remove" ]; do
        if command -v runcon >/dev/null 2>&1 && runcon u:r:wg_dnsguard_t:s0 true 2>/dev/null; then
            runcon u:r:wg_dnsguard_t:s0 "$BIN" </dev/null >/dev/null 2>&1 &
        else
            "$BIN" </dev/null >/dev/null 2>&1 &
        fi
        dpid=$!
        echo "$dpid" > "$PID_FILE"
        wait "$dpid"
        rc=$?
        restore_native_socket
        # Clean exit (SIGTERM/SIGINT) -> do not restart
        [ "$rc" -eq 0 ] && break
        sleep 3
    done
) </dev/null >/dev/null 2>&1 &
