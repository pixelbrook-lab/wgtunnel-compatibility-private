#!/system/bin/sh
# Only signal the process whose executable belongs to this module.
MODDIR=$(cd "$(dirname "$0")" && pwd -P) || exit 1
. "$MODDIR/guard-lib.sh" || exit 1
if pid=$(guard_pid); then
    kill -TERM "$pid" 2>/dev/null || true
    for i in 1 2 3 4 5 6 7 8 9 10; do
        guard_pid >/dev/null || break
        sleep 0.2
    done
fi
guard_pid >/dev/null && exit 1
restore_native_socket || exit 1
rm -f /dev/socket/.wgdns_priv/dnsproxyd_orig /dev/socket/.wgdns_priv/wg_dnsproxyd.sock
rmdir /dev/socket/.wgdns_priv 2>/dev/null || true
rm -f "$PID_FILE" "$STATUS" "$ERROR_FILE"
if [ -f "$DATA_DIR/oif.rule" ] && read -r iface table < "$DATA_DIR/oif.rule"; then
    case "$iface" in ''|*[!a-zA-Z0-9_.-]*) exit 1 ;; esac
    case "$table" in ''|*[!0-9]*) exit 1 ;; esac
    ip -4 rule del pref 11050 iif lo oif "$iface" uidrange 0-0 lookup "$table" 2>/dev/null || true
    rm -f "$DATA_DIR/oif.rule"
fi
while iptables -t filter -D OUTPUT -j WG_DNSGUARD 2>/dev/null; do :; done
iptables -t filter -F WG_DNSGUARD 2>/dev/null || true
iptables -t filter -F WG_DNSGUARD_DOH 2>/dev/null || true
iptables -t filter -F WG_DNSGUARD_UID 2>/dev/null || true
iptables -t filter -X WG_DNSGUARD 2>/dev/null || true
iptables -t filter -X WG_DNSGUARD_DOH 2>/dev/null || true
iptables -t filter -X WG_DNSGUARD_UID 2>/dev/null || true
while ip6tables -t filter -D OUTPUT -j WG_DNSGUARD6 2>/dev/null; do :; done
ip6tables -t filter -F WG_DNSGUARD6 2>/dev/null || true
ip6tables -t filter -F WG_DNSGUARD6_UID 2>/dev/null || true
ip6tables -t filter -X WG_DNSGUARD6 2>/dev/null || true
ip6tables -t filter -X WG_DNSGUARD6_UID 2>/dev/null || true
