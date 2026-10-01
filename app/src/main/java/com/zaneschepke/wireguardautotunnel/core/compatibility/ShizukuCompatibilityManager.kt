package com.zaneschepke.wireguardautotunnel.core.compatibility

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Compatibility privilege facade.
 *
 * Preferred signal source: an already-running Shizuku/Sui server through
 * [ShizukuFastActivityMonitor]. Fallback: WG Tunnel's embedded Root/ADB service. Existing settings
 * and UI APIs keep their historical names so database migrations are unnecessary.
 */
class ShizukuCompatibilityManager(
    private val systemPrivilegeServiceManager: SystemPrivilegeServiceManager,
    private val fastActivityMonitor: ShizukuFastActivityMonitor,
    private val applicationScope: CoroutineScope,
) {
    data class State(
        val binderAvailable: Boolean = false,
        val permissionGranted: Boolean = false,
        val serverUid: Int? = null,
        val serverVersion: Int? = null,
        val activityWatcherGranted: Boolean = false,
        val monitorRunning: Boolean = false,
        val monitorVerified: Boolean = false,
        val usingFastShizukuPath: Boolean = false,
        val lastError: String? = null,
    ) {
        val ready: Boolean
            get() = binderAvailable && permissionGranted && activityWatcherGranted
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private var started = false
    private var stateJob: Job? = null

    fun start() {
        if (started) return
        started = true
        stateJob =
            applicationScope.launch {
                combine(systemPrivilegeServiceManager.state, fastActivityMonitor.state) { embedded, fast ->
                    // Prefer Shizuku only once it is actually authorized/connected. Merely having
                    // the Shizuku app installed must not hide a healthy embedded fallback.
                    val useFast = fast.permissionGranted && fast.serviceConnected
                    if (useFast) {
                        State(
                            binderAvailable = fast.binderAvailable,
                            permissionGranted = fast.permissionGranted,
                            serverUid = fast.serverUid,
                            serverVersion = fast.serverVersion,
                            activityWatcherGranted = fast.monitorRunning,
                            monitorRunning = fast.monitorRunning,
                            monitorVerified = fast.monitorVerified,
                            usingFastShizukuPath = true,
                            lastError = fast.lastError,
                        )
                    } else {
                        State(
                            binderAvailable = embedded.binderAvailable || fast.binderAvailable,
                            permissionGranted = embedded.permissionGranted,
                            serverUid = embedded.serverUid,
                            serverVersion = fast.serverVersion,
                            activityWatcherGranted = embedded.activityWatcherGranted,
                            monitorRunning = embedded.monitorRunning,
                            monitorVerified = embedded.monitorVerified,
                            usingFastShizukuPath = false,
                            lastError = fast.lastError ?: embedded.lastError,
                        )
                    }
                }
                    .distinctUntilChanged()
                    .collect { _state.value = it }
            }
    }

    /**
     * First try the user-visible Shizuku/Sui fast path. If no Shizuku binder is alive, retain the
     * previous behavior and connect WG Tunnel's embedded Root/ADB service.
     */
    fun requestConnection() {
        if (!fastActivityMonitor.requestPermissionOrConnect()) {
            systemPrivilegeServiceManager.requestConnection()
        }
    }

    /** Historical API name retained for SettingsViewModel compatibility. */
    fun requestShizukuPermission() = requestConnection()

    fun refresh() {
        fastActivityMonitor.refresh()
        systemPrivilegeServiceManager.refresh()
    }
}
