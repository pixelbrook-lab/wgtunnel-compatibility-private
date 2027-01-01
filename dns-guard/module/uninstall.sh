#!/system/bin/sh
# Cleanup on module uninstall
PID_FILE="/data/adb/wg-dns-guard/daemon.pid"
if [ -f "$PID_FILE" ]; then
    kill -TERM "$(cat "$PID_FILE" 2>/dev/null)" 2>/dev/null || true
    sleep 1
fi
if [ -S /dev/socket/.wgdns_priv/dnsproxyd_orig ]; then
    rm -f /dev/socket/.wgdns_stage
    ln /dev/socket/.wgdns_priv/dnsproxyd_orig /dev/socket/.wgdns_stage 2>/dev/null && \
        mv -f /dev/socket/.wgdns_stage /dev/socket/dnsproxyd 2>/dev/null || true
    rm -rf /dev/socket/.wgdns_priv /dev/socket/.wgdns_stage
fi
while ip -4 rule del pref 11050 2>/dev/null; do :; done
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
