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
    val resources: KernelTunnelResources,
    val ipv4Addresses: List<String>,
    val ipv6Addresses: List<String>,
    val ipv4AllowedIps: List<String>,
    val ipv6AllowedIps: List<String>,
    val mtu: Int,
    val dnsIpv4: String?,
    val tunnelUidRanges: List<IntRange>,
) {
    val hasIpv6Route: Boolean
        get() = ipv6Addresses.isNotEmpty() && ipv6AllowedIps.isNotEmpty()

    val localIpv4Host: String?
        get() = ipv4Addresses.firstOrNull()?.substringBefore('/')?.takeIf { it.isNotBlank() }
}

data class KernelTunnelResources(
    val interfaceName: String,
    val id: String,
    val ipv6Mss: Boolean = false,
    val allocationPending: Boolean = false,
) {
    init {
        require(KernelTunnelPlanBuilder.sanitizeInterfaceName(interfaceName) == interfaceName)
        require(id.matches(Regex("[0-9a-f]{16}")))
    }

    val interfaceAlias: String
        get() = "wgtunnel-$id"

    val routeTable: Int
        get() = 100_000_000 + id.take(7).toInt(16)

    val dnsChain: String
        get() = "WGKR_${id}_D"

    val postChain: String
        get() = "WGKR_${id}_P"

    val mssChain: String
        get() = "WGKR_${id}_M"
}

object KernelTunnelPlanBuilder {
    const val FWMARK_MASK_HEX = "0x01000000"
    const val FWMARK_DEC = 0x01000000
    const val PREF_UID_INCLUDE = 12500
    const val BOOTSTRAP_HANDSHAKE_KEEPALIVE = 15
    const val DEFAULT_MTU_IPV4 = 1420
    const val DEFAULT_MTU_DUAL_STACK = 1280
    private const val APP_UID_MIN = 10000
    private const val APP_UID_MAX = 99999999

    private val interfaceNamePattern = Regex("^[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,14}$")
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
        resources: KernelTunnelResources,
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
            resources = resources,
            ipv4Addresses = ipv4Addrs,
            ipv6Addresses = ipv6Addrs,
            ipv4AllowedIps = ipv4Allowed,
            ipv6AllowedIps = ipv6Allowed,
            mtu = mtu,
            dnsIpv4 = dnsIpv4,
            tunnelUidRanges =
                if (iface.allIncludedApps.isNotEmpty()) mergeUidRanges(includedUids)
                else appUidRangesExcluding(excludedUids),
        )
    }

    private fun appUidRangesExcluding(excludedUids: Collection<Int>): List<IntRange> = buildList {
        var start = APP_UID_MIN
        for (range in mergeUidRanges(excludedUids.filter { it in APP_UID_MIN..APP_UID_MAX })) {
            if (start < range.first) add(start until range.first)
            start = range.last + 1
        }
        if (start <= APP_UID_MAX) add(start..APP_UID_MAX)
    }

    fun buildSetupScript(plan: KernelTunnelRoutePlan): String = buildString {
        val resources = plan.resources
        val dev = resources.interfaceName
        val table = resources.routeTable
        appendLine("set -e")
        appendLine("test \"\$(cat /sys/class/net/$dev/ifalias)\" = '${resources.interfaceAlias}'")
        plan.ipv4Addresses.forEach { cidr ->
            appendLine("ip -4 addr add $cidr dev $dev noprefixroute")
        }
        plan.ipv6Addresses.forEach { cidr ->
            appendLine("ip -6 addr add $cidr dev $dev noprefixroute")
        }
        appendLine("ip link set dev $dev mtu ${plan.mtu} up")
        appendLine("sysctl -w net.ipv4.conf.$dev.rp_filter=0 >/dev/null 2>&1 || true")

        if (plan.tunnelUidRanges.isEmpty()) return@buildString
        plan.ipv4AllowedIps.forEach { cidr ->
            val target = if (cidr == "0.0.0.0/0") "default" else cidr
            appendLine("ip -4 route replace $target dev $dev table $table")
        }
        if (plan.hasIpv6Route) {
            plan.ipv6AllowedIps.forEach { cidr ->
                val target = if (cidr == "::/0") "default" else cidr
                appendLine("ip -6 route replace $target dev $dev table $table")
            }
        } else {
            appendLine("ip -6 route replace unreachable default table $table")
        }
        plan.tunnelUidRanges.forEach { range ->
            val span = "${range.first}-${range.last}"
            val selector =
                "pref $PREF_UID_INCLUDE iif lo fwmark 0/$FWMARK_MASK_HEX uidrange $span lookup $table"
            if (plan.ipv4AllowedIps.isNotEmpty()) appendLine("ip -4 rule add $selector")
            appendLine("ip -6 rule add $selector")
        }

        plan.localIpv4Host?.let { srcIp ->
            val chain = resources.postChain
            appendLine("iptables -t nat -N $chain")
            appendLine("iptables -t nat -A $chain -o $dev -j SNAT --to-source $srcIp")
            appendLine("iptables -t nat -I POSTROUTING 1 -j $chain")
        }

        plan.dnsIpv4?.let { dnsIp ->
            val chain = resources.dnsChain
            appendLine("iptables -t nat -N $chain")
            plan.tunnelUidRanges.forEach { range ->
                val span = "${range.first}-${range.last}"
                appendLine(
                    "iptables -t nat -A $chain -m owner --uid-owner $span -p udp --dport 53 -j DNAT --to-destination $dnsIp:53",
                )
                appendLine(
                    "iptables -t nat -A $chain -m owner --uid-owner $span -p tcp --dport 53 -j DNAT --to-destination $dnsIp:53",
                )
            }
            appendLine("iptables -t nat -I OUTPUT 1 -j $chain")
        }

        val mssChain = resources.mssChain
        appendLine("iptables -t mangle -N $mssChain")
        appendLine(
            "iptables -t mangle -A $mssChain -o $dev -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu",
        )
        appendLine("iptables -t mangle -I POSTROUTING 1 -j $mssChain")
        if (resources.ipv6Mss) {
            appendLine("ip6tables -t mangle -N $mssChain")
            appendLine(
                "ip6tables -t mangle -A $mssChain -o $dev -p tcp --tcp-flags SYN,RST SYN -j TCPMSS --clamp-mss-to-pmtu",
            )
            appendLine("ip6tables -t mangle -I POSTROUTING 1 -j $mssChain")
        }
    }

    fun buildResourceCheckScript(resources: KernelTunnelResources): String = buildString {
        appendLine("set -e")
        val table = resources.routeTable
        for (family in listOf("-4", "-6")) {
            appendLine("rules=\$(ip $family rule show)")
            appendLine("routes=\$(ip $family route show table all)")
            appendLine(
                "if printf '%s\\n' \"\$rules\" \"\$routes\" | " +
                    "grep -Eq '(lookup|table)[[:space:]]+$table([[:space:]]|\$)'; then exit 1; fi",
            )
        }
        val firewallTables = buildList {
            add("iptables -t nat" to listOf(resources.dnsChain, resources.postChain))
            add("iptables -t mangle" to listOf(resources.mssChain))
            if (resources.ipv6Mss) add("ip6tables -t mangle" to listOf(resources.mssChain))
        }
        for ((tableCommand, chains) in firewallTables) {
            appendLine("rules=\$($tableCommand -S)")
            for (chain in chains) {
                appendLine(
                    "if printf '%s\\n' \"\$rules\" | grep -Fxq -- '-N $chain'; then exit 1; fi",
                )
            }
        }
    }

    fun buildTeardownScript(resources: KernelTunnelResources): String = buildString {
        val dev = resources.interfaceName
        val table = resources.routeTable
        appendLine("failure=0")
        appendLine(
            """
            cleanup_chain() {
              tool=${'$'}1; table=${'$'}2; hook=${'$'}3; chain=${'$'}4
              rules=${'$'}("${'$'}tool" -t "${'$'}table" -S) || return 1
              if ! printf '%s\n' "${'$'}rules" | grep -Fxq -- "-N ${'$'}chain"; then return 0; fi
              while "${'$'}tool" -t "${'$'}table" -C "${'$'}hook" -j "${'$'}chain" 2>/dev/null; do
                "${'$'}tool" -t "${'$'}table" -D "${'$'}hook" -j "${'$'}chain" || return 1
              done
              "${'$'}tool" -t "${'$'}table" -F "${'$'}chain" &&
                "${'$'}tool" -t "${'$'}table" -X "${'$'}chain"
            }
            """
                .trimIndent(),
        )
        appendLine("cleanup_chain iptables nat OUTPUT ${resources.dnsChain} || failure=1")
        appendLine("cleanup_chain iptables nat POSTROUTING ${resources.postChain} || failure=1")
        appendLine("cleanup_chain iptables mangle POSTROUTING ${resources.mssChain} || failure=1")
        if (resources.ipv6Mss) {
            appendLine(
                "cleanup_chain ip6tables mangle POSTROUTING ${resources.mssChain} || failure=1",
            )
        }
        for (family in listOf("-4", "-6")) {
            appendLine(
                "while ip $family rule del pref $PREF_UID_INCLUDE lookup $table 2>/dev/null; do :; done",
            )
            appendLine("ip $family route flush table $table 2>/dev/null || true")
            appendLine("rules=\$(ip $family rule show) || failure=1")
            appendLine("routes=\$(ip $family route show table all) || failure=1")
            appendLine(
                "if printf '%s\\n' \"\$rules\" \"\$routes\" | " +
                    "grep -Eq '(lookup|table)[[:space:]]+$table([[:space:]]|\$)'; then failure=1; fi",
            )
        }
        appendLine("if ip link show dev $dev >/dev/null 2>&1; then")
        appendLine("  alias=\$(cat /sys/class/net/$dev/ifalias) || failure=1")
        appendLine("  if [ \"\$alias\" = '${resources.interfaceAlias}' ]; then")
        appendLine("    ip link del dev $dev || failure=1")
        if (resources.allocationPending) {
            // A device existed after an interrupted create, but ownership was never recorded.
            appendLine("  else")
            appendLine("    failure=1")
        }
        appendLine("  fi")
        appendLine("fi")
        appendLine("exit \$failure")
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
