package com.zaneschepke.wireguardautotunnel.core.compat

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.telecom.TelecomManager
import android.view.inputmethod.InputMethodManager
import androidx.core.content.ContextCompat
import com.zaneschepke.wireguardautotunnel.core.orchestration.TunnelCoordinator
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelActionSource
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelMode
import com.zaneschepke.wireguardautotunnel.domain.repository.GeneralSettingRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.TunnelRepository
import com.zaneschepke.wireguardautotunnel.service.ServiceManager
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber

enum class CompatPausePhase {
    IDLE,
    PAUSED,
    OVERLAY,
    WAITING_FOR_PROCESS,
    RESUMING,
}

data class CompatPauseStatus(
    val phase: CompatPausePhase = CompatPausePhase.IDLE,
    val packages: Set<String> = emptySet(),
    val seconds: Int = 0,
)

data class CompatRuntimeState(
    val settings: CompatSettings = CompatSettings(),
    val capabilities: CompatCapabilities = CompatCapabilities(),
    val mode: TunnelMode = TunnelMode.VPN,
    val plan: CompatRoutingPlan = CompatRoutingPlan(),
    val pause: CompatPauseStatus = CompatPauseStatus(),
)

@OptIn(FlowPreview::class)
class CompatModeCoordinator(
    private val context: Context,
    private val repository: CompatModeRepository,
    private val monitors: CompatMonitorOrchestrator,
    private val bridge: XposedCompatBridge,
    private val tunnels: TunnelCoordinator,
    private val tunnelRepository: TunnelRepository,
    private val generalSettings: GeneralSettingRepository,
    private val serviceManager: ServiceManager,
) {
    private val _state = MutableStateFlow(CompatRuntimeState())
    val state = _state.asStateFlow()
    val isAutoTunnelSuppressed: Boolean
        get() = tunnels.isCompatAutoTunnelSuppressed

    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val observation = MutableStateFlow<ForegroundObservation?>(null)
    private val awake = MutableStateFlow(false)
    private var session: CompatPauseSession? = null
    private var ignoredForeground = false

    fun bind(scope: CoroutineScope) {
        bridge.bind(scope, repository)
        monitors.bind(scope)
        awake.value = context.getSystemService(PowerManager::class.java)?.isInteractive == true
        registerScreenReceiver()
        observeAudioMode(scope)
        scope.launch {
            val tunnelBackend =
                combine(
                    generalSettings.flow.map { it.tunnelMode }.distinctUntilChanged(),
                    tunnels.isKernelBackendActive,
                    ::Pair,
                )
            combine(
                    repository.settings,
                    monitors.capabilities,
                    bridge.status,
                    tunnelBackend,
                    awake,
                ) { settings, capabilities, xposed, (mode, kernelActive), screen ->
                    val caps = capabilities.copy(xposedStatus = xposed)
                    val plan = CompatRoutingResolver.resolve(settings, caps, mode, kernelActive)
                    monitors.configure(plan, settings.detectionMode, screen, settings.enabled)
                    CompatRuntimeState(settings, caps, mode, plan)
                }
                .collect { next ->
                    _state.update { next.copy(pause = it.pause) }
                    wake.trySend(Unit)
                }
        }
        scope.launch {
            state
                .map { it.plan.activeMonitorTier != MonitorTier.NONE }
                .distinctUntilChanged()
                .collect { monitoring ->
                    runCatching {
                        if (monitoring) serviceManager.startCompatForegroundService()
                        else serviceManager.stopCompatForegroundService()
                    }
                        .onFailure {
                            Timber.w(it, "Could not update compatibility foreground service")
                        }
                }
        }
        scope.launch {
            monitors.observations.collect {
                observation.value = it
                wake.trySend(Unit)
            }
        }
        scope.launch {
            tunnels.actions.collect { if (it.source == TunnelActionSource.USER) wake.trySend(Unit) }
        }
        scope.launch {
            _state
                .map {
                    val settings = it.settings
                    val kernelInterface =
                        settings.kernelInterfaceName.takeIf { settings.permitsKernelStealth }
                    Triple(
                        CompatRoutingResolver.exclusions(settings, it.mode),
                        kernelInterface,
                        if (kernelInterface == null) emptySet()
                        else
                            CompatRoutingResolver.exclusions(
                                settings,
                                it.mode,
                                kernelActive = true,
                            ),
                    )
                }
                .distinctUntilChanged()
                .debounce(1500.milliseconds)
                .collect { tunnels.reapplyCompatSplitIfNeeded() }
        }
        scope.launch {
            var timer: Job? = null
            for (signal in wake) {
                timer?.cancel()
                val next =
                    try {
                        evaluate()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: Exception) {
                        Timber.w(failure, "Compatibility state update failed")
                        if (session == null || !awake.value) null else 1_000L
                    }
                if (next != null)
                    timer = launch {
                        delay(next.coerceAtLeast(1))
                        val phase = state.value.pause.phase
                        if (phase == CompatPausePhase.PAUSED || phase == CompatPausePhase.OVERLAY)
                            monitors.calibrate()
                        wake.trySend(Unit)
                    }
            }
        }
    }

    private suspend fun evaluate(): Long? {
        val current = state.value
        val activePauseApps = current.plan.activePauseApps
        val previous = session
        if (previous != null) {
            val manual = previous.userRevision != tunnels.userActionRevision
            if (manual) {
                val active = tunnels.backendStatus.value.activeTunnels.isNotEmpty()
                if (active) {
                    ignoredForeground = true
                    release(previous, restore = false)
                    return null
                }
                // A manual stop invalidates the snapshot while preserving the auto-tunnel gate.
                session = previous.withoutSnapshot(tunnels.userActionRevision)
            }
            val owned = checkNotNull(session)
            if (owned.mode != current.mode || owned.packages.none { it in activePauseApps }) {
                release(owned, restore = owned.mode == current.mode)
            }
        }
        if (!awake.value) {
            session = session?.hold()
            return null
        }
        val tier = current.plan.activeMonitorTier
        if (tier == MonitorTier.NONE || tier == MonitorTier.UNAVAILABLE) {
            if (session != null) publish(CompatPausePhase.PAUSED)
            return null
        }
        val foreground = decision(activePauseApps.keys)
        if (session != null) {
            val observed = observation.value
            Timber.d(
                "Compatibility pause: kind=%s top=%s overlay=%s visible=%s tier=%s",
                foreground.kind,
                observed?.topPackage,
                observed?.isTransientOverlay,
                observed?.visibleAppPackages,
                tier,
            )
        }
        return when (foreground.kind) {
            ForegroundKind.COMPAT -> {
                val owned = session
                if (owned != null) {
                    session = owned.hold(foreground.packages)
                } else if (!ignoredForeground) {
                    val pendingScopeMatch =
                        current.capabilities.xposedStatus.isActive &&
                            foreground.packages.any {
                                current.plan.effectiveAppModes[it] ==
                                    EffectiveAppMode.PAUSE_FALLBACK_PENDING_SCOPE
                            }
                    val targetPackages =
                        if (pendingScopeMatch) {
                            val refreshed = bridge.refreshScopeNow()
                            if (refreshed.scope != current.capabilities.xposedStatus.scope) {
                                val updatedCaps =
                                    current.capabilities.copy(xposedStatus = refreshed)
                                val updatedPlan =
                                    CompatRoutingResolver.resolve(
                                        current.settings,
                                        updatedCaps,
                                        current.mode,
                                        tunnels.isKernelBackendActive.value,
                                    )
                                monitors.configure(
                                    updatedPlan,
                                    current.settings.detectionMode,
                                    awake.value,
                                    current.settings.enabled,
                                )
                                _state.update {
                                    it.copy(capabilities = updatedCaps, plan = updatedPlan)
                                }
                                val rechecked = decision(updatedPlan.activePauseApps.keys)
                                if (rechecked.kind == ForegroundKind.COMPAT) rechecked.packages
                                else emptySet()
                            } else {
                                foreground.packages
                            }
                        } else {
                            foreground.packages
                        }
                    if (targetPackages.isNotEmpty()) {
                        pause(current.mode, targetPackages)
                    }
                }
                if (session != null) publish(CompatPausePhase.PAUSED)
                // Some OEM launchers omit a resumed-activity event on Home. Bound the stale
                // observation while a pause is held, with polling suspended when the screen is off.
                if (session != null && monitors.shell(tier) != null) 3_000L else null
            }
            ForegroundKind.HOLD_OVERLAY -> {
                session = session?.hold()
                if (session != null) publish(CompatPausePhase.OVERLAY)
                // A shell snapshot may time out during an app transition. Retry while paused
                // so a missing event cannot leave the VPN suppressed after returning home.
                if (session == null) null
                else if (monitors.shell(tier) != null) 1_500L
                else if (observation.value?.topPackage == null) null
                else if (!audioModeListenerWorks) 1_500L else null
            }
            ForegroundKind.NORMAL -> {
                ignoredForeground = false
                session?.let { evaluateResume(it, current) }
            }
        }
    }

    private suspend fun evaluateResume(
        owned: CompatPauseSession,
        current: CompatRuntimeState,
    ): Long? {
        val now = SystemClock.elapsedRealtime()
        val shell = monitors.shell(current.plan.activeMonitorTier)
        val guards = current.plan.activePauseApps.filterKeys { it in owned.packages }
        val hold = guards.filterValues { it == PauseBackgroundGuard.HOLD_WHILE_PROCESS_ALIVE }.keys
        var next = owned
        if (shell != null && hold.isNotEmpty()) {
            if (now >= owned.nextProbeAt) {
                val alive = hold.any { shell.isPackageProcessAlive(it) == true }
                next = owned.withProcessResult(now, alive)
            }
            if (next.waitingForProcess) {
                session = next.copy(deadline = null)
                publish(CompatPausePhase.WAITING_FOR_PROCESS)
                return next.nextProbeAt - SystemClock.elapsedRealtime()
            }
        }
        next = next.withResumeDeadline(now, current.settings.resumeDelaySeconds)
        session = next
        val deadline = checkNotNull(next.deadline)
        if (now < deadline) {
            publish(CompatPausePhase.RESUMING, ((deadline - now + 999) / 1000).toInt())
            return (deadline - now).coerceAtMost(1_000L)
        }
        if (shell != null) {
            // Verify once at expiry even with the default guard. A non-resuming overlay may have
            // opened after the last activity event.
            val confirmed = shell.observe() ?: return 1_000L
            if (
                decision(current.plan.activePauseApps.keys, confirmed).kind != ForegroundKind.NORMAL
            ) {
                observation.value = confirmed
                return 1
            }
            val forceStop = next.forceStopTargets(now, ForegroundKind.NORMAL, guards)
            for (pkg in forceStop) {
                val livePlan = state.value.plan
                if (
                    !awake.value ||
                        owned.userRevision != tunnels.userActionRevision ||
                        livePlan.activeMonitorTier != current.plan.activeMonitorTier ||
                        livePlan.activePauseApps[pkg] !=
                            PauseBackgroundGuard.FORCE_STOP_BEFORE_RESUME ||
                        decision(livePlan.activePauseApps.keys).kind != ForegroundKind.NORMAL
                )
                    return 1
                shell.forceStopPackage(pkg)
            }
        }
        if (
            !awake.value ||
                decision(state.value.plan.activePauseApps.keys).kind != ForegroundKind.NORMAL
        )
            return 1
        release(next, restore = true)
        return null
    }

    private suspend fun pause(mode: TunnelMode, packages: Set<String>) {
        tunnels.exclusively { locked ->
            val runtime = state.value
            if (!awake.value || runtime.mode != mode) return@exclusively
            val livePlan =
                CompatRoutingResolver.resolve(
                    runtime.settings,
                    runtime.capabilities,
                    mode,
                    tunnels.isKernelBackendActive.value,
                )
            val current = decision(livePlan.activePauseApps.keys)
            if (current.kind != ForegroundKind.COMPAT || current.packages != packages)
                return@exclusively
            beginCompatPause(
                mode = mode,
                packages = packages,
                suppressAutoTunnel = { tunnels.isCompatAutoTunnelSuppressed = true },
                activeIds = { tunnels.backendStatus.value.activeTunnels.keys.toList() },
                userRevision = { tunnels.userActionRevision },
                save = { session = it },
                stop = { locked.stop(it, TunnelActionSource.COMPAT_MODE) },
            )
        }
    }

    private suspend fun release(owned: CompatPauseSession, restore: Boolean) {
        tunnels.exclusively { locked ->
            tunnels.isCompatAutoTunnelSuppressed = false
            session = null
            publish(CompatPausePhase.IDLE)
            if (!restore) return@exclusively
            owned
                .restorableIds(
                    tunnels.userActionRevision,
                    tunnels.backendStatus.value.activeTunnels.isNotEmpty(),
                )
                .forEach { id ->
                    tunnelRepository.getById(id)?.let {
                        locked.start(it, TunnelActionSource.COMPAT_MODE)
                    }
                }
        }
    }

    private fun publish(phase: CompatPausePhase, seconds: Int = 0) {
        _state.update {
            it.copy(pause = CompatPauseStatus(phase, session?.packages.orEmpty(), seconds))
        }
    }

    private fun decision(
        packages: Set<String>,
        observed: ForegroundObservation? = observation.value,
    ): ForegroundDecision {
        val audioMode = context.getSystemService(AudioManager::class.java)?.mode
        val inCall = audioMode in callModes
        val dialer = runCatching {
            context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage
        }
            .getOrNull()
        val top = observed?.topPackage
        val phoneApp = top != null && (top == dialer || top.split('.').any { it in dialerLabels })
        val keyboards =
            context
                .getSystemService(InputMethodManager::class.java)
                ?.enabledInputMethodList
                .orEmpty()
                .map { it.packageName }
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val launchers =
            context.packageManager.queryIntentActivities(home, 0).mapTo(mutableSetOf()) {
                it.activityInfo.packageName
            }
        return classifyForeground(
            observed ?: ForegroundObservation(null),
            packages,
            inCall || phoneApp,
            systemOverlays + keyboards,
            launchers,
        )
    }

    @Volatile private var audioModeListenerWorks = false

    private fun observeAudioMode(scope: CoroutineScope) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val audio = context.getSystemService(AudioManager::class.java) ?: return
        scope.launch {
            combine(state.map { it.plan.activeMonitorTier }.distinctUntilChanged(), awake) {
                    tier,
                    screen ->
                    screen && tier != MonitorTier.NONE && tier != MonitorTier.UNAVAILABLE
                }
                .distinctUntilChanged()
                .collectLatest { monitor ->
                    if (!monitor) return@collectLatest
                    val listener = AudioManager.OnModeChangedListener {
                        monitors.calibrate()
                        wake.trySend(Unit)
                    }
                    audioModeListenerWorks =
                        runCatching {
                            audio.addOnModeChangedListener(context.mainExecutor, listener)
                        }
                            .isSuccess
                    if (!audioModeListenerWorks) return@collectLatest
                    try {
                        awaitCancellation()
                    } finally {
                        audioModeListenerWorks = false
                        runCatching { audio.removeOnModeChangedListener(listener) }
                    }
                }
        }
    }

    internal fun diagnosticStatus(): String {
        val paused = session
        return buildString {
            appendLine("awake=" + awake.value)
            appendLine(
                "interactive=" + context.getSystemService(PowerManager::class.java)?.isInteractive,
            )
            appendLine(
                "keyguardLocked=" +
                    context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked,
            )
            appendLine("observation=" + observation.value)
            appendLine("pause=" + state.value.pause)
            appendLine("snapshotIds=" + paused?.ids)
            appendLine("deadline=" + paused?.deadline)
            appendLine("autoTunnelSuppressed=" + isAutoTunnelSuppressed)
        }
    }

    fun onAppForeground() {
        observation.value = null
        awake.value = isScreenUsable()
        if (awake.value) {
            monitors.calibrate()
            bridge.refreshScope()
        }
        wake.trySend(Unit)
    }

    private fun isScreenUsable(): Boolean =
        context.getSystemService(PowerManager::class.java)?.isInteractive == true &&
            context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == false

    private fun registerScreenReceiver() {
        val receiver =
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val interactive = isScreenUsable()
                    Timber.d("Compatibility screen event=%s usable=%s", intent.action, interactive)
                    if (awake.value == interactive) return
                    observation.value = null
                    awake.value = interactive
                    if (interactive) bridge.refreshScope()
                    wake.trySend(Unit)
                }
            }
        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
        ContextCompat.registerReceiver(
            context,
            receiver,
            filter,
            // USER_PRESENT can originate from SystemUI under a separate privileged UID.
            // All actions in this filter are protected Android system broadcasts.
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    private companion object {
        val callModes =
            setOf(
                AudioManager.MODE_RINGTONE,
                AudioManager.MODE_IN_CALL,
                AudioManager.MODE_IN_COMMUNICATION,
            )
        val dialerLabels = setOf("incallui", "dialer", "telecom")
        val systemOverlays =
            setOf(
                "android",
                "com.android.systemui",
                "com.android.permissioncontroller",
                "com.google.android.permissioncontroller",
                "com.android.packageinstaller",
                "com.google.android.packageinstaller",
                "com.android.vpndialogs",
            )
    }
}
