package com.zaneschepke.wireguardautotunnel.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.zaneschepke.wireguardautotunnel.core.compatibility.SystemPrivilegeServiceManager
import kotlinx.coroutines.launch

class SystemPrivilegeServiceViewModel(
    private val manager: SystemPrivilegeServiceManager,
) : ViewModel() {
    val state = manager.state

    fun refresh() = manager.refresh()
    fun requestOneTapAuthorization() = manager.requestOneTapAuthorization()
    fun continueOneTapAuthorization() = manager.continueOneTapAuthorization()
    fun queueCompatibilitySetup() = manager.queueCompatibilitySetup()
    fun cancelCompatibilitySetup() = manager.cancelCompatibilitySetup()
    fun completePendingSetup() = manager.finishPendingCompatibilitySetup()
    fun changeAppPermission(packageName: String, request: com.zaneschepke.wireguardautotunnel.core.compatibility.PermissionCommandPolicy.Request, grant: Boolean) = manager.changeAppPermission(packageName, request, grant)
    fun requestConnection() = manager.requestConnection()
    fun requestRootConnection() = manager.requestRootConnection()
    fun startOneTapPairing() = manager.startOneTapPairing()
    fun submitDiscoveredPairingCode(port: Int, code: String) = manager.submitDiscoveredPairingCode(port, code)
    fun pairWirelessDebugging(port: Int, code: String) = manager.pairWirelessDebugging(port, code)
    fun cancelOneTapPairing() = manager.cancelOneTapPairing()
    fun onPairingUiResumed() = manager.onPairingUiResumed()

    fun setBootRecoveryEnabled(enabled: Boolean) = manager.setBootRecoveryEnabled(enabled)
    fun setWatchdogEnabled(enabled: Boolean) = manager.setWatchdogEnabled(enabled)
    fun setOfflinePersistenceEnabled(enabled: Boolean) = manager.setOfflinePersistenceEnabled(enabled)
    fun setTcpPort(port: Int) = manager.setTcpPort(port)
    fun notifyManualRecovery() = manager.openRecoveryNotificationNow()
    fun enableAccessibility() {
        viewModelScope.launch { manager.enableOwnAccessibilityViaShizuku() }
    }
    fun grantUsageAccess() {
        viewModelScope.launch { manager.grantUsageAccessViaShizuku() }
    }
    fun checkOfflineRecovery() {
        viewModelScope.launch { manager.checkOfflineRecoveryCapability() }
    }
}
