package com.zaneschepke.wireguardautotunnel.core.compat

import com.wgtunnel.backend.Tunnel

internal data class KernelHealthSample(
    val nowMs: Long,
    val startedAtMs: Long,
    val latestHandshakeSec: Long,
    val peerRxBytes: Long,
    val peerTxBytes: Long,
    val ifaceCounters: KernelInterfaceCounters?,
    val hasConfiguredKeepalive: Boolean,
)

internal data class KernelHealthDecision(
    val transportState: Tunnel.State,
    val probingNeeded: Boolean,
)

internal class KernelHealthTracker(
    private val handshakeHealthySec: Long = HANDSHAKE_HEALTHY_SEC,
    private val initialHandshakeGraceMs: Long = INITIAL_HANDSHAKE_GRACE_MS,
    private val staleBlackholeConfirmMs: Long = STALE_BLACKHOLE_CONFIRM_MS,
    private val freshBlackholeConfirmMs: Long = FRESH_BLACKHOLE_CONFIRM_MS,
    private val suspectWindowExpiryMs: Long = SUSPECT_WINDOW_EXPIRY_MS,
) {
    private var lastSample: KernelHealthSample? = null
    private var lastState: Tunnel.State = Tunnel.State.Starting
    private var stallSuspectSinceMs: Long? = null
    private var suspectTxEvents: Int = 0

    @Synchronized
    fun evaluate(sample: KernelHealthSample): KernelHealthDecision {
        val prev = lastSample
        val nowSec = sample.nowMs / 1000L

        val decision =
            when {
                sample.latestHandshakeSec <= 0L -> {
                    stallSuspectSinceMs = null
                    suspectTxEvents = 0
                    val state =
                        if ((sample.nowMs - sample.startedAtMs) < initialHandshakeGraceMs) {
                            Tunnel.State.Starting
                        } else {
                            Tunnel.State.Up.HandshakeFailure
                        }
                    KernelHealthDecision(state, probingNeeded = true)
                }

                sample.hasConfiguredKeepalive -> {
                    stallSuspectSinceMs = null
                    suspectTxEvents = 0
                    if ((nowSec - sample.latestHandshakeSec) <= handshakeHealthySec) {
                        KernelHealthDecision(Tunnel.State.Up.Healthy, probingNeeded = false)
                    } else {
                        KernelHealthDecision(
                            Tunnel.State.Up.HandshakeFailure,
                            probingNeeded = true,
                        )
                    }
                }

                else -> evaluateOnDemand(sample, prev, nowSec)
            }

        lastSample = sample
        lastState = decision.transportState
        return decision
    }

    private fun evaluateOnDemand(
        sample: KernelHealthSample,
        prev: KernelHealthSample?,
        nowSec: Long,
    ): KernelHealthDecision {
        val handshakeFresh = (nowSec - sample.latestHandshakeSec) <= handshakeHealthySec
        val handshakeAdvanced = prev != null && sample.latestHandshakeSec > prev.latestHandshakeSec
        val rxAdvanced =
            prev != null &&
                (sample.peerRxBytes > prev.peerRxBytes ||
                    (sample.ifaceCounters != null &&
                        prev.ifaceCounters != null &&
                        sample.ifaceCounters.rxPackets > prev.ifaceCounters.rxPackets))
        val txErrorAdvanced =
            prev != null &&
                sample.ifaceCounters != null &&
                prev.ifaceCounters != null &&
                (sample.ifaceCounters.txErrors > prev.ifaceCounters.txErrors ||
                    sample.ifaceCounters.txDropped > prev.ifaceCounters.txDropped)
        val txAdvanced =
            prev != null &&
                (sample.peerTxBytes > prev.peerTxBytes ||
                    txErrorAdvanced ||
                    (sample.ifaceCounters != null &&
                        prev.ifaceCounters != null &&
                        sample.ifaceCounters.txPackets > prev.ifaceCounters.txPackets))

        if (handshakeAdvanced || rxAdvanced) {
            stallSuspectSinceMs = null
            suspectTxEvents = 0
            return KernelHealthDecision(Tunnel.State.Up.Healthy, probingNeeded = false)
        }

        if (lastState is Tunnel.State.Up.HandshakeFailure) {
            return KernelHealthDecision(Tunnel.State.Up.HandshakeFailure, probingNeeded = true)
        }

        if (txAdvanced) {
            if (stallSuspectSinceMs == null) {
                stallSuspectSinceMs = sample.nowMs
            }
            suspectTxEvents++
            val elapsed = (sample.nowMs - stallSuspectSinceMs!!).coerceAtLeast(0L)
            val confirmed =
                (!handshakeFresh && (txErrorAdvanced || elapsed >= staleBlackholeConfirmMs)) ||
                    (handshakeFresh && suspectTxEvents >= 2 && elapsed >= freshBlackholeConfirmMs)
            return if (confirmed) {
                KernelHealthDecision(Tunnel.State.Up.HandshakeFailure, probingNeeded = true)
            } else {
                KernelHealthDecision(Tunnel.State.Up.Healthy, probingNeeded = true)
            }
        }

        val suspectSince = stallSuspectSinceMs
        if (suspectSince != null) {
            val elapsed = (sample.nowMs - suspectSince).coerceAtLeast(0L)
            return when {
                !handshakeFresh && elapsed >= staleBlackholeConfirmMs ->
                    KernelHealthDecision(Tunnel.State.Up.HandshakeFailure, probingNeeded = true)

                elapsed >= suspectWindowExpiryMs -> {
                    stallSuspectSinceMs = null
                    suspectTxEvents = 0
                    KernelHealthDecision(Tunnel.State.Up.Healthy, probingNeeded = false)
                }

                else ->
                    KernelHealthDecision(
                        Tunnel.State.Up.Healthy,
                        probingNeeded = !handshakeFresh,
                    )
            }
        }

        return KernelHealthDecision(Tunnel.State.Up.Healthy, probingNeeded = false)
    }

    @Synchronized
    fun reset() {
        lastSample = null
        stallSuspectSinceMs = null
        suspectTxEvents = 0
        if (lastState is Tunnel.State.Up.HandshakeFailure) {
            lastState = Tunnel.State.Up.Healthy
        }
    }

    companion object {
        const val HANDSHAKE_HEALTHY_SEC = 180L
        const val INITIAL_HANDSHAKE_GRACE_MS = 15_000L
        const val STALE_BLACKHOLE_CONFIRM_MS = 12_000L
        const val FRESH_BLACKHOLE_CONFIRM_MS = 20_000L
        const val SUSPECT_WINDOW_EXPIRY_MS = 60_000L
    }
}

internal fun extractEndpointHost(endpoint: String?): String? {
    val trimmed = endpoint?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return if (trimmed.startsWith("[")) {
        trimmed.substringAfter("[").substringBefore("]").takeIf { it.isNotEmpty() }
    } else {
        val lastColon = trimmed.lastIndexOf(':')
        if (lastColon > 0 && trimmed.indexOf(':') == lastColon) {
            trimmed.substring(0, lastColon).takeIf { it.isNotEmpty() }
        } else {
            trimmed
        }
    }
}

internal fun selectEndpointAddress(
    currentEndpoint: String?,
    v4Addresses: List<String>,
    v6Addresses: List<String>,
    preferV6: Boolean,
    failed: Boolean,
    attempt: Int,
    forceRestoreV6: Boolean,
): String? {
    val v4 = v4Addresses.firstOrNull()
    val v6 = v6Addresses.firstOrNull()
    if (!failed || forceRestoreV6) {
        return if (preferV6) v6 ?: v4 else v4 ?: v6
    }
    if (!preferV6) {
        return v4 ?: v6
    }
    val currentHost = extractEndpointHost(currentEndpoint)
    val currentIsV6 = currentHost != null && ':' in currentHost
    return if (attempt <= 1) {
        if (v6 != null && v6 != currentHost) v6 else v4 ?: v6
    } else if (currentIsV6 || v6 == null) {
        v4 ?: v6
    } else if (attempt % 2 == 1) {
        v6
    } else {
        v4 ?: v6
    }
}
