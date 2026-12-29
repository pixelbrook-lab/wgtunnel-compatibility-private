package com.zaneschepke.wireguardautotunnel.core.orchestration

import com.dokar.sonner.ToastType
import com.wgtunnel.backend.model.BackendMode
import com.wgtunnel.backend.model.dns.TunnelDnsConfig
import com.wgtunnel.parser.AmneziaConfigNormalizer
import com.wgtunnel.parser.Config
import com.wgtunnel.parser.ConfigReconciler
import com.zaneschepke.wireguardautotunnel.BuildConfig
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.core.compat.CompatModeRepository
import com.zaneschepke.wireguardautotunnel.core.compat.CompatRoutingResolver
import com.zaneschepke.wireguardautotunnel.core.compat.CompatSettings
import com.zaneschepke.wireguardautotunnel.core.compat.permitsKernelStealth
import com.zaneschepke.wireguardautotunnel.core.event.TunnelErrorEvent
import com.zaneschepke.wireguardautotunnel.core.tunnel.HybridTunnelProvider
import com.zaneschepke.wireguardautotunnel.core.tunnel.StrictSplitDefaults
import com.zaneschepke.wireguardautotunnel.core.tunnel.TunnelProvider
import com.zaneschepke.wireguardautotunnel.data.repository.RoomDnsSettingsRepository
import com.zaneschepke.wireguardautotunnel.domain.enums.BootstrapDnsProtocol
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelActionSource
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelMode
import com.zaneschepke.wireguardautotunnel.domain.events.TunnelActionEvent
import com.zaneschepke.wireguardautotunnel.domain.model.DnsSettings
import com.zaneschepke.wireguardautotunnel.domain.model.GeneralSettings
import com.zaneschepke.wireguardautotunnel.domain.model.LockdownSettings
import com.zaneschepke.wireguardautotunnel.domain.model.MonitoringSettings
import com.zaneschepke.wireguardautotunnel.domain.model.ProxySettings
import com.zaneschepke.wireguardautotunnel.domain.model.TunnelConfig
import com.zaneschepke.wireguardautotunnel.domain.repository.AppStateRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.GeneralSettingRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.GlobalEffectRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.LockdownSettingsRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.MonitoringSettingsRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.ProxySettingsRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.TunnelRepository
import com.zaneschepke.wireguardautotunnel.domain.sideeffect.GlobalSideEffect
import com.zaneschepke.wireguardautotunnel.service.ServiceManager
import com.zaneschepke.wireguardautotunnel.util.StringValue
import com.zaneschepke.wireguardautotunnel.util.extensions.toTunnelDnsConfigOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

class TunnelCoordinator(
    private val tunnelProvider: TunnelProvider,
    private val serviceManager: ServiceManager,
    private val bootstrapCoordinator: AppBoostrapCoordinator,
    settingsRepository: GeneralSettingRepository,
    private val tunnelRepository: TunnelRepository,
    dnsSettingsRepository: RoomDnsSettingsRepository,
    monitoringSettingsRepository: MonitoringSettingsRepository,
    private val globalEffectRepository: GlobalEffectRepository,
    proxyRepository: ProxySettingsRepository,
    lockdownModeRepository: LockdownSettingsRepository,
    private val appStateRepository: AppStateRepository,
    private val strictSplitDefaults: StrictSplitDefaults,
    private val compatRepository: CompatModeRepository,
    scope: CoroutineScope,
) {

    // Invoked synchronously inside the user action's lock, so an auto tunnel action queued behind
    // it already sees the override when it checks its guard
    @Volatile var userOverrideListener: (() -> Unit)? = null

    @Volatile
    var isCompatAutoTunnelSuppressed: Boolean = false
        internal set

    @Volatile
    var userActionRevision: Long = 0
        private set

    private var appliedCompatExclusions = emptySet<String>()
    private var appliedKernelInterface: String? = null

    private fun markUserOverride() {
        userActionRevision++
        userOverrideListener?.invoke()
    }

    data class RuntimeSettingsSnapshot(
        val general: GeneralSettings,
        val dns: DnsSettings,
        val monitoring: MonitoringSettings,
        val proxy: ProxySettings,
        val lockdown: LockdownSettings,
    )

    private val runtimeSettingsSnapshot =
        combine(
            settingsRepository.flow,
            dnsSettingsRepository.flow,
            monitoringSettingsRepository.flow,
            proxyRepository.flow,
            lockdownModeRepository.flow,
        ) { general, dns, monitoring, proxy, lockdown ->
            RuntimeSettingsSnapshot(
                general = general,
                dns = dns,
                monitoring = monitoring,
                proxy = proxy,
                lockdown = lockdown,
            )
        }

    private val _actions = MutableSharedFlow<TunnelActionEvent>(extraBufferCapacity = 8)
    val actions = _actions.asSharedFlow()

    private val runtimeSettingsSnapshotState =
        runtimeSettingsSnapshot.stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = null,
        )

    val backendStatus = tunnelProvider.backendStatus
    private val hybridProvider = tunnelProvider as? HybridTunnelProvider
    val isKernelBackendActive = hybridProvider?.isKernelBackendActive ?: MutableStateFlow(false)

    init {
        scope.launch {
            combine(
                    runtimeSettingsSnapshot,
                    tunnelRepository.userTunnelsFlow,
                    backendStatus,
                ) { snapshot, tunnels, status ->
                    val activeIds = status.activeTunnels.keys
                    LiveTunnelFeatureKey(
                        statsEnabled = snapshot.monitoring.tunnelStatisticsEnabled,
                        statsInterval = snapshot.monitoring.tunnelStatisticsPollInterval,
                        seamlessRecovery = snapshot.general.seamlessRecoveryEnabled,
                        bounceDelaySec = snapshot.general.seamlessRecoveryBounceDelaySec,
                        perTunnel =
                            tunnels.associate { tun ->
                                tun.id to
                                    Triple(
                                        tun.isDDNSTunnel,
                                        tun.isIpv6Preferred,
                                        tun.ipv6RestoreEnabled,
                                    )
                            },
                    ) to
                        LiveTunnelFeaturePayload(
                            general = snapshot.general,
                            monitoring = snapshot.monitoring,
                            tunnels = tunnels.filter { it.id in activeIds },
                        )
                }
                .distinctUntilChangedBy { it.first }
                .drop(1)
                .collect { (_, payload) ->
                    payload.tunnels.forEach { config ->
                        tunnelProvider
                            .updateTunnel(
                                config.toBackendTunnel(
                                    payload.monitoring,
                                    payload.general.tunnelScriptingEnabled,
                                    payload.general,
                                ),
                            )
                            .onFailure {
                                Timber.e(
                                    it,
                                    "Failed to apply live tunnel features to tunnel ${config.id}",
                                )
                            }
                            .onSuccess {
                                globalEffectRepository.post(
                                    GlobalSideEffect.Snackbar(
                                        message =
                                            StringValue.StringResource(
                                                R.string.active_tunnel_updated,
                                            ),
                                        ToastType.Success,
                                    ),
                                )
                            }
                    }
                }
        }
    }

    private data class LiveTunnelFeatureKey(
        val statsEnabled: Boolean,
        val statsInterval: Int,
        val seamlessRecovery: Boolean,
        val bounceDelaySec: Int,
        val perTunnel: Map<Int, Triple<Boolean, Boolean, Boolean>>,
    )

    private data class LiveTunnelFeaturePayload(
        val general: GeneralSettings,
        val monitoring: MonitoringSettings,
        val tunnels: List<TunnelConfig>,
    )

    private suspend fun getSnapshot(): RuntimeSettingsSnapshot {
        return runtimeSettingsSnapshotState.filterNotNull().first()
    }

    private val tunnelMutex = Mutex()
    private val _errors = MutableSharedFlow<TunnelErrorEvent>()
    val errors = _errors.asSharedFlow()

    suspend fun awaitReady() {
        bootstrapCoordinator.isReady.first { it }
    }

    suspend fun requiresVpnPermission(config: TunnelConfig): Boolean {
        val snapshot = getSnapshot()
        if (snapshot.general.tunnelMode != TunnelMode.VPN) return false
        val compat = compatRepository.current()
        if (hybridProvider == null || !compat.permitsKernelStealth) return true
        return try {
            !prepareStart(config, snapshot, compat).useKernel
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The normal start path reports configuration errors before requesting VPN consent.
            false
        }
    }

    suspend fun startTunnel(
        config: TunnelConfig,
        source: TunnelActionSource = TunnelActionSource.USER,
    ) = tunnelMutex.withLock {
        // wait for app to be bootstrapped
        bootstrapCoordinator.isReady.first { it }

        if (source == TunnelActionSource.USER) {
            markUserOverride()
        }

        // Auto-start, an always-on callback or a second UI request can win the lock
        // while this action is queued. Only explicit restart paths should bounce it.
        if (config.id in tunnelProvider.backendStatus.value.activeTunnels) return@withLock
        startExclusive(config, source)
    }

    // enforce single tunnel, for now. We do not clear the last active here as start success
    // replaces it
    private suspend fun startExclusive(config: TunnelConfig, source: TunnelActionSource) {
        startTunnelInternal(config, source, stopExisting = true)
    }

    suspend fun stopTunnel(id: Int, source: TunnelActionSource = TunnelActionSource.USER) =
        tunnelMutex.withLock {
            if (source == TunnelActionSource.USER) {
                markUserOverride()
            }
            stopTunnelInternal(id, source)
        }

    /** Start/stop without taking [tunnelMutex], only reachable through [exclusively]. */
    inner class Exclusive internal constructor() {
        suspend fun start(config: TunnelConfig, source: TunnelActionSource) =
            startExclusive(config, source)

        suspend fun stop(id: Int, source: TunnelActionSource) = stopTunnelInternal(id, source)
    }

    private val exclusive = Exclusive()

    /**
     * Runs [block] holding the lock every start/stop holds, so a caller can decide and act without
     * anything changing in between.
     */
    suspend fun <T> exclusively(block: suspend (Exclusive) -> T): T = tunnelMutex.withLock {
        block(exclusive)
    }

    suspend fun stopActiveTunnels(source: TunnelActionSource = TunnelActionSource.USER): Unit =
        tunnelMutex.withLock {
            if (source == TunnelActionSource.USER) {
                markUserOverride()
            }
            stopActiveTunnelsInternal(source, persistLastActive = true)
        }

    private data class PreparedStart(
        val snapshot: RuntimeSettingsSnapshot,
        val reconciledConfig: Config,
        val compat: CompatSettings,
        val dns: TunnelDnsConfig?,
        val outer: Config?,
        val useKernel: Boolean,
    ) {
        val mode
            get() = snapshot.general.tunnelMode

        fun exclusions(kernel: Boolean) =
            CompatRoutingResolver.exclusions(compat, mode, kernelActive = kernel)
    }

    private suspend fun prepareStart(
        tunnelConfig: TunnelConfig,
        snapshot: RuntimeSettingsSnapshot,
        compat: CompatSettings,
    ): PreparedStart {
        val settings = snapshot.general
        val config = AmneziaConfigNormalizer.ensureAmneziaCompatibility(tunnelConfig.getConfig())
        val policy =
            ConfigReconciler.ConfigReconcilePolicy(
                snapshot.dns.isGlobalTunnelConfigDnsEnabled,
                settings.isGlobalSplitTunnelEnabled,
                settings.isGlobalAmneziaEnabled,
            )

        val globalConfig =
            if (policy.hasAnyOverrides) {
                tunnelRepository.globalTunnelFlow.firstOrNull()?.getConfig()
            } else {
                null
            }

        val reconciledConfig =
            if (policy.hasAnyOverrides) {
                ConfigReconciler.reconcileConfig(config, globalConfig, policy)
            } else config

        val tunnelDnsConfig = snapshot.dns.toTunnelDnsConfigOrNull(reconciledConfig)
        val outerConfig = resolveOuterConfig(tunnelConfig, globalConfig, policy)
        val useKernel =
            settings.tunnelMode == TunnelMode.VPN &&
                snapshot.dns.bootstrapDnsProtocol == BootstrapDnsProtocol.SYSTEM &&
                hybridProvider?.canUseKernel(
                    compat,
                    reconciledConfig,
                    tunnelDnsConfig,
                    outerConfig,
                ) == true
        return PreparedStart(
            snapshot,
            reconciledConfig,
            compat,
            tunnelDnsConfig,
            outerConfig,
            useKernel,
        )
    }

    private suspend fun prepareStartOrReport(tunnelConfig: TunnelConfig): PreparedStart? =
        try {
            prepareStart(tunnelConfig, getSnapshot(), compatRepository.current())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            if (failure is EntryLoadFailure) {
                globalEffectRepository.post(
                    GlobalSideEffect.Snackbar(
                        StringValue.StringResource(R.string.entry_load_failed),
                        ToastType.Error,
                    ),
                )
            } else {
                Timber.e(failure)
                _errors.emit(TunnelErrorEvent.from(failure, tunnelConfig.id))
            }
            null
        }

    private fun Config.withCompatExclusions(packages: Set<String>): Config {
        if (packages.isEmpty()) return this
        val iface = `interface`
        val (included, excluded) =
            CompatRoutingResolver.mergeSplit(
                iface.allIncludedApps.toSet(),
                iface.allExcludedApps.toSet(),
                packages,
                BuildConfig.APPLICATION_ID,
            )
        return copy(
            `interface` =
                iface.copy(
                    includedApplications = included.toList(),
                    excludedApplications = excluded.toList(),
                ),
        )
    }

    private suspend fun startTunnelInternal(
        tunnelConfig: TunnelConfig,
        source: TunnelActionSource,
        stopExisting: Boolean = false,
        prepared: PreparedStart? = null,
    ) {
        val plan = prepared ?: prepareStartOrReport(tunnelConfig) ?: return
        if (plan.mode == TunnelMode.VPN && !plan.useKernel && !serviceManager.hasVpnPermission()) {
            _errors.emit(TunnelErrorEvent.VpnPermissionDenied(tunnelConfig.id))
            return
        }
        val settings = strictSplitDefaults.beforeStart(plan.snapshot.general, plan.reconciledConfig)
        val splitConfig = plan.reconciledConfig.withCompatExclusions(plan.exclusions(false))
        val ordinaryConfig =
            if (settings.tunnelMode == TunnelMode.VPN) {
                splitConfig.withResolverAccess(plan.dns, BuildConfig.APPLICATION_ID)
            } else splitConfig
        val kernelMode =
            if (plan.useKernel) {
                BackendMode.Vpn(plan.reconciledConfig.withCompatExclusions(plan.exclusions(true)))
            } else null

        val backendMode =
            when (settings.tunnelMode) {
                TunnelMode.VPN -> BackendMode.Vpn(ordinaryConfig)
                TunnelMode.PROXY -> {
                    BackendMode.Proxy.Standard(
                        config = ordinaryConfig,
                        proxyConfig = plan.snapshot.proxy.toProxyConfig(),
                    )
                }

                TunnelMode.LOCK_DOWN -> {
                    BackendMode.Proxy.KillSwitchPrimary(
                        ordinaryConfig,
                        plan.snapshot.lockdown.toKillSwitchConfig(),
                    )
                }
            }

        if (
            stopExisting &&
                backendStatus.value.activeTunnels.isNotEmpty() &&
                !stopActiveTunnelsInternal(
                    source,
                    persistLastActive = false,
                    keepGuard = kernelMode != null && plan.compat.protectSelectedApps,
                )
        )
            return

        val tunnel =
            tunnelConfig.toBackendTunnel(
                plan.snapshot.monitoring,
                settings.tunnelScriptingEnabled,
                settings,
            )

        val result =
            hybridProvider?.startSelected(tunnel, backendMode, kernelMode, plan.dns, plan.outer)
                ?: tunnelProvider.startTunnel(tunnel, backendMode, plan.dns, plan.outer).map {
                    false
                }
        result
            .onSuccess { kernelStarted ->
                if (plan.useKernel && !kernelStarted) {
                    globalEffectRepository.post(
                        GlobalSideEffect.Snackbar(
                            StringValue.StringResource(R.string.vpn_kernel_fallback),
                            ToastType.Warning,
                        ),
                    )
                }
                appliedCompatExclusions = plan.exclusions(kernelStarted)
                appliedKernelInterface = plan.compat.kernelInterfaceName.takeIf { kernelStarted }
                _actions.emit(
                    TunnelActionEvent.Started(tunnelId = tunnelConfig.id, source = source),
                )
                replaceLastActiveTunnelIds(
                    tunnelProvider.backendStatus.value.activeTunnels.keys + tunnelConfig.id,
                    rememberAsUsed = source != TunnelActionSource.COMPAT_MODE,
                )
            }
            .onFailure {
                Timber.e(it)
                if (it is CancellationException) throw it
                _errors.emit(TunnelErrorEvent.from(it, tunnelConfig.id))
            }
    }

    private suspend fun resolveOuterConfig(
        exit: TunnelConfig,
        globalConfig: Config?,
        policy: ConfigReconciler.ConfigReconcilePolicy,
    ): Config? {
        val entryId = exit.entryTunnelId ?: return null
        return try {
            check(entryId != exit.id)
            val entry = checkNotNull(tunnelRepository.getById(entryId))
            var outer = AmneziaConfigNormalizer.ensureAmneziaCompatibility(entry.getConfig())
            if (policy.amnezia) {
                outer =
                    ConfigReconciler.reconcileConfig(
                        outer,
                        globalConfig,
                        ConfigReconciler.ConfigReconcilePolicy(
                            dns = false,
                            splitTunnel = false,
                            amnezia = true,
                        ),
                    )
            }
            outer
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (cause: Exception) {
            throw EntryLoadFailure(cause)
        }
    }

    private class EntryLoadFailure(cause: Throwable) : Exception(cause)

    suspend fun startDefault() {
        tunnelRepository.getDefaultTunnel()?.let { tunnel -> startTunnel(tunnel) }
    }

    suspend fun reapplyCompatSplitIfNeeded() = tunnelMutex.withLock {
        if (isCompatAutoTunnelSuppressed || backendStatus.value.activeTunnels.isEmpty())
            return@withLock
        val mode = getSnapshot().general.tunnelMode
        if (mode != TunnelMode.VPN) return@withLock
        val configs =
            backendStatus.value.activeTunnels.keys.mapNotNull { tunnelRepository.getById(it) }
        for (config in configs) {
            val plan = prepareStartOrReport(config) ?: continue
            val kernelInterface = plan.compat.kernelInterfaceName.takeIf { plan.useKernel }
            if (
                plan.exclusions(plan.useKernel) == appliedCompatExclusions &&
                    kernelInterface == appliedKernelInterface
            )
                continue
            startTunnelInternal(
                config,
                TunnelActionSource.COMPAT_MODE,
                stopExisting = true,
                prepared = plan,
            )
        }
    }

    suspend fun restartActiveTunnels() = tunnelMutex.withLock {
        val configs =
            backendStatus.value.activeTunnels.keys.mapNotNull { tunnelRepository.getById(it) }
        if (configs.isEmpty()) return@withLock
        val starts = configs.map { it to (prepareStartOrReport(it) ?: return@withLock) }
        if (!serviceManager.hasVpnPermission()) {
            val blocked = starts.firstOrNull { (_, plan) ->
                plan.mode == TunnelMode.VPN && !plan.useKernel
            }
            if (blocked != null) {
                _errors.emit(TunnelErrorEvent.VpnPermissionDenied(blocked.first.id))
                return@withLock
            }
        }
        val keepGuard = starts.any { it.second.useKernel && it.second.compat.protectSelectedApps }
        if (!stopActiveTunnelsInternal(TunnelActionSource.USER, false, keepGuard)) return@withLock
        starts.forEach { (config, plan) ->
            startTunnelInternal(config, TunnelActionSource.USER, prepared = plan)
        }
    }

    /**
     * Rebuild the kill-switch TUN in place. HEV is rebound to the new fd by VpnService using the
     * still-running SOCKS listener
     */
    // Not cancellable so leaving the screen mid rebuild left a new TUN without HEV rebound
    suspend fun applyLockdownSettings(settings: LockdownSettings): Result<Unit> =
        withContext(NonCancellable) {
            tunnelMutex.withLock {
                tunnelProvider.setLockDown(settings).onFailure {
                    Timber.e(it, "Failed to apply lockdown/kill-switch settings")
                }
            }
        }

    suspend fun toggleTunnel(
        tunnelConfig: TunnelConfig,
        source: TunnelActionSource = TunnelActionSource.USER,
    ) = tunnelMutex.withLock {
        if (source == TunnelActionSource.USER) {
            markUserOverride()
        }

        val isActive =
            tunnelProvider.backendStatus.value.activeTunnels.keys.contains(tunnelConfig.id)
        if (isActive) {
            stopTunnelInternal(tunnelConfig.id, source)
            return@withLock
        }
        startTunnelInternal(tunnelConfig, source)
    }

    // for quick settings tile
    suspend fun toggleActiveTunnels(source: TunnelActionSource = TunnelActionSource.USER) =
        tunnelMutex.withLock {
            if (source == TunnelActionSource.USER) {
                markUserOverride()
            }

            val active = tunnelProvider.backendStatus.value.activeTunnels
            if (active.isNotEmpty()) {
                stopActiveTunnelsInternal(source, persistLastActive = true)
                return@withLock
            }

            quickStartTunnels().forEach { startTunnelInternal(it, source) }
        }

    suspend fun quickStart(source: TunnelActionSource = TunnelActionSource.USER) =
        tunnelMutex.withLock {
            bootstrapCoordinator.isReady.first { it }
            if (tunnelProvider.backendStatus.value.activeTunnels.isNotEmpty()) return@withLock
            if (source == TunnelActionSource.USER) {
                markUserOverride()
            }
            quickStartTunnels().forEach { startTunnelInternal(it, source) }
        }

    suspend fun quickStartTunnels(): List<TunnelConfig> =
        appStateRepository
            .getLastUsedTunnelIds()
            .mapNotNull { tunnelRepository.getById(it) }
            .ifEmpty { listOfNotNull(tunnelRepository.getDefaultTunnel()) }

    private suspend fun stopTunnelInternal(id: Int, source: TunnelActionSource) {
        tunnelProvider
            .stopTunnel(id)
            .onSuccess {
                _actions.emit(TunnelActionEvent.Stopped(tunnelId = id, source = source))
                replaceLastActiveTunnelIds(
                    tunnelProvider.backendStatus.value.activeTunnels.keys - id,
                    rememberAsUsed = source != TunnelActionSource.COMPAT_MODE,
                )
            }
            .onFailure { _errors.emit(TunnelErrorEvent.from(it, id)) }
    }

    private suspend fun stopActiveTunnelsInternal(
        source: TunnelActionSource = TunnelActionSource.USER,
        persistLastActive: Boolean,
        keepGuard: Boolean = false,
    ): Boolean {
        val active = tunnelProvider.backendStatus.value.activeTunnels

        val stopped =
            if (keepGuard && hybridProvider != null) hybridProvider.stopForReplacement(true)
            else tunnelProvider.stopActiveTunnels()
        val failure = stopped.exceptionOrNull()
        if (failure != null) {
            if (failure is CancellationException) throw failure
            Timber.e(failure)
            active.keys.forEach { id -> _errors.emit(TunnelErrorEvent.from(failure, id)) }
            return false
        }

        active.keys.forEach { id ->
            _actions.emit(TunnelActionEvent.Stopped(tunnelId = id, source = source))
        }
        if (persistLastActive) {
            replaceLastActiveTunnelIds(emptySet())
        }
        return true
    }

    private suspend fun replaceLastActiveTunnelIds(ids: Set<Int>, rememberAsUsed: Boolean = true) {
        if (ids.isEmpty()) {
            appStateRepository.clearLastActiveTunnelIds()
        } else {
            appStateRepository.setLastActiveTunnelIds(ids.toList())
            if (rememberAsUsed) appStateRepository.setLastUsedTunnelIds(ids.toList())
        }
    }
}

// The encrypted resolver opens its VPN-bound socket in our UID. Only adjust
// the in-memory VPN allowlist. Never replace an empty list with a single UID.
internal fun Config.withResolverAccess(dns: TunnelDnsConfig?, ownPackage: String): Config {
    if (dns?.defaultTransport !in setOf("doh", "dot")) return this
    val iface = `interface`
    if (iface.allIncludedApps.isEmpty() || ownPackage in iface.allIncludedApps) return this
    return copy(`interface` = iface.copy(includedApplications = iface.allIncludedApps + ownPackage))
}
