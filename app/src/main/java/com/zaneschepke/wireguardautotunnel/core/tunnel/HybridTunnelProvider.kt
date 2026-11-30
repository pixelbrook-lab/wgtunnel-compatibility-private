package com.zaneschepke.wireguardautotunnel.core.tunnel

import com.wgtunnel.backend.Tunnel
import com.wgtunnel.backend.event.TunnelEvent
import com.wgtunnel.backend.model.BackendMode
import com.wgtunnel.backend.model.dns.TunnelDnsConfig
import com.wgtunnel.backend.state.BackendStatus
import com.wgtunnel.parser.Config
import com.zaneschepke.wireguardautotunnel.core.compat.CompatModeRepository
import com.zaneschepke.wireguardautotunnel.core.compat.KernelEligibility
import com.zaneschepke.wireguardautotunnel.core.compat.KernelTunnelManager
import com.zaneschepke.wireguardautotunnel.core.compat.permitsKernelStealth
import com.zaneschepke.wireguardautotunnel.domain.model.LockdownSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.plus
import timber.log.Timber

class HybridTunnelProvider(
    private val delegate: TunnelProvider,
    private val kernelManager: KernelTunnelManager,
    private val compatRepository: CompatModeRepository,
    applicationScope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
) : TunnelProvider {

    override val backendStatus: StateFlow<BackendStatus> =
        combine(delegate.backendStatus, kernelManager.activeTunnels) { base, kernelTunnels ->
                if (kernelTunnels.isEmpty()) base
                else base.copy(activeTunnels = base.activeTunnels + kernelTunnels)
            }
            .stateIn(
                scope = applicationScope.plus(ioDispatcher),
                started = SharingStarted.Eagerly,
                initialValue = BackendStatus(),
            )

    override val events: Flow<TunnelEvent> = delegate.events

    suspend fun shouldUseKernelStealth(mode: BackendMode, outerConfig: Config?): Boolean {
        if (mode !is BackendMode.Vpn) return false
        val compat = compatRepository.current()
        if (!compat.permitsKernelStealth) return false
        return kernelManager.checkEligibility(mode.config, outerConfig) ==
            KernelEligibility.Eligible
    }

    override suspend fun startTunnel(
        tunnel: Tunnel,
        mode: BackendMode,
        tunnelDnsConfig: TunnelDnsConfig?,
        outerConfig: Config?,
    ): Result<Unit> {
        if (mode is BackendMode.Vpn) {
            val compat = compatRepository.current()
            if (compat.permitsKernelStealth) {
                when (val eligibility = kernelManager.checkEligibility(mode.config, outerConfig)) {
                    KernelEligibility.Eligible -> {
                        delegate.stopActiveTunnels()
                        return kernelManager.start(tunnel, mode, tunnelDnsConfig, outerConfig)
                    }
                    is KernelEligibility.Ineligible -> {
                        Timber.i(
                            "Kernel stealth skipped for tunnel %s (%s); falling back to VpnService",
                            tunnel.name,
                            eligibility.reason,
                        )
                    }
                }
            }
        }
        kernelManager.stopAll()
        return delegate.startTunnel(tunnel, mode, tunnelDnsConfig, outerConfig)
    }

    override suspend fun stopTunnel(tunnelId: Int): Result<Unit> {
        return if (kernelManager.isActive(tunnelId)) {
            kernelManager.stop(tunnelId)
        } else {
            delegate.stopTunnel(tunnelId)
        }
    }

    override suspend fun stopActiveTunnels(): Result<Unit> {
        val kernelResult = kernelManager.stopAll()
        val delegateResult = delegate.stopActiveTunnels()
        return if (kernelResult.isFailure) kernelResult else delegateResult
    }

    override suspend fun setLockDown(settings: LockdownSettings): Result<Unit> {
        kernelManager.stopAll()
        return delegate.setLockDown(settings)
    }

    override suspend fun disableLockDown(): Result<Unit> = delegate.disableLockDown()

    override suspend fun updateTunnel(tunnel: Tunnel): Result<Unit> {
        return if (kernelManager.isActive(tunnel.id)) {
            kernelManager.updateTunnel(tunnel)
        } else {
            delegate.updateTunnel(tunnel)
        }
    }
}
