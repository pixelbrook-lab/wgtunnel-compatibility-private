package com.zaneschepke.wireguardautotunnel.core.tunnel

import com.wgtunnel.backend.Tunnel
import com.wgtunnel.backend.event.TunnelEvent
import com.wgtunnel.backend.exception.BackendException
import com.wgtunnel.backend.model.BackendMode
import com.wgtunnel.backend.model.dns.TunnelDnsConfig
import com.wgtunnel.backend.state.BackendStatus
import com.wgtunnel.parser.Config
import com.zaneschepke.wireguardautotunnel.core.compat.CompatSettings
import com.zaneschepke.wireguardautotunnel.core.compat.KernelEligibility
import com.zaneschepke.wireguardautotunnel.core.compat.KernelTunnelManager
import com.zaneschepke.wireguardautotunnel.core.compat.permitsKernelStealth
import com.zaneschepke.wireguardautotunnel.domain.model.LockdownSettings
import com.zaneschepke.wireguardautotunnel.service.ServiceManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import timber.log.Timber

class HybridTunnelProvider(
    private val delegate: TunnelProvider,
    private val kernelManager: KernelTunnelManager,
    private val serviceManager: ServiceManager,
    applicationScope: CoroutineScope,
    ioDispatcher: CoroutineDispatcher,
) : TunnelProvider {

    private val status = MutableStateFlow(delegate.backendStatus.value)
    override val backendStatus: StateFlow<BackendStatus> = status.asStateFlow()

    private val kernelActive = MutableStateFlow(kernelManager.hasActiveTunnel())
    val isKernelBackendActive: StateFlow<Boolean> = kernelActive.asStateFlow()

    override val events: Flow<TunnelEvent> = delegate.events

    init {
        applicationScope.launch(ioDispatcher) {
            combine(delegate.backendStatus, kernelManager.activeTunnels) { _, _ -> Unit }
                .collect { publishStatus() }
        }
    }

    // The auto-tunnel reconciler reads status as soon as its action returns.
    @Synchronized
    private fun publishStatus() {
        val ordinary = delegate.backendStatus.value
        val kernel = kernelManager.activeTunnels.value
        status.value =
            if (kernel.isEmpty()) ordinary
            else ordinary.copy(activeTunnels = ordinary.activeTunnels + kernel)
        kernelActive.value = kernel.isNotEmpty()
    }

    internal suspend fun canUseKernel(
        settings: CompatSettings,
        config: Config,
        tunnelDnsConfig: TunnelDnsConfig?,
        outerConfig: Config?,
    ): Boolean =
        settings.permitsKernelStealth &&
            tunnelDnsConfig == null &&
            kernelManager.checkEligibility(config, outerConfig) == KernelEligibility.Eligible &&
            kernelManager.probeKernelSupport()

    internal suspend fun startSelected(
        tunnel: Tunnel,
        ordinaryMode: BackendMode,
        kernelMode: BackendMode.Vpn?,
        tunnelDnsConfig: TunnelDnsConfig?,
        outerConfig: Config?,
    ): Result<Boolean> {
        if (kernelMode != null) {
            if (delegate.backendStatus.value.activeTunnels.isNotEmpty()) {
                val stopped = delegate.stopActiveTunnels()
                publishStatus()
                stopped.exceptionOrNull()?.let {
                    return Result.failure(it)
                }
            }

            val started = kernelManager.start(tunnel, kernelMode, null, outerConfig)
            publishStatus()
            val failure = started.exceptionOrNull() ?: return Result.success(true)
            if (failure is CancellationException) throw failure
            if (kernelManager.hasPendingCleanup() || kernelManager.hasGuard())
                return Result.failure(failure)

            Timber.w(
                "Kernel WireGuard could not start for tunnel %d (%s); checking ordinary VPN fallback",
                tunnel.id,
                failure.javaClass.simpleName,
            )
        }

        return startTunnel(tunnel, ordinaryMode, tunnelDnsConfig, outerConfig).map { false }
    }

    override suspend fun startTunnel(
        tunnel: Tunnel,
        mode: BackendMode,
        tunnelDnsConfig: TunnelDnsConfig?,
        outerConfig: Config?,
    ): Result<Unit> {
        if (mode is BackendMode.Vpn && !serviceManager.hasVpnPermission()) {
            return Result.failure(BackendException.Unauthorized("VPN permission denied"))
        }
        val stopped = kernelManager.stopAll()
        publishStatus()
        if (stopped.isFailure) return stopped
        return delegate.startTunnel(tunnel, mode, tunnelDnsConfig, outerConfig).also {
            publishStatus()
        }
    }

    override suspend fun stopTunnel(tunnelId: Int): Result<Unit> {
        val result =
            when {
                kernelManager.isActive(tunnelId) -> kernelManager.stop(tunnelId)
                !kernelManager.hasActiveTunnel() &&
                    (kernelManager.hasPendingCleanup() || kernelManager.hasGuard()) -> {
                    val stopped = kernelManager.stopAll()
                    if (
                        stopped.isFailure || tunnelId !in delegate.backendStatus.value.activeTunnels
                    )
                        stopped
                    else delegate.stopTunnel(tunnelId)
                }
                else -> delegate.stopTunnel(tunnelId)
            }
        publishStatus()
        return result
    }

    override suspend fun stopActiveTunnels(): Result<Unit> = stopForReplacement(false)

    internal suspend fun stopForReplacement(keepGuard: Boolean): Result<Unit> {
        val kernelResult = kernelManager.stopAll(keepGuard)
        val delegateResult = delegate.stopActiveTunnels()
        publishStatus()
        return if (kernelResult.isFailure) kernelResult else delegateResult
    }

    override suspend fun setLockDown(settings: LockdownSettings): Result<Unit> {
        val stopped = kernelManager.stopAll()
        publishStatus()
        if (stopped.isFailure) return stopped
        return delegate.setLockDown(settings).also { publishStatus() }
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
