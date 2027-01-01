#!/system/bin/sh
# Run once at late_start or from the app. The lock is held by the supervisor.
MODDIR=$(cd "$(dirname "$0")" && pwd -P) || exit 1
. "$MODDIR/guard-lib.sh" || exit 1
umask 077
mkdir -p "$DATA_DIR" && chmod 700 "$DATA_DIR" || exit 1

enabled() {
    [ ! -e "$MODDIR/disable" ] && [ ! -e "$MODDIR/remove" ]
}

fail_start() {
    printf '%s\n' "$1" > "$ERROR_FILE"
    exit 1
}

prepare_binary() {
    # A module manager may have normalized executable modes to 0644 again.
    [ -f "$BIN" ] && [ ! -L "$BIN" ] && [ ! -L "$MODDIR/bin" ] &&
        [ "$(stat -c %u "$BIN")" = 0 ] || fail_start invalid_binary
    [ -x "$BIN" ] || chmod 0755 "$BIN" || fail_start missing_execute
    [ -x "$BIN" ] || fail_start missing_execute
}

(
    enabled || exit 0
    exec 9>"$DATA_DIR/watchdog.lock" || fail_start lock_open
    command -v flock >/dev/null 2>&1 || fail_start lock_unavailable
    # Android mksh closes exec-allocated descriptors on execve. Pass fd 9
    # explicitly to flock so both the app's mksh and KernelSU's ash can lock.
    flock -n 9 9>&9 || exit 0
    guard_pid >/dev/null && exit 0
    rm -f "$PID_FILE" "$STATUS" "$ERROR_FILE"
    prepare_binary
    if [ ! -f "$DATA_DIR/config.conf" ]; then
        cp "$MODDIR/config.conf.example" "$DATA_DIR/config.conf" || fail_start config_copy
        chmod 600 "$DATA_DIR/config.conf" || fail_start config_mode
    fi

    tries=0
    while [ ! -S /dev/socket/dnsproxyd ] && [ "$tries" -lt 60 ]; do
        enabled || exit 0
        sleep 1
        tries=$((tries + 1))
    done
    [ -S /dev/socket/dnsproxyd ] || fail_start no_native_dns

    if [ -x /data/adb/ksu/bin/ksud ] && [ -f "$MODDIR/sepolicy.rule" ]; then
        /data/adb/ksu/bin/ksud sepolicy apply "$MODDIR/sepolicy.rule" >/dev/null 2>&1 || true
    fi
    # Do not start outside the module's domain when the transition is unavailable.
    command -v runcon >/dev/null 2>&1 && runcon u:r:wg_dnsguard_t:s0 true || fail_start domain_unavailable
    failures=0
    while enabled; do
        prepare_binary
        runcon u:r:wg_dnsguard_t:s0 "$BIN" 9>&- &
        child=$!
        n=0
        while [ "$n" -lt 60 ] && kill -0 "$child" 2>/dev/null; do
            if guard_ready "$child" && [ "$(readlink "/proc/$child/exe")" = "$BIN" ]; then
                printf '%s\n' "$child" > "$PID_FILE.tmp" && mv -f "$PID_FILE.tmp" "$PID_FILE"
                rm -f "$ERROR_FILE"
                break
            fi
            sleep 0.1
            n=$((n + 1))
        done
        if [ "$n" -ge 60 ]; then
            echo startup_timeout > "$ERROR_FILE"
            if [ "$(readlink "/proc/$child/exe")" = "$BIN" ]; then
                kill -TERM "$child" 2>/dev/null
            fi
        fi
        wait "$child"
        rc=$?
        rm -f "$PID_FILE" "$STATUS"
        restore_native_socket || fail_start restore_failed
        enabled || exit 0
        [ "$rc" -eq 0 ] && [ "$n" -lt 60 ] && exit 0
        failures=$((failures + 1))
        echo "daemon_exit_$rc" > "$ERROR_FILE"
        # Keep spontaneous crash recovery but stop a permanent exec failure loop.
        case "$rc" in 126|127) exit 1 ;; esac
        if [ "$failures" -lt 4 ]; then sleep 3; else sleep 30; fi
    done
) </dev/null >/dev/null 2>&1 &
