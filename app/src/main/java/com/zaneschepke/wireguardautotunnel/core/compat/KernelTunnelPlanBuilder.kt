package com.zaneschepke.wireguardautotunnel.core.compat

import com.wgtunnel.parser.ActivePeer
import com.wgtunnel.parser.Config
import com.wgtunnel.parser.InterfaceSection
import com.wgtunnel.parser.PeerSection

sealed interface KernelEligibility {
    data object Eligible : KernelEligibility

    data class Ineligible(val reason: String) : KernelEligibility
}

data class KernelTunnelRoutePlan(
    val interfaceName: String,
    val ipv4Addresses: List<String>,
    val ipv6Addresses: List<String>,
    val ipv4AllowedIps: List<String>,
    val ipv6AllowedIps: List<String>,
    val mtu: Int,
    val dnsIpv4: String?,
    val includedUidRanges: List<IntRange>,
    val excludedUidRanges: List<IntRange>,
) {
    val isAllowlist: Boolean
        get() = includedUidRanges.isNotEmpty()

    val hasIpv6Route: Boolean
        get() = ipv6Addresses.isNotEmpty() && ipv6AllowedIps.isNotEmpty()

    val localIpv4Host: String?
        get() = ipv4Addresses.firstOrNull()?.substringBefore('/')?.takeIf { it.isNotBlank() }
}

object KernelTunnelPlanBuilder {
    const val FWMARK_HEX = "0x01000000"
    const val FWMARK_MASK_HEX = "0x01000000"
    const val FWMARK_DEC = 0x01000000
    const val ROUTE_TABLE = 51820
    const val PREF_FWMARK_BYPASS = 12400
    const val PREF_UID_EXCLUDE = 12450
    const val PREF_UID_INCLUDE = 12500
    const val NETD_FALLBACK_PREF = 16000
    const val DNS_CHAIN = "WG_KRNL_DNS"
    const val POST_CHAIN = "WG_KRNL_POST"
    const val MSS_CHAIN = "WG_KRNL_MSS"
    const val BOOTSTRAP_HANDSHAKE_KEEPALIVE = 15
    const val DEFAULT_MTU_IPV4 = 1420
    const val DEFAULT_MTU_DUAL_STACK = 1280
    private const val APP_UID_MIN = 10000
    private const val APP_UID_MAX = 99999999

    private val interfaceNamePattern = Regex("^[a-zA-Z0-9_.-]{1,15}$")
    private val forbiddenInterfacePrefixes = listOf("tun", "ppp", "ipsec")
    private val ipv4LiteralPattern =
        Regex(
            "^(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}$",
        )
    private val ipv4CidrPattern =
        Regex(
            "^(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(?:\\.(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}/(?:3[0-2]|[12]?\\d)$",
        )
    private val ipv6CidrPattern = Regex("^[0-9a-fA-F:]+/(?:12[0-8]|1[01]\\d|[1-9]?\\d)$")

    fun checkEligibility(config: Config, outerConfig: Config?): KernelEligibility {
        if (outerConfig != null) {
            return KernelEligibility.Ineligible("Multi-hop tunnel requires userspace backend")
        }
        val iface = config.`interface`
        if (hasAmneziaExtensions(iface)) {
            return KernelEligibility.Ineligible(
                "AmneziaWG obfuscation requires userspace backend",
            )
        }
        if (config.peers.isEmpty()) {
            return KernelEligibility.Ineligible("No WireGuard peer configured")
        }
        val (ipv4Addrs, ipv6Addrs) = splitAddresses(iface.address)
        if (ipv4Addrs.isEmpty() && ipv6Addrs.isEmpty()) {
            return KernelEligibility.Ineligible("Missing tunnel interface address")
        }
        return KernelEligibility.Eligible
    }

    fun hasAmneziaExtensions(iface: InterfaceSection): Boolean =
        iface.jC != null ||
            iface.jMin != null ||
            iface.jMax != null ||
            iface.s1 != null ||
            iface.s2 != null ||
            iface.s3 != null ||
            iface.s4 != null ||
            !iface.h1.isNullOrBlank() ||
            !iface.h2.isNullOrBlank() ||
            !iface.h3.isNullOrBlank() ||
            !iface.h4.isNullOrBlank() ||
            !iface.i1.isNullOrBlank() ||
            !iface.i2.isNullOrBlank() ||
            !iface.i3.isNullOrBlank() ||
            !iface.i4.isNullOrBlank() ||
            !iface.i5.isNullOrBlank() ||
            !iface.headerProtectionKey.isNullOrBlank() ||
            !iface.contentPaddingAddition.isNullOrBlank()

    fun sanitizeInterfaceName(raw: String): String {
        val trimmed = raw.trim()
        val lower = trimmed.lowercase()
        val forbidden = lower == "lo" || forbiddenInterfacePrefixes.any { lower.startsWith(it) }
        return if (interfaceNamePattern.matches(trimmed) && !forbidden) {
            trimmed
        } else {
            CompatSettings.DEFAULT_KERNEL_INTERFACE_NAME
        }
    }

    fun candidateInterfaceNames(preferred: String): List<String> {
        val primary = sanitizeInterfaceName(preferred)
        return (listOf(primary) +
                CompatSettings.kernelInterfacePresets +
                listOf("rmnet_data11", "eth9"))
            .distinct()
    }

    fun splitAddresses(raw: String?): Pair<List<String>, List<String>> {
        val v4 = mutableListOf<String>()
        val v6 = mutableListOf<String>()
        raw.orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .forEach { token ->
                val normalized =
                    if ('/' in token) token else if (':' in token) "$token/128" else "$token/32"
                when {
                    ipv4CidrPattern.matches(normalized) -> v4 += normalized
                    ipv6CidrPattern.matches(normalized) -> v6 += normalized
                }
            }
        return v4 to v6
    }

    fun splitAllowedIps(peers: List<PeerSection>): Pair<List<String>, List<String>> {
        val v4 = linkedSetOf<String>()
        val v6 = linkedSetOf<String>()
        peers.forEach { peer ->
            peer.allowedIPs
                .orEmpty()
                .split(',')
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .forEach { token ->
                    val normalized =
                        if ('/' in token) token else if (':' in token) "$token/128" else "$token/32"
                    when {
                        ipv4CidrPattern.matches(normalized) -> v4 += normalized
                        ipv6CidrPattern.matches(normalized) -> v6 += normalized
                    }
                }
        }
        return v4.toList() to v6.toList()
    }

    fun firstIpv4Dns(rawDns: String?): String? =
        rawDns.orEmpty().split(',').map { it.trim() }.firstOrNull { ipv4LiteralPattern.matches(it) }

    fun mergeUidRanges(uids: Collection<Int>): List<IntRange> {
        val sorted = uids.filter { it >= 0 }.distinct().sorted()
        if (sorted.isEmpty()) return emptyList()
        val ranges = mutableListOf<IntRange>()
        var start = sorted.first()
        var end = start
        for (i in 1 until sorted.size) {
            val next = sorted[i]
            if (next == end + 1) {
                end = next
            } else {
                ranges += start..end
                start = next
                end = next
            }
        }
        ranges += start..end
        return ranges
    }

    fun formatEndpoint(host: String, port: Int): String =
        if (':' in host && !host.startsWith("[")) "[$host]:$port" else "$host:$port"

    fun buildWgSetConf(config: Config, resolvedEndpoints: Map<Int, String>): String = buildString {
        val iface = config.`interface`
        appendLine("[Interface]")
        appendLine("PrivateKey = ${iface.privateKey.trim()}")
        iface.listenPort?.takeIf { it in 1..65535 }?.let { appendLine("ListenPort = $it") }
        appendLine("FwMark = $FWMARK_DEC")
        config.peers.forEachIndexed { index, peer ->
            appendLine()
            appendLine("[Peer]")
            appendLine("PublicKey = ${peer.publicKey.trim()}")
            peer.presharedKey
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { appendLine("PresharedKey = $it") }
            val endpoint = resolvedEndpoints[index] ?: peer.endpoint?.trim()
            if (!endpoint.isNullOrBlank()) {
                appendLine("Endpoint = $endpoint")
            }
            val allowed =
                peer.allowedIPs
                    ?.split(',')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.joinToString(", ")
                    .orEmpty()
            if (allowed.isNotEmpty()) {
                appendLine("AllowedIPs = $allowed")
            }
            val configuredKeepalive =
                peer.persistentKeepalive?.trim()?.toIntOrNull()?.takeIf { it > 0 }
            // 若用户未配置 Keepalive，仅在启动阶段挂临时保活以触发首次握手，握手成功后由管理器自动归零以省电
            val effectiveKeepalive = configuredKeepalive ?: BOOTSTRAP_HANDSHAKE_KEEPALIVE
            appendLine("PersistentKeepalive = $effectiveKeepalive")
        }
    }

    fun peersWithoutConfiguredKeepalive(config: Config): Set<String> =
        config.peers
            .filter { (it.persistentKeepalive?.trim()?.toIntOrNull() ?: 0) <= 0 }
            .mapTo(linkedSetOf()) { it.publicKey.trim() }

    fun buildRoutePlan(
        interfaceName: String,
        config: Config,
        includedUids: Collection<Int>,
        excludedUids: Collection<Int>,
        fallbackDnsIpv4: String? = null,
    ): KernelTunnelRoutePlan {
        val iface = config.`interface`
        val (ipv4Addrs, ipv6Addrs) = splitAddresses(iface.address)
        val (ipv4Allowed, ipv6Allowed) = splitAllowedIps(config.peers)
        val defaultMtu = if (ipv6Addrs.isNotEmpty()) DEFAULT_MTU_DUAL_STACK else DEFAULT_MTU_IPV4
        val mtu = iface.mtu?.takeIf { it in 576..65535 } ?: defaultMtu
        val dnsIpv4 =
            firstIpv4Dns(iface.dns) ?: fallbackDnsIpv4?.takeIf { ipv4LiteralPattern.matches(it) }
        return KernelTunnelRoutePlan(
            interfaceName = sanitizeInterfaceName(interfaceName),
            ipv4Addresses = ipv4Addrs,
            ipv6Addresses = ipv6Addrs,
            ipv4AllowedIps = ipv4Allowed,
            ipv6AllowedIps = ipv6Allowed,
            mtu = mtu,
            dnsIpv4 = dnsIpv4,
            includedUidRanges = mergeUidRanges(includedUids),
            excludedUidRanges = mergeUidRanges(excludedUids),
        )
    }

    fun buildSetupScript(plan: KernelTunnelRoutePlan): String = buildString {
        val dev = plan.interfaceName
        appendLine("set -e")
        appendLine("ip addr flush dev $dev 2>/dev/null || true")
        plan.ipv4Addresses.forEach { cidr -> appendLine("ip -4 addr add $cidr dev $dev") }
        plan.ipv6Addresses.forEach { cidr -> appendLine("ip -6 addr add $cidr dev $dev") }
        appendLine("ip link set dev $dev mtu ${plan.mtu} up")
        appendLine("sysctl -w net.ipv4.conf.$dev.rp_filter=0 >/dev/null 2>&1 || true")
        appendLine("sysctl -w net.ipv4.conf.all.rp_filter=0 >/dev/null 2>&1 || true")

        appendLine("ip -4 route flush table $ROUTE_TABLE 2>/dev/null || true")
        appendLine("ip -6 route flush table $ROUTE_TABLE 2>/dev/null || true")
        plan.ipv4AllowedIps.forEach { cidr ->
            val target = if (cidr == "0.0.0.0/0") "default" else cidr
            appendLine("ip -4 route replace $target dev $dev table $ROUTE_TABLE")
        }
        if (plan.hasIpv6Route) {
            plan.ipv6AllowedIps.forEach { cidr ->
                val target = if (cidr == "::/0") "default" else cidr
                appendLine("ip -6 route replace $target dev $dev table $ROUTE_TABLE")
            }
        }

        appendCleanupRulesOnly(this)

        appendLine(
            "ip -4 rule add pref $PREF_FWMARK_BYPASS fwmark $FWMARK_HEX/$FWMARK_MASK_HEX goto $NETD_FALLBACK_PREF",
        )
        appendLine(
            "ip -6 rule add pref $PREF_FWMARK_BYPASS fwmark $FWMARK_HEX/$FWMARK_MASK_HEX goto $NETD_FALLBACK_PREF",
        )

        if (plan.isAllowlist) {
            plan.includedUidRanges.forEach { range ->
                val span = "${range.first}-${range.last}"
                appendLine(
                    "ip -4 rule add pref $PREF_UID_INCLUDE iif lo not fwmark $FWMARK_HEX/$FWMARK_MASK_HEX uidrange $span lookup $ROUTE_TABLE",
                )
                if (plan.hasIpv6Route) {
                    appendLine(
                        "ip -6 rule add pref $PREF_UID_INCLUDE iif lo not fwmark $FWMARK_HEX/$FWMARK_MASK_HEX uidrange $span lookup $ROUTE_TABLE",
                    )
                } else {
                    appendLine(
                        "ip -6 rule add pref $PREF_UID_INCLUDE iif lo not fwmark $FWMARK_HEX/$FWMARK_MASK_HEX uidrange $span unreachable",
                    )
                }
            }
        } else {
            plan.excludedUidRanges.forEach { range ->
                val span = "${range.first}-${range.last}"
                appendLine(
                    "ip -4 rule add pref $PREF_UID_EXCLUDE iif lo uidrange $span goto $NETD_FALLBACK_PREF",
                )
                appendLine(
                    "ip -6 rule add pref $PREF_UID_EXCLUDE iif lo uidrange $span goto $NETD_FALLBACK_PREF",
                )
            }
            val allAppsSpan = "$APP_UID_MIN-$APP_UID_MAX"
            appendLine(
                "ip -4 rule add pref $PREF_UID_INCLUDE iif lo not fwmark $FWMARK_HEX/$FWMARK_MASK_HEX uidrange $allAppsSpan lookup $ROUTE_TABLE",
            )
            if (plan.hasIpv6Route) {
                appendLine(
                    "ip -6 rule add pref $PREF_UID_INCLUDE iif lo not fwmark $FWMARK_HEX/$FWMARK_MASK_HEX uidrange $allAppsSpan lookup $ROUTE_TABLE",
                )
            } else {
                appendLine(
                    "ip -6 rule add pref $PREF_UID_INCLUDE iif lo not fwmark $FWMARK_HEX/$FWMARK_MASK_HEX uidrange $allAppsSpan unreachable",
                )
            }
        }

        // 源地址 SNAT：确保 DNAT 或网络切换后经隧道发出的 IPv4 包始终携带合法隧道源 IP
        plan.localIpv4Host?.let { srcIp ->
            appendLine("iptables -t nat -N $POST_CHAIN")
            appendLine("iptables -t nat -A $POST_CHAIN -o $dev -j SNAT --to-source $srcIp")
            appendLine("iptables -t nat -I POSTROUTING 1 -j $POST_CHAIN")
        }

        // 按 UID 精准劫持明文 DNS（仅作用于走隧道的 UID，零影响直连应用）
        plan.dnsIpv4?.let { dnsIp ->
            appendLine("iptables -t nat -N $DNS_CHAIN")
            if (plan.isAllowlist) {
                plan.includedUidRanges.forEach { range ->
                    val span = "${range.first}-${range.last}"
                    appendLine(
                        "iptables -t nat -A $DNS_CHAIN -m owner --uid-owner $span -p udp --dport 53 -j DNAT --to-destination $dnsIp:53",
                    )
                    appendLine(
                        "iptables -t nat -A $DNS_CHAIN -m owner --uid-owner $span -p tcp --dport 53 -j DNAT --to-destination $dnsIp:53",
                    )
                }
            } else {
                plan.excludedUidRanges.forEach { range ->
                    val span = "${range.first}-${range.last}"
                    appendLine("iptables -t nat -A $DNS_CHAIN -m owner --uid-owner $span -j RETURN")
                }
                val allAppsSpan = "$APP_UID_MIN-$APP_UID_MAX"
                appendLine(
                    "iptables -t nat -A $DNS_CHAIN -m owner --uid-owner $allAppsSpan -p udp --dport 53 -j DNAT --to-destination $dnsIp:53",
                )
                appendLine(
                    "iptables -t nat -A $DNS_CHAIN -m owner --uid-owner $allAppsSpan -p tcp --dport 53 -j DNAT --to-destination $dnsIp:53",
                )
            }
            appendLine("iptables -t nat -I OUTPUT 1 -j $DNS_CHAIN")
        }

        // TCP MSS Clamping，避免移动网络与隧道封装下的 PMTUD 黑洞
        appendLine("iptables -t mangle -N $MSS_CHAIN")
        appendLine(
            "iptables -t mangle -A $MSS_CHAIN -o $dev -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu",
        )
        appendLine("iptables -t mangle -I POSTROUTING 1 -j $MSS_CHAIN")
        appendLine("(ip6tables -t mangle -N $MSS_CHAIN 2>/dev/null || true)")
        appendLine(
            "(ip6tables -t mangle -A $MSS_CHAIN -o $dev -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu 2>/dev/null || true)",
        )
        appendLine("(ip6tables -t mangle -I POSTROUTING 1 -j $MSS_CHAIN 2>/dev/null || true)")
    }

    fun buildTeardownScript(interfaceName: String?): String = buildString {
        appendCleanupRulesOnly(this)
        appendLine("ip -4 route flush table $ROUTE_TABLE 2>/dev/null || true")
        appendLine("ip -6 route flush table $ROUTE_TABLE 2>/dev/null || true")
        interfaceName?.let(::sanitizeInterfaceName)?.let { dev ->
            appendLine(
                "if ip -d link show dev $dev 2>/dev/null | grep -q 'wireguard'; then ip link del dev $dev 2>/dev/null || true; fi",
            )
        }
    }

    private fun appendCleanupRulesOnly(sb: StringBuilder) {
        sb.appendLine(
            "for p in $PREF_FWMARK_BYPASS $PREF_UID_EXCLUDE $PREF_UID_INCLUDE; do " +
                "while ip -4 rule del pref \$p 2>/dev/null; do :; done; " +
                "while ip -6 rule del pref \$p 2>/dev/null; do :; done; " +
                "done",
        )
        sb.appendLine("while iptables -t nat -D OUTPUT -j $DNS_CHAIN 2>/dev/null; do :; done")
        sb.appendLine("iptables -t nat -F $DNS_CHAIN 2>/dev/null || true")
        sb.appendLine("iptables -t nat -X $DNS_CHAIN 2>/dev/null || true")
        sb.appendLine("while iptables -t nat -D POSTROUTING -j $POST_CHAIN 2>/dev/null; do :; done")
        sb.appendLine("iptables -t nat -F $POST_CHAIN 2>/dev/null || true")
        sb.appendLine("iptables -t nat -X $POST_CHAIN 2>/dev/null || true")
        sb.appendLine(
            "while iptables -t mangle -D POSTROUTING -j $MSS_CHAIN 2>/dev/null; do :; done",
        )
        sb.appendLine("iptables -t mangle -F $MSS_CHAIN 2>/dev/null || true")
        sb.appendLine("iptables -t mangle -X $MSS_CHAIN 2>/dev/null || true")
        sb.appendLine(
            "while ip6tables -t mangle -D POSTROUTING -j $MSS_CHAIN 2>/dev/null; do :; done",
        )
        sb.appendLine("ip6tables -t mangle -F $MSS_CHAIN 2>/dev/null || true")
        sb.appendLine("ip6tables -t mangle -X $MSS_CHAIN 2>/dev/null || true")
    }

    fun parseWgDump(dumpOutput: String, configuredPeers: List<PeerSection>): List<ActivePeer> {
        val byKey = configuredPeers.associateBy { it.publicKey.trim() }
        val lines =
            dumpOutput.lineSequence().map { it.trimEnd('\r') }.filter { it.isNotBlank() }.toList()
        if (lines.size <= 1) {
            return configuredPeers.map { peer ->
                ActivePeer(
                    publicKey = peer.publicKey,
                    allowedIPs = peer.allowedIPs,
                    endpoint = peer.endpoint,
                    presharedKey = peer.presharedKey,
                    persistentKeepalive = peer.persistentKeepalive,
                )
            }
        }
        return lines.drop(1).mapNotNull { line ->
            val cols = line.split('\t')
            if (cols.size < 8) return@mapNotNull null
            val pubKey = cols[0].trim()
            val configured = byKey[pubKey]
            val psk =
                cols[1].trim().takeUnless { it == "(none)" || it.isEmpty() }
                    ?: configured?.presharedKey
            val endpoint =
                cols[2].trim().takeUnless { it == "(none)" || it.isEmpty() } ?: configured?.endpoint
            val allowed =
                cols[3].trim().takeUnless { it == "(none)" || it.isEmpty() }
                    ?: configured?.allowedIPs
            val handshakeSec = cols[4].trim().toLongOrNull()?.takeIf { it > 0L }
            val rxBytes = cols[5].trim().toLongOrNull() ?: 0L
            val txBytes = cols[6].trim().toLongOrNull() ?: 0L
            val keepalive =
                cols[7].trim().takeUnless { it == "off" || it.isEmpty() }
                    ?: configured?.persistentKeepalive
            ActivePeer(
                publicKey = pubKey,
                allowedIPs = allowed,
                endpoint = endpoint,
                presharedKey = psk,
                persistentKeepalive = keepalive,
                lastHandshakeSeconds = handshakeSec,
                lastHandshakeNanos = if (handshakeSec != null) 0L else null,
                txBytes = txBytes,
                rxBytes = rxBytes,
            )
        }
    }
}
