package com.zaneschepke.wireguardautotunnel.core.compat

import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelMode
import kotlinx.serialization.Serializable

enum class CompatDetectionMode {
    AUTO_TIERED,
    ROOT_ONLY,
    SHIZUKU_ONLY,
    ACCESSIBILITY_ONLY,
}

enum class CompatAppPolicy {
    AUTO_ISOLATE,
    SPLIT_ONLY,
    FORCE_PAUSE,
}

enum class PauseBackgroundGuard {
    NONE,
    FORCE_STOP_BEFORE_RESUME,
    HOLD_WHILE_PROCESS_ALIVE,
}

enum class MonitorTier {
    NONE,
    ROOT,
    SHIZUKU,
    ACCESSIBILITY,
    UNAVAILABLE,
}

enum class EffectiveAppMode {
    KERNEL_STEALTH_BYPASS,
    XPOSED_CONTINUOUS_COMPAT,
    SPLIT_ONLY_CONTINUOUS,
    PAUSE_FALLBACK_PENDING_SCOPE,
    PAUSE_FORCED,
    PAUSE_DEGRADED,
}

@Serializable
data class CompatAppRule(
    val policy: CompatAppPolicy = CompatAppPolicy.AUTO_ISOLATE,
    val backgroundGuard: PauseBackgroundGuard = PauseBackgroundGuard.NONE,
)

@Serializable
data class CompatSettings(
    val enabled: Boolean = false,
    val detectionMode: CompatDetectionMode = CompatDetectionMode.AUTO_TIERED,
    val resumeDelaySeconds: Int = 5,
    val xposedCompatEnabled: Boolean = true,
    val xposedExcludeProxyProps: Boolean = true,
    val excludeCompatAppsFromTunnel: Boolean = true,
    val kernelStealthTunnelEnabled: Boolean = false,
    val kernelInterfaceName: String = DEFAULT_KERNEL_INTERFACE_NAME,
    val appRules: Map<String, CompatAppRule> = emptyMap(),
) {
    internal fun preferContinuousForAll(): CompatSettings =
        copy(
            appRules =
                appRules.mapValues { (_, rule) ->
                    rule.copy(policy = CompatAppPolicy.AUTO_ISOLATE)
                },
        )

    companion object {
        const val DEFAULT_KERNEL_INTERFACE_NAME = "rmnet_data9"
        val kernelInterfacePresets = listOf("rmnet_data9", "rmnet_data10", "ccmni9", "wlan1", "wg0")
        val resumeDelays = listOf(0, 1, 3, 5, 10, 15, 30)
    }
}

enum class XposedConnectionIssue {
    NO_CONNECTION,
    UNSUPPORTED,
    SYNC_FAILED,
}

data class XposedCompatStatus(
    val isActive: Boolean = false,
    val scope: Set<String> = emptySet(),
    val frameworkName: String = "",
    val apiVersion: Int = 0,
    val issue: XposedConnectionIssue? = null,
)

data class CompatCapabilities(
    val rootAvailable: Boolean = false,
    val shizukuAvailable: Boolean = false,
    val accessibilityConnected: Boolean = false,
    val xposedStatus: XposedCompatStatus = XposedCompatStatus(),
    val kernelWireGuardAvailable: Boolean = false,
)

data class CompatRoutingPlan(
    val effectiveAppModes: Map<String, EffectiveAppMode> = emptyMap(),
    val activeMonitorTier: MonitorTier = MonitorTier.NONE,
    val activePauseApps: Map<String, PauseBackgroundGuard> = emptyMap(),
    val dynamicExcludedPackages: Set<String> = emptySet(),
    val kernelStealthActive: Boolean = false,
)

internal val CompatSettings.permitsXposed: Boolean
    get() =
        enabled &&
            xposedCompatEnabled &&
            detectionMode in setOf(CompatDetectionMode.AUTO_TIERED, CompatDetectionMode.ROOT_ONLY)

internal val CompatSettings.permitsKernelStealth: Boolean
    get() =
        enabled &&
            kernelStealthTunnelEnabled &&
            detectionMode in setOf(CompatDetectionMode.AUTO_TIERED, CompatDetectionMode.ROOT_ONLY)

object CompatRoutingResolver {
    fun resolve(
        settings: CompatSettings,
        capabilities: CompatCapabilities,
        tunnelMode: TunnelMode,
    ): CompatRoutingPlan {
        if (!settings.enabled || tunnelMode == TunnelMode.PROXY) return CompatRoutingPlan()
        val kernelStealthReady =
            tunnelMode == TunnelMode.VPN &&
                settings.permitsKernelStealth &&
                capabilities.rootAvailable &&
                capabilities.kernelWireGuardAvailable
        val xposedReady = settings.permitsXposed && capabilities.xposedStatus.isActive
        val modes =
            settings.appRules.mapValues { (pkg, rule) ->
                when {
                    rule.policy == CompatAppPolicy.FORCE_PAUSE -> EffectiveAppMode.PAUSE_FORCED
                    kernelStealthReady -> EffectiveAppMode.KERNEL_STEALTH_BYPASS
                    rule.policy == CompatAppPolicy.SPLIT_ONLY ->
                        EffectiveAppMode.SPLIT_ONLY_CONTINUOUS
                    !xposedReady -> EffectiveAppMode.PAUSE_DEGRADED
                    pkg in capabilities.xposedStatus.scope ->
                        EffectiveAppMode.XPOSED_CONTINUOUS_COMPAT
                    else -> EffectiveAppMode.PAUSE_FALLBACK_PENDING_SCOPE
                }
            }
        val pausePackages =
            modes
                .filterValues {
                    it != EffectiveAppMode.KERNEL_STEALTH_BYPASS &&
                        it != EffectiveAppMode.XPOSED_CONTINUOUS_COMPAT &&
                        it != EffectiveAppMode.SPLIT_ONLY_CONTINUOUS
                }
                .keys
        val tier =
            if (pausePackages.isEmpty()) MonitorTier.NONE
            else
                when (settings.detectionMode) {
                    CompatDetectionMode.AUTO_TIERED ->
                        when {
                            capabilities.rootAvailable -> MonitorTier.ROOT
                            capabilities.shizukuAvailable -> MonitorTier.SHIZUKU
                            capabilities.accessibilityConnected -> MonitorTier.ACCESSIBILITY
                            else -> MonitorTier.UNAVAILABLE
                        }
                    CompatDetectionMode.ROOT_ONLY ->
                        if (capabilities.rootAvailable) MonitorTier.ROOT
                        else MonitorTier.UNAVAILABLE
                    CompatDetectionMode.SHIZUKU_ONLY ->
                        if (capabilities.shizukuAvailable) MonitorTier.SHIZUKU
                        else MonitorTier.UNAVAILABLE
                    CompatDetectionMode.ACCESSIBILITY_ONLY ->
                        if (capabilities.accessibilityConnected) MonitorTier.ACCESSIBILITY
                        else MonitorTier.UNAVAILABLE
                }
        return CompatRoutingPlan(
            effectiveAppModes = modes,
            activeMonitorTier = tier,
            activePauseApps =
                pausePackages.associateWith {
                    if (tier == MonitorTier.ROOT || tier == MonitorTier.SHIZUKU) {
                        settings.appRules.getValue(it).backgroundGuard
                    } else PauseBackgroundGuard.NONE
                },
            dynamicExcludedPackages = exclusions(settings, tunnelMode),
            kernelStealthActive = kernelStealthReady,
        )
    }

    fun exclusions(settings: CompatSettings, tunnelMode: TunnelMode): Set<String> =
        if (!settings.enabled || tunnelMode != TunnelMode.VPN) emptySet()
        else if (settings.excludeCompatAppsFromTunnel || settings.permitsKernelStealth) {
            settings.appRules.keys
        } else {
            settings.appRules.filterValues { it.policy == CompatAppPolicy.SPLIT_ONLY }.keys
        }

    fun mergeSplit(
        included: Set<String>,
        excluded: Set<String>,
        dynamicExcluded: Set<String>,
        ownPackage: String,
    ): Pair<Set<String>, Set<String>> {
        if (included.isEmpty()) return included to (excluded + dynamicExcluded)
        // An empty allowlist would default to tunnelling every app.
        return (included - dynamicExcluded).ifEmpty { setOf(ownPackage) } to excluded
    }
}
