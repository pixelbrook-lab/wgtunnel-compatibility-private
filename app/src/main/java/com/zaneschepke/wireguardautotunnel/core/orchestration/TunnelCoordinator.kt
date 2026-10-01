package com.zaneschepke.wireguardautotunnel.core.orchestration

import com.zaneschepke.wireguardautotunnel.core.compatibility.CompatibilityPackageParser
import com.zaneschepke.tunnel.model.BackendMode
import com.zaneschepke.wireguardautotunnel.core.event.TunnelErrorEvent
import com.zaneschepke.wireguardautotunnel.core.tunnel.TunnelProvider
import com.zaneschepke.wireguardautotunnel.data.repository.RoomDnsSettingsRepository
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelActionSource
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelMode
import com.zaneschepke.wireguardautotunnel.domain.events.TunnelActionEvent
import com.zaneschepke.wireguardautotunnel.domain.model.DnsSettings
import com.zaneschepke.wireguardautotunnel.domain.model.GeneralSettings
import com.zaneschepke.wireguardautotunnel.domain.model.LockdownSettings
import com.zaneschepke.wireguardautotunnel.domain.model.MonitoringSettings
import com.zaneschepke.wireguardautotunnel.domain.model.ProxySettings
import com.zaneschepke.wireguardautotunnel.domain.model.TunnelConfig
import com.zaneschepke.wireguardautotunnel.domain.repository.GeneralSettingRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.LockdownSettingsRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.MonitoringSettingsRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.ProxySettingsRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.TunnelRepository
import com.zaneschepke.wireguardautotunnel.service.ServiceManager
import com.zaneschepke.wireguardautotunnel.util.extensions.toTunnelDnsConfigOrNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

class TunnelCoordinator(
    private val tunnelProvider: TunnelProvider,
    private val serviceManager: ServiceManager,
    private val bootstrapCoordinator: AppBoostrapCoordinator,
    settingsRepository: GeneralSettingRepository,
    private val tunnelRepository: TunnelRepository,
    dnsSettingsRepository: RoomDnsSettingsRepository,
    monitoringSettingsRepository: MonitoringSettingsRepository,
    proxyRepository: ProxySettingsRepository,
    lockdownModeRepository: LockdownSettingsRepository,
    scope: CoroutineScope,
) {

    private val _userOverrideFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val userOverrideFlow = _userOverrideFlow.asSharedFlow()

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

    private val _actions = MutableSharedFlow<TunnelActionEvent>()
    val actions = _actions.asSharedFlow()

    private val runtimeSettingsSnapshotState =
        runtimeSettingsSnapshot.stateIn(
            scope = scope,
            started = SharingStarted.Eagerly,
            initialValue = null,
        )

    private suspend fun getSnapshot(): RuntimeSettingsSnapshot {
        return runtimeSettingsSnapshotState.filterNotNull().first()
    }

    private var lastActiveTunnels: List<Int> = emptyList()
    private val tunnelMutex = Mutex()
    private val _errors = MutableSharedFlow<TunnelErrorEvent>()
    val errors = _errors.asSharedFlow()

    val backendStatus = tunnelProvider.backendStatus

    suspend fun startTunnel(
        config: TunnelConfig,
        source: TunnelActionSource = TunnelActionSource.USER,
    ) = tunnelMutex.withLock {
        // wait for app to be bootstrapped
        bootstrapCoordinator.isReady.first { it }

        if (source == TunnelActionSource.USER) {
            _userOverrideFlow.tryEmit(Unit)
        }

        // enforce single tunnel, for now
        if (backendStatus.value.activeTunnels.isNotEmpty()) {
            stopActiveTunnelsInternal(source)
        }

        startTunnelInternal(config, source)
    }

    suspend fun stopTunnel(id: Int, source: TunnelActionSource = TunnelActionSource.USER) =
        tunnelMutex.withLock {
            if (source == TunnelActionSource.USER) {
                _userOverrideFlow.tryEmit(Unit)
            }
            stopTunnelInternal(id, source)
        }

    suspend fun stopActiveTunnels(source: TunnelActionSource = TunnelActionSource.USER) =
        tunnelMutex.withLock {
            if (source == TunnelActionSource.USER) {
                _userOverrideFlow.tryEmit(Unit)
            }
            stopActiveTunnelsInternal(source)
        }

    private suspend fun startTunnelInternal(
        tunnelConfig: TunnelConfig,
        source: TunnelActionSource,
    ) {

        val snapshot = getSnapshot()
        val settings = snapshot.general
        val dnsSettings = snapshot.dns
        val proxySettings = snapshot.proxy
        val monitoringSettings = snapshot.monitoring
        val lockdownSettings = snapshot.lockdown

        var config = tunnelConfig.getConfig()

        // makes sure Amnezia configs are 2.0 compatible
        config = AmneziaConfigNormalizer.ensureAmneziaCompatibility(config)

        val policy =
            ConfigReconciler.ConfigReconcilePolicy(
                dnsSettings.isGlobalTunnelConfigDnsEnabled,
                settings.isGlobalSplitTunnelEnabled,
                settings.isGlobalAmneziaEnabled,
            )

        val runConfig =
            if (policy.hasAnyOverrides) {
                val globalConfig = tunnelRepository.globalTunnelFlow.firstOrNull()?.getConfig()
                ConfigReconciler.reconcileConfig(config, globalConfig, policy)
            } else config

        // Modification 6: Add compatibility apps to VPN excluded applications
        // Read directly from GeneralSettings to avoid circular dependency
        val finalConfig = if (settings.tunnelMode == TunnelMode.VPN && settings.compatibilityModeEnabled) {
            val compatApps = CompatibilityPackageParser.parse(settings.compatibilityPackages)
            if (compatApps.isNotEmpty()) {
                val included = runConfig.`interface`.includedApplications.orEmpty()
                if (included.isNotEmpty()) {
                    // Include-list mode: remove compat apps from allowed list. If nothing changes,
                    // reuse the existing immutable config instead of allocating two copy objects.
                    val filtered = included.filter { it !in compatApps }
                    when {
                        filtered.size == included.size -> runConfig
                        filtered.isNotEmpty() ->
                            runConfig.copy(
                                `interface` = runConfig.`interface`.copy(includedApplications = filtered),
                            )
                        else -> {
                            // Edge case: ALL included apps are compat apps
                            // Keep original include-list to preserve "allow-list" semantics
                            // Foreground detection will handle stopping VPN when compat app opens
                            Timber.w("CompatFix: include-list would be empty after filtering, preserving original")
                            runConfig
                        }
                    }
                } else {
                    // Exclude-list mode: avoid rebuilding config when all compatibility apps are
                    // already excluded. Preserve original list order when a merge is required.
                    val currentExcluded = runConfig.`interface`.excludedApplications.orEmpty()
                    val merged = LinkedHashSet<String>(currentExcluded.size + compatApps.size)
                    var changed = false
                    for (packageName in currentExcluded) {
                        if (!merged.add(packageName)) changed = true
                    }
                    for (packageName in compatApps) {
                        if (merged.add(packageName)) changed = true
                    }
                    if (!changed) {
                        runConfig
                    } else {
                        runConfig.copy(
                            `interface` =
                                runConfig.`interface`.copy(excludedApplications = merged.toList()),
                        )
                    }
                }
            } else runConfig
        } else runConfig

        val tunnelDnsConfig = dnsSettings.toTunnelDnsConfigOrNull(finalConfig)

        val backendMode =
            when (settings.tunnelMode) {
                TunnelMode.VPN -> {

                    if (!serviceManager.hasVpnPermission()) {
                        _errors.emit(TunnelErrorEvent.VpnPermissionDenied(tunnelConfig.id))
                        return
                    }

                    BackendMode.Vpn(finalConfig)
                }

                TunnelMode.PROXY -> {
                    BackendMode.Proxy.Standard(
                        config = finalConfig,
                        proxyConfig = proxySettings.toProxyConfig(),
                    )
                }

                TunnelMode.LOCK_DOWN -> {
                    BackendMode.Proxy.KillSwitchPrimary(
                        finalConfig,
                        lockdownSettings.toKillSwitchConfig(),
                    )
                }
            }

        tunnelProvider
            .startTunnel(
                tunnel =
                    tunnelConfig.toBackendTunnel(
                        monitoringSettings,
                        settings.tunnelScriptingEnabled,
                        settings,
                    ),
                mode = backendMode,
                tunnelDnsConfig,
            )
            .onSuccess {
                _actions.emit(
                    TunnelActionEvent.Started(tunnelId = tunnelConfig.id, source = source)
                )
            }
            .onFailure {
                Timber.e(it)
                _errors.emit(TunnelErrorEvent.from(it, tunnelConfig.id))
            }
    }

    suspend fun startDefault() {
        tunnelRepository.getDefaultTunnel()?.let { tunnel -> startTunnel(tunnel) }
    }

    suspend fun toggleTunnel(
        tunnelConfig: TunnelConfig,
        source: TunnelActionSource = TunnelActionSource.USER,
    ) = tunnelMutex.withLock {
        if (source == TunnelActionSource.USER) {
            _userOverrideFlow.tryEmit(Unit)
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
                _userOverrideFlow.tryEmit(Unit)
            }

            val active = tunnelProvider.backendStatus.value.activeTunnels
            if (active.isNotEmpty()) {
                lastActiveTunnels = active.keys.toList()

                active.keys.forEach { id ->
                    _actions.emit(TunnelActionEvent.Stopped(tunnelId = id, source = source))
                }

                stopActiveTunnelsInternal(source)
                return@withLock
            }

            val tunnelsToStart =
                when {
                    lastActiveTunnels.isNotEmpty() -> {
                        lastActiveTunnels.mapNotNull { tunnelRepository.getById(it) }
                    }

                    else -> {
                        tunnelRepository.getDefaultTunnel()?.let(::listOf) ?: emptyList()
                    }
                }

            tunnelsToStart.forEach { startTunnelInternal(it, source) }
        }

    private suspend fun stopTunnelInternal(id: Int, source: TunnelActionSource) {
        tunnelProvider
            .stopTunnel(id)
            .onSuccess { _actions.emit(TunnelActionEvent.Stopped(tunnelId = id, source = source)) }
            .onFailure { _errors.emit(TunnelErrorEvent.from(it, id)) }
    }

    private suspend fun stopActiveTunnelsInternal(
        source: TunnelActionSource = TunnelActionSource.USER
    ) {
        val active = tunnelProvider.backendStatus.value.activeTunnels

        active.keys.forEach { id ->
            _actions.emit(TunnelActionEvent.Stopped(tunnelId = id, source = source))
        }

        tunnelProvider.stopActiveTunnels()
    }
}
