/*
 * wg-dnsproxyd: Per-UID transparent /dev/socket/dnsproxyd proxy for Android
 * kernel-mode split-tunnel WireGuard.
 *
 * - Non-tunneled UIDs (and all UIDs when no kernel WG tunnel is active) are
 *   transparently spliced to the original netd dnsproxyd socket with zero
 *   protocol alteration.
 * - Tunneled UIDs (auto-discovered from kernel ip rules pointing to the active
 *   WireGuard interface table) have getaddrinfo / gethostbyname / resnsend
 *   resolved strictly through the WireGuard interface (SO_BINDTODEVICE +
 *   tunnel source IP) against the tunnel DNS server, with Fail-Closed on
 *   upstream timeout and zero AAAA leak when the tunnel has no IPv6 default.
 */

#define _GNU_SOURCE
#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <net/if.h>
#include <netdb.h>
#include <netinet/in.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/mount.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

#define DNSPROXYD_PATH       "/dev/socket/dnsproxyd"
#define DNSPROXYD_PRIV_DIR   "/dev/socket/.wgdns_priv"
#define DNSPROXYD_ORIG_PATH  "/dev/socket/.wgdns_priv/dnsproxyd_orig"
#define DNSPROXYD_OUR_PATH   "/dev/socket/.wgdns_priv/wg_dnsproxyd.sock"
#define DNSPROXYD_STAGE_PATH "/dev/socket/.wgdns_stage"
#define CONFIG_PATH          "/data/adb/wg-dns-guard/config.conf"
#define STATUS_PATH          "/data/adb/wg-dns-guard/status.json"
#define LOG_PATH             "/data/adb/wg-dns-guard/daemon.log"

#define OIF_RULE_FILE        "/data/adb/wg-dns-guard/oif.rule"
#define OIF_RULE_PREF        11050
#define MAX_UID_RANGES 512
#define MAX_IPS        16
#define MAX_DNS_PKT    4096

typedef struct {
    uint32_t start;
    uint32_t end;
} uid_range_t;

typedef struct {
    bool active;
    bool has_ipv6_route;
    char wg_iface[32];
    char wg_src_ip[64];
    char upstream_dns[64];
    uint32_t route_table;
    uid_range_t ranges[MAX_UID_RANGES];
    size_t range_count;
} runtime_state_t;

typedef struct {
    char wg_iface_override[32];
    char upstream_dns_override[64];
    bool fail_closed;
    bool block_doh_bypass;
    int poll_sec;
    int dns_timeout_ms;
    bool debug_log;
} app_config_t;

static app_config_t g_cfg = {
    .wg_iface_override = "",
    .upstream_dns_override = "",
    .fail_closed = true,
    .block_doh_bypass = true,
    .poll_sec = 2,
    .dns_timeout_ms = 2500,
    .debug_log = false,
};

static pthread_rwlock_t g_state_lock = PTHREAD_RWLOCK_INITIALIZER;
static runtime_state_t g_state;
static volatile sig_atomic_t g_stop = 0;
static int g_listen_fd = -1;
static bool g_mounted = false;

static _Atomic uint64_t g_stat_tunneled = 0;
static _Atomic uint64_t g_stat_passthrough = 0;
static _Atomic uint64_t g_stat_fail_closed = 0;
static _Atomic uint64_t g_stat_blocked_aaaa = 0;
static _Atomic uint64_t g_stat_resnsend = 0;
static _Atomic uint64_t g_stat_errors = 0;

static pthread_mutex_t g_log_lock = PTHREAD_MUTEX_INITIALIZER;

static void log_msg(const char *level, const char *fmt, ...) {
    if (strcmp(level, "DBG") == 0 && !g_cfg.debug_log) return;
    pthread_mutex_lock(&g_log_lock);
    FILE *fp = fopen(LOG_PATH, "a");
    if (fp) {
        time_t now = time(NULL);
        struct tm tm_now;
        localtime_r(&now, &tm_now);
        char tbuf[32];
        strftime(tbuf, sizeof(tbuf), "%Y-%m-%d %H:%M:%S", &tm_now);
        fprintf(fp, "[%s] [%s] ", tbuf, level);
        va_list ap;
        va_start(ap, fmt);
        vfprintf(fp, fmt, ap);
        va_end(ap);
        fputc('\n', fp);
        fclose(fp);
    }
    pthread_mutex_unlock(&g_log_lock);
}

static void trim_ws(char *s) {
    char *p = s;
    while (*p && isspace((unsigned char)*p)) p++;
    if (p != s) memmove(s, p, strlen(p) + 1);
    size_t n = strlen(s);
    while (n > 0 && isspace((unsigned char)s[n - 1])) s[--n] = '\0';
}

static bool is_valid_ipv4(const char *s) {
    struct in_addr a;
    return s && s[0] && inet_pton(AF_INET, s, &a) == 1;
}

static bool is_valid_iface(const char *s) {
    if (!s || !s[0] || strlen(s) >= 16) return false;
    for (const char *p = s; *p; p++) {
        if (!isalnum((unsigned char)*p) && *p != '_' && *p != '-' && *p != '.') return false;
    }
    return true;
}

static void load_config(void) {
    FILE *fp = fopen(CONFIG_PATH, "r");
    if (!fp) return;
    char line[256];
    while (fgets(line, sizeof(line), fp)) {
        trim_ws(line);
        if (!line[0] || line[0] == '#') continue;
        char *eq = strchr(line, '=');
        if (!eq) continue;
        *eq = '\0';
        char *k = line, *v = eq + 1;
        trim_ws(k);
        trim_ws(v);
        if (strcmp(k, "WG_IFACE") == 0 && is_valid_iface(v)) {
            snprintf(g_cfg.wg_iface_override, sizeof(g_cfg.wg_iface_override), "%s", v);
        } else if (strcmp(k, "UPSTREAM_DNS") == 0 && is_valid_ipv4(v)) {
            snprintf(g_cfg.upstream_dns_override, sizeof(g_cfg.upstream_dns_override), "%s", v);
        } else if (strcmp(k, "FAIL_CLOSED") == 0) {
            g_cfg.fail_closed = (strcmp(v, "1") == 0 || strcasecmp(v, "true") == 0);
        } else if (strcmp(k, "BLOCK_DOH_BYPASS") == 0) {
            g_cfg.block_doh_bypass = (strcmp(v, "1") == 0 || strcasecmp(v, "true") == 0);
        } else if (strcmp(k, "POLL_SEC") == 0) {
            int x = atoi(v);
            if (x >= 1 && x <= 30) g_cfg.poll_sec = x;
        } else if (strcmp(k, "DNS_TIMEOUT_MS") == 0) {
            int x = atoi(v);
            if (x >= 500 && x <= 10000) g_cfg.dns_timeout_ms = x;
        } else if (strcmp(k, "DEBUG_LOG") == 0) {
            g_cfg.debug_log = (strcmp(v, "1") == 0 || strcasecmp(v, "true") == 0);
        }
    }
    fclose(fp);
}

static int run_cmd_capture(const char *cmd, char *out, size_t out_sz) {
    out[0] = '\0';
    FILE *fp = popen(cmd, "r");
    if (!fp) return -1;
    size_t used = 0;
    while (used + 1 < out_sz) {
        size_t n = fread(out + used, 1, out_sz - 1 - used, fp);
        if (n == 0) break;
        used += n;
    }
    out[used] = '\0';
    int st = pclose(fp);
    return WIFEXITED(st) ? WEXITSTATUS(st) : -1;
}

static void cleanup_bypass_firewall(void) {
    /* Priority alone does not prove ownership. Preserve other policy rules. */
    FILE *owner = fopen(OIF_RULE_FILE, "r");
    if (owner) {
        char iface[16], remove_cmd[192];
        unsigned table;
        if (fscanf(owner, "%15s %u", iface, &table) == 2 && is_valid_iface(iface) && table) {
            snprintf(remove_cmd, sizeof(remove_cmd),
                     "ip -4 rule del pref %d iif lo oif %s uidrange 0-0 lookup %u 2>/dev/null",
                     OIF_RULE_PREF, iface, table);
            (void)system(remove_cmd);
        }
        fclose(owner);
        unlink(OIF_RULE_FILE);
    }
    static const char *cmd =
        "while iptables -t filter -D OUTPUT -j WG_DNSGUARD 2>/dev/null; do :; done; "
        "iptables -t filter -F WG_DNSGUARD 2>/dev/null || true; "
        "iptables -t filter -F WG_DNSGUARD_DOH 2>/dev/null || true; "
        "iptables -t filter -F WG_DNSGUARD_UID 2>/dev/null || true; "
        "iptables -t filter -X WG_DNSGUARD 2>/dev/null || true; "
        "iptables -t filter -X WG_DNSGUARD_DOH 2>/dev/null || true; "
        "iptables -t filter -X WG_DNSGUARD_UID 2>/dev/null || true; "
        "while ip6tables -t filter -D OUTPUT -j WG_DNSGUARD6 2>/dev/null; do :; done; "
        "ip6tables -t filter -F WG_DNSGUARD6 2>/dev/null || true; "
        "ip6tables -t filter -F WG_DNSGUARD6_UID 2>/dev/null || true; "
        "ip6tables -t filter -X WG_DNSGUARD6 2>/dev/null || true; "
        "ip6tables -t filter -X WG_DNSGUARD6_UID 2>/dev/null || true";
    int rc = system(cmd);
    (void)rc;
}

static void apply_bypass_firewall(const runtime_state_t *st) {
    cleanup_bypass_firewall();
    if (!st->active || st->range_count == 0) return;

    /* Route root sockets explicitly bound to wg_iface (SO_BINDTODEVICE) into the WG table */
    {
        char rcmd[192];
        snprintf(rcmd, sizeof(rcmd),
                 "ip -4 rule add pref %d iif lo oif %s uidrange 0-0 lookup %u 2>/dev/null",
                 OIF_RULE_PREF, st->wg_iface, st->route_table);
        FILE *owner = fopen(OIF_RULE_FILE, "w");
        if (!owner) {
            log_msg("ERR", "cannot record owned DNS route");
            return;
        }
        int written = fprintf(owner, "%s %u\n", st->wg_iface, st->route_table);
        if (fclose(owner) || written <= 0 || system(rcmd) != 0) {
            unlink(OIF_RULE_FILE);
            log_msg("ERR", "cannot install DNS route");
            return;
        }
    }

    if (!g_cfg.block_doh_bypass) return;

    /*
     * Two-level fast filter chains (~118 rules instead of O(uids * ips)):
     * 99.9% of regular traffic never scans the UID table.
     */
    static const char *pub_doh_v4[] = {
        "1.1.1.1", "1.0.0.1", "8.8.8.8", "8.8.4.4", "9.9.9.9", "149.112.112.112",
        "223.5.5.5", "223.6.6.6", "119.29.29.29", "119.28.28.28",
        "1.12.12.12", "120.53.53.53", "203.107.1.1", "114.114.114.114"
    };

    FILE *f4 = popen("iptables-restore --noflush -w 2>/dev/null", "w");
    if (f4) {
        fprintf(f4, "*filter\n:WG_DNSGUARD - [0:0]\n:WG_DNSGUARD_DOH - [0:0]\n:WG_DNSGUARD_UID - [0:0]\n");
        if (st->upstream_dns[0]) {
            fprintf(f4, "-A WG_DNSGUARD -d %s/32 -p udp --dport 53 -j RETURN\n", st->upstream_dns);
            fprintf(f4, "-A WG_DNSGUARD -d %s/32 -p tcp --dport 53 -j RETURN\n", st->upstream_dns);
        }
        fprintf(f4, "-A WG_DNSGUARD -p tcp --dport 853 -j WG_DNSGUARD_UID\n");
        fprintf(f4, "-A WG_DNSGUARD -p udp --dport 853 -j WG_DNSGUARD_UID\n");
        fprintf(f4, "-A WG_DNSGUARD -p tcp --dport 443 -j WG_DNSGUARD_DOH\n");
        fprintf(f4, "-A WG_DNSGUARD -p udp --dport 443 -j WG_DNSGUARD_DOH\n");
        for (size_t j = 0; j < sizeof(pub_doh_v4) / sizeof(pub_doh_v4[0]); j++) {
            fprintf(f4, "-A WG_DNSGUARD_DOH -d %s/32 -j WG_DNSGUARD_UID\n", pub_doh_v4[j]);
        }
        for (size_t i = 0; i < st->range_count; i++) {
            uint32_t a = st->ranges[i].start, b = st->ranges[i].end;
            if (a == 0) continue;
            fprintf(f4, "-A WG_DNSGUARD_UID -m owner --uid-owner %u-%u -p tcp -j REJECT --reject-with tcp-reset\n", a, b);
            fprintf(f4, "-A WG_DNSGUARD_UID -m owner --uid-owner %u-%u -p udp -j REJECT\n", a, b);
        }
        fprintf(f4, "-I OUTPUT 1 -j WG_DNSGUARD\nCOMMIT\n");
        pclose(f4);
    }

    FILE *f6 = popen("ip6tables-restore --noflush -w 2>/dev/null", "w");
    if (f6) {
        fprintf(f6, "*filter\n:WG_DNSGUARD6 - [0:0]\n:WG_DNSGUARD6_UID - [0:0]\n");
        fprintf(f6, "-A WG_DNSGUARD6 -p udp --dport 53 -j WG_DNSGUARD6_UID\n");
        fprintf(f6, "-A WG_DNSGUARD6 -p tcp --dport 53 -j WG_DNSGUARD6_UID\n");
        fprintf(f6, "-A WG_DNSGUARD6 -p udp --dport 853 -j WG_DNSGUARD6_UID\n");
        fprintf(f6, "-A WG_DNSGUARD6 -p tcp --dport 853 -j WG_DNSGUARD6_UID\n");
        for (size_t i = 0; i < st->range_count; i++) {
            uint32_t a = st->ranges[i].start, b = st->ranges[i].end;
            if (a == 0) continue;
            fprintf(f6, "-A WG_DNSGUARD6_UID -m owner --uid-owner %u-%u -p tcp -j REJECT --reject-with tcp-reset\n", a, b);
            fprintf(f6, "-A WG_DNSGUARD6_UID -m owner --uid-owner %u-%u -p udp -j REJECT\n", a, b);
        }
        fprintf(f6, "-I OUTPUT 1 -j WG_DNSGUARD6\nCOMMIT\n");
        pclose(f6);
    }
}

static void write_status_json(const runtime_state_t *st) {
    char tmp[256];
    snprintf(tmp, sizeof(tmp), "%s.tmp", STATUS_PATH);
    FILE *fp = fopen(tmp, "w");
    if (!fp) return;
    fprintf(fp,
            "{\n"
            "  \"pid\": %d,\n"
            "  \"block_doh_bypass\": %s,\n"
            "  \"active\": %s,\n"
            "  \"wg_iface\": \"%s\",\n"
            "  \"wg_src_ip\": \"%s\",\n"
            "  \"upstream_dns\": \"%s\",\n"
            "  \"route_table\": %u,\n"
            "  \"has_ipv6_route\": %s,\n"
            "  \"managed_uid_ranges\": %zu,\n"
            "  \"fail_closed\": %s,\n"
            "  \"tunneled_queries\": %llu,\n"
            "  \"resnsend_queries\": %llu,\n"
            "  \"passthrough_queries\": %llu,\n"
            "  \"blocked_aaaa_queries\": %llu,\n"
            "  \"fail_closed_queries\": %llu,\n"
            "  \"errors\": %llu\n"
            "}\n",
            (int)getpid(),
            g_cfg.block_doh_bypass ? "true" : "false",
            st->active ? "true" : "false",
            st->wg_iface,
            st->wg_src_ip,
            st->upstream_dns,
            st->route_table,
            st->has_ipv6_route ? "true" : "false",
            st->range_count,
            g_cfg.fail_closed ? "true" : "false",
            (unsigned long long)g_stat_tunneled,
            (unsigned long long)g_stat_resnsend,
            (unsigned long long)g_stat_passthrough,
            (unsigned long long)g_stat_blocked_aaaa,
            (unsigned long long)g_stat_fail_closed,
            (unsigned long long)g_stat_errors);
    fclose(fp);
    rename(tmp, STATUS_PATH);
}

static bool states_equal(const runtime_state_t *a, const runtime_state_t *b) {
    if (a->active != b->active || a->has_ipv6_route != b->has_ipv6_route ||
        a->route_table != b->route_table || a->range_count != b->range_count)
        return false;
    if (strcmp(a->wg_iface, b->wg_iface) != 0 ||
        strcmp(a->wg_src_ip, b->wg_src_ip) != 0 ||
        strcmp(a->upstream_dns, b->upstream_dns) != 0)
        return false;
    if (a->range_count > 0 &&
        memcmp(a->ranges, b->ranges, a->range_count * sizeof(uid_range_t)) != 0)
        return false;
    return true;
}

static void probe_runtime_state(runtime_state_t *out) {
    memset(out, 0, sizeof(*out));
    char buf[65536];

    /* 1. Discover active WireGuard kernel interface */
    if (g_cfg.wg_iface_override[0]) {
        char cmd[128];
        snprintf(cmd, sizeof(cmd), "ip -d link show dev %s 2>/dev/null", g_cfg.wg_iface_override);
        if (run_cmd_capture(cmd, buf, sizeof(buf)) == 0 && strstr(buf, "wireguard") && strstr(buf, ",UP")) {
            snprintf(out->wg_iface, sizeof(out->wg_iface), "%s", g_cfg.wg_iface_override);
        }
    } else {
        if (run_cmd_capture("ip -d link show type wireguard 2>/dev/null", buf, sizeof(buf)) == 0) {
            /* Pick the first UP wireguard interface, preferring alias wgtunnel-* */
            char first_up[32] = "";
            char cur_if[32] = "";
            bool cur_up = false;
            char *save = NULL;
            for (char *ln = strtok_r(buf, "\n", &save); ln; ln = strtok_r(NULL, "\n", &save)) {
                if (isdigit((unsigned char)ln[0])) {
                    cur_if[0] = '\0';
                    cur_up = (strstr(ln, "<") && strstr(ln, "UP") != NULL);
                    char *c1 = strchr(ln, ':');
                    if (c1) {
                        c1++;
                        while (*c1 == ' ') c1++;
                        char *c2 = strpbrk(c1, ":@ ");
                        size_t len = c2 ? (size_t)(c2 - c1) : strlen(c1);
                        if (len > 0 && len < sizeof(cur_if)) {
                            memcpy(cur_if, c1, len);
                            cur_if[len] = '\0';
                            if (cur_up && !first_up[0] && is_valid_iface(cur_if)) {
                                snprintf(first_up, sizeof(first_up), "%s", cur_if);
                            }
                        }
                    }
                } else if (cur_up && cur_if[0] && strstr(ln, "alias wgtunnel-")) {
                    snprintf(out->wg_iface, sizeof(out->wg_iface), "%s", cur_if);
                    break;
                }
            }
            if (!out->wg_iface[0] && first_up[0]) {
                snprintf(out->wg_iface, sizeof(out->wg_iface), "%s", first_up);
            }
        }
    }
    if (!out->wg_iface[0]) return;

    /* 2. Extract IPv4 address of WG interface */
    {
        char cmd[128];
        snprintf(cmd, sizeof(cmd), "ip -4 -o addr show dev %s 2>/dev/null", out->wg_iface);
        if (run_cmd_capture(cmd, buf, sizeof(buf)) == 0) {
            char *p = strstr(buf, "inet ");
            if (p) {
                p += 5;
                char *sl = strpbrk(p, "/ \t\r\n");
                if (sl) *sl = '\0';
                if (is_valid_ipv4(p)) {
                    snprintf(out->wg_src_ip, sizeof(out->wg_src_ip), "%s", p);
                }
            }
        }
    }

    /* 3. Find routing table that has default dev <wg_iface> */
    if (run_cmd_capture("ip -4 route show table all 2>/dev/null", buf, sizeof(buf)) == 0) {
        char needle[64];
        snprintf(needle, sizeof(needle), "dev %s table ", out->wg_iface);
        char *save = NULL;
        for (char *ln = strtok_r(buf, "\n", &save); ln; ln = strtok_r(NULL, "\n", &save)) {
            if (strncmp(ln, "default ", 8) != 0) continue;
            char *p = strstr(ln, needle);
            if (p) {
                p += strlen(needle);
                unsigned long tbl = strtoul(p, NULL, 10);
                if (tbl > 0 && tbl <= 0xFFFFFFFFUL) {
                    out->route_table = (uint32_t)tbl;
                    break;
                }
            }
        }
    }
    if (out->route_table == 0) return;

    /* Check if IPv6 default route exists on WG table */
    {
        char cmd[128];
        snprintf(cmd, sizeof(cmd), "ip -6 route show table %u 2>/dev/null", out->route_table);
        if (run_cmd_capture(cmd, buf, sizeof(buf)) == 0) {
            char needle[64];
            snprintf(needle, sizeof(needle), "dev %s", out->wg_iface);
            if (strstr(buf, "default ") && strstr(buf, needle) && !strstr(buf, "unreachable default")) {
                out->has_ipv6_route = true;
            }
        }
    }

    /* 4. Parse ip -4 rule show for all uidrange rules pointing to out->route_table */
    if (run_cmd_capture("ip -4 rule show 2>/dev/null", buf, sizeof(buf)) == 0) {
        char tbl_needle[48];
        snprintf(tbl_needle, sizeof(tbl_needle), "lookup %u", out->route_table);
        char *save = NULL;
        for (char *ln = strtok_r(buf, "\n", &save); ln; ln = strtok_r(NULL, "\n", &save)) {
            const char *lookup = strstr(ln, tbl_needle);
            if (!lookup || isdigit((unsigned char)lookup[strlen(tbl_needle)])) continue;
            char *u = strstr(ln, "uidrange ");
            if (!u) continue;
            u += 9;
            unsigned long a = 0, b = 0;
            if (sscanf(u, "%lu-%lu", &a, &b) == 2 && a <= b && out->range_count < MAX_UID_RANGES) {
                if (a == 0 && b == 0) continue;
                out->ranges[out->range_count].start = (uint32_t)a;
                out->ranges[out->range_count].end = (uint32_t)b;
                out->range_count++;
            }
        }
    }
    if (out->range_count == 0) return;

    /* 5. Discover upstream DNS IPv4: config override -> iptables nat DNAT rule -> fail */
    if (g_cfg.upstream_dns_override[0]) {
        snprintf(out->upstream_dns, sizeof(out->upstream_dns), "%s", g_cfg.upstream_dns_override);
    } else if (run_cmd_capture("iptables -w 1 -t nat -S 2>/dev/null", buf, sizeof(buf)) == 0) {
        char *save = NULL;
        for (char *ln = strtok_r(buf, "\n", &save); ln; ln = strtok_r(NULL, "\n", &save)) {
            if (!strstr(ln, "--dport 53") || !strstr(ln, "--to-destination ")) continue;
            if (!strstr(ln, "WGKR_") && !strstr(ln, "WG_KRNL_DNS")) continue;
            char *p = strstr(ln, "--to-destination ");
            if (!p) continue;
            p += 17;
            char ip[64] = "";
            size_t i = 0;
            while (p[i] && p[i] != ':' && !isspace((unsigned char)p[i]) && i + 1 < sizeof(ip)) {
                ip[i] = p[i];
                i++;
            }
            ip[i] = '\0';
            if (is_valid_ipv4(ip)) {
                snprintf(out->upstream_dns, sizeof(out->upstream_dns), "%s", ip);
                break;
            }
        }
    }

    if (out->upstream_dns[0] && out->wg_src_ip[0]) {
        out->active = true;
    }
}

static bool is_uid_tunneled_locked(const runtime_state_t *st, uint32_t uid) {
    /* A known selected UID must not fall through to netd just because the
     * upstream rule is momentarily missing. With no UID policy, pass through. */
    if (uid == 0 || (!st->active && !g_cfg.fail_closed)) return false;
    for (size_t i = 0; i < st->range_count; i++) {
        if (uid >= st->ranges[i].start && uid <= st->ranges[i].end) return true;
    }
    return false;
}

/* ---------- Exact I/O Helpers ---------- */

static bool write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    while (len > 0) {
        ssize_t n = send(fd, p, len, MSG_NOSIGNAL);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        p += n;
        len -= (size_t)n;
    }
    return true;
}

static bool write_be32(int fd, uint32_t v) {
    uint32_t be = htonl(v);
    return write_all(fd, &be, 4);
}

static bool read_all(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    while (len > 0) {
        ssize_t n = recv(fd, p, len, 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return false;
        }
        if (n == 0) return false;
        p += n;
        len -= (size_t)n;
    }
    return true;
}

/* ---------- Passthrough Splice to Original netd ---------- */

static void splice_to_orig_netd(int cfd, const uint8_t *initial, size_t initial_len) {
    int ufd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (ufd < 0) return;

    struct timeval tv = {.tv_sec = 10, .tv_usec = 0};
    setsockopt(ufd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(ufd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", DNSPROXYD_ORIG_PATH);

    if (connect(ufd, (struct sockaddr *)&addr, sizeof(addr)) < 0) {
        close(ufd);
        return;
    }

    if (initial_len > 0 && !write_all(ufd, initial, initial_len)) {
        close(ufd);
        return;
    }

    struct pollfd pfds[2] = {
        {.fd = cfd, .events = POLLIN},
        {.fd = ufd, .events = POLLIN},
    };
    uint8_t buf[4096];
    bool c_eof = false, u_eof = false;

    while (!c_eof || !u_eof) {
        pfds[0].events = c_eof ? 0 : POLLIN;
        pfds[1].events = u_eof ? 0 : POLLIN;
        int rc = poll(pfds, 2, 10000);
        if (rc <= 0) break;

        if (!c_eof && (pfds[0].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t n = recv(cfd, buf, sizeof(buf), 0);
            if (n <= 0) {
                c_eof = true;
                shutdown(ufd, SHUT_WR);
            } else if (!write_all(ufd, buf, (size_t)n)) {
                break;
            }
        }
        if (!u_eof && (pfds[1].revents & (POLLIN | POLLHUP | POLLERR))) {
            ssize_t n = recv(ufd, buf, sizeof(buf), 0);
            if (n <= 0) {
                u_eof = true;
                shutdown(cfd, SHUT_WR);
            } else if (!write_all(cfd, buf, (size_t)n)) {
                break;
            }
        }
    }
    close(ufd);
}

/* ---------- Tunnel-Bound DNS Wire Transport (UDP with TCP TC=1 Fallback) ---------- */

/* Raw kernel connect/socket bypassing Android libnetd_client fwmarkd hook */
static int raw_connect(int fd, const struct sockaddr *addr, socklen_t len) {
    return (int)syscall(SYS_connect, fd, addr, len);
}

static ssize_t exchange_dns_tcp(const char *wg_iface, const char *wg_src_ip, const char *dns_ip,
                                const uint8_t *q, size_t qlen, uint8_t *resp, size_t resp_cap) {
    int fd = (int)syscall(SYS_socket, AF_INET, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -1;

    struct timeval tv = {.tv_sec = g_cfg.dns_timeout_ms / 1000,
                         .tv_usec = (g_cfg.dns_timeout_ms % 1000) * 1000};
    setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
    if (setsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, wg_iface, (socklen_t)(strlen(wg_iface) + 1)) < 0) {
        close(fd);
        return -1;
    }

    struct sockaddr_in src;
    memset(&src, 0, sizeof(src));
    src.sin_family = AF_INET;
    inet_pton(AF_INET, wg_src_ip, &src.sin_addr);
    if (bind(fd, (struct sockaddr *)&src, sizeof(src)) < 0) {
        close(fd);
        return -1;
    }

    struct sockaddr_in dst;
    memset(&dst, 0, sizeof(dst));
    dst.sin_family = AF_INET;
    dst.sin_port = htons(53);
    inet_pton(AF_INET, dns_ip, &dst.sin_addr);

    if (raw_connect(fd, (struct sockaddr *)&dst, sizeof(dst)) < 0) {
        close(fd);
        return -1;
    }

    uint16_t len_be = htons((uint16_t)qlen);
    if (!write_all(fd, &len_be, 2) || !write_all(fd, q, qlen)) {
        close(fd);
        return -1;
    }

    uint16_t rlen_be = 0;
    if (!read_all(fd, &rlen_be, 2)) {
        close(fd);
        return -1;
    }
    uint16_t rlen = ntohs(rlen_be);
    if (rlen == 0 || rlen > resp_cap || !read_all(fd, resp, rlen)) {
        close(fd);
        return -1;
    }
    close(fd);
    return (ssize_t)rlen;
}

static ssize_t exchange_dns_via_wg(const char *wg_iface, const char *wg_src_ip, const char *dns_ip,
                                   const uint8_t *q, size_t qlen, uint8_t *resp, size_t resp_cap) {
    if (qlen < 12 || qlen > MAX_DNS_PKT) return -1;
    if (!is_valid_iface(wg_iface) || !is_valid_ipv4(wg_src_ip) || !is_valid_ipv4(dns_ip)) {
        return -1;
    }

    for (int attempt = 0; attempt < 2; attempt++) {
        int fd = (int)syscall(SYS_socket, AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, 0);
        if (fd < 0) return -1;

        struct timeval tv = {.tv_sec = g_cfg.dns_timeout_ms / 1000,
                             .tv_usec = (g_cfg.dns_timeout_ms % 1000) * 1000};
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));
        if (setsockopt(fd, SOL_SOCKET, SO_BINDTODEVICE, wg_iface, (socklen_t)(strlen(wg_iface) + 1)) < 0) {
            close(fd);
            return -1;
        }

        struct sockaddr_in src;
        memset(&src, 0, sizeof(src));
        src.sin_family = AF_INET;
        inet_pton(AF_INET, wg_src_ip, &src.sin_addr);
        if (bind(fd, (struct sockaddr *)&src, sizeof(src)) < 0) {
            close(fd);
            return -1;
        }

        struct sockaddr_in dst;
        memset(&dst, 0, sizeof(dst));
        dst.sin_family = AF_INET;
        dst.sin_port = htons(53);
        inet_pton(AF_INET, dns_ip, &dst.sin_addr);

        if (raw_connect(fd, (struct sockaddr *)&dst, sizeof(dst)) < 0) {
            close(fd);
            continue;
        }
        if (send(fd, q, qlen, 0) != (ssize_t)qlen) {
            close(fd);
            continue;
        }
        ssize_t n = recv(fd, resp, resp_cap, 0);
        close(fd);
        if (n >= 12 && resp[0] == q[0] && resp[1] == q[1]) {
            /* TC (truncated) bit set -> retry over TCP 53 */
            if (resp[2] & 0x02) {
                ssize_t tn = exchange_dns_tcp(wg_iface, wg_src_ip, dns_ip, q, qlen, resp, resp_cap);
                if (tn >= 12) return tn;
            }
            return n;
        }
    }
    return -1;
}

/* ---------- Minimal Safe DNS Wire Builder & Parser (A + CNAME) ---------- */

static size_t build_dns_query_a(const char *host, uint16_t txid, uint8_t *out, size_t cap) {
    if (cap < 512) return 0;
    memset(out, 0, 12);
    out[0] = (uint8_t)(txid >> 8);
    out[1] = (uint8_t)(txid & 0xFF);
    out[2] = 0x01; /* RD = 1 */
    out[5] = 0x01; /* QDCOUNT = 1 */
    size_t pos = 12;

    const char *p = host;
    while (*p) {
        if (*p == '.') {
            p++;
            continue;
        }
        const char *dot = strchr(p, '.');
        size_t lab = dot ? (size_t)(dot - p) : strlen(p);
        if (lab == 0 || lab > 63 || pos + 1 + lab + 5 > cap) return 0;
        out[pos++] = (uint8_t)lab;
        memcpy(out + pos, p, lab);
        pos += lab;
        p += lab;
    }
    out[pos++] = 0x00;
    /* QTYPE = A (1), QCLASS = IN (1) */
    out[pos++] = 0x00;
    out[pos++] = 0x01;
    out[pos++] = 0x00;
    out[pos++] = 0x01;
    return pos;
}

static bool skip_dns_name(const uint8_t *pkt, size_t len, size_t *off) {
    size_t pos = *off;
    int jumps = 0;
    bool jumped = false;
    size_t end_pos = 0;

    while (pos < len) {
        uint8_t b = pkt[pos];
        if (b == 0) {
            pos++;
            *off = jumped ? end_pos : pos;
            return true;
        }
        if ((b & 0xC0) == 0xC0) {
            if (pos + 1 >= len || ++jumps > 16) return false;
            if (!jumped) {
                end_pos = pos + 2;
                jumped = true;
            }
            pos = ((size_t)(b & 0x3F) << 8) | pkt[pos + 1];
        } else if ((b & 0xC0) == 0) {
            pos += 1 + b;
            if (pos > len) return false;
        } else {
            return false;
        }
    }
    return false;
}

static bool decode_dns_name(const uint8_t *pkt, size_t len, size_t off, char *out, size_t cap) {
    size_t pos = off, w = 0;
    int jumps = 0;
    out[0] = '\0';

    while (pos < len) {
        uint8_t b = pkt[pos];
        if (b == 0) {
            if (w > 0 && out[w - 1] == '.') w--;
            out[w] = '\0';
            return true;
        }
        if ((b & 0xC0) == 0xC0) {
            if (pos + 1 >= len || ++jumps > 16) return false;
            pos = ((size_t)(b & 0x3F) << 8) | pkt[pos + 1];
        } else if ((b & 0xC0) == 0) {
            if (pos + 1 + b > len || w + b + 2 >= cap) return false;
            memcpy(out + w, pkt + pos + 1, b);
            w += b;
            out[w++] = '.';
            pos += 1 + b;
        } else {
            return false;
        }
    }
    return false;
}

static size_t parse_dns_a_answers(const uint8_t *pkt, size_t len,
                                  struct in_addr ips[MAX_IPS],
                                  char *cname_out, size_t cname_cap) {
    if (len < 12) return 0;
    uint8_t rcode = pkt[3] & 0x0F;
    if (rcode != 0) return 0;

    uint16_t qd = (uint16_t)((pkt[4] << 8) | pkt[5]);
    uint16_t an = (uint16_t)((pkt[6] << 8) | pkt[7]);
    size_t pos = 12;

    for (uint16_t i = 0; i < qd; i++) {
        if (!skip_dns_name(pkt, len, &pos) || pos + 4 > len) return 0;
        pos += 4;
    }

    size_t cnt = 0;
    for (uint16_t i = 0; i < an; i++) {
        if (!skip_dns_name(pkt, len, &pos) || pos + 10 > len) break;
        uint16_t rtype = (uint16_t)((pkt[pos] << 8) | pkt[pos + 1]);
        uint16_t rclass = (uint16_t)((pkt[pos + 2] << 8) | pkt[pos + 3]);
        uint16_t rdlen = (uint16_t)((pkt[pos + 8] << 8) | pkt[pos + 9]);
        pos += 10;
        if (pos + rdlen > len) break;

        if (rclass == 1 && rtype == 1 && rdlen == 4 && cnt < MAX_IPS) {
            memcpy(&ips[cnt], pkt + pos, 4);
            cnt++;
        } else if (rclass == 1 && rtype == 5 && cname_out && cname_cap > 0) {
            decode_dns_name(pkt, len, pos, cname_out, cname_cap);
        }
        pos += rdlen;
    }
    return cnt;
}

/* ---------- Base64 Decoder for resnsend ---------- */

static int b64_val(unsigned char c) {
    if (c >= 'A' && c <= 'Z') return c - 'A';
    if (c >= 'a' && c <= 'z') return c - 'a' + 26;
    if (c >= '0' && c <= '9') return c - '0' + 52;
    if (c == '+') return 62;
    if (c == '/') return 63;
    return -1;
}

static ssize_t b64_decode(const char *in, uint8_t *out, size_t cap) {
    size_t w = 0;
    int buf = 0, bits = 0;
    for (const char *p = in; *p; p++) {
        if (*p == '=' || isspace((unsigned char)*p)) continue;
        int v = b64_val((unsigned char)*p);
        if (v < 0) return -1;
        buf = (buf << 6) | v;
        bits += 6;
        if (bits >= 8) {
            bits -= 8;
            if (w >= cap) return -1;
            out[w++] = (uint8_t)((buf >> bits) & 0xFF);
        }
    }
    return (ssize_t)w;
}

/* ---------- Android dnsproxyd Response Writers (Verified against Android 16 netd) ---------- */

static void send_gai_error(int cfd, int32_t eai_err) {
    uint8_t pkt[12];
    memcpy(pkt, "401\0", 4);
    uint32_t len_be = htonl(4);
    memcpy(pkt + 4, &len_be, 4);
    memcpy(pkt + 8, &eai_err, 4);
    write_all(cfd, pkt, sizeof(pkt));
}

static uint16_t parse_service_port(const char *serv) {
    if (!serv || !serv[0] || strcmp(serv, "^") == 0) return 0;
    char *end = NULL;
    unsigned long p = strtoul(serv, &end, 10);
    if (end && *end == '\0' && p <= 65535) return (uint16_t)p;
    struct servent *se = getservbyname(serv, NULL);
    return se ? ntohs((uint16_t)se->s_port) : 0;
}

static bool write_gai_ipv4_entry(int cfd, struct in_addr ip, uint16_t port,
                                 int32_t socktype, int32_t proto, const char *canon) {
    struct sockaddr_in sin;
    memset(&sin, 0, sizeof(sin));
    sin.sin_family = AF_INET;
    sin.sin_port = htons(port);
    sin.sin_addr = ip;

    if (!write_be32(cfd, 1)) return false;           /* has_next = 1 */
    if (!write_be32(cfd, 0)) return false;           /* ai_flags = 0 */
    if (!write_be32(cfd, AF_INET)) return false;     /* ai_family = 2 */
    if (!write_be32(cfd, (uint32_t)socktype)) return false;
    if (!write_be32(cfd, (uint32_t)proto)) return false;
    if (!write_be32(cfd, sizeof(sin))) return false; /* ai_addrlen = 16 */
    if (!write_all(cfd, &sin, sizeof(sin))) return false;
    if (canon && canon[0]) {
        uint32_t clen = (uint32_t)(strlen(canon) + 1);
        if (!write_be32(cfd, clen) || !write_all(cfd, canon, clen)) return false;
    } else {
        if (!write_be32(cfd, 0)) return false;
    }
    return true;
}

static void handle_getaddrinfo(int cfd, const char *host, const char *serv,
                               int ai_flags, int ai_family, int ai_socktype, int ai_protocol,
                               const runtime_state_t *st, uint32_t caller_uid) {
    uint16_t port = parse_service_port(serv);

    /* Literal IPv4 or localhost handling without network RTT */
    struct in_addr lit4;
    if (strcmp(host, "^") == 0 || strcasecmp(host, "localhost") == 0) {
        inet_pton(AF_INET, "127.0.0.1", &lit4);
        write_all(cfd, "222\0", 4);
        int stype = ai_socktype ? ai_socktype : SOCK_STREAM;
        int proto = ai_protocol ? ai_protocol : (stype == SOCK_DGRAM ? IPPROTO_UDP : IPPROTO_TCP);
        write_gai_ipv4_entry(cfd, lit4, port, stype, proto, NULL);
        write_be32(cfd, 0);
        return;
    }
    if (inet_pton(AF_INET, host, &lit4) == 1) {
        write_all(cfd, "222\0", 4);
        if (ai_socktype == 0 && ai_protocol == 0) {
            write_gai_ipv4_entry(cfd, lit4, port, SOCK_DGRAM, IPPROTO_UDP, NULL);
            write_gai_ipv4_entry(cfd, lit4, port, SOCK_STREAM, IPPROTO_TCP, NULL);
        } else {
            int stype = ai_socktype ? ai_socktype : (ai_protocol == IPPROTO_UDP ? SOCK_DGRAM : SOCK_STREAM);
            int proto = ai_protocol ? ai_protocol : (stype == SOCK_DGRAM ? IPPROTO_UDP : IPPROTO_TCP);
            write_gai_ipv4_entry(cfd, lit4, port, stype, proto, NULL);
        }
        write_be32(cfd, 0);
        return;
    }
    struct in6_addr lit6;
    if (inet_pton(AF_INET6, host, &lit6) == 1) {
        /* Literal IPv6 -> return directly without external query */
        struct sockaddr_in6 sin6;
        memset(&sin6, 0, sizeof(sin6));
        sin6.sin6_family = AF_INET6;
        sin6.sin6_port = htons(port);
        sin6.sin6_addr = lit6;
        write_all(cfd, "222\0", 4);
        int stype = ai_socktype ? ai_socktype : SOCK_STREAM;
        int proto = ai_protocol ? ai_protocol : (stype == SOCK_DGRAM ? IPPROTO_UDP : IPPROTO_TCP);
        write_be32(cfd, 1);
        write_be32(cfd, 0);
        write_be32(cfd, AF_INET6);
        write_be32(cfd, (uint32_t)stype);
        write_be32(cfd, (uint32_t)proto);
        write_be32(cfd, sizeof(sin6));
        write_all(cfd, &sin6, sizeof(sin6));
        write_be32(cfd, 0);
        write_be32(cfd, 0);
        return;
    }

    /* Block pure IPv6 AAAA lookup when tunnel has no IPv6 route */
    if (ai_family == AF_INET6 && !st->has_ipv6_route) {
        g_stat_blocked_aaaa++;
        send_gai_error(cfd, EAI_NODATA);
        return;
    }

    uint8_t q[512], r[MAX_DNS_PKT];
    uint16_t txid = (uint16_t)((uintptr_t)q ^ (uint32_t)time(NULL) ^ caller_uid);
    size_t qlen = build_dns_query_a(host, txid, q, sizeof(q));
    if (qlen == 0) {
        send_gai_error(cfd, EAI_NONAME);
        return;
    }

    ssize_t rlen = exchange_dns_via_wg(st->wg_iface, st->wg_src_ip, st->upstream_dns,
                                       q, qlen, r, sizeof(r));
    if (rlen < 12) {
        g_stat_fail_closed++;
        log_msg("DBG", "uid=%u getaddrinfo(%s) upstream timeout -> Fail-Closed", caller_uid, host);
        send_gai_error(cfd, EAI_AGAIN);
        return;
    }

    struct in_addr ips[MAX_IPS];
    char cname[256] = "";
    size_t n_ips = parse_dns_a_answers(r, (size_t)rlen, ips, cname, sizeof(cname));
    g_stat_tunneled++;

    if (n_ips == 0) {
        send_gai_error(cfd, EAI_NODATA);
        return;
    }

    const char *canon = (ai_flags & AI_CANONNAME) ? (cname[0] ? cname : host) : NULL;
    write_all(cfd, "222\0", 4);
    if (ai_socktype == 0 && ai_protocol == 0) {
        for (size_t i = 0; i < n_ips; i++) {
            write_gai_ipv4_entry(cfd, ips[i], port, SOCK_DGRAM, IPPROTO_UDP, i == 0 ? canon : NULL);
        }
        for (size_t i = 0; i < n_ips; i++) {
            write_gai_ipv4_entry(cfd, ips[i], port, SOCK_STREAM, IPPROTO_TCP, NULL);
        }
    } else {
        int stype = ai_socktype ? ai_socktype : (ai_protocol == IPPROTO_UDP ? SOCK_DGRAM : SOCK_STREAM);
        int proto = ai_protocol ? ai_protocol : (stype == SOCK_DGRAM ? IPPROTO_UDP : IPPROTO_TCP);
        for (size_t i = 0; i < n_ips; i++) {
            write_gai_ipv4_entry(cfd, ips[i], port, stype, proto, i == 0 ? canon : NULL);
        }
    }
    write_be32(cfd, 0);
}

static void handle_gethostbyname(int cfd, const char *host, int af,
                                 const runtime_state_t *st, uint32_t caller_uid) {
    if (af == AF_INET6 && !st->has_ipv6_route) {
        g_stat_blocked_aaaa++;
        write_all(cfd, "401\0", 4);
        write_be32(cfd, 0);
        return;
    }

    uint8_t q[512], r[MAX_DNS_PKT];
    uint16_t txid = (uint16_t)((uintptr_t)q ^ (uint32_t)time(NULL) ^ caller_uid);
    size_t qlen = build_dns_query_a(host, txid, q, sizeof(q));
    if (qlen == 0) {
        write_all(cfd, "401\0", 4);
        write_be32(cfd, 0);
        return;
    }

    ssize_t rlen = exchange_dns_via_wg(st->wg_iface, st->wg_src_ip, st->upstream_dns,
                                       q, qlen, r, sizeof(r));
    if (rlen < 12) {
        g_stat_fail_closed++;
        write_all(cfd, "401\0", 4);
        write_be32(cfd, 0);
        return;
    }

    struct in_addr ips[MAX_IPS];
    char cname[256] = "";
    size_t n_ips = parse_dns_a_answers(r, (size_t)rlen, ips, cname, sizeof(cname));
    g_stat_tunneled++;

    if (n_ips == 0) {
        write_all(cfd, "401\0", 4);
        write_be32(cfd, 0);
        return;
    }

    const char *hname = cname[0] ? cname : host;
    uint32_t hlen = (uint32_t)(strlen(hname) + 1);
    write_all(cfd, "222\0", 4);
    write_be32(cfd, hlen);
    write_all(cfd, hname, hlen);
    write_be32(cfd, 0);       /* aliases end */
    write_be32(cfd, AF_INET); /* addrtype */
    write_be32(cfd, 4);       /* h_length */
    for (size_t i = 0; i < n_ips; i++) {
        uint8_t padded[16] = {0};
        memcpy(padded, &ips[i], 4);
        write_be32(cfd, 16);
        write_all(cfd, padded, 16);
    }
    write_be32(cfd, 0); /* addr list end */
}

static void handle_resnsend(int cfd, const char *b64_query,
                            const runtime_state_t *st, uint32_t caller_uid) {
    uint8_t q[MAX_DNS_PKT], r[MAX_DNS_PKT];
    ssize_t qlen = b64_decode(b64_query, q, sizeof(q));
    if (qlen < 12) {
        uint32_t hdr[2] = {htonl((uint32_t)(-EINVAL)), 0};
        write_all(cfd, hdr, sizeof(hdr));
        return;
    }

    ssize_t rlen = exchange_dns_via_wg(st->wg_iface, st->wg_src_ip, st->upstream_dns,
                                       q, (size_t)qlen, r, sizeof(r));
    if (rlen < 12) {
        g_stat_fail_closed++;
        log_msg("DBG", "uid=%u resnsend upstream timeout -> Fail-Closed", caller_uid);
        uint32_t hdr[2] = {htonl((uint32_t)(-ETIMEDOUT)), 0};
        write_all(cfd, hdr, sizeof(hdr));
        return;
    }

    g_stat_resnsend++;
    uint8_t out[8 + MAX_DNS_PKT];
    uint32_t rc_be = 0;
    uint32_t rl_be = htonl((uint32_t)rlen);
    memcpy(out, &rc_be, 4);
    memcpy(out + 4, &rl_be, 4);
    memcpy(out + 8, r, (size_t)rlen);
    write_all(cfd, out, 8 + (size_t)rlen);
}

/* ---------- Per-Connection Worker ---------- */

static void *client_worker(void *arg) {
    int cfd = (int)(intptr_t)arg;

    struct timeval tv = {.tv_sec = 8, .tv_usec = 0};
    setsockopt(cfd, SOL_SOCKET, SO_RCVTIMEO, &tv, sizeof(tv));
    setsockopt(cfd, SOL_SOCKET, SO_SNDTIMEO, &tv, sizeof(tv));

    struct ucred cred;
    socklen_t clen = sizeof(cred);
    uint32_t caller_uid = 0;
    if (getsockopt(cfd, SOL_SOCKET, SO_PEERCRED, &cred, &clen) == 0) {
        caller_uid = (uint32_t)cred.uid;
    }

    runtime_state_t st;
    pthread_rwlock_rdlock(&g_state_lock);
    st = g_state;
    bool tunneled = is_uid_tunneled_locked(&st, caller_uid);
    pthread_rwlock_unlock(&g_state_lock);

    if (!tunneled) {
        g_stat_passthrough++;
        splice_to_orig_netd(cfd, NULL, 0);
        close(cfd);
        return NULL;
    }

    /* Read null-terminated dnsproxyd command */
    uint8_t cmdbuf[4096];
    size_t used = 0;
    bool got_nul = false;
    while (used + 1 < sizeof(cmdbuf)) {
        ssize_t n = recv(cfd, cmdbuf + used, sizeof(cmdbuf) - 1 - used, 0);
        if (n <= 0) break;
        used += (size_t)n;
        if (memchr(cmdbuf, '\0', used) != NULL) {
            got_nul = true;
            break;
        }
    }
    if (!got_nul || used == 0) {
        close(cfd);
        return NULL;
    }
    cmdbuf[used] = '\0';
    const char *cmdline = (const char *)cmdbuf;

    if (strncmp(cmdline, "getaddrinfo ", 12) == 0) {
        char host[512] = "", serv[128] = "";
        int ai_flags = 0, ai_family = 0, ai_socktype = 0, ai_proto = 0;
        unsigned int netid = 0;
        if (sscanf(cmdline + 12, "%511s %127s %d %d %d %d %u",
                   host, serv, &ai_flags, &ai_family, &ai_socktype, &ai_proto, &netid) >= 6) {
            handle_getaddrinfo(cfd, host, serv, ai_flags, ai_family, ai_socktype, ai_proto,
                               &st, caller_uid);
            close(cfd);
            return NULL;
        }
    } else if (strncmp(cmdline, "gethostbyname ", 14) == 0) {
        unsigned int netid = 0;
        char host[512] = "";
        int af = AF_INET;
        if (sscanf(cmdline + 14, "%u %511s %d", &netid, host, &af) == 3) {
            handle_gethostbyname(cfd, host, af, &st, caller_uid);
            close(cfd);
            return NULL;
        }
    } else if (strncmp(cmdline, "resnsend ", 9) == 0) {
        unsigned int netid = 0, flags = 0;
        char b64[3500] = "";
        if (sscanf(cmdline + 9, "%u %u %3499s", &netid, &flags, b64) == 3) {
            handle_resnsend(cfd, b64, &st, caller_uid);
            close(cfd);
            return NULL;
        }
    } else if (strncmp(cmdline, "gethostbyaddr ", 14) == 0) {
        /* Suppress reverse PTR leak for tunneled UIDs */
        write_all(cfd, "401\0", 4);
        write_be32(cfd, 0);
        close(cfd);
        return NULL;
    }

    /* Non-network metadata commands (e.g. getdnsnetid) -> passthrough */
    g_stat_passthrough++;
    splice_to_orig_netd(cfd, cmdbuf, used);
    close(cfd);
    return NULL;
}

/* ---------- Watcher Thread ---------- */

static void *state_watcher(void *arg) {
    (void)arg;
    /* The initial state has already been applied before accepting queries. */
    runtime_state_t prev = g_state;
    unsigned missed_dns = 0;
    int tick = 0;

    while (!g_stop) {
        runtime_state_t cur;
        probe_runtime_state(&cur);
        /* netd and WG may briefly rebuild the NAT chains. Reuse only the
         * resolver address, never an old UID list, and never across tunnels.
         * After two missed polls a selected UID fails closed by default. */
        if (cur.active) {
            missed_dns = 0;
        } else if (g_cfg.fail_closed && prev.active && cur.range_count > 0 &&
                   !cur.upstream_dns[0] && cur.route_table == prev.route_table &&
                   strcmp(cur.wg_iface, prev.wg_iface) == 0 &&
                   strcmp(cur.wg_src_ip, prev.wg_src_ip) == 0 && missed_dns < 2) {
            missed_dns++;
            snprintf(cur.upstream_dns, sizeof(cur.upstream_dns), "%s", prev.upstream_dns);
            cur.active = true;
            log_msg("INF", "DNS rule temporarily absent; reusing tunnel resolver (%u/2)", missed_dns);
        }
        bool changed = !states_equal(&prev, &cur);
        if (changed) {
            pthread_rwlock_wrlock(&g_state_lock);
            g_state = cur;
            pthread_rwlock_unlock(&g_state_lock);
            apply_bypass_firewall(&cur);
            log_msg("INF", "state changed: active=%d iface=%s src=%s dns=%s table=%u ranges=%zu v6=%d",
                    cur.active, cur.wg_iface, cur.wg_src_ip, cur.upstream_dns,
                    cur.route_table, cur.range_count, cur.has_ipv6_route);
            prev = cur;
            write_status_json(&cur);
        } else if (++tick % 5 == 0) {
            write_status_json(&cur);
        }
        for (int i = 0; i < g_cfg.poll_sec * 10 && !g_stop; i++) {
            usleep(100000);
        }
    }
    return NULL;
}

/* ---------- Lifecycle & Clean Recovery ---------- */

static void restore_dnsproxyd(void) {
    if (g_mounted) {
        struct stat st_orig;
        if (stat(DNSPROXYD_ORIG_PATH, &st_orig) == 0) {
            unlink(DNSPROXYD_STAGE_PATH);
            if (link(DNSPROXYD_ORIG_PATH, DNSPROXYD_STAGE_PATH) == 0) {
                if (rename(DNSPROXYD_STAGE_PATH, DNSPROXYD_PATH) != 0) {
                    unlink(DNSPROXYD_STAGE_PATH);
                }
            }
        }
        g_mounted = false;
    }
    if (g_listen_fd >= 0) {
        close(g_listen_fd);
        g_listen_fd = -1;
    }
    unlink(DNSPROXYD_OUR_PATH);
    struct stat restored, original;
    if (stat(DNSPROXYD_PATH, &restored) == 0 && stat(DNSPROXYD_ORIG_PATH, &original) == 0 &&
        restored.st_dev == original.st_dev && restored.st_ino == original.st_ino) {
        unlink(DNSPROXYD_ORIG_PATH);
    } else {
        log_msg("ERR", "socket recovery pending; preserving original for supervisor");
    }
    unlink(DNSPROXYD_STAGE_PATH);
    rmdir(DNSPROXYD_PRIV_DIR);
    cleanup_bypass_firewall();
    log_msg("INF", "restored native /dev/socket/dnsproxyd cleanly");
}

static void on_signal(int sig) {
    (void)sig;
    g_stop = 1;
    if (g_listen_fd >= 0) shutdown(g_listen_fd, SHUT_RDWR);
}

static bool setup_dnsproxyd_intercept(void) {
    struct stat st_cur, st_orig;
    if (stat(DNSPROXYD_PATH, &st_cur) != 0) {
        log_msg("ERR", "native %s not found", DNSPROXYD_PATH);
        return false;
    }

    mkdir(DNSPROXYD_PRIV_DIR, 0700);
    chmod(DNSPROXYD_PRIV_DIR, 0700);

    /* Preserve original netd socket inode safely inside root-only dir (NEVER chmod orig inode!) */
    if (stat(DNSPROXYD_ORIG_PATH, &st_orig) != 0) {
        if (link(DNSPROXYD_PATH, DNSPROXYD_ORIG_PATH) != 0) {
            log_msg("ERR", "link(%s -> %s) failed: %s", DNSPROXYD_PATH, DNSPROXYD_ORIG_PATH, strerror(errno));
            return false;
        }
    }

    unlink(DNSPROXYD_OUR_PATH);
    int lfd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (lfd < 0) return false;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    snprintf(addr.sun_path, sizeof(addr.sun_path), "%s", DNSPROXYD_OUR_PATH);
    if (bind(lfd, (struct sockaddr *)&addr, sizeof(addr)) != 0 || listen(lfd, 256) != 0) {
        log_msg("ERR", "bind/listen %s failed: %s", DNSPROXYD_OUR_PATH, strerror(errno));
        close(lfd);
        return false;
    }

    /* Match exact Android dnsproxyd permissions (root:inet 0660) & SELinux file label */
    if (chown(DNSPROXYD_OUR_PATH, 0, 3003) != 0 ||
        chmod(DNSPROXYD_OUR_PATH, 0660) != 0 ||
        system("chcon u:object_r:dnsproxyd_socket:s0 " DNSPROXYD_OUR_PATH " 2>/dev/null") != 0) {
        log_msg("ERR", "could not prepare socket permissions; leaving native DNS intact");
        close(lfd);
        unlink(DNSPROXYD_OUR_PATH);
        return false;
    }

    /* Atomic same-tmpfs rename: immediately visible across ALL mount namespaces without restarting netd */
    if (rename(DNSPROXYD_OUR_PATH, DNSPROXYD_PATH) != 0) {
        log_msg("ERR", "rename(%s -> %s) failed: %s", DNSPROXYD_OUR_PATH, DNSPROXYD_PATH, strerror(errno));
        close(lfd);
        unlink(DNSPROXYD_OUR_PATH);
        return false;
    }

    g_listen_fd = lfd;
    g_mounted = true;
    log_msg("INF", "atomically intercepted %s (orig preserved at %s)", DNSPROXYD_PATH, DNSPROXYD_ORIG_PATH);
    return true;
}

int main(int argc, char **argv) {
    bool daemonize = false;
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "--version") == 0) {
            puts("wg-dnsproxyd 1.0.1");
            return 0;
        } else if (strcmp(argv[i], "-d") == 0 || strcmp(argv[i], "--daemon") == 0) {
            daemonize = true;
        }
    }

    if (daemonize) {
        if (daemon(0, 0) != 0) return 1;
        /* Close any inherited high FDs (>2) so callers (ADB/KSU) never hang */
        for (int fd = 3; fd < 64; fd++) close(fd);
    }

    signal(SIGPIPE, SIG_IGN);
    signal(SIGINT, on_signal);
    signal(SIGTERM, on_signal);

    umask(0077);
    mkdir("/data/adb/wg-dns-guard", 0700);
    int lock_fd = open("/data/adb/wg-dns-guard/daemon.lock",
                       O_RDWR | O_CREAT | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (lock_fd < 0 || flock(lock_fd, LOCK_EX | LOCK_NB) != 0) return 1;
    unlink(STATUS_PATH);
    load_config();

    /* Initial synchronous probe so rules are live before taking over socket */
    probe_runtime_state(&g_state);
    apply_bypass_firewall(&g_state);
    if (!setup_dnsproxyd_intercept()) {
        cleanup_bypass_firewall();
        return 1;
    }

    pthread_t watch_tid;
    if (pthread_create(&watch_tid, NULL, state_watcher, NULL) != 0) {
        restore_dnsproxyd();
        return 1;
    }
    pthread_rwlock_rdlock(&g_state_lock);
    write_status_json(&g_state);
    pthread_rwlock_unlock(&g_state_lock);

    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setdetachstate(&attr, PTHREAD_CREATE_DETACHED);
    pthread_attr_setstacksize(&attr, 128 * 1024);

    while (!g_stop) {
        int cfd = accept4(g_listen_fd, NULL, NULL, SOCK_CLOEXEC);
        if (cfd < 0) {
            if (errno == EINTR) continue;
            if (g_stop) break;
            g_stat_errors++;
            usleep(10000);
            continue;
        }
        pthread_t tid;
        if (pthread_create(&tid, &attr, client_worker, (void *)(intptr_t)cfd) != 0) {
            g_stat_errors++;
            close(cfd);
        }
    }

    pthread_attr_destroy(&attr);
    pthread_join(watch_tid, NULL);
    unlink(STATUS_PATH);
    restore_dnsproxyd();
    return 0;
}
