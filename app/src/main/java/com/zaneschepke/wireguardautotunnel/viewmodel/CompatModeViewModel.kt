package com.zaneschepke.wireguardautotunnel.viewmodel

import androidx.lifecycle.ViewModel
import com.zaneschepke.wireguardautotunnel.core.compat.CompatModeCoordinator
import com.zaneschepke.wireguardautotunnel.core.compat.CompatModeRepository
import com.zaneschepke.wireguardautotunnel.core.compat.CompatMonitorOrchestrator
import com.zaneschepke.wireguardautotunnel.core.compat.CompatRuntimeState
import com.zaneschepke.wireguardautotunnel.core.compat.CompatSettings
import com.zaneschepke.wireguardautotunnel.core.compat.KernelTunnelManager
import com.zaneschepke.wireguardautotunnel.core.compat.XposedCompatBridge
import com.zaneschepke.wireguardautotunnel.domain.model.InstalledPackage
import com.zaneschepke.wireguardautotunnel.domain.repository.InstalledPackageRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import org.orbitmvi.orbit.OrbitContainerHost
import org.orbitmvi.orbit.viewmodel.orbitContainer

data class CompatModeUiState(
    val runtime: CompatRuntimeState = CompatRuntimeState(),
    val packages: List<InstalledPackage> = emptyList(),
)

class CompatModeViewModel(
    private val repository: CompatModeRepository,
    coordinator: CompatModeCoordinator,
    private val monitors: CompatMonitorOrchestrator,
    private val bridge: XposedCompatBridge,
    packages: InstalledPackageRepository,
    private val kernel: KernelTunnelManager,
) : OrbitContainerHost<CompatModeUiState, CompatModeUiState, Nothing>, ViewModel() {
    override val container =
        orbitContainer<CompatModeUiState, Nothing>(CompatModeUiState()) {
            intent {
                repeatOnSubscription {
                    combine(coordinator.state, packages.installedPackages, ::CompatModeUiState)
                        .collect { next -> reduce { next } }
                }
            }
        }

    fun update(transform: (CompatSettings) -> CompatSettings) = intent {
        repository.update(transform)
    }

    internal val guardStatus = kernel.guardStatus
    internal val guardFailed = MutableStateFlow(false)
    internal val dnsGuardStatus = kernel.dnsGuardStatus

    fun updateProtection(enabled: Boolean) = intent {
        try {
            kernel.setAppProtection(enabled)
            guardFailed.value = false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            guardFailed.value = true
        }
    }

    fun refreshDnsGuard() = intent { kernel.refreshDnsGuard() }

    fun setDnsGuardRunning(enabled: Boolean) = intent { kernel.setDnsGuardRunning(enabled) }

    fun updateDnsGuardConfig(failClosed: Boolean, blockDohBypass: Boolean) = intent {
        kernel.updateDnsGuardConfig(failClosed, blockDohBypass)
    }

    fun requestRoot() = intent { monitors.requestRoot() }

    fun requestShizuku() = intent { monitors.requestShizuku() }

    fun refresh() = intent {
        monitors.refresh()
        bridge.refreshScope()
        kernel.refreshDnsGuard()
    }

    fun requestScopes(packages: Set<String>) = intent { bridge.requestScopes(packages) }

    fun removeScope(pkg: String) = intent { bridge.removeScope(pkg) }
}
