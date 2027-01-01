package com.zaneschepke.wireguardautotunnel.core.compat

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsGuardParserTest {

    @Test
    fun parseProbeOutput_notInstalled_returnsUninstalledStatus() {
        val raw =
            """
            ${DnsGuardParser.MARKER_PROP}
            ${DnsGuardParser.MARKER_DISABLED}
            0
            ${DnsGuardParser.MARKER_ALIVE}
            0
            ${DnsGuardParser.MARKER_STATUS}
            ${DnsGuardParser.MARKER_CONF}
            """
                .trimIndent()

        val status = DnsGuardParser.parseProbeOutput(raw)
        assertTrue(status.probed)
        assertFalse(status.installed)
        assertFalse(status.running)
        assertFalse(status.active)
    }

    @Test
    fun parseProbeOutput_runningActive_parsesAllFields() {
        val raw =
            """
            ${DnsGuardParser.MARKER_PROP}
            id=wg_dns_guard
            name=WG Kernel Split-DNS Guard
            version=v1.0.0
            ${DnsGuardParser.MARKER_DISABLED}
            0
            ${DnsGuardParser.MARKER_ALIVE}
            1
            ${DnsGuardParser.MARKER_STATUS}
            {
              "active": true,
              "wg_iface": "rmnet_data9",
              "upstream_dns": "192.168.31.1",
              "managed_uid_ranges": 86,
              "fail_closed": true,
              "tunneled_queries": 42,
              "fail_closed_queries": 3,
              "errors": 0
            }
            ${DnsGuardParser.MARKER_CONF}
            # comment
            FAIL_CLOSED=1
            BLOCK_DOH_BYPASS=0
            """
                .trimIndent()

        val status = DnsGuardParser.parseProbeOutput(raw)
        assertTrue(status.probed)
        assertTrue(status.installed)
        assertEquals("v1.0.0", status.version)
        assertTrue(status.running)
        assertTrue(status.active)
        assertEquals("rmnet_data9", status.wgIface)
        assertEquals("192.168.31.1", status.upstreamDns)
        assertEquals(86, status.managedUidRanges)
        assertEquals(42L, status.tunneledQueries)
        assertEquals(3L, status.failClosedQueries)
        assertEquals(0L, status.errors)
        assertTrue(status.failClosed)
        assertFalse(status.blockDohBypass)
    }

    @Test
    fun parseProbeOutput_stopped_setsActiveFalseEvenWithStaleStatusJson() {
        val raw =
            """
            ${DnsGuardParser.MARKER_PROP}
            id=wg_dns_guard
            version=v1.0.0
            ${DnsGuardParser.MARKER_DISABLED}
            1
            ${DnsGuardParser.MARKER_ALIVE}
            0
            ${DnsGuardParser.MARKER_STATUS}
            {"active": true, "wg_iface": "rmnet_data9", "upstream_dns": "192.168.31.1"}
            ${DnsGuardParser.MARKER_CONF}
            FAIL_CLOSED=0
            BLOCK_DOH_BYPASS=1
            """
                .trimIndent()

        val status = DnsGuardParser.parseProbeOutput(raw)
        assertTrue(status.installed)
        assertTrue(status.disabledOnBoot)
        assertFalse(status.running)
        assertFalse(status.active)
        assertFalse(status.failClosed)
        assertTrue(status.blockDohBypass)
    }

    @Test
    fun updateConfigContent_preservesCustomKeysAndComments() {
        val existing =
            """
            # Custom header
            WG_IFACE=rmnet_data9
            # UPSTREAM_DNS=
            FAIL_CLOSED=1
            BLOCK_DOH_BYPASS=1
            POLL_SEC=5
            """
                .trimIndent()

        val updated =
            DnsGuardParser.updateConfigContent(
                existing = existing,
                failClosed = false,
                blockDohBypass = true,
            )

        assertTrue(updated.contains("# Custom header"))
        assertTrue(updated.contains("WG_IFACE=rmnet_data9"))
        assertTrue(updated.contains("POLL_SEC=5"))
        assertTrue(updated.contains("FAIL_CLOSED=0"))
        assertTrue(updated.contains("BLOCK_DOH_BYPASS=1"))
    }

    @Test
    fun updateConfigContent_appendsMissingKeys() {
        val updated =
            DnsGuardParser.updateConfigContent(
                existing = "POLL_SEC=3\n",
                failClosed = true,
                blockDohBypass = false,
            )

        assertTrue(updated.contains("POLL_SEC=3"))
        assertTrue(updated.contains("FAIL_CLOSED=1"))
        assertTrue(updated.contains("BLOCK_DOH_BYPASS=0"))
    }

    @Test
    fun controller_rootFailure_setsRootUnavailable() = runBlocking {
        val controller = DnsGuardController { _, _ -> false to "" }
        val status = controller.refresh()
        assertTrue(status.probed)
        assertTrue(status.rootUnavailable)
        assertFalse(status.installed)
    }

    @Test
    fun controller_setRunningAndUpdateConfig_convergeViaPolling() = runBlocking {
        var alive = false
        var conf = "FAIL_CLOSED=1\nBLOCK_DOH_BYPASS=1\n"
        var probesAfterStart = 0

        fun fakeProbe(): String =
            """
            ${DnsGuardParser.MARKER_PROP}
            id=wg_dns_guard
            version=v1.0.0
            ${DnsGuardParser.MARKER_DISABLED}
            ${if (alive) "0" else "1"}
            ${DnsGuardParser.MARKER_ALIVE}
            ${if (alive) "1" else "0"}
            ${DnsGuardParser.MARKER_STATUS}
            {"active": $alive, "wg_iface": "rmnet_data9", "upstream_dns": "192.168.31.1", "managed_uid_ranges": 10}
            ${DnsGuardParser.MARKER_CONF}
            $conf
            """
                .trimIndent()

        val controller = DnsGuardController { cmd, stdin ->
            when {
                stdin == DnsGuardParser.probeScript -> {
                    if (probesAfterStart > 0) {
                        probesAfterStart--
                        if (probesAfterStart == 0) alive = true
                    }
                    true to fakeProbe()
                }
                stdin == DnsGuardParser.startScript -> {
                    alive = false
                    probesAfterStart = 2
                    true to ""
                }
                stdin == DnsGuardParser.stopScript -> {
                    alive = false
                    true to ""
                }
                stdin == DnsGuardParser.readConfigScript -> true to conf
                cmd == DnsGuardParser.writeConfigScript -> {
                    conf = stdin.orEmpty()
                    true to ""
                }
                else -> false to ""
            }
        }

        val started = controller.setRunning(true)
        assertTrue(started.running)
        assertFalse(started.actionFailed)

        val updated = controller.updateConfig(failClosed = false, blockDohBypass = true)
        assertTrue(updated.running)
        assertFalse(updated.failClosed)
        assertTrue(updated.blockDohBypass)
        assertFalse(updated.actionFailed)

        val stopped = controller.setRunning(false)
        assertFalse(stopped.running)
        assertFalse(stopped.actionFailed)
    }
}
