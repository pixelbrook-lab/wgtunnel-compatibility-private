package com.zaneschepke.wireguardautotunnel.core.compat

import com.wgtunnel.backend.Tunnel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KernelHealthTrackerTest {
    private fun sample(
        nowMs: Long,
        startedAtMs: Long = 0L,
        handshakeSec: Long = 100L,
        rxBytes: Long = 1_000L,
        txBytes: Long = 1_000L,
        txPackets: Long = 10L,
        rxPackets: Long = 10L,
        txErrors: Long = 0L,
        txDropped: Long = 0L,
        keepalive: Boolean = false,
        withCounters: Boolean = true,
    ): KernelHealthSample =
        KernelHealthSample(
            nowMs = nowMs,
            startedAtMs = startedAtMs,
            latestHandshakeSec = handshakeSec,
            peerRxBytes = rxBytes,
            peerTxBytes = txBytes,
            ifaceCounters =
                if (withCounters) {
                    KernelInterfaceCounters(
                        txPackets = txPackets,
                        rxPackets = rxPackets,
                        txErrors = txErrors,
                        txDropped = txDropped,
                    )
                } else {
                    null
                },
            hasConfiguredKeepalive = keepalive,
        )

    @Test
    fun initialHandshakeRespectsGraceWindow() {
        val tracker = KernelHealthTracker()
        val duringGrace =
            tracker.evaluate(sample(nowMs = 10_000L, startedAtMs = 0L, handshakeSec = 0L))
        assertEquals(Tunnel.State.Starting, duringGrace.transportState)
        assertTrue(duringGrace.probingNeeded)

        val afterGrace =
            tracker.evaluate(sample(nowMs = 15_000L, startedAtMs = 0L, handshakeSec = 0L))
        assertEquals(Tunnel.State.Up.HandshakeFailure, afterGrace.transportState)
        assertTrue(afterGrace.probingNeeded)
    }

    @Test
    fun explicitKeepaliveEnforces180SecondWindow() {
        val tracker = KernelHealthTracker()
        val healthy =
            tracker.evaluate(
                sample(nowMs = 280_000L, handshakeSec = 100L, keepalive = true),
            )
        assertEquals(Tunnel.State.Up.Healthy, healthy.transportState)
        assertFalse(healthy.probingNeeded)

        val failed =
            tracker.evaluate(
                sample(nowMs = 281_000L, handshakeSec = 100L, keepalive = true),
            )
        assertEquals(Tunnel.State.Up.HandshakeFailure, failed.transportState)
        assertTrue(failed.probingNeeded)
    }

    @Test
    fun idleOnDemandTunnelRemainsHealthyWithoutProbing() {
        val tracker = KernelHealthTracker()
        val base = tracker.evaluate(sample(nowMs = 300_000L, handshakeSec = 100L))
        assertEquals(Tunnel.State.Up.Healthy, base.transportState)
        assertFalse(base.probingNeeded)

        val laterIdle = tracker.evaluate(sample(nowMs = 900_000L, handshakeSec = 100L))
        assertEquals(Tunnel.State.Up.Healthy, laterIdle.transportState)
        assertFalse(laterIdle.probingNeeded)
    }

    @Test
    fun staleOnDemandSingleTxBurstBecomesFailureAfter12Seconds() {
        val tracker = KernelHealthTracker()
        tracker.evaluate(sample(nowMs = 300_000L, handshakeSec = 100L))

        val firstTx =
            tracker.evaluate(
                sample(nowMs = 305_000L, handshakeSec = 100L, txBytes = 1_200L, txPackets = 11L),
            )
        assertEquals(Tunnel.State.Up.Healthy, firstTx.transportState)
        assertTrue(firstTx.probingNeeded)

        val beforeConfirm =
            tracker.evaluate(
                sample(nowMs = 315_000L, handshakeSec = 100L, txBytes = 1_200L, txPackets = 11L),
            )
        assertEquals(Tunnel.State.Up.Healthy, beforeConfirm.transportState)
        assertTrue(beforeConfirm.probingNeeded)

        val confirmed =
            tracker.evaluate(
                sample(nowMs = 317_000L, handshakeSec = 100L, txBytes = 1_200L, txPackets = 11L),
            )
        assertEquals(Tunnel.State.Up.HandshakeFailure, confirmed.transportState)
        assertTrue(confirmed.probingNeeded)
    }

    @Test
    fun staleOnDemandTxErrorFailsImmediately() {
        val tracker = KernelHealthTracker()
        tracker.evaluate(sample(nowMs = 300_000L, handshakeSec = 100L))

        val failed =
            tracker.evaluate(
                sample(nowMs = 302_000L, handshakeSec = 100L, txErrors = 1L),
            )
        assertEquals(Tunnel.State.Up.HandshakeFailure, failed.transportState)
        assertTrue(failed.probingNeeded)
    }

    @Test
    fun freshOnDemandSustainedTxWithoutRxFailsAfter20Seconds() {
        val tracker = KernelHealthTracker()
        tracker.evaluate(sample(nowMs = 150_000L, handshakeSec = 100L))

        val first =
            tracker.evaluate(
                sample(nowMs = 155_000L, handshakeSec = 100L, txBytes = 1_200L, txPackets = 11L),
            )
        assertEquals(Tunnel.State.Up.Healthy, first.transportState)
        assertTrue(first.probingNeeded)

        val second =
            tracker.evaluate(
                sample(nowMs = 175_000L, handshakeSec = 100L, txBytes = 1_400L, txPackets = 12L),
            )
        assertEquals(Tunnel.State.Up.HandshakeFailure, second.transportState)
        assertTrue(second.probingNeeded)
    }

    @Test
    fun freshOnDemandSingleIsolatedTxClearsAfter60Seconds() {
        val tracker = KernelHealthTracker()
        tracker.evaluate(sample(nowMs = 150_000L, handshakeSec = 100L))

        val first =
            tracker.evaluate(
                sample(nowMs = 155_000L, handshakeSec = 100L, txBytes = 1_200L, txPackets = 11L),
            )
        assertEquals(Tunnel.State.Up.Healthy, first.transportState)
        assertTrue(first.probingNeeded)

        val midQuiet =
            tracker.evaluate(
                sample(nowMs = 190_000L, handshakeSec = 100L, txBytes = 1_200L, txPackets = 11L),
            )
        assertEquals(Tunnel.State.Up.Healthy, midQuiet.transportState)
        assertFalse(midQuiet.probingNeeded)

        val expired =
            tracker.evaluate(
                sample(nowMs = 216_000L, handshakeSec = 100L, txBytes = 1_200L, txPackets = 11L),
            )
        assertEquals(Tunnel.State.Up.Healthy, expired.transportState)
        assertFalse(expired.probingNeeded)

        // New single TX after expiry starts a fresh suspect window instead of failing immediately
        val freshBurst =
            tracker.evaluate(
                sample(nowMs = 220_000L, handshakeSec = 100L, txBytes = 1_500L, txPackets = 12L),
            )
        assertEquals(Tunnel.State.Up.Healthy, freshBurst.transportState)
        assertTrue(freshBurst.probingNeeded)
    }

    @Test
    fun failurePersistsUntilHandshakeOrRxAdvances() {
        val tracker = KernelHealthTracker()
        tracker.evaluate(sample(nowMs = 300_000L, handshakeSec = 100L))
        tracker.evaluate(sample(nowMs = 302_000L, handshakeSec = 100L, txErrors = 1L))

        val stillFailing =
            tracker.evaluate(sample(nowMs = 310_000L, handshakeSec = 100L, txErrors = 1L))
        assertEquals(Tunnel.State.Up.HandshakeFailure, stillFailing.transportState)
        assertTrue(stillFailing.probingNeeded)

        val recoveredByRx =
            tracker.evaluate(
                sample(nowMs = 312_000L, handshakeSec = 100L, rxBytes = 1_256L, txErrors = 1L),
            )
        assertEquals(Tunnel.State.Up.Healthy, recoveredByRx.transportState)
        assertFalse(recoveredByRx.probingNeeded)

        // Fail again and recover by handshake advancement
        tracker.evaluate(
            sample(nowMs = 315_000L, handshakeSec = 100L, rxBytes = 1_256L, txErrors = 2L),
        )
        val recoveredByHandshake =
            tracker.evaluate(
                sample(nowMs = 318_000L, handshakeSec = 318L, rxBytes = 1_256L, txErrors = 2L),
            )
        assertEquals(Tunnel.State.Up.Healthy, recoveredByHandshake.transportState)
        assertFalse(recoveredByHandshake.probingNeeded)
    }

    @Test
    fun selectEndpointAddressHandlesDdnsRotationAndFallback() {
        val v4 = listOf("203.0.113.10")
        val oldV6 = "2001:db8::1"
        val newV6 = "2001:db8::2"

        // DDNS rotated to a brand-new IPv6: try new IPv6 first, then fall back to IPv4
        assertEquals(
            newV6,
            selectEndpointAddress(
                currentEndpoint = "[$oldV6]:51820",
                v4Addresses = v4,
                v6Addresses = listOf(newV6),
                preferV6 = true,
                failed = true,
                attempt = 1,
                forceRestoreV6 = false,
            ),
        )
        assertEquals(
            "203.0.113.10",
            selectEndpointAddress(
                currentEndpoint = "[$newV6]:51820",
                v4Addresses = v4,
                v6Addresses = listOf(newV6),
                preferV6 = true,
                failed = true,
                attempt = 2,
                forceRestoreV6 = false,
            ),
        )

        // Same IPv6 unchanged during blackhole: fall back immediately to IPv4
        assertEquals(
            "203.0.113.10",
            selectEndpointAddress(
                currentEndpoint = "[$oldV6]:51820",
                v4Addresses = v4,
                v6Addresses = listOf(oldV6),
                preferV6 = true,
                failed = true,
                attempt = 1,
                forceRestoreV6 = false,
            ),
        )

        // Odd later retry while on IPv4 probes IPv6 again
        assertEquals(
            newV6,
            selectEndpointAddress(
                currentEndpoint = "203.0.113.10:51820",
                v4Addresses = v4,
                v6Addresses = listOf(newV6),
                preferV6 = true,
                failed = true,
                attempt = 3,
                forceRestoreV6 = false,
            ),
        )

        // Explicit IPv6 restore chooses IPv6
        assertEquals(
            newV6,
            selectEndpointAddress(
                currentEndpoint = "203.0.113.10:51820",
                v4Addresses = v4,
                v6Addresses = listOf(newV6),
                preferV6 = true,
                failed = false,
                attempt = 1,
                forceRestoreV6 = true,
            ),
        )
    }

    @Test
    fun splitStatsOutputParsesCountersAndHandlesMissingSeparator() {
        val raw =
            """
            priv	pub	51820	0x1000000
            AAAA	(none)	203.0.113.10:51820	0.0.0.0/0	1764498000	100	200	off
            ---IFSTATS---
            139694
            98300
            706
            0
            """
                .trimIndent()
        val (dump, counters) = KernelTunnelPlanBuilder.splitStatsOutput(raw)
        assertTrue(dump.startsWith("priv\tpub"))
        assertFalse(dump.contains("---IFSTATS---"))
        assertEquals(KernelInterfaceCounters(139694L, 98300L, 706L, 0L), counters)

        val legacy =
            "priv\tpub\t51820\t0x1000000\nAAAA\t(none)\t203.0.113.10:51820\t0.0.0.0/0\t1764498000\t100\t200\toff"
        val (legacyDump, legacyCounters) = KernelTunnelPlanBuilder.splitStatsOutput(legacy)
        assertEquals(legacy, legacyDump)
        assertNull(legacyCounters)

        assertNull(KernelTunnelPlanBuilder.parseInterfaceCounters("10\n20\nbad"))
    }
}
