#!/system/bin/sh
# Sourced only by the installed module. daemon.pid is a hint, never authority.
BIN="$MODDIR/bin/wg-dnsproxyd"
DATA_DIR="/data/adb/wg-dns-guard"
PID_FILE="$DATA_DIR/daemon.pid"
STATUS="$DATA_DIR/status.json"
ERROR_FILE="$DATA_DIR/start.error"

guard_pid() {
    for p in $(cat "$PID_FILE" 2>/dev/null) $(pidof wg-dnsproxyd 2>/dev/null); do
        case "$p" in ''|*[!0-9]*|0|1) continue ;; esac
        [ "$(readlink "/proc/$p/exe" 2>/dev/null)" = "$BIN" ] || continue
        echo "$p"
        return 0
    done
    return 1
}

restore_native_socket() {
    original=/dev/socket/.wgdns_priv/dnsproxyd_orig
    [ -S "$original" ] || return 0
    [ ! /dev/socket/dnsproxyd -ef "$original" ] || return 0
    rm -f /dev/socket/.wgdns_stage
    ln "$original" /dev/socket/.wgdns_stage &&
        mv -f /dev/socket/.wgdns_stage /dev/socket/dnsproxyd
}

guard_ready() {
    [ -n "$1" ] &&
        [ -S /dev/socket/.wgdns_priv/dnsproxyd_orig ] &&
        [ -S /dev/socket/dnsproxyd ] &&
        [ ! /dev/socket/dnsproxyd -ef /dev/socket/.wgdns_priv/dnsproxyd_orig ] &&
        grep -q "\"pid\": $1," "$STATUS" 2>/dev/null
}
