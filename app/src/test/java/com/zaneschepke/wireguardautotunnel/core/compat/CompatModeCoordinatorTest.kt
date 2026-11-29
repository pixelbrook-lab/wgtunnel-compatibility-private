package com.zaneschepke.wireguardautotunnel.core.compat

import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelMode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatModeCoordinatorTest {
    private val a = "test.app.a"
    private val b = "test.app.b"
    private val home = "test.launcher"
    private val app = "test.ordinary"
    private val targets = setOf(a, b)
    private val overlays =
        setOf(
            "android",
            "com.android.systemui",
            "test.keyboard",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
        )
    private val session = CompatPauseSession(listOf(7), 0, TunnelMode.VPN, setOf(a))

    @Test
    fun autoTunnelIsBlockedBeforeSnapshotAndStop() = runBlocking {
        var gate = false
        val actions = mutableListOf<String>()
        beginCompatPause(
            mode = TunnelMode.VPN,
            packages = setOf(a),
            suppressAutoTunnel = {
                gate = true
                actions.add("gate")
            },
            activeIds = {
                assertTrue(gate)
                actions.add("snapshot")
                listOf(7)
            },
            userRevision = { 0 },
            save = { assertEquals(session, it) },
            stop = { id ->
                assertTrue(gate)
                actions.add("stop $id")
            },
        )
        assertEquals(listOf("gate", "snapshot", "stop 7"), actions)
    }

    @Test
    fun switchingBetweenCompatAppsCancelsPendingRecoveryAndKeepsSnapshot() {
        val next = classify(ForegroundObservation(b))
        assertEquals(ForegroundKind.COMPAT, next.kind)
        val held = session.withResumeDeadline(1_000, 5).hold(next.packages)
        assertNull(held.deadline)
        assertEquals(setOf(b), held.packages)
        assertEquals(listOf(7), held.restorableIds(0, false))
    }

    @Test
    fun ordinaryAppAndLauncherStartDelayWithDefaultGuard() {
        for (pkg in listOf(home, app)) {
            assertEquals(
                ForegroundKind.NORMAL,
                classify(ForegroundObservation(pkg, pkg == home)).kind,
            )
        }
        val leaving = session.withResumeDeadline(1_000, 5)
        assertEquals(6_000L, leaving.deadline)
        assertTrue(
            leaving
                .forceStopTargets(
                    6_000,
                    ForegroundKind.NORMAL,
                    mapOf(a to PauseBackgroundGuard.NONE),
                )
                .isEmpty(),
        )
        assertEquals(listOf(7), leaving.restorableIds(0, false))
    }

    @Test
    fun callAndTransientWindowsFreezePause() {
        assertEquals(
            ForegroundKind.HOLD_OVERLAY,
            classify(ForegroundObservation(a), inCall = true).kind,
        )
        for (overlay in overlays) {
            assertEquals(ForegroundKind.HOLD_OVERLAY, classify(ForegroundObservation(overlay)).kind)
        }
        assertEquals(ForegroundKind.HOLD_OVERLAY, classify(ForegroundObservation(app, true)).kind)
        assertNull(session.withResumeDeadline(1_000, 5).hold().deadline)
    }

    @Test
    fun appsStillVisibleInMultiWindowRemainPaused() {
        val observed = ForegroundObservation(app, visibleAppPackages = setOf(a, app))
        val decision = classify(observed)
        assertEquals(ForegroundKind.COMPAT, decision.kind)
        assertEquals(setOf(a), decision.packages)
    }

    @Test
    fun forceStopOnlyBecomesEligibleAfterDelayAndWhileNormal() {
        val guards = mapOf(a to PauseBackgroundGuard.FORCE_STOP_BEFORE_RESUME)
        val leaving = session.withResumeDeadline(1_000, 5)
        assertTrue(leaving.forceStopTargets(5_999, ForegroundKind.NORMAL, guards).isEmpty())
        assertTrue(leaving.forceStopTargets(6_000, ForegroundKind.HOLD_OVERLAY, guards).isEmpty())
        assertTrue(
            leaving.hold(setOf(a)).forceStopTargets(6_001, ForegroundKind.NORMAL, guards).isEmpty(),
        )
        assertEquals(setOf(a), leaving.forceStopTargets(6_000, ForegroundKind.NORMAL, guards))
    }

    @Test
    fun processGuardStartsDelayAfterProcessExits() {
        val alive = session.withProcessResult(1_000, true)
        assertTrue(alive.waitingForProcess)
        assertNull(alive.deadline)
        assertEquals(5_000L, alive.nextProbeAt)
        val exited = alive.withProcessResult(5_000, false).withResumeDeadline(5_000, 5)
        assertFalse(exited.waitingForProcess)
        assertEquals(10_000L, exited.deadline)
    }

    @Test
    fun manualStartAndStopBothInvalidateRestoration() {
        assertTrue(session.restorableIds(1, true).isEmpty())
        assertTrue(session.restorableIds(1, false).isEmpty())
        assertTrue(session.withoutSnapshot(1).restorableIds(1, false).isEmpty())
    }

    @Test
    fun hotTierChangesKeepPauseSessionAndDropUnavailableGuard() {
        val settings =
            CompatSettings(
                enabled = true,
                appRules =
                    mapOf(
                        a to
                            CompatAppRule(
                                backgroundGuard = PauseBackgroundGuard.FORCE_STOP_BEFORE_RESUME,
                            ),
                    ),
            )
        val leaving = session.withResumeDeadline(1_000, 5)
        val downgraded =
            CompatRoutingResolver.resolve(
                settings,
                CompatCapabilities(accessibilityConnected = true),
                TunnelMode.VPN,
            )
        val upgraded =
            CompatRoutingResolver.resolve(
                settings,
                CompatCapabilities(rootAvailable = true),
                TunnelMode.VPN,
            )
        assertTrue(
            leaving
                .forceStopTargets(6_000, ForegroundKind.NORMAL, downgraded.activePauseApps)
                .isEmpty(),
        )
        assertEquals(
            setOf(a),
            leaving.forceStopTargets(6_000, ForegroundKind.NORMAL, upgraded.activePauseApps),
        )
        assertEquals(listOf(7), leaving.restorableIds(0, false))
    }

    @Test
    fun foregroundParserCombinesResumedAndVisibleActivities() {
        val snapshot =
            ShellForegroundMonitor.parseForeground(
                listOf(
                    "topResumedActivity=ActivityRecord{123 u0 test.ordinary/.Main t5}",
                    "VISIBLE * Hist  #0: ActivityRecord{124 u0 test.app.a/.Main t6}",
                    "mCurrentFocus=Window{123 u0 test.ordinary/.Main}",
                ),
            )
        assertEquals(app, snapshot.topPackage)
        assertEquals(setOf(a, app), snapshot.visibleAppPackages)
    }

    private fun classify(observation: ForegroundObservation, inCall: Boolean = false) =
        classifyForeground(observation, targets, inCall, overlays, setOf(home))
}
