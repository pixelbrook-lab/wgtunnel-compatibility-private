package com.zaneschepke.wireguardautotunnel.core.compat

import java.io.File
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SelectedAppGuardTest {
    private val res = KernelTunnelResources("wgtest", "abcdef0198765432")
    private val sample =
        KernelTunnelRoutePlan(
            resources = res,
            ipv4Addresses = listOf("10.253.18.2/32"),
            ipv6Addresses = emptyList(),
            ipv4AllowedIps = listOf("0.0.0.0/0"),
            ipv6AllowedIps = listOf("::/0"),
            mtu = 1420,
            dnsIpv4 = "192.0.2.1",
            tunnelUidRanges = listOf(10101..10102, 10501..10501, 20501..20501),
            explicitAllowlist = true,
        )

    @Test
    fun existingPreferencesStayOffUnlessExplicitlyEnabled() {
        assertFalse(CompatSettings().protectSelectedApps)
        val old = Json.decodeFromString<CompatSettings>("""{"kernelStealthTunnelEnabled":true}""")
        assertFalse(old.protectSelectedApps)
        val new = old.copy(protectSelectedApps = true)
        assertEquals(new, Json.decodeFromString<CompatSettings>(Json.encodeToString(new)))
    }

    @Test
    fun emptyExcludeOnlySystemOrSharedDefaultPoliciesNeverExpandToGlobal() {
        listOf(
                sample.copy(explicitAllowlist = false),
                sample.copy(tunnelUidRanges = emptyList()),
                sample.copy(tunnelUidRanges = listOf(9999..10001)),
                sample.copy(tunnelUidRanges = listOf(10000..99999999)),
                sample.copy(tunnelUidRanges = listOf(10001..10000)),
                sample.copy(tunnelUidRanges = listOf(110001..200001)),
                sample.copy(ipv4AllowedIps = listOf("192.168.0.0/16")),
                sample.copy(ipv4Addresses = emptyList()),
                sample.copy(
                    ipv6Addresses = listOf("fd00::2/128"),
                    ipv6AllowedIps = listOf("fd00::/64"),
                ),
            )
            .forEach { candidate ->
                assertFalse(SelectedAppGuard.eligible(candidate))
                assertTrue(runCatching { SelectedAppGuard.install(candidate) }.isFailure)
            }
    }

    @Test
    fun twoFamiliesAndOnlySelectedRangesFollowNormalLookup() {
        val table = SelectedAppGuard.tableFor(res)
        assertTrue(table != res.routeTable)
        val script = SelectedAppGuard.install(sample)
        assertEquals(12501, SelectedAppGuard.PRIORITY)
        assertEquals(2, script.lines().count { it == "route add unreachable default table $table" })
        assertEquals(6, script.lines().count { it.startsWith("rule add ") })
        assertFalse(script.contains("uidrange 10103"))
        assertTrue(script.contains("iif lo uidrange 10101-10102 lookup $table"))
        assertTrue(script.contains("iif lo uidrange 20501-20501 lookup $table"))
        assertTrue(SelectedAppGuard.eligible(sample.copy(ipv6Addresses = listOf("fd00::2/128"))))
        assertTrue(SelectedAppGuard.eligible(sample.copy(tunnelUidRanges = listOf(110101..110102))))
    }

    @Test
    fun cleanupIsScopedEvenWithCorruptOrLegacyRecords() {
        val table = SelectedAppGuard.tableFor(res)
        val remove = SelectedAppGuard.remove(table)
        assertTrue(remove.contains("rule del pref 12501 iif lo lookup $table"))
        assertFalse(remove.contains("flush"))
        assertFalse(remove.contains("12500"))
        assertFalse(remove.contains(res.routeTable.toString()))
        for (bad in listOf(0, 254, -1, res.routeTable, 668435456, Int.MAX_VALUE)) {
            assertTrue(runCatching { SelectedAppGuard.remove(bad) }.isFailure)
            assertTrue(runCatching { SelectedAppGuard.vacant(bad) }.isFailure)
        }
        assertEquals(listOf(table), SelectedAppGuard.parseJournal(listOf("$table", "$table")))
        for (lines in
            listOf(
                emptyList(),
                listOf("1"),
                listOf("$table; reboot"),
                listOf("400000000", "400000001", "400000002"),
            )) {
            assertTrue(runCatching { SelectedAppGuard.parseJournal(lines) }.isFailure)
        }
    }

    private class FakeStore : GuardStore {
        var entries = emptyList<Int>()

        override fun exists() = entries.isNotEmpty()

        override fun read() = entries

        override fun write(tables: List<Int>) {
            entries = tables
        }
    }

    @Test
    fun stopIsIdempotentAndFailedCleanupCanBeRetried() {
        val store = FakeStore()
        var fail = false
        val calls = mutableListOf<String>()
        val session =
            GuardSession(store) { script ->
                calls.add(script)
                !fail
            }
        session.release()
        assertTrue(calls.isEmpty())
        session.arm(sample)
        assertEquals(GuardStatus.ACTIVE, session.status.value)
        session.arm(sample)
        assertEquals(2, calls.size)
        fail = true
        assertTrue(runCatching { session.release() }.isFailure)
        assertEquals(GuardStatus.ERROR, session.status.value)
        assertTrue(store.exists())
        fail = false
        session.release()
        assertFalse(store.exists())
        session.release()
        assertEquals(4, calls.size)
        assertEquals(GuardStatus.OFF, session.status.value)
    }

    @Test
    fun replacementProtectsNewAppsBeforeRemovingOldRules() {
        val store = FakeStore()
        val calls = mutableListOf<String>()
        val old = SelectedAppGuard.tableFor(res)
        val next = sample.copy(resources = res.copy(id = "6322456789abcdef"))
        val session =
            GuardSession(store) { script ->
                calls.add(script)
                true
            }
        session.arm(sample)
        session.hold()
        assertEquals(GuardStatus.HELD, session.status.value)
        session.arm(next)
        assertEquals(SelectedAppGuard.install(next), calls[3])
        assertEquals(SelectedAppGuard.remove(old), calls[4])
        assertEquals(listOf(SelectedAppGuard.tableFor(next.resources)), store.entries)
    }

    @Test
    fun failedReplacementDoesNotDiscardPreviousRules() {
        val store = FakeStore()
        val next = sample.copy(resources = res.copy(id = "1322456789abcdef"))
        val session = GuardSession(store) { it != SelectedAppGuard.install(next) }
        session.arm(sample)
        assertTrue(runCatching { session.arm(next) }.isFailure)
        assertEquals(listOf(SelectedAppGuard.tableFor(res)), store.entries)
        assertEquals(GuardStatus.ERROR, session.status.value)
        session.release()
        assertFalse(store.exists())
    }

    @Test
    fun processRecoveryDoesNotConfuseRebootWithActiveRules() {
        val store = FakeStore()
        val table = SelectedAppGuard.tableFor(res)
        store.entries = listOf(table)
        val first = GuardSession(store) { it == SelectedAppGuard.present(table) }
        first.reconcile()
        assertEquals(GuardStatus.HELD, first.status.value)
        val partial = GuardSession(store) { false }
        partial.reconcile()
        assertEquals(GuardStatus.ERROR, partial.status.value)
        assertTrue(store.exists())
        val afterReboot = GuardSession(store) { it == SelectedAppGuard.vacant(table) }
        afterReboot.reconcile()
        assertEquals(GuardStatus.OFF, afterReboot.status.value)
        assertFalse(store.exists())
    }

    @Test
    fun tableCollisionIsReadOnlyAndNeverClaimsForeignTable() {
        val store = FakeStore()
        val calls = mutableListOf<String>()
        val session =
            GuardSession(store) {
                calls.add(it)
                false
            }
        assertTrue(runCatching { session.arm(sample) }.isFailure)
        assertEquals(listOf(SelectedAppGuard.vacant(SelectedAppGuard.tableFor(res))), calls)
        assertFalse(store.exists())
    }

    @Test
    fun exportScriptsForIsolatedDeviceRegressionWhenRequested() {
        val dir = System.getenv("WG_GUARD_TEST_EXPORT")?.let(::File) ?: return
        require(dir.isDirectory)
        val table = SelectedAppGuard.tableFor(res)
        File(dir, "check.sh").writeText(SelectedAppGuard.vacant(table))
        File(dir, "enable.sh").writeText(SelectedAppGuard.install(sample))
        File(dir, "disable.sh").writeText(SelectedAppGuard.remove(table))
        File(dir, "routes.sh").writeText(KernelTunnelPlanBuilder.buildSetupScript(sample))
        File(dir, "cleanup.sh").writeText(KernelTunnelPlanBuilder.buildTeardownScript(res))
        val large = sample.copy(tunnelUidRanges = List(82) { i -> 10001 + 2 * i..10001 + 2 * i })
        File(dir, "large.sh").writeText(SelectedAppGuard.install(large))
        File(dir, "numbers").writeText("$table ${res.routeTable} ${res.interfaceAlias}")
    }
}
