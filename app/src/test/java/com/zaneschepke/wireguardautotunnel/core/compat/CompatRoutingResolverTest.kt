package com.zaneschepke.wireguardautotunnel.core.compat

import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CompatRoutingResolverTest {
    private val pkg = "test.compat"
    private val settings = CompatSettings(enabled = true, appRules = mapOf(pkg to CompatAppRule()))
    private val xposed = XposedCompatStatus(true, setOf(pkg))

    @Test
    fun preferContinuousForAllPreservesGuardsAndRespectsExistingScope() {
        val missing = "test.not.installed"
        val guard = PauseBackgroundGuard.HOLD_WHILE_PROCESS_ALIVE
        val selected =
            settings.copy(
                detectionMode = CompatDetectionMode.ROOT_ONLY,
                resumeDelaySeconds = 1,
                excludeCompatAppsFromTunnel = false,
                appRules =
                    mapOf(
                        pkg to CompatAppRule(CompatAppPolicy.FORCE_PAUSE),
                        missing to CompatAppRule(CompatAppPolicy.FORCE_PAUSE, guard),
                    ),
            )

        val updated = selected.preferContinuousForAll()
        assertEquals(
            selected.copy(
                appRules =
                    mapOf(
                        pkg to CompatAppRule(),
                        missing to CompatAppRule(backgroundGuard = guard),
                    ),
            ),
            updated,
        )
        val plan = resolve(CompatCapabilities(rootAvailable = true, xposedStatus = xposed), updated)
        assertEquals(EffectiveAppMode.XPOSED_CONTINUOUS_COMPAT, plan.effectiveAppModes[pkg])
        assertEquals(EffectiveAppMode.PAUSE_FALLBACK_PENDING_SCOPE, plan.effectiveAppModes[missing])
        assertEquals(mapOf(missing to guard), plan.activePauseApps)
    }

    @Test
    fun scopedAppsNeedNoForegroundMonitor() {
        val plan = resolve(CompatCapabilities(rootAvailable = true, xposedStatus = xposed))
        assertEquals(EffectiveAppMode.XPOSED_CONTINUOUS_COMPAT, plan.effectiveAppModes[pkg])
        assertEquals(MonitorTier.NONE, plan.activeMonitorTier)
        assertTrue(plan.activePauseApps.isEmpty())
        assertEquals(setOf(pkg), plan.dynamicExcludedPackages)
    }

    @Test
    fun scopePendingFallsBackToPause() {
        val plan =
            resolve(
                CompatCapabilities(
                    rootAvailable = true,
                    xposedStatus = xposed.copy(scope = emptySet()),
                ),
            )
        assertEquals(EffectiveAppMode.PAUSE_FALLBACK_PENDING_SCOPE, plan.effectiveAppModes[pkg])
        assertEquals(setOf(pkg), plan.activePauseApps.keys)
        assertEquals(MonitorTier.ROOT, plan.activeMonitorTier)
    }

    @Test
    fun forcePauseTakesPrecedenceOverFrameworkScope() {
        val forced =
            settings.copy(appRules = mapOf(pkg to CompatAppRule(CompatAppPolicy.FORCE_PAUSE)))
        val plan =
            resolve(CompatCapabilities(shizukuAvailable = true, xposedStatus = xposed), forced)
        assertEquals(EffectiveAppMode.PAUSE_FORCED, plan.effectiveAppModes[pkg])
        assertEquals(MonitorTier.SHIZUKU, plan.activeMonitorTier)
    }

    @Test
    fun splitOnlyKeepsVpnRunningWithoutFrameworkScope() {
        val split =
            settings.copy(
                excludeCompatAppsFromTunnel = false,
                appRules = mapOf(pkg to CompatAppRule(CompatAppPolicy.SPLIT_ONLY)),
            )
        val plan =
            resolve(
                CompatCapabilities(
                    rootAvailable = true,
                    xposedStatus = xposed.copy(isActive = false, scope = emptySet()),
                ),
                split,
            )
        assertEquals(EffectiveAppMode.SPLIT_ONLY_CONTINUOUS, plan.effectiveAppModes[pkg])
        assertEquals(MonitorTier.NONE, plan.activeMonitorTier)
        assertTrue(plan.activePauseApps.isEmpty())
        assertEquals(setOf(pkg), plan.dynamicExcludedPackages)
    }

    @Test
    fun kernelStealthBypassesAppsWithoutXposedWhileRespectingForcePause() {
        val forcedPkg = "test.forced"
        val kernelSettings =
            settings.copy(
                kernelStealthTunnelEnabled = true,
                excludeCompatAppsFromTunnel = false,
                appRules =
                    mapOf(
                        pkg to CompatAppRule(CompatAppPolicy.AUTO_ISOLATE),
                        forcedPkg to CompatAppRule(CompatAppPolicy.FORCE_PAUSE),
                    ),
            )
        val plan =
            resolve(
                CompatCapabilities(
                    rootAvailable = true,
                    kernelWireGuardAvailable = true,
                    xposedStatus = XposedCompatStatus(isActive = false),
                ),
                kernelSettings,
                kernelActive = true,
            )
        assertTrue(plan.kernelStealthActive)
        assertEquals(EffectiveAppMode.KERNEL_STEALTH_BYPASS, plan.effectiveAppModes[pkg])
        assertEquals(EffectiveAppMode.PAUSE_FORCED, plan.effectiveAppModes[forcedPkg])
        assertEquals(setOf(forcedPkg), plan.activePauseApps.keys)
        assertEquals(MonitorTier.ROOT, plan.activeMonitorTier)
        assertEquals(setOf(pkg, forcedPkg), plan.dynamicExcludedPackages)
    }

    @Test
    fun kernelStealthNeedsNoMonitorWhenAllAppsAreContinuous() {
        val kernelSettings = settings.copy(kernelStealthTunnelEnabled = true)
        val plan =
            resolve(
                CompatCapabilities(
                    rootAvailable = true,
                    kernelWireGuardAvailable = true,
                    xposedStatus = XposedCompatStatus(isActive = false),
                ),
                kernelSettings,
                kernelActive = true,
            )
        assertTrue(plan.kernelStealthActive)
        assertEquals(EffectiveAppMode.KERNEL_STEALTH_BYPASS, plan.effectiveAppModes[pkg])
        assertEquals(MonitorTier.NONE, plan.activeMonitorTier)
        assertTrue(plan.activePauseApps.isEmpty())
    }

    @Test
    fun ordinaryVpnKeepsPauseFallbackAndOnlyExplicitSplitExclusions() {
        val splitPkg = "test.split"
        val kernelSettings =
            settings.copy(
                kernelStealthTunnelEnabled = true,
                xposedCompatEnabled = false,
                excludeCompatAppsFromTunnel = false,
                appRules =
                    mapOf(
                        pkg to CompatAppRule(),
                        splitPkg to CompatAppRule(CompatAppPolicy.SPLIT_ONLY),
                    ),
            )
        val plan =
            resolve(
                CompatCapabilities(rootAvailable = true, kernelWireGuardAvailable = true),
                kernelSettings,
            )
        assertFalse(plan.kernelStealthActive)
        assertEquals(EffectiveAppMode.PAUSE_DEGRADED, plan.effectiveAppModes[pkg])
        assertEquals(EffectiveAppMode.SPLIT_ONLY_CONTINUOUS, plan.effectiveAppModes[splitPkg])
        assertEquals(setOf(pkg), plan.activePauseApps.keys)
        assertEquals(setOf(splitPkg), plan.dynamicExcludedPackages)
    }

    @Test
    fun runningKernelDoesNotDependOnCachedCapabilityState() {
        val plan =
            resolve(
                CompatCapabilities(),
                settings.copy(kernelStealthTunnelEnabled = true),
                kernelActive = true,
            )
        assertTrue(plan.kernelStealthActive)
        assertEquals(EffectiveAppMode.KERNEL_STEALTH_BYPASS, plan.effectiveAppModes[pkg])
        assertEquals(MonitorTier.NONE, plan.activeMonitorTier)
    }

    @Test
    fun automaticDetectionFallsBackInPermissionOrder() {
        val root = CompatCapabilities(true, true, true)
        val shizuku = root.copy(rootAvailable = false)
        val accessibility = shizuku.copy(shizukuAvailable = false)
        val unavailable = accessibility.copy(accessibilityConnected = false)
        listOf(
                root to MonitorTier.ROOT,
                shizuku to MonitorTier.SHIZUKU,
                accessibility to MonitorTier.ACCESSIBILITY,
                unavailable to MonitorTier.UNAVAILABLE,
            )
            .forEach { (capabilities, tier) ->
                val plan = resolve(capabilities)
                assertEquals(tier, plan.activeMonitorTier)
                assertEquals(EffectiveAppMode.PAUSE_DEGRADED, plan.effectiveAppModes[pkg])
            }
    }

    @Test
    fun accessibilityDisablesProcessGuardAndXposed() {
        val limited =
            settings.copy(
                detectionMode = CompatDetectionMode.ACCESSIBILITY_ONLY,
                appRules =
                    mapOf(
                        pkg to
                            CompatAppRule(
                                backgroundGuard = PauseBackgroundGuard.HOLD_WHILE_PROCESS_ALIVE,
                            ),
                    ),
            )
        val plan = resolve(CompatCapabilities(true, true, true, xposed), limited)
        assertEquals(MonitorTier.ACCESSIBILITY, plan.activeMonitorTier)
        assertEquals(PauseBackgroundGuard.NONE, plan.activePauseApps[pkg])
    }

    @Test
    fun proxyAndDisabledModesAreIdle() {
        val capabilities = CompatCapabilities(true, true, true, xposed)
        assertEquals(CompatRoutingPlan(), resolve(capabilities, mode = TunnelMode.PROXY))
        assertEquals(CompatRoutingPlan(), resolve(capabilities, settings.copy(enabled = false)))
    }

    @Test
    fun splitExclusionsAreMergedWithoutOpeningAnEmptyAllowlist() {
        val own = "test.host"
        val other = "test.other"
        val existing = "test.existing"
        assertEquals(
            emptySet<String>() to setOf(pkg),
            CompatRoutingResolver.mergeSplit(emptySet(), emptySet(), setOf(pkg), own),
        )
        assertEquals(
            emptySet<String>() to setOf(existing, pkg),
            CompatRoutingResolver.mergeSplit(emptySet(), setOf(existing), setOf(pkg), own),
        )
        assertEquals(
            setOf(other) to emptySet<String>(),
            CompatRoutingResolver.mergeSplit(setOf(pkg, other), emptySet(), setOf(pkg), own),
        )
        assertEquals(
            setOf(own) to emptySet<String>(),
            CompatRoutingResolver.mergeSplit(setOf(pkg), emptySet(), setOf(pkg), own),
        )
    }

    private fun resolve(
        capabilities: CompatCapabilities,
        settings: CompatSettings = this.settings,
        mode: TunnelMode = TunnelMode.VPN,
        kernelActive: Boolean = false,
    ) = CompatRoutingResolver.resolve(settings, capabilities, mode, kernelActive)
}
