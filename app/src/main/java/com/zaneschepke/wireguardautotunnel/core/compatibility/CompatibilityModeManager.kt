package com.zaneschepke.wireguardautotunnel.core.compatibility

import android.app.ActivityManager
import android.app.Application
import android.provider.Telephony
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import com.zaneschepke.wireguardautotunnel.core.orchestration.TunnelCoordinator
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelActionSource
import com.zaneschepke.wireguardautotunnel.domain.model.TunnelConfig
import com.zaneschepke.wireguardautotunnel.domain.repository.GeneralSettingRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.TunnelRepository
import com.zaneschepke.wireguardautotunnel.service.autotunnel.AutoTunnelStateHolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import timber.log.Timber

class CompatibilityModeManager(
    private val context: Application,
    private val foregroundAppDetector: ForegroundAppDetector,
    private val tunnelCoordinator: TunnelCoordinator,
    private val tunnelRepository: TunnelRepository,
    private val autoTunnelStateHolder: AutoTunnelStateHolder,
    private val settingsRepository: GeneralSettingRepository,
    private val compatibilityPreferences: CompatibilityPreferences,
) {
    // Application-level scope — NEVER cancelled by Activity lifecycle
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // Stable application services/requests are cached once. Compatibility launches can be latency
    // sensitive, so avoid rebuilding the same NetworkRequest and service lookup on every entry.
    private val connectivityManager by lazy {
        context.getSystemService(ConnectivityManager::class.java)
    }
    private val vpnNetworkRequest by lazy {
        NetworkRequest.Builder()
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .build()
    }

    private val launchMutex = Mutex()
    // Main-thread scoped: our transparent launch Activity is not a user departure.
    private var explicitLaunchPreparing = false
    private var explicitLaunchCandidate: String? = null
    private val visitedCompatibilityPackages = mutableSetOf<String>()
    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()

    enum class CompatState {
        DISABLED, IDLE, PAUSING, PAUSED, EXIT_DELAY, RESUMING, ERROR
    }

    private val _compatState = MutableStateFlow(CompatState.DISABLED)
    val compatState: StateFlow<CompatState> = _compatState.asStateFlow()

    private var restoreJob: Job? = null
    private var enterJob: Job? = null
    private var routingRebuildJob: Job? = null
    private var pendingRestoreWasTransient: Boolean = false
    private var scopeJob: Job? = null
    private var accessibilityStateJob: Job? = null
    private var settingsJob: Job? = null
    private val initialSettingsApplied = CompletableDeferred<Unit>()
    private var useAccessibility: Boolean = false

    // ---- Config (synced from Room Flow) ----
    private var enabledPackages: Set<String> = emptySet()
    private var restoreDelayMs: Long = 2000L
    private var isEnabled: Boolean = false
    private var handlingMode: CompatibilityHandlingMode = CompatibilityHandlingMode.SMART_PAUSE

    // ---- Runtime session state (NEVER cleared by config or Flow) ----
    private var savedTunnelConfig: TunnelConfig? = null
    private var savedTunnelId: Int? = null
    private var pausedByCompat: Boolean = false
    private var sessionGeneration: Long = 0

    // ---- Single source of truth for foreground ----
    // Updated only by real foreground transition sources: Accessibility, privileged Activity
    // RESUMING events, or the foreground-only UsageEvents fallback. Background process/task
    // existence is never allowed to own compatibility pause state.
    @Volatile private var confirmedForegroundPackage: String? = null
    @Volatile private var confirmedForegroundAt: Long = 0L
    private var confirmedForegroundImmediateRestore = false

    // Event-driven privileged sources (Shizuku / embedded Root-ADB WindowManager event stream). When any
    // source is active there is no reason to wake the app every second for UsageStats polling.
    // Mutated only on [scope] (Main.immediate).
    private val privilegedMonitorSources = linkedSetOf<String>()

    companion object {
        private const val PREEMPTIVE_CONFIRM_MS = 1500L
        private const val VPN_NETWORK_GONE_TIMEOUT_MS = 1500L
        private const val VPN_NETWORK_FALLBACK_POLL_MS = 150L
        private const val TRANSIENT_SYSTEM_GRACE_MS = 1800L
        private var instance: CompatibilityModeManager? = null

        fun init(manager: CompatibilityModeManager) {
            instance = manager
            Timber.i("CompatFix: SINGLETON_INIT instance=${System.identityHashCode(manager)}")
        }

        fun onForegroundAppDetected(packageName: String) {
            val mgr = instance
            if (mgr == null) {
                Timber.w("CompatFix: onForegroundAppDetected but instance is NULL pkg=$packageName")
                return
            }
            mgr.scope.launch {
                // Only Accessibility entry point sets useAccessibility = true. All foreground state
                // transitions are serialized onto the manager's Main.immediate scope so Accessibility
                // and privileged monitor callbacks cannot mutate the compatibility session concurrently.
                mgr.useAccessibility = true
                mgr.stopUsageStatsPolling()
                mgr.handleForegroundAppChanged(packageName)
            }
        }

        /**
         * Preemptive enter from Launcher/Recents click detection.
         * Called before the target App's TYPE_WINDOW_STATE_CHANGED arrives.
         */
        /** Explicit launch gates target startup on disappearance of all visible VPN networks. */
        suspend fun launchAfterVpnPause(packageName: String, launch: () -> Unit): Boolean {
            val mgr = instance ?: return false
            return withContext(Dispatchers.Main.immediate) {
                mgr.launchMutex.withLock {
                    if (mgr.settingsJob != null && withTimeoutOrNull(3000) { mgr.initialSettingsApplied.await() } == null)
                        return@withLock false
                    if (!mgr.isEnabled || mgr.handlingMode != CompatibilityHandlingMode.SMART_PAUSE ||
                        packageName !in mgr.enabledPackages) return@withLock false
                    if (!ForegroundAppAccessibilityService.isRunning.value && mgr.privilegedMonitorSources.isEmpty() &&
                        !mgr.foregroundAppDetector.hasUsageStatsPermission()) return@withLock false
                    mgr.explicitLaunchPreparing = true
                    mgr.explicitLaunchCandidate = packageName
                    var dispatched = false
                    try {
                        if (mgr.tunnelCoordinator.backendStatus.value.activeTunnels.isNotEmpty()) {
                            mgr.handlePreemptiveEnter(packageName, confirmationWindowMs = 6000L)
                            val paused = withTimeoutOrNull(4000) { mgr.isPaused.filter { it }.first() }
                            if (paused == null) return@withLock false
                        }
                        val generation = mgr.sessionGeneration
                        if (!mgr.awaitVpnNetworkGone(VPN_NETWORK_GONE_TIMEOUT_MS) || !mgr.confirmNoVpnForExplicitLaunch() ||
                            generation != mgr.sessionGeneration || !mgr.isEnabled ||
                            mgr.handlingMode != CompatibilityHandlingMode.SMART_PAUSE ||
                            packageName !in mgr.enabledPackages ||
                            mgr.tunnelCoordinator.backendStatus.value.activeTunnels.isNotEmpty()) return@withLock false
                        // No suspension between the last checks and dispatching the target Intent.
                        launch()
                        dispatched = true
                        true
                    } finally {
                        mgr.explicitLaunchPreparing = false
                        if (!dispatched) mgr.explicitLaunchCandidate = null
                    }
                }
            }
        }

        fun onPreemptiveEnter(packageName: String) {
            val mgr = instance
            if (mgr == null) {
                Timber.w("CompatFix: onPreemptiveEnter but instance is NULL pkg=$packageName")
                return
            }
            mgr.scope.launch { mgr.handlePreemptiveEnter(packageName) }
        }

        /**
         * Foreground transition reported by a privileged system-level detector (for example the
         * optional Shizuku WindowManager event monitor). Unlike the Accessibility entry point this
         * must not mark Accessibility as available or change the UsageStats fallback lifecycle.
         */
        fun onPrivilegedForegroundAppDetected(packageName: String) {
            val mgr = instance
            if (mgr == null) {
                Timber.w(
                    "CompatFix: onPrivilegedForegroundAppDetected but instance is NULL pkg=$packageName"
                )
                return
            }
            mgr.scope.launch {
                mgr.handleForegroundAppChanged(packageName, immediateRestore = true)
            }
        }

        /**
         * Marks an event-driven privileged foreground source as active/inactive. While at least one
         * privileged source is alive, the 1-second UsageStats fallback is suspended completely.
         * Sources are keyed so a Shizuku/embedded handoff cannot accidentally re-enable polling.
         */
        fun onPrivilegedMonitorStateChanged(source: String, active: Boolean) {
            val mgr = instance ?: return
            mgr.scope.launch { mgr.updatePrivilegedMonitorSource(source, active) }
        }
    }

    // ==================== FLOW SYNC ====================

    /**
     * Start collecting GeneralSettings flow for real-time sync.
     * Should be called once at app startup (after Koin init).
     */
    fun startSettingsSync() {
        if (settingsJob != null) {
            Timber.i("CompatFix: SETTINGS_SYNC already running")
            return
        }
        Timber.i("CompatFix: SETTINGS_SYNC starting")
        // Track old values for diff
        var oldCompatEnabled = isEnabled
        var oldCompatPackages = enabledPackages
        settingsJob =
            combine(settingsRepository.flow, compatibilityPreferences.handlingMode) { settings, mode ->
                settings to mode
            }
                .distinctUntilChanged()
                .onEach { (settings, mode) ->
                    val compatEnabled = settings.compatibilityModeEnabled
                    val packages = CompatibilityPackageParser.parse(settings.compatibilityPackages)
                    val delayMs = settings.restoreDelayMs
                    val hideRecents = settings.hideFromRecents

                    Timber.i(
                        "CompatFix: SETTINGS_SYNC_EMISSION enabled=$compatEnabled " +
                            "packages=$packages delayMs=$delayMs hideRecents=$hideRecents mode=$mode"
                    )

                    // Apply settings without resetting runtime state. Handling mode is applied before
                    // setEnabled so Accessibility RICH mode is enabled only when foreground pausing
                    // is actually required.
                    updateHandlingMode(mode)
                    setEnabled(compatEnabled)
                    updatePackages(packages)
                    updateRestoreDelay(delayMs)
                    setExcludeFromRecents(hideRecents)
                    initialSettingsApplied.complete(Unit)

                    // Compatibility apps are always excluded at VpnService.Builder routing level.
                    // Therefore only enabled/packages changes require a VPN rebuild; switching
                    // SMART_PAUSE <-> EXCLUDE_ONLY does not alter the effective routing set.
                    val oldEffective = if (oldCompatEnabled) oldCompatPackages else emptySet()
                    val newEffective = if (compatEnabled) packages else emptySet()
                    val routingChanged = oldEffective != newEffective

                    if (routingChanged) {
                        routingRebuildJob?.cancelAndJoin()
                        val rebuildGeneration = sessionGeneration
                        val activeTunnels = tunnelCoordinator.backendStatus.value.activeTunnels
                        if (activeTunnels.isNotEmpty() && !pausedByCompat) {
                            Timber.i("CompatFix: ROUTING_CHANGED old=$oldEffective new=$newEffective")
                            routingRebuildJob = scope.launch {
                                try {
                                    for ((tunnelId, _) in activeTunnels) {
                                        val config = tunnelRepository.getById(tunnelId) ?: continue
                                        if (pausedByCompat || rebuildGeneration != sessionGeneration) return@launch
                                        if (tunnelId !in tunnelCoordinator.backendStatus.value.activeTunnels) continue
                                        tunnelCoordinator.startTunnel(
                                            config,
                                            TunnelActionSource.COMPATIBILITY,
                                        )
                                        Timber.i("CompatFix: VPN_REBUILT tunnelId=$tunnelId")
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    Timber.e(e, "CompatFix: VPN_REBUILD_FAILED")
                                }
                            }
                        }
                    }
                    oldCompatEnabled = compatEnabled
                    oldCompatPackages = packages

                    if (compatEnabled && handlingMode == CompatibilityHandlingMode.SMART_PAUSE) {
                        startChecking()
                    } else {
                        stopChecking()
                    }
                }
                .launchIn(scope)
    }

    fun stopSettingsSync() {
        settingsJob?.cancel()
        settingsJob = null
    }

    // ==================== CONFIG (never resets runtime state) ====================

    fun updatePackages(packages: Set<String>) {
        if (packages == enabledPackages) return
        enabledPackages = packages
        ForegroundAppAccessibilityService.setEnabledPackages(packages)
        Timber.i("CompatFix: CONFIG_UPDATE packages=$packages state=${_compatState.value}")
    }

    fun updateRestoreDelay(delayMs: Long) {
        if (restoreDelayMs == delayMs) return
        restoreDelayMs = delayMs
    }

    private suspend fun updateHandlingMode(mode: CompatibilityHandlingMode) {
        if (mode == handlingMode) return
        val oldMode = handlingMode
        handlingMode = mode
        Timber.i("CompatFix: HANDLING_MODE_CHANGED old=$oldMode new=$mode")

        // RICH Accessibility and privileged activity-event monitoring are only useful for SMART_PAUSE.
        // EXCLUDE_ONLY keeps the VPN up and relies solely on VpnService app exclusion, so stop
        // foreground detection immediately to minimize background work.
        ForegroundAppAccessibilityService.setCompatibilityEnabled(
            isEnabled &&
                mode == CompatibilityHandlingMode.SMART_PAUSE &&
                privilegedMonitorSources.isEmpty()
        )

        if (mode == CompatibilityHandlingMode.EXCLUDE_ONLY) {
            // Finish cancellation before deciding whether a tunnel was paused. This closes the
            // edge case where a preemptive stop completes just after the mode switch check.
            enterJob?.cancelAndJoin()
            enterJob = null
            preemptiveJob?.cancelAndJoin()
            preemptiveJob = null
            preemptiveConfirmation?.cancel()
            preemptiveConfirmation = null
            preemptivePackage = null
            restoreJob?.cancelAndJoin()
            restoreJob = null
            stopChecking()
            if (pausedByCompat) restorePausedTunnelForExcludeOnly()
        } else if (isEnabled) {
            startChecking()
        }
    }

    private fun restorePausedTunnelForExcludeOnly() {
        val config = savedTunnelConfig
        val tunnelId = savedTunnelId
        cancelRestore()

        if (!pausedByCompat || config == null || tunnelId == null) {
            clearRuntimeState()
            _isPaused.value = false
            _compatState.value = if (isEnabled) CompatState.IDLE else CompatState.DISABLED
            return
        }

        val generation = sessionGeneration
        _compatState.value = CompatState.RESUMING
        scope.launch {
            try {
                Timber.i(
                    "CompatFix: EXCLUDE_ONLY_RESTORE_START tunnelId=$tunnelId gen=$generation"
                )
                withContext(Dispatchers.IO) {
                    tunnelCoordinator.startTunnel(config, TunnelActionSource.COMPATIBILITY)
                }
                val ready = awaitTunnelEngineReady(tunnelId, 5000L)
                Timber.i(
                    "CompatFix: EXCLUDE_ONLY_RESTORE_DONE tunnelId=$tunnelId engineReady=$ready"
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // In EXCLUDE_ONLY mode Compatibility must never keep AutoTunnel suppressed.
                // Release runtime ownership even if direct restoration failed so the normal
                // coordinator can recover according to its existing policy.
                Timber.e(e, "CompatFix: EXCLUDE_ONLY_RESTORE_FAILED tunnelId=$tunnelId")
            } finally {
                // An older mode-switch restoration must never clear a newer pause session.
                if (generation == sessionGeneration) {
                    clearRuntimeState()
                    _isPaused.value = false
                    _compatState.value = if (isEnabled) CompatState.IDLE else CompatState.DISABLED
                }
            }
        }
    }

    /** Get current enabled packages for VPN exclusion (Modification 6) */
    fun getEnabledPackages(): Set<String> = enabledPackages

    /**
     * Enable/disable. Only actually changes state on true transitions.
     * Calling setEnabled(true) when already enabled is a NOOP — preserves runtime session.
     */
    suspend fun setEnabled(enabled: Boolean) {
        val oldState = _compatState.value
        val oldEnabled = isEnabled

        if (enabled == oldEnabled) {
            // NOOP — already in requested state, preserve everything.
            return
        }

        if (enabled && oldState == CompatState.DISABLED) {
            restoreJob?.cancelAndJoin()
            restoreJob = null
        }
        isEnabled = enabled
        // Sync compatibility state to AccessibilityService (Fix D)
        ForegroundAppAccessibilityService.setCompatibilityEnabled(
            enabled &&
                handlingMode == CompatibilityHandlingMode.SMART_PAUSE &&
                privilegedMonitorSources.isEmpty()
        )
        if (!enabled) {
            Timber.i("CompatFix: MANAGER_DISABLED reason=user_disabled_feature oldState=$oldState")
            stopChecking()
            // Finish the in-flight stop before restoring; otherwise its delayed completion can
            // overwrite DISABLED or stop a tunnel which has already been restored.
            enterJob?.cancelAndJoin()
            enterJob = null
            preemptiveJob?.cancelAndJoin()
            preemptiveJob = null
            routingRebuildJob?.cancelAndJoin()
            routingRebuildJob = null
            _isPaused.value = false

            // Restore paused tunnel if one exists (Modification 4)
            if (pausedByCompat && savedTunnelId != null) {
                Timber.i("CompatFix: DISABLED_RESTORING_PAUSED tunnelId=$savedTunnelId")
                val savedId = savedTunnelId
                val savedConfig = savedTunnelConfig
                cancelRestore()
                clearRuntimeState()
                _compatState.value = CompatState.DISABLED
                // Restore tunnel asynchronously, but keep ownership and reject a new session.
                val restoreGeneration = sessionGeneration
                if (savedConfig != null && savedId != null) {
                    restoreJob = scope.launch {
                        try {
                            if (restoreGeneration != sessionGeneration || pausedByCompat) return@launch
                            withContext(Dispatchers.IO) {
                                tunnelCoordinator.startTunnel(savedConfig, TunnelActionSource.COMPATIBILITY)
                            }
                            Timber.i("CompatFix: DISABLED_RESTORE_SUCCESS tunnelId=$savedId")
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Timber.e(e, "CompatFix: DISABLED_RESTORE_FAILED tunnelId=$savedId")
                        }
                    }
                }
            } else {
                clearRuntimeState()
                _compatState.value = CompatState.DISABLED
            }
        } else {
            Timber.i("CompatFix: MANAGER_ENABLED oldState=$oldState")
            if (oldState == CompatState.DISABLED) {
                _compatState.value = CompatState.IDLE
            }
            // If there was a runtime session, preserve it
            if (pausedByCompat) {
                Timber.i("CompatFix: MANAGER_ENABLED_PRESERVING_SESSION " +
                        "state=$oldState pausedByCompat=true savedId=$savedTunnelId")
            }
        }
    }

    fun setUseAccessibility(use: Boolean) {
        useAccessibility = use
        if (use) stopChecking() else startChecking()
    }

    // ==================== LIFECYCLE ====================

    fun onActivityDestroyed() {
        Timber.i("CompatFix: UI_DESTROY_ONLY no_runtime_cancel=true " +
                "state=${_compatState.value} pausedByCompat=$pausedByCompat " +
                "restoreActive=${restoreJob?.isActive}")
    }

    fun destroy() {
        Timber.i("CompatFix: DESTROY full teardown")
        stopChecking()
        cancelRestore()
        stopSettingsSync()
        clearRuntimeState()
        scope.coroutineContext.cancel()
        if (instance === this) instance = null
    }

    // ==================== CHECKING ====================

    fun startChecking() {
        if (
            !isEnabled ||
                handlingMode != CompatibilityHandlingMode.SMART_PAUSE ||
                enabledPackages.isEmpty()
        ) return

        // Check current Accessibility state
        val accessibilityRunning = ForegroundAppAccessibilityService.isRunning.value
        if (accessibilityRunning) {
            useAccessibility = true
            startAccessibilityStateObserver() // ensure observer is running
            return
        }

        // Start Accessibility state observer (independent of UsageStats)
        startAccessibilityStateObserver()

        // If Accessibility or a privileged event source already owns foreground detection,
        // do not run the 1-second UsageStats fallback. This keeps standby work at zero polling.
        if (useAccessibility || privilegedMonitorSources.isNotEmpty()) return

        // Start UsageStats fallback only when every event-driven source is unavailable.
        startUsageStatsPolling()
    }

    /**
     * Long-lived observer for AccessibilityService.isRunning.
     * Independent of UsageStats polling — never cancelled by stopUsageStatsPolling.
     */
    private fun startAccessibilityStateObserver() {
        if (accessibilityStateJob?.isActive == true) return
        accessibilityStateJob = scope.launch {
            ForegroundAppAccessibilityService.isRunning.collect { running ->
                if (running) {
                    Timber.i("CompatFix: ACCESSIBILITY_CONNECTED stopping UsageStats polling")
                    useAccessibility = true
                    stopUsageStatsPolling()
                } else {
                    Timber.i("CompatFix: ACCESSIBILITY_DISCONNECTED restoring UsageStats fallback")
                    useAccessibility = false
                    if (isEnabled && enabledPackages.isNotEmpty() &&
                        privilegedMonitorSources.isEmpty() &&
                        foregroundAppDetector.hasUsageStatsPermission()) {
                        startUsageStatsPolling()
                    }
                }
            }
        }
    }

    private fun updatePrivilegedMonitorSource(source: String, active: Boolean) {
        if (source.isBlank()) return
        val wasActive = privilegedMonitorSources.isNotEmpty()
        if (active) privilegedMonitorSources.add(source) else privilegedMonitorSources.remove(source)
        val nowActive = privilegedMonitorSources.isNotEmpty()
        if (wasActive == nowActive) return

        Timber.i(
            "CompatFix: PRIVILEGED_SIGNAL_STATE active=$nowActive sources=$privilegedMonitorSources"
        )
        // Rich Accessibility launcher/node probing is useful only as a fallback. Basic
        // TYPE_WINDOW_STATE_CHANGED foreground reporting still remains available in the service.
        ForegroundAppAccessibilityService.setCompatibilityEnabled(
            isEnabled &&
                handlingMode == CompatibilityHandlingMode.SMART_PAUSE &&
                !nowActive
        )

        if (nowActive) {
            stopUsageStatsPolling()
        } else if (
            isEnabled &&
                handlingMode == CompatibilityHandlingMode.SMART_PAUSE &&
                enabledPackages.isNotEmpty() &&
                !useAccessibility &&
                foregroundAppDetector.hasUsageStatsPermission()
        ) {
            // Event source disappeared: restore the existing low-priority safety fallback.
            startUsageStatsPolling()
        }
    }

    private fun startUsageStatsPolling() {
        if (scopeJob?.isActive == true) return
        if (!foregroundAppDetector.hasUsageStatsPermission()) {
            _compatState.value = CompatState.ERROR
            return
        }
        Timber.i("CompatFix: USAGE_STATS_POLLING_START")
        scopeJob = scope.launch {
            while (true) {
                try { checkForegroundApp() } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.e(e, "CompatFix: Error polling foreground")
                }
                delay(1000)
            }
        }
    }

    fun stopUsageStatsPolling() {
        if (scopeJob?.isActive == true) {
            Timber.i("CompatFix: USAGE_STATS_POLLING_STOP")
        }
        scopeJob?.cancel()
        scopeJob = null
    }

    fun stopChecking() {
        stopUsageStatsPolling()
        accessibilityStateJob?.cancel()
        accessibilityStateJob = null
    }

    // ==================== PREEMPTIVE ENTER ====================

    @Volatile private var preemptivePackage: String? = null
    @Volatile private var preemptiveJob: Job? = null
    private var preemptiveConfirmation: CompletableDeferred<String>? = null

    private fun handlePreemptiveEnter(packageName: String, confirmationWindowMs: Long = PREEMPTIVE_CONFIRM_MS) {
        if (handlingMode != CompatibilityHandlingMode.SMART_PAUSE) return
        if (!isEnabled || enabledPackages.isEmpty()) return
        if (packageName !in enabledPackages) return

        // One preemptive stop is enough for the whole compatibility foreground session. If another
        // compatibility app starts while the first candidate is still resolving, keep the existing
        // stop instead of cancelling a tunnel transition halfway through.
        val activeCandidate = preemptivePackage
        if (activeCandidate != null) {
            Timber.i(
                "CompatLaunchProbe PREEMPTIVE_SKIP candidate_active=$activeCandidate new=$packageName"
            )
            return
        }
        if (_isPaused.value && confirmedForegroundPackage in enabledPackages) {
            Timber.i("CompatLaunchProbe PREEMPTIVE_SKIP compat_session_already_paused pkg=$packageName")
            return
        }

        val now = SystemClock.elapsedRealtime()
        val confirmation = CompletableDeferred<String>()
        Timber.i("CompatLaunchProbe PREEMPTIVE_ENTER pkg=$packageName")
        preemptivePackage = packageName
        preemptiveConfirmation = confirmation

        preemptiveJob = scope.launch {
            try {
                // Stop immediately, but do not poll for foreground confirmation. Formal foreground
                // callbacks complete [confirmation] directly, so this coroutine sleeps at zero CPU.
                stopVpnForCompatibility(packageName)
                Timber.i("CompatLaunchProbe PREEMPTIVE_VPN_STOPPED pkg=$packageName")

                val foreground =
                    withTimeoutOrNull(confirmationWindowMs) { confirmation.await() }

                when {
                    foreground != null && foreground in enabledPackages -> {
                        // Candidate itself or another configured compatibility app won the foreground.
                        Timber.i(
                            "CompatLaunchProbe PREEMPTIVE_CONFIRMED candidate=$packageName " +
                                "foreground=$foreground elapsed=${SystemClock.elapsedRealtime() - now}ms"
                        )
                    }
                    foreground != null -> {
                        Timber.i(
                            "CompatLaunchProbe PREEMPTIVE_CANCELLED candidate=$packageName " +
                                "new_fg=$foreground elapsed=${SystemClock.elapsedRealtime() - now}ms"
                        )
                        if (_isPaused.value) restoreVpnAfterTimeout(packageName)
                    }
                    else -> {
                        Timber.w(
                            "CompatLaunchProbe PREEMPTIVE_TIMEOUT pkg=$packageName " +
                                "elapsed=${SystemClock.elapsedRealtime() - now}ms"
                        )
                        restoreVpnAfterTimeout(packageName)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } finally {
                if (preemptiveConfirmation === confirmation) {
                    preemptiveConfirmation = null
                    if (explicitLaunchCandidate == packageName) explicitLaunchCandidate = null
                    preemptivePackage = null
                    preemptiveJob = null
                }
            }
        }
    }

    /** Formal foreground callbacks resolve the launch candidate without a 50 ms polling loop. */
    private fun onPreemptiveConfirmed(packageName: String) {
        val confirmation = preemptiveConfirmation ?: return
        if (packageName == explicitLaunchCandidate) explicitLaunchCandidate = null
        if (!confirmation.isCompleted) confirmation.complete(packageName)
    }

    // ==================== CORE STATE MACHINE ====================

    private fun handleForegroundAppChanged(packageName: String, immediateRestore: Boolean = false) {
        if (handlingMode != CompatibilityHandlingMode.SMART_PAUSE) return
        if (!isEnabled || enabledPackages.isEmpty()) return

        // NEVER set useAccessibility here — this is called by both Accessibility and UsageStats
        // Only the Accessibility entry point (onForegroundAppDetected) should set it

        // System panels and SMS are adjuncts of the last compatibility app, not a real exit.
        // Do not start a fixed timer: reading a code/notification can legitimately take minutes.
        val previousForeground = confirmedForegroundPackage
        if (previousForeground in enabledPackages && packageName !in enabledPackages &&
            (isTransientSystemPackage(packageName) || packageName == defaultSmsPackage)) {
            Timber.i("CompatFix: ADJUNCT_UI_SESSION_RETAINED")
            return
        }

        // ALWAYS update confirmed foreground — this is the single source of truth
        if (packageName == context.packageName && (explicitLaunchPreparing ||
            (explicitLaunchCandidate != null && explicitLaunchCandidate == preemptivePackage))) {
            Timber.i("CompatLaunchProbe EXPLICIT_LAUNCH_OWN_ACTIVITY_IGNORED")
            return
        }
        if (packageName in enabledPackages && packageName != context.packageName) visitedCompatibilityPackages.add(packageName)
        val oldConfirmed = confirmedForegroundPackage
        confirmedForegroundPackage = packageName
        confirmedForegroundAt = SystemClock.elapsedRealtime()
        confirmedForegroundImmediateRestore = immediateRestore

        // Event-driven resolution of ActivityStarting candidate. This is intentionally done before
        // the same-package dedup check because a RESUMING confirmation can legitimately repeat the
        // package that was last known before the preemptive STARTING event.
        onPreemptiveConfirmed(packageName)

        val shouldPause = packageName in enabledPackages
        val currentState = _compatState.value

        // Only process real foreground transitions (not repeated resume signals for the same app).
        // Repeated signals are common on some ROMs; avoid formatting/writing logs for a no-op path.
        if (packageName == oldConfirmed) return

        Timber.i("CompatFix: FG pkg=$packageName shouldPause=$shouldPause " +
                "state=$currentState pausedByCompat=$pausedByCompat " +
                "savedId=$savedTunnelId savedConfig=${savedTunnelConfig != null} " +
                "restoreActive=${restoreJob?.isActive} prevConfirmed=$oldConfirmed")

        if (shouldPause) {
            handleEnteringCompat(packageName, currentState)
        } else {
            handleLeavingCompat(packageName, currentState, immediateRestore)
        }
    }

    private fun handleEnteringCompat(packageName: String, currentState: CompatState) {
        when (currentState) {
            CompatState.EXIT_DELAY -> {
                Timber.i("CompatFix: REENTER_COMPAT_CANCEL_RESUME pkg=$packageName")
                cancelRestore()
                _compatState.value = CompatState.PAUSED
                return
            }
            CompatState.RESUMING -> {
                Timber.i("CompatFix: REENTER_COMPAT_DURING_RESUME pkg=$packageName")
                cancelRestore()
                _compatState.value = CompatState.PAUSED
                return
            }
            CompatState.PAUSED, CompatState.PAUSING -> return
            CompatState.IDLE -> {
                Timber.i("CompatFix: ENTERING pkg=$packageName gen=${sessionGeneration + 1}")
                _compatState.value = CompatState.PAUSING
                enterJob = scope.launch {
                    enterCompatibilityMode(packageName)
                }
            }
            else -> {
                Timber.i("CompatFix: ENTER_IGNORED state=$currentState pkg=$packageName")
            }
        }
    }

    private fun handleLeavingCompat(
        packageName: String,
        currentState: CompatState,
        immediateRestore: Boolean = false,
    ) {
        if (!pausedByCompat || savedTunnelId == null) {
            if (currentState != CompatState.IDLE && currentState != CompatState.DISABLED) {
                Timber.i(
                    "CompatFix: LEAVE_RESET_WITHOUT_SESSION state=$currentState " +
                        "pausedByCompat=$pausedByCompat savedId=$savedTunnelId"
                )
                _compatState.value = CompatState.IDLE
            }
            return
        }

        // An unconfirmed STARTING candidate owns its own rollback. This prevents two competing
        // restore jobs while the target app is still proving that it actually reached foreground.
        if (preemptivePackage != null) {
            Timber.i(
                "CompatFix: LEAVE_SKIP_CANDIDATE_ACTIVE candidate=$preemptivePackage " +
                    "pkg=$packageName — rollback owned by candidate"
            )
            return
        }

        when (currentState) {
            CompatState.PAUSING -> {
                // The enter job finishes the stop, then consumes the latest foreground and
                // schedules restoration. Starting it here would race the in-flight stop.
                Timber.i("CompatFix: LEAVE_DURING_PAUSE pkg=$packageName")
            }
            CompatState.PAUSED -> {
                val transient = isTransientSystemPackage(packageName)
                val delayOverride =
                    when {
                        transient -> maxOf(restoreDelayMs, TRANSIENT_SYSTEM_GRACE_MS)
                        immediateRestore -> 0L
                        else -> null
                    }
                pendingRestoreWasTransient = transient
                Timber.i(
                    "CompatFix: LEAVE_SCHEDULING pkg=$packageName gen=$sessionGeneration " +
                        "immediate=$immediateRestore transient=$transient " +
                        "delayOverride=$delayOverride"
                )
                _compatState.value = CompatState.EXIT_DELAY
                scheduleResumeOnce(delayOverrideMs = delayOverride)
            }
            CompatState.EXIT_DELAY -> {
                val transient = isTransientSystemPackage(packageName)
                if (pendingRestoreWasTransient && !transient) {
                    // Example: bank -> biometric/SystemUI -> WeChat. The first hop intentionally
                    // received a longer grace period, but once a real normal app is confirmed there
                    // is no reason to make the user wait for that system-UI timer.
                    Timber.i(
                        "CompatFix: LEAVE_TRANSIENT_REPLACED_BY_NORMAL pkg=$packageName " +
                            "immediate=$immediateRestore"
                    )
                    cancelRestore()
                    pendingRestoreWasTransient = false
                    _compatState.value = CompatState.EXIT_DELAY
                    scheduleResumeOnce(delayOverrideMs = if (immediateRestore) 0L else null)
                } else {
                    Timber.i("CompatFix: LEAVE_ALREADY_SCHEDULED pkg=$packageName transient=$transient")
                }
            }
            CompatState.RESUMING -> {
                Timber.i("CompatFix: LEAVE_DURING_RESUME pkg=$packageName")
            }
            else -> {
                Timber.i("CompatFix: LEAVE_UNEXPECTED_STATE state=$currentState pkg=$packageName")
            }
        }
    }

    // ==================== PAUSE ====================

    private suspend fun enterCompatibilityMode(foregroundPackage: String) {
        // If preemptive already stopped VPN for this package, skip duplicate stop
        if (preemptivePackage == foregroundPackage || (_isPaused.value && confirmedForegroundPackage == foregroundPackage)) {
            Timber.i("CompatFix: ENTER_SKIP preemptive_or_already_paused pkg=$foregroundPackage")
            // Must set confirmedForegroundPackage so preemptive job can detect real FG confirmation
            confirmedForegroundPackage = foregroundPackage
            onPreemptiveConfirmed(foregroundPackage)
            return
        }

        val requestGeneration = sessionGeneration
        try {
            val activeTunnels = tunnelCoordinator.backendStatus.value.activeTunnels
            if (activeTunnels.isEmpty()) {
                Timber.i("CompatFix: ENTER_ABORTED reason=no_active_tunnel")
                _compatState.value = CompatState.IDLE
                return
            }

            val activeTunnelId = activeTunnels.keys.first()
            val tunnelConfig = tunnelRepository.getById(activeTunnelId)

            if (tunnelConfig == null) {
                Timber.i("CompatFix: ENTER_ABORTED reason=config_null id=$activeTunnelId")
                _compatState.value = CompatState.IDLE
                return
            }

            if (requestGeneration != sessionGeneration || !isEnabled ||
                handlingMode != CompatibilityHandlingMode.SMART_PAUSE) return
            if (confirmedForegroundPackage !in enabledPackages) {
                _compatState.value = CompatState.IDLE
                return
            }
            savedTunnelConfig = tunnelConfig
            savedTunnelId = activeTunnelId
            pausedByCompat = true
            sessionGeneration++
            val pauseGeneration = sessionGeneration

            Timber.i(
                "CompatFix: PAUSE_ATTEMPT tunnelId=$activeTunnelId " +
                    "name=${tunnelConfig.name} gen=$sessionGeneration"
            )

            // IMPORTANT: suppress AutoTunnel BEFORE stopping the tunnel. If suppression is set only
            // after stopTunnel() returns, network-state reconciliation can race the stop and start
            // the VPN again while a compatibility app is already opening.
            autoTunnelStateHolder.setCompatibilityModePaused(true)

            // Use COMPATIBILITY source — does not create a user override.
            tunnelCoordinator.stopTunnel(activeTunnelId, TunnelActionSource.COMPATIBILITY)

            val vpnGone = awaitVpnNetworkGone(VPN_NETWORK_GONE_TIMEOUT_MS)
            Timber.i(
                "CompatFix: VPN_NETWORK_GONE_AFTER_STOP result=$vpnGone tunnelId=$activeTunnelId"
            )

            if (pauseGeneration != sessionGeneration || !isEnabled ||
                handlingMode != CompatibilityHandlingMode.SMART_PAUSE) return
            _isPaused.value = true
            _compatState.value = CompatState.PAUSED

            // Foreground may have changed while stop/NetworkCallback was suspended. Never
            // overwrite that newer observation with the original request package.
            val latestForeground = confirmedForegroundPackage
            if (latestForeground != null && latestForeground !in enabledPackages) {
                handleLeavingCompat(latestForeground, CompatState.PAUSED, confirmedForegroundImmediateRestore)
                return
            }
            // Cancel preemptive timer if formal state machine took over.
            onPreemptiveConfirmed(latestForeground ?: foregroundPackage)

            Timber.i("CompatFix: PAUSE_SUCCESS tunnelId=$activeTunnelId gen=$sessionGeneration")

        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "CompatFix: PAUSE_FAILED")
            clearRuntimeState()
            _isPaused.value = false
            _compatState.value = CompatState.IDLE
        }
    }

    // ==================== RESUME ====================

    private fun scheduleResumeOnce(delayOverrideMs: Long? = null) {
        if (restoreJob?.isActive == true) {
            Timber.i("CompatFix: RESUME_ALREADY_SCHEDULED")
            return
        }

        val gen = sessionGeneration
        val effectiveDelayMs = delayOverrideMs ?: restoreDelayMs
        Timber.i("CompatFix: RESUME_SCHEDULED delay=${effectiveDelayMs}ms gen=$gen")
        restoreJob = scope.launch {
            try {
                if (effectiveDelayMs > 0) delay(effectiveDelayMs)
                performResumeAttempt(gen)
            } catch (e: kotlinx.coroutines.CancellationException) {
                Timber.i("CompatFix: RESUME_CANCELLED reason=${e.message}")
                throw e
            } catch (e: Exception) {
                Timber.e(e, "CompatFix: RESUME_FAILED")
                _compatState.value = CompatState.PAUSED
                scheduleRetry()
            } finally {
                Timber.i("CompatFix: RESUME_JOB_END state=${_compatState.value}")
            }
        }
    }

    /**
     * Core resume attempt logic. Called by both scheduleResumeOnce (after delay)
     * and scheduleRetry (after retry delay). NOT gated by restoreJob?.isActive
     * to prevent the self-blocking bug where retry job checks itself.
     */
    private suspend fun performResumeAttempt(expectedGeneration: Long) {
        val gen = expectedGeneration

        // STALE GENERATION CHECK
        if (gen != sessionGeneration) {
            Timber.i("CompatFix: RESUME_SKIPPED reason=stale_generation " +
                    "jobGen=$gen currentGen=$sessionGeneration")
            return
        }

        // Use the confirmed foreground from AccessibilityService — NOT UsageEvents
        val confirmedPkg = confirmedForegroundPackage
        val confirmedAge = SystemClock.elapsedRealtime() - confirmedForegroundAt

        Timber.i("CompatFix: RESUME_FG_CHECK confirmedPkg=$confirmedPkg " +
                "confirmedAgeMs=$confirmedAge state=${_compatState.value}")

        // If foreground is still a compat app, stay paused
        if (confirmedPkg != null && confirmedPkg in enabledPackages) {
            Timber.i("CompatFix: RESUME_SKIPPED reason=foreground_is_compat " +
                    "pkg=$confirmedPkg")
            _compatState.value = CompatState.PAUSED
            pendingRestoreWasTransient = false
            return
        }

        if (!pausedByCompat) {
            Timber.i("CompatFix: RESUME_SKIPPED reason=not_paused_by_compat")
            clearRuntimeState()
            _compatState.value = CompatState.IDLE
            return
        }

        val config = savedTunnelConfig
        if (config == null) {
            Timber.i("CompatFix: RESUME_SKIPPED reason=no_saved_config")
            clearRuntimeState()
            _compatState.value = CompatState.IDLE
            return
        }

        val tunnelId = savedTunnelId
        if (tunnelId == null) {
            Timber.i("CompatFix: RESUME_SKIPPED reason=no_saved_tunnel_id")
            clearRuntimeState()
            _compatState.value = CompatState.IDLE
            return
        }

        if (!isEnabled) {
            Timber.i("CompatFix: RESUME_SKIPPED reason=manager_disabled")
            clearRuntimeState()
            _compatState.value = CompatState.DISABLED
            return
        }

        if (CompatibilityExitProtection.enabled(context)) {
            for (packageName in visitedCompatibilityPackages.toList()) {
                val closed = launchMutex.withLock {
                    if (gen != sessionGeneration || confirmedForegroundPackage in enabledPackages) return@withLock false
                    if (packageName !in enabledPackages) return@withLock false
                    CompatibilityExitProtection.closeBackground(context, packageName)
                }
                Timber.i("CompatFix: COMPAT_BACKGROUND_CLOSE success=$closed")
                if (gen != sessionGeneration || confirmedForegroundPackage in enabledPackages) return
            }
            visitedCompatibilityPackages.clear()
        }

        // All checks passed
        _compatState.value = CompatState.RESUMING
        Timber.i("CompatFix: RESUME_ATTEMPT tunnelId=$tunnelId " +
                "name=${config.name} gen=$sessionGeneration " +
                "thread=${Thread.currentThread().name}")

        withContext(Dispatchers.IO) {
            Timber.i("CompatFix: START_TUNNEL_ATTEMPT tunnelId=$tunnelId")
            tunnelCoordinator.startTunnel(config, TunnelActionSource.COMPATIBILITY)
            Timber.i("CompatFix: START_TUNNEL_RETURNED tunnelId=$tunnelId")
        }

        // Wait for backend to confirm tunnel engine is truly started before releasing suppression
        Timber.i("CompatFix: WAITING_ENGINE_READY tunnelId=$tunnelId")
        val waitStart = SystemClock.elapsedRealtime()
        val engineReady = awaitTunnelEngineReady(tunnelId, 5000L)
        val waitMs = SystemClock.elapsedRealtime() - waitStart
        if (engineReady) {
            Timber.i("CompatFix: RESUME_ACTIVE_CONFIRMED tunnelId=$tunnelId waitMs=$waitMs")
        } else {
            Timber.w("CompatFix: RESUME_ACTIVE_TIMEOUT tunnelId=$tunnelId waitMs=$waitMs")
        }

        if (gen != sessionGeneration) return
        Timber.i("CompatFix: RESUME_SUCCESS tunnelId=$tunnelId gen=$sessionGeneration")
        clearRuntimeState()
        _isPaused.value = false
        _compatState.value = CompatState.IDLE
        Timber.i("CompatFix: SUPPRESSION_RELEASED tunnelId=$tunnelId")
    }

    private fun scheduleRetry() {
        if (!pausedByCompat || savedTunnelId == null) return
        val gen = sessionGeneration
        Timber.i("CompatFix: RETRY_SCHEDULED delay=3000ms gen=$gen")
        restoreJob = scope.launch {
            delay(3000)
            if (gen != sessionGeneration) {
                Timber.i("CompatFix: RETRY_CANCELLED reason=stale_generation")
                return@launch
            }
            val fg = confirmedForegroundPackage
            if (fg != null && fg in enabledPackages) {
                Timber.i("CompatFix: RETRY_CANCELLED reason=foreground_is_compat pkg=$fg")
                _compatState.value = CompatState.PAUSED
                return@launch
            }
            // Directly call performResumeAttempt — NOT scheduleResumeOnce
            // This avoids the self-blocking bug where restoreJob?.isActive == true
            try {
                performResumeAttempt(gen)
            } catch (e: kotlinx.coroutines.CancellationException) {
                Timber.i("CompatFix: RETRY_CANCELLED reason=${e.message}")
                throw e
            } catch (e: Exception) {
                Timber.e(e, "CompatFix: RETRY_FAILED")
                _compatState.value = CompatState.PAUSED
                scheduleRetry()
            }
        }
    }

    // ==================== ENGINE READY HELPER ====================

    /**
     * Wait for tunnel engine to be truly ready (interfaceName != null).
     * Returns true if ready, false on timeout.
     */
    private suspend fun awaitTunnelEngineReady(tunnelId: Int, timeoutMs: Long): Boolean {
        val current = tunnelCoordinator.backendStatus.value.activeTunnels[tunnelId]
        if (current?.interfaceName != null) return true
        return try {
            withTimeout(timeoutMs) {
                tunnelCoordinator.backendStatus
                    .filter { it.activeTunnels[tunnelId]?.interfaceName != null }
                    .first()
            }
            true
        } catch (e: TimeoutCancellationException) {
            false
        }
    }

    // ==================== PREEMPTIVE HELPERS ====================

    /**
     * Immediately stop VPN for preemptive enter. Reuses existing save/stop logic.
     */
    private suspend fun stopVpnForCompatibility(packageName: String) {
        val requestGeneration = sessionGeneration
        try {
            val activeTunnels = tunnelCoordinator.backendStatus.value.activeTunnels
            if (activeTunnels.isEmpty()) {
                Timber.i("CompatLaunchProbe PREEMPTIVE_STOP_SKIP no_active_tunnel")
                return
            }
            val activeTunnelId = activeTunnels.keys.first()
            val tunnelConfig = tunnelRepository.getById(activeTunnelId) ?: return

            if (requestGeneration != sessionGeneration || !isEnabled ||
                handlingMode != CompatibilityHandlingMode.SMART_PAUSE) return
            savedTunnelConfig = tunnelConfig
            savedTunnelId = activeTunnelId
            pausedByCompat = true
            sessionGeneration++
            val pauseGeneration = sessionGeneration
            // DO NOT set confirmedForegroundPackage here — that's self-confirmation. Only a formal
            // foreground detector may promote the candidate into an active compatibility session.

            // Set suppression before stopTunnel() so AutoTunnel cannot race the transition and
            // immediately recreate the VPN while the target Activity is starting.
            autoTunnelStateHolder.setCompatibilityModePaused(true)
            tunnelCoordinator.stopTunnel(activeTunnelId, TunnelActionSource.COMPATIBILITY)

            val vpnGone = awaitVpnNetworkGone(VPN_NETWORK_GONE_TIMEOUT_MS)
            Timber.i(
                "CompatLaunchProbe PREEMPTIVE_NETWORK_GONE result=$vpnGone " +
                    "tunnelId=$activeTunnelId pkg=$packageName"
            )
            if (pauseGeneration != sessionGeneration || !isEnabled ||
                handlingMode != CompatibilityHandlingMode.SMART_PAUSE) return
            _isPaused.value = true
            _compatState.value = CompatState.PAUSED

            Timber.i("CompatLaunchProbe PREEMPTIVE_STOP_DONE tunnelId=$activeTunnelId pkg=$packageName")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "CompatLaunchProbe PREEMPTIVE_STOP_FAILED pkg=$packageName")
            clearRuntimeState()
            _isPaused.value = false
            _compatState.value = if (isEnabled) CompatState.IDLE else CompatState.DISABLED
        }
    }

    /**
     * Restore VPN after preemptive confirmation timeout (user didn't actually enter the app).
     */
    private suspend fun restoreVpnAfterTimeout(packageName: String) {
        // A failed second launch from one compatibility app to another must not restore VPN while
        // the first compatibility app is still genuinely foreground. Background/process state is
        // irrelevant; only the last confirmed foreground package participates in this decision.
        val foreground = confirmedForegroundPackage
        if (foreground != null && foreground in enabledPackages) {
            Timber.i(
                "CompatLaunchProbe PREEMPTIVE_RESTORE_SKIP foreground_still_compat " +
                    "candidate=$packageName foreground=$foreground"
            )
            _compatState.value = CompatState.PAUSED
            return
        }

        val restoreGeneration = sessionGeneration
        val maxAttempts = 3
        val retryDelaysMs = longArrayOf(0L, 3000L, 5000L)

        for (attempt in 1..maxAttempts) {
            try {
                if (!pausedByCompat || savedTunnelConfig == null) {
                    Timber.i("CompatLaunchProbe PREEMPTIVE_RESTORE_SKIP nothing_to_restore attempt=$attempt")
                    return
                }
                val config = savedTunnelConfig ?: return
                val tunnelId = savedTunnelId ?: return

                val delayMs = retryDelaysMs[attempt - 1]
                if (delayMs > 0) {
                    Timber.i("CompatLaunchProbe PREEMPTIVE_RESTORE_RETRY_DELAY attempt=$attempt delay=${delayMs}ms")
                    delay(delayMs)
                }

                // Re-check after delay (user may have re-entered compat app)
                if (!pausedByCompat || savedTunnelConfig == null) {
                    Timber.i("CompatLaunchProbe PREEMPTIVE_RESTORE_SKIP_ABANDONED attempt=$attempt")
                    return
                }

                if (restoreGeneration != sessionGeneration) return
                val latestForeground = confirmedForegroundPackage
                if (latestForeground != null && latestForeground in enabledPackages) {
                    _compatState.value = CompatState.PAUSED
                    return
                }
                Timber.i("CompatLaunchProbe PREEMPTIVE_RESTORE_START tunnelId=$tunnelId attempt=$attempt/$maxAttempts")
                withContext(Dispatchers.IO) {
                    tunnelCoordinator.startTunnel(config, TunnelActionSource.COMPATIBILITY)
                }
                val engineReady = awaitTunnelEngineReady(tunnelId, 5000L)
                if (engineReady) {
                    Timber.i("CompatLaunchProbe PREEMPTIVE_RESTORE_ENGINE_READY tunnelId=$tunnelId attempt=$attempt")
                } else {
                    Timber.w("CompatLaunchProbe PREEMPTIVE_RESTORE_ENGINE_TIMEOUT tunnelId=$tunnelId attempt=$attempt")
                }
                if (restoreGeneration != sessionGeneration) return
                clearRuntimeState()
                _isPaused.value = false
                _compatState.value = CompatState.IDLE
                Timber.i("CompatLaunchProbe PREEMPTIVE_RESTORE_DONE tunnelId=$tunnelId attempt=$attempt")
                return
            } catch (e: CancellationException) {
                Timber.i("CompatLaunchProbe PREEMPTIVE_RESTORE_CANCELLED attempt=$attempt reason=${e.message}")
                throw e
            } catch (e: Exception) {
                Timber.e(e, "CompatLaunchProbe PREEMPTIVE_RESTORE_FAILED attempt=$attempt/$maxAttempts")
                if (attempt == maxAttempts) {
                    Timber.e("CompatLaunchProbe PREEMPTIVE_RESTORE_FINAL_FAILED tunnelId=$savedTunnelId — releasing suppression for AutoTunnel takeover")
                    clearRuntimeState()
                    _isPaused.value = false
                    _compatState.value = CompatState.IDLE
                }
            }
        }
    }

    // ==================== HELPERS ====================

    private fun clearRuntimeState() {
        explicitLaunchCandidate = null
        visitedCompatibilityPackages.clear()
        val hadSession = pausedByCompat || savedTunnelId != null
        preemptiveConfirmation?.cancel()
        preemptiveConfirmation = null
        preemptivePackage = null
        preemptiveJob = null
        savedTunnelConfig = null
        savedTunnelId = null
        pausedByCompat = false
        pendingRestoreWasTransient = false
        sessionGeneration++
        autoTunnelStateHolder.setCompatibilityModePaused(false)
        if (hadSession) {
            Timber.i("CompatFix: SESSION_CLEARED gen=$sessionGeneration")
        }
    }

    private fun cancelRestore() {
        if (restoreJob?.isActive == true) {
            Timber.i("CompatFix: CANCEL_RESTORE")
        }
        restoreJob?.cancel()
        restoreJob = null
        pendingRestoreWasTransient = false
    }

    private suspend fun checkForegroundApp() {
        if (!isEnabled || enabledPackages.isEmpty()) return
        val fg = foregroundAppDetector.detectForegroundPackage() ?: return
        handleForegroundAppChanged(fg)
    }

    /**
     * Wait until ordinary app-visible Android networking no longer exposes a VPN transport.
     * Timeout is non-fatal: OEMs can retain a stale Network object briefly after the tunnel engine
     * stops, so we log the result and keep the compatibility session instead of blocking forever.
     */
    private suspend fun awaitVpnNetworkGone(timeoutMs: Long): Boolean {
        val connectivity = connectivityManager ?: return true
        if (!isVpnVisible(connectivity)) return true

        val eventResult = awaitVpnNetworkGoneByCallback(connectivity, timeoutMs)
        if (eventResult != null) return eventResult

        // Very old/vendor-modified frameworks can reject a TRANSPORT_VPN NetworkRequest. Keep a
        // bounded, sparse fallback only for that exceptional path; normal devices never poll.
        Timber.w("CompatFix: VPN_NETWORK_CALLBACK_UNAVAILABLE using_sparse_fallback=true")
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (!isVpnVisible(connectivity)) return true
            delay(VPN_NETWORK_FALLBACK_POLL_MS)
        }
        return !isVpnVisible(connectivity)
    }

    /**
     * Event-driven wait for the system VPN network to disappear. Returns null only when callback
     * registration itself is unsupported/rejected, allowing the bounded compatibility fallback.
     */
    private suspend fun awaitVpnNetworkGoneByCallback(
        connectivity: ConnectivityManager,
        timeoutMs: Long,
    ): Boolean? {
        // NetworkRequest has NET_CAPABILITY_NOT_VPN by default. The cached request removes it
        // explicitly so TRANSPORT_VPN callbacks can match.
        val request = vpnNetworkRequest

        return try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine<Boolean> { continuation ->
                    val finished = AtomicBoolean(false)
                    val registered = AtomicBoolean(false)

                    lateinit var callback: ConnectivityManager.NetworkCallback

                    fun unregisterOnce() {
                        if (registered.compareAndSet(true, false)) {
                            runCatching { connectivity.unregisterNetworkCallback(callback) }
                        }
                    }

                    fun completeIfGone() {
                        if (isVpnVisible(connectivity)) return
                        if (finished.compareAndSet(false, true)) {
                            unregisterOnce()
                            if (continuation.isActive) continuation.resume(true)
                        }
                    }

                    callback =
                        object : ConnectivityManager.NetworkCallback() {
                            override fun onLost(network: Network) = completeIfGone()

                            override fun onCapabilitiesChanged(
                                network: Network,
                                networkCapabilities: NetworkCapabilities,
                            ) = completeIfGone()
                        }

                    continuation.invokeOnCancellation {
                        finished.set(true)
                        unregisterOnce()
                    }

                    try {
                        connectivity.registerNetworkCallback(request, callback)
                        registered.set(true)
                        // A callback can race registration completion on a fast binder thread. If it
                        // already completed while `registered` was false, unregister immediately.
                        if (finished.get()) {
                            unregisterOnce()
                        } else {
                            // Close the other race: VPN may have disappeared between the initial
                            // check above and registerNetworkCallback().
                            completeIfGone()
                        }
                    } catch (e: RuntimeException) {
                        finished.set(true)
                        unregisterOnce()
                        Timber.w(e, "CompatFix: VPN_NETWORK_CALLBACK_REGISTER_FAILED")
                        if (continuation.isActive) continuation.resumeWithException(e)
                    }
                }
            } ?: false
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecurityException) {
            Timber.w(e, "CompatFix: VPN_NETWORK_CALLBACK_SECURITY_REJECTED")
            null
        } catch (e: RuntimeException) {
            Timber.w(e, "CompatFix: VPN_NETWORK_CALLBACK_RUNTIME_REJECTED")
            null
        }
    }

    private fun isVpnVisible(connectivity: ConnectivityManager): Boolean =
        runCatching {
                connectivity.allNetworks.any { network ->
                    connectivity.getNetworkCapabilities(network)
                        ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
                }
            }
            .getOrDefault(false)

    /** Unlike passive recovery, an explicit launch fails closed when VPN visibility is unknown. */
    private suspend fun confirmNoVpnForExplicitLaunch(): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            val connectivity = connectivityManager ?: return@runCatching false
            val noVpnTransport = connectivity.allNetworks.none { network ->
                // A disappearing network may legitimately have no remaining capabilities.
                connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return@runCatching false
            val noVpnInterface = java.util.Collections.list(interfaces).none {
                val name = it.name.lowercase()
                name.startsWith("tun") || name.startsWith("tap") || name.startsWith("wg") ||
                    name.startsWith("ppp") || name.contains("vpn")
            }
            noVpnTransport && noVpnInterface
        }.getOrDefault(false)
    }

    /**
     * System-owned foreground surfaces are often temporary hops (biometric prompt, permission UI,
     * document picker). Give them a short grace period instead of bouncing VPN ON/OFF immediately.
     * Normal third-party apps are not included here, so switching from a compatibility app to WeChat
     * or any other ordinary app restores VPN using the normal configured delay.
     */
    private val defaultSmsPackage: String? by lazy {
        runCatching { Telephony.Sms.getDefaultSmsPackage(context) }.getOrNull()
    }

    private fun isTransientSystemPackage(packageName: String): Boolean =
        packageName == "android" ||
            packageName == "com.android.systemui" ||
            packageName == "com.android.permissioncontroller" ||
            packageName == "com.google.android.permissioncontroller" ||
            packageName == "com.android.packageinstaller" ||
            packageName == "com.google.android.packageinstaller" ||
            packageName == "com.android.documentsui" ||
            packageName == "com.google.android.documentsui"

    fun setExcludeFromRecents(exclude: Boolean) {
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            am?.appTasks?.forEach { it.setExcludeFromRecents(exclude) }
        } catch (e: Exception) {
            Timber.e(e, "CompatFix: Failed to set excludeFromRecents")
        }
    }
}
