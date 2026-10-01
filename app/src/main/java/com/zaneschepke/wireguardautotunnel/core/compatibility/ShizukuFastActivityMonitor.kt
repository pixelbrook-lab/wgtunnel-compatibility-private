package com.zaneschepke.wireguardautotunnel.core.compatibility

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import com.zaneschepke.wireguardautotunnel.core.compatibility.shizuku.IShizukuActivityCallback
import com.zaneschepke.wireguardautotunnel.core.compatibility.shizuku.IShizukuActivityMonitor
import com.zaneschepke.wireguardautotunnel.core.compatibility.shizuku.ShizukuActivityMonitorUserService
import com.zaneschepke.wireguardautotunnel.domain.repository.GeneralSettingRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import rikka.shizuku.Shizuku
import timber.log.Timber

/**
 * Optional fast foreground/activity signal path backed by an already-running Shizuku/Sui server.
 *
 * This does not replace WG Tunnel's embedded Root/ADB privilege service. When Shizuku is available
 * and authorized, its UserService runs a passive filtered WindowManager event stream locally as shell/root and
 * becomes the preferred event source. If Shizuku is absent, denied, killed, or the monitor exits,
 * [SystemPrivilegeServiceManager] is automatically released to resume the existing embedded path.
 */
class ShizukuFastActivityMonitor(
    private val context: Context,
    private val settingsRepository: GeneralSettingRepository,
    private val compatibilityPreferences: CompatibilityPreferences,
    private val systemPrivilegeServiceManager: SystemPrivilegeServiceManager,
    private val applicationScope: CoroutineScope,
) {
    data class State(
        val binderAvailable: Boolean = false,
        val permissionGranted: Boolean = false,
        val serverUid: Int? = null,
        val serverVersion: Int? = null,
        val serviceConnected: Boolean = false,
        val monitorRunning: Boolean = false,
        val monitorVerified: Boolean = false,
        val lastError: String? = null,
    ) {
        val ready: Boolean
            get() = binderAvailable && permissionGranted && serviceConnected && monitorRunning
    }

    private data class Config(
        val enabled: Boolean,
        val packages: Set<String>,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile private var started = false
    @Volatile private var binding = false
    @Volatile private var config = Config(false, emptySet())
    @Volatile private var remote: IShizukuActivityMonitor? = null
    @Volatile private var ownsPreferredMonitor = false

    private val userServiceArgs by lazy(LazyThreadSafetyMode.NONE) {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShizukuActivityMonitorUserService::class.java.name),
        )
            .daemon(false)
            .tag("wg_compat_activity")
            .processNameSuffix("compat_activity")
            .debuggable(false)
            .version(USER_SERVICE_VERSION)
    }

    private val callback =
        object : IShizukuActivityCallback.Stub() {
            override fun onMonitorReady() {
                applicationScope.launch {
                    // A stop/config change can race the remote process start. Never let a late READY
                    // callback reclaim the preferred source after compatibility was disabled.
                    if (!config.enabled || config.packages.isEmpty()) {
                        runCatching { remote?.stopMonitor() }
                        releasePreferredMonitorOwnership()
                        _state.value =
                            _state.value.copy(monitorRunning = false, monitorVerified = false)
                        return@launch
                    }
                    _state.value =
                        _state.value.copy(
                            monitorRunning = true,
                            lastError = null,
                        )
                    // A running logcat has not yet proved it can read WM events. Keep both
                    // the embedded reader and Accessibility/UsageStats fallback until first data.
                    Timber.i("CompatShizuku FAST_MONITOR_READY uid=${_state.value.serverUid}")
                }
            }

            override fun onActivityEvent(
                event: String?,
                packageName: String?,
                elapsedRealtimeMs: Long,
            ) {
                val pkg = packageName?.trim().orEmpty()
                if (pkg.isBlank()) return
                val snapshot = config
                if (!snapshot.enabled || snapshot.packages.isEmpty()) return

                // The UserService emits callbacks serially from one reader thread. Keep this ingress
                // path synchronous and tiny instead of allocating an extra coroutine for every
                // activity event; CompatibilityModeManager still serializes all state transitions
                // on its Main.immediate scope. This preserves ordering and lowers dispatch overhead.
                val current = _state.value
                val firstVerified = !current.monitorVerified
                if (firstVerified || !current.monitorRunning || current.lastError != null) {
                    _state.value =
                        current.copy(
                            monitorRunning = true,
                            monitorVerified = true,
                            lastError = null,
                        )
                }
                if (firstVerified) {
                    if (!ownsPreferredMonitor) {
                        ownsPreferredMonitor = true
                        systemPrivilegeServiceManager.setExternalFastMonitorActive(true)
                    }
                    CompatibilityModeManager.onPrivilegedMonitorStateChanged(
                        PRIVILEGED_SOURCE,
                        true,
                    )
                    Timber.i("CompatShizuku FAST_MONITOR_VERIFIED event=$event pkg=$pkg")
                }

                // Settings can change concurrently with the binder callback. Never dispatch an
                // event against a stale package snapshot after compatibility was disabled or its
                // package list was replaced. A subsequent system event will use the fresh config.
                if (config !== snapshot) return
                dispatchActivityEvent(
                    event = event.orEmpty(),
                    packageName = pkg,
                    elapsedRealtimeMs = elapsedRealtimeMs,
                    target = pkg in snapshot.packages,
                )
            }

            override fun onMonitorError(message: String?) {
                applicationScope.launch {
                    if (!config.enabled || config.packages.isEmpty()) {
                        releasePreferredMonitorOwnership()
                        _state.value =
                            _state.value.copy(monitorRunning = false, monitorVerified = false)
                        return@launch
                    }
                    failFastPath(message ?: "Shizuku activity monitor failed")
                }
            }
        }

    private val serviceConnection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                binding = false
                if (service == null || !service.pingBinder()) {
                    applicationScope.launch { failFastPath("Shizuku UserService binder unavailable") }
                    return
                }
                val monitor = IShizukuActivityMonitor.Stub.asInterface(service)
                remote = monitor
                _state.value = _state.value.copy(serviceConnected = true, lastError = null)
                try {
                    monitor.setCallback(callback)
                    if (config.enabled && config.packages.isNotEmpty()) {
                        startRemoteMonitor(monitor)
                    }
                } catch (e: RemoteException) {
                    applicationScope.launch { failFastPath(e.message ?: "Shizuku UserService call failed") }
                } catch (e: RuntimeException) {
                    applicationScope.launch { failFastPath(e.message ?: "Shizuku UserService call failed") }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                binding = false
                remote = null
                applicationScope.launch { failFastPath("Shizuku UserService disconnected") }
            }
        }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        applicationScope.launch { refreshBinderState(bindIfPossible = true) }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        applicationScope.launch {
            remote = null
            binding = false
            releasePreferredMonitorOwnership()
            CompatibilityModeManager.onPrivilegedMonitorStateChanged(PRIVILEGED_SOURCE, false)
            _state.value = State(lastError = "Shizuku server stopped; embedded privilege fallback restored")
        }
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == PERMISSION_REQUEST_CODE) {
                applicationScope.launch {
                    val granted = grantResult == PackageManager.PERMISSION_GRANTED
                    refreshBinderState(bindIfPossible = granted)
                    if (granted) systemPrivilegeServiceManager.finishPendingCompatibilitySetup()
                    if (!granted) {
                        _state.value = _state.value.copy(lastError = "Shizuku permission denied")
                    }
                }
            }
        }

    fun start() {
        if (started) return
        started = true
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)

        applicationScope.launch {
            combine(settingsRepository.flow, compatibilityPreferences.handlingMode) { settings, mode ->
                Config(
                    enabled =
                        settings.compatibilityModeEnabled &&
                            settings.shizukuCompatibilityEnabled &&
                            mode == CompatibilityHandlingMode.SMART_PAUSE,
                    packages = CompatibilityPackageParser.parse(settings.compatibilityPackages),
                )
            }
                .distinctUntilChanged()
                .collect { newConfig ->
                    config = newConfig
                    reconcile()
                }
        }
        applicationScope.launch { refreshBinderState(bindIfPossible = true) }
    }

    /** User-triggered from the advanced-compatibility UI. */
    fun requestPermissionOrConnect(): Boolean {
        if (!safeBinderAlive()) return false
        return try {
            if (Shizuku.isPreV11()) {
                _state.value = _state.value.copy(lastError = "Shizuku API v11+ is required")
                false
            } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                applicationScope.launch { refreshBinderState(bindIfPossible = true) }
                true
            } else if (Shizuku.shouldShowRequestPermissionRationale()) {
                _state.value = _state.value.copy(lastError = "Shizuku permission was denied")
                false
            } else {
                Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
                true
            }
        } catch (e: RuntimeException) {
            _state.value = _state.value.copy(lastError = e.message ?: "Shizuku permission request failed")
            false
        }
    }

    fun refresh() {
        applicationScope.launch { refreshBinderState(bindIfPossible = true) }
    }

    private fun reconcile() {
        if (!config.enabled || config.packages.isEmpty()) {
            runCatching { remote?.stopMonitor() }
            CompatibilityModeManager.onPrivilegedMonitorStateChanged(PRIVILEGED_SOURCE, false)
            _state.value = _state.value.copy(monitorRunning = false, monitorVerified = false)
            releasePreferredMonitorOwnership()
            return
        }
        applicationScope.launch { refreshBinderState(bindIfPossible = true) }
    }

    private suspend fun refreshBinderState(bindIfPossible: Boolean) {
        val binderAlive = safeBinderAlive()
        if (!binderAlive) {
            releasePreferredMonitorOwnership()
            CompatibilityModeManager.onPrivilegedMonitorStateChanged(PRIVILEGED_SOURCE, false)
            _state.value = _state.value.copy(
                binderAvailable = false,
                permissionGranted = false,
                serviceConnected = false,
                monitorRunning = false,
                monitorVerified = false,
            )
            return
        }

        val permissionGranted =
            runCatching { Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED }
                .getOrDefault(false)
        val uid = runCatching { Shizuku.getUid() }.getOrNull()
        val version = runCatching { Shizuku.getVersion() }.getOrNull()
        _state.value =
            _state.value.copy(
                binderAvailable = true,
                permissionGranted = permissionGranted,
                serverUid = uid,
                serverVersion = version,
            )
        if (bindIfPossible && permissionGranted && config.enabled && config.packages.isNotEmpty()) {
            bindUserServiceIfNeeded()
        }
    }

    private fun bindUserServiceIfNeeded() {
        val connected = remote
        if (connected != null) {
            startRemoteMonitor(connected)
            return
        }
        if (binding) return
        binding = true
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
            Timber.i("CompatShizuku USER_SERVICE_BIND_REQUESTED")
        } catch (e: RuntimeException) {
            binding = false
            applicationScope.launch { failFastPath(e.message ?: "Unable to bind Shizuku UserService") }
        }
    }

    private fun startRemoteMonitor(monitor: IShizukuActivityMonitor) {
        if (_state.value.monitorRunning) return
        // No global controller is installed anymore, so there is no need for a timed handoff. Start
        // Shizuku immediately; only a real activity event suspends the embedded duplicate reader.
        try {
            if (remote === monitor && config.enabled && config.packages.isNotEmpty()) {
                monitor.startMonitor()
                _state.value = _state.value.copy(monitorRunning = true, lastError = null)
            }
        } catch (e: Exception) {
            applicationScope.launch {
                failFastPath(e.message ?: "Shizuku monitor start failed")
            }
        }
    }

    private fun dispatchActivityEvent(
        event: String,
        packageName: String,
        elapsedRealtimeMs: Long,
        target: Boolean,
    ) {
        when (event) {
            "STARTING" -> {
                if (!target) return
                Timber.i(
                    "CompatShizuku ACTIVITY_STARTING pkg=$packageName target=true " +
                        "sourceElapsed=$elapsedRealtimeMs receiveElapsed=${SystemClock.elapsedRealtime()}"
                )
                CompatibilityModeManager.onPreemptiveEnter(packageName)
            }
            "RESUMING" -> {
                if (target) {
                    Timber.i(
                        "CompatShizuku ACTIVITY_RESUMING pkg=$packageName target=true " +
                            "sourceElapsed=$elapsedRealtimeMs receiveElapsed=${SystemClock.elapsedRealtime()}"
                    )
                    CompatibilityModeManager.onPreemptiveEnter(packageName)
                }
                // Every RESUMING package is significant. A normal app becoming foreground is what
                // ends a compatibility foreground session and permits VPN restoration.
                CompatibilityModeManager.onPrivilegedForegroundAppDetected(packageName)
            }
        }
    }

    private suspend fun failFastPath(message: String) {
        Timber.w("CompatShizuku FAST_MONITOR_FAILED error=$message")
        CompatibilityModeManager.onPrivilegedMonitorStateChanged(PRIVILEGED_SOURCE, false)
        runCatching { remote?.stopMonitor() }
        remote = null
        binding = false
        releasePreferredMonitorOwnership()
        _state.value =
            _state.value.copy(
                serviceConnected = false,
                monitorRunning = false,
                monitorVerified = false,
                lastError = message,
            )
    }

    private fun releasePreferredMonitorOwnership() {
        CompatibilityModeManager.onPrivilegedMonitorStateChanged(PRIVILEGED_SOURCE, false)
        if (!ownsPreferredMonitor) return
        ownsPreferredMonitor = false
        systemPrivilegeServiceManager.setExternalFastMonitorActive(false)
    }

    private fun safeBinderAlive(): Boolean =
        try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }

    private companion object {
        const val PERMISSION_REQUEST_CODE = 0x5747
        const val USER_SERVICE_VERSION = 4
        const val PRIVILEGED_SOURCE = "shizuku"
    }
}
