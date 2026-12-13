package com.zaneschepke.wireguardautotunnel.core.compat

import com.wgtunnel.parser.Config
import com.wgtunnel.parser.InterfaceSection
import com.wgtunnel.parser.PeerSection
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KernelTunnelPlanBuilderTest {
    private val resources = KernelTunnelResources("rmnet_data9", "1234567890abcdef")
    private val samplePeer =
        PeerSection(
            publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            allowedIPs = "0.0.0.0/0",
            endpoint = "example.com:51820",
        )

    private val sampleConfig =
        Config(
            `interface` =
                InterfaceSection(
                    privateKey = "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
                    address = "10.66.66.2/32",
                    dns = "1.1.1.1, 8.8.8.8",
                    mtu = 1420,
                ),
            peers = listOf(samplePeer),
        )

    @Test
    fun eligibilityAcceptsStandardSingleHopAndRejectsAmneziaOrMultihop() {
        assertEquals(
            KernelEligibility.Eligible,
            KernelTunnelPlanBuilder.checkEligibility(sampleConfig, null),
        )
        assertTrue(
            KernelTunnelPlanBuilder.checkEligibility(sampleConfig, sampleConfig)
                is KernelEligibility.Ineligible,
        )
        val amnezia =
            sampleConfig.copy(`interface` = sampleConfig.`interface`.copy(jC = 4, jMin = 40))
        assertTrue(
            KernelTunnelPlanBuilder.checkEligibility(amnezia, null) is KernelEligibility.Ineligible,
        )
    }

    @Test
    fun sanitizeInterfaceNameRejectsTunAndUnsafeCharacters() {
        assertEquals("rmnet_data9", KernelTunnelPlanBuilder.sanitizeInterfaceName("tun0"))
        assertEquals("rmnet_data9", KernelTunnelPlanBuilder.sanitizeInterfaceName("TUN1"))
        assertEquals("rmnet_data9", KernelTunnelPlanBuilder.sanitizeInterfaceName("rmnet;reboot"))
        assertEquals("rmnet_data10", KernelTunnelPlanBuilder.sanitizeInterfaceName("rmnet_data10"))
        assertEquals("wg0", KernelTunnelPlanBuilder.sanitizeInterfaceName("wg0"))
    }

    @Test
    fun mergeUidRangesCollapsesContiguousUids() {
        assertEquals(
            listOf(10100..10102, 10200..10200, 20100..20101),
            KernelTunnelPlanBuilder.mergeUidRanges(
                listOf(10102, 10100, 10101, 10200, 20101, 20100),
            ),
        )
    }

    @Test
    fun allowlistSetupScriptConfiguresMarkSnatDnsAndIpv6LeakGuard() {
        val plan =
            KernelTunnelPlanBuilder.buildRoutePlan(
                resources = resources,
                config =
                    sampleConfig.copy(
                        `interface` =
                            sampleConfig.`interface`.copy(
                                includedApplications = listOf("org.example"),
                            ),
                    ),
                includedUids = listOf(10100, 10101, 10300),
                excludedUids = emptyList(),
            )
        val script = KernelTunnelPlanBuilder.buildSetupScript(plan)
        assertTrue(script.contains("ip -4 addr add 10.66.66.2/32 dev rmnet_data9"))
        val table = resources.routeTable
        assertTrue(script.contains("ip -4 route replace default dev rmnet_data9 table $table"))
        assertTrue(
            script.contains(
                "ip -4 -batch - <<'WG_RULES'\nrule add pref 12500 iif lo fwmark 0/0x01000000 uidrange 10100-10101 lookup $table",
            ),
        )
        assertTrue(
            script.contains(
                "ip -6 -batch - <<'WG_RULES'\nrule add pref 12500 iif lo fwmark 0/0x01000000 uidrange 10100-10101 lookup $table",
            ),
        )
        assertTrue(script.contains("ip -6 route replace unreachable default table $table"))
        assertTrue(
            script.contains(
                "-A ${resources.postChain} -o rmnet_data9 -j SNAT --to-source 10.66.66.2",
            ),
        )
        assertTrue(
            script.contains(
                "--uid-owner 10100-10101 -p udp --dport 53 -j DNAT --to-destination 1.1.1.1:53",
            ),
        )
        assertTrue(script.contains("TCPMSS --clamp-mss-to-pmtu"))
        assertFalse(script.contains("tun0"))
        assertFalse(script.contains("not fwmark"))
        assertFalse(script.contains("conf.all.rp_filter"))
    }

    @Test
    fun unresolvedAllowlistDoesNotBecomeAnAllAppsTunnel() {
        val config =
            sampleConfig.copy(
                `interface` =
                    sampleConfig.`interface`.copy(includedApplications = listOf("org.uninstalled")),
            )
        val plan = KernelTunnelPlanBuilder.buildRoutePlan(resources, config, emptySet(), emptySet())
        assertTrue(plan.tunnelUidRanges.isEmpty())
        val script = KernelTunnelPlanBuilder.buildSetupScript(plan)
        assertFalse(script.contains("rule add"))
        assertFalse(script.contains("-j DNAT"))
    }

    @Test
    fun excludedUidsAreOutsideEveryIpv4Ipv6AndDnsRule() {
        val excluded = setOf(10000, 10100, 10101, 99999999)
        val plan =
            KernelTunnelPlanBuilder.buildRoutePlan(resources, sampleConfig, emptySet(), excluded)
        assertEquals(listOf(10001..10099, 10102..99999998), plan.tunnelUidRanges)
        assertFalse(KernelTunnelPlanBuilder.buildSetupScript(plan).contains("goto"))
    }

    @Test
    fun cleanupReferencesOnlyTheReservedRoutingTableAndOwnedInterface() {
        val script = KernelTunnelPlanBuilder.buildTeardownScript(resources)
        assertTrue(script.contains("rule del pref 12500 lookup ${resources.routeTable}"))
        assertTrue(script.contains("route flush table ${resources.routeTable}"))
        assertTrue(script.contains("= '${resources.interfaceAlias}'"))
        assertTrue(script.contains(resources.dnsChain))
        assertTrue(script.contains("exit \$failure"))
        assertFalse(script.contains("table 51820"))
    }

    @Test
    fun wgSetConfUsesResolvedEndpointAndFwMarkWithoutQuickOnlyKeys() {
        val conf =
            KernelTunnelPlanBuilder.buildWgSetConf(
                sampleConfig,
                mapOf(0 to "203.0.113.10:51820"),
            )
        assertTrue(conf.contains("FwMark = 16777216"))
        assertTrue(conf.contains("Endpoint = 203.0.113.10:51820"))
        assertTrue(conf.contains("PersistentKeepalive = 15"))
        assertFalse(conf.contains("Address ="))
        assertFalse(conf.contains("DNS ="))
        assertEquals(
            setOf(samplePeer.publicKey),
            KernelTunnelPlanBuilder.peersWithoutConfiguredKeepalive(sampleConfig),
        )
        val explicitKeepaliveConfig =
            sampleConfig.copy(peers = listOf(samplePeer.copy(persistentKeepalive = "30")))
        assertTrue(
            KernelTunnelPlanBuilder.peersWithoutConfiguredKeepalive(explicitKeepaliveConfig)
                .isEmpty(),
        )
    }

    @Test
    fun parseWgDumpExtractsHandshakeAndTransferBytes() {
        val dump =
            """
            priv	pub	51820	0x1000000
            AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=	(none)	203.0.113.10:51820	0.0.0.0/0	1764498000	123456	789012	25
            """
                .trimIndent()
        val peers = KernelTunnelPlanBuilder.parseWgDump(dump, listOf(samplePeer))
        assertEquals(1, peers.size)
        assertEquals(1764498000L, peers[0].lastHandshakeSeconds)
        assertEquals(123456L, peers[0].rxBytes)
        assertEquals(789012L, peers[0].txBytes)
        assertEquals("203.0.113.10:51820", peers[0].endpoint)
    }

    @Test
    fun largeSplitIsBatchedByFamilyWithOneNatCommit() {
        val cfg =
            sampleConfig.copy(
                `interface` =
                    sampleConfig.`interface`.copy(includedApplications = listOf("sample.app")),
            )
        val plan =
            KernelTunnelPlanBuilder.buildRoutePlan(
                resources,
                cfg,
                List(74) { 10100 + 2 * it },
                emptySet(),
            )
        val lines = KernelTunnelPlanBuilder.buildSetupScript(plan).lines()
        assertEquals(2, lines.count { it.contains("-batch -") })
        assertEquals(148, lines.count { it.startsWith("rule add ") })
        assertEquals(148, lines.count { it.contains("--uid-owner") })
        assertEquals(2, lines.count { it == "COMMIT" })
        assertTrue(lines.any { it.startsWith("iptables-restore -w 3 -n ") })
        assertFalse(lines.any { it.contains(" -F ") })
    }

    @Test
    fun ipv6OnlyResolverRequiresAndroidVpn() {
        val config = sampleConfig.copy(`interface` = sampleConfig.`interface`.copy(dns = "fd00::1"))
        assertTrue(
            KernelTunnelPlanBuilder.checkEligibility(config, null) is KernelEligibility.Ineligible,
        )
    }
}
