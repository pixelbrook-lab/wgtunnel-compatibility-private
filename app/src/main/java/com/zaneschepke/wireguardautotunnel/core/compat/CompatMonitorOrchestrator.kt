package com.zaneschepke.wireguardautotunnel.core.compat

import android.content.pm.PackageManager
import com.wgtunnel.backend.shell.ShellExecutor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import timber.log.Timber

@OptIn(ExperimentalCoroutinesApi::class)
class CompatMonitorOrchestrator(
    private val kernelTunnelManager: KernelTunnelManager? = null,
) {
    private val root = RootForegroundMonitor()
    private val shizuku = ShizukuForegroundMonitor()
    private val plan = MutableStateFlow(CompatRoutingPlan())
    private val requestedMode = MutableStateFlow(CompatDetectionMode.AUTO_TIERED)
    private val awake = MutableStateFlow(false)
    private val probeRequested = MutableStateFlow(false)
    private val calibrations = MutableSharedFlow<String>(extraBufferCapacity = 1)
    private val probes = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val permissions = MutableStateFlow(CompatCapabilities())
    internal val capabilities =
        combine(permissions, CompatAccessibilityService.connected) { caps, a11y ->
            caps.copy(accessibilityConnected = a11y)
        }

    internal fun bind(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            combine(plan, requestedMode, awake, probeRequested) { current, mode, screen, enabled ->
                    mode.takeIf {
                        screen && (enabled || current.activeMonitorTier != MonitorTier.NONE)
                    }
                }
                .distinctUntilChanged()
                .collectLatest { mode ->
                    if (mode == null) return@collectLatest
                    val recoverHigherTier =
                        plan
                            .map {
                                if (it.activeMonitorTier == MonitorTier.NONE) false
                                else
                                    when (mode) {
                                        CompatDetectionMode.AUTO_TIERED,
                                        CompatDetectionMode.ROOT_ONLY ->
                                            it.activeMonitorTier != MonitorTier.ROOT
                                        CompatDetectionMode.SHIZUKU_ONLY ->
                                            it.activeMonitorTier != MonitorTier.SHIZUKU
                                        CompatDetectionMode.ACCESSIBILITY_ONLY -> false
                                    }
                            }
                            .distinctUntilChanged()
                            .flatMapLatest { needsProbe ->
                                if (!needsProbe) emptyFlow()
                                else
                                    flow {
                                        while (true) {
                                            delay(15_000)
                                            emit(Unit)
                                        }
                                    }
                            }
                    val alreadySatisfiedIdle =
                        plan.value.activeMonitorTier == MonitorTier.NONE &&
                            permissions.value.rootAvailable &&
                            permissions.value.kernelWireGuardAvailable
                    val trigger =
                        if (alreadySatisfiedIdle) merge(probes, recoverHigherTier)
                        else merge(probes, recoverHigherTier).onStart { emit(Unit) }
                    trigger.collect { probe(mode) }
                }
        }
        scope.launch(Dispatchers.IO) { shizukuChanges().collect { refresh() } }
    }

    internal fun configure(
        current: CompatRoutingPlan,
        mode: CompatDetectionMode,
        screen: Boolean,
        probeCapabilities: Boolean = false,
    ) {
        requestedMode.value = mode
        awake.value = screen
        probeRequested.value = probeCapabilities
        plan.value = current
    }

    internal fun calibrate() {
        calibrations.tryEmit("")
    }

    fun refresh() {
        probes.tryEmit(Unit)
    }

    suspend fun requestRoot() {
        try {
            withTimeoutOrNull(2_000) {
                runInterruptible(Dispatchers.IO) { ShellExecutor.requestPrivilegedAccess() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Timber.w(failure, "Root authorization unavailable")
        }
        val available = root.available()
        val kernelReady = available && (kernelTunnelManager?.probeKernelSupport() == true)
        permissions.update {
            it.copy(rootAvailable = available, kernelWireGuardAvailable = kernelReady)
        }
        refresh()
    }

    suspend fun requestShizuku() {
        try {
            withTimeoutOrNull(2_000) {
                runInterruptible(Dispatchers.IO) {
                    if (
                        Shizuku.pingBinder() &&
                            Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED &&
                            !Shizuku.shouldShowRequestPermissionRationale()
                    )
                        Shizuku.requestPermission(701)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Timber.w(failure, "Shizuku authorization unavailable")
        }
        refresh()
    }

    private suspend fun probe(mode: CompatDetectionMode) {
        val rootAvailable =
            mode in setOf(CompatDetectionMode.AUTO_TIERED, CompatDetectionMode.ROOT_ONLY) &&
                root.available()
        val shizukuAvailable =
            mode in setOf(CompatDetectionMode.AUTO_TIERED, CompatDetectionMode.SHIZUKU_ONLY) &&
                shizuku.available()
        val kernelReady = rootAvailable && (kernelTunnelManager?.probeKernelSupport() == true)
        permissions.value =
            CompatCapabilities(
                rootAvailable = rootAvailable,
                shizukuAvailable = shizukuAvailable,
                kernelWireGuardAvailable = kernelReady,
            )
    }

    internal fun shell(tier: MonitorTier): ForegroundAppMonitor? =
        when (tier) {
            MonitorTier.ROOT -> root
            MonitorTier.SHIZUKU -> shizuku
            else -> null
        }

    internal val observations: Flow<ForegroundObservation?> =
        combine(plan, awake) { current, screen -> current.activeMonitorTier.takeIf { screen } }
            .distinctUntilChanged()
            .flatMapLatest { tier ->
                when (tier) {
                    MonitorTier.ROOT,
                    MonitorTier.SHIZUKU -> shellObservations(tier)
                    MonitorTier.ACCESSIBILITY ->
                        flow {
                            CompatAccessibilityService.observing = true
                            try {
                                CompatAccessibilityService.observation.collect { emit(it) }
                            } finally {
                                CompatAccessibilityService.observing = false
                                CompatAccessibilityService.clearObservation()
                            }
                        }
                    else -> emptyFlow()
                }.onStart { emit(null) }
            }

    private fun shellObservations(tier: MonitorTier): Flow<ForegroundObservation?> = flow {
        val monitor = checkNotNull(shell(tier))
        try {
            merge(
                    monitor.changes.onCompletion { cause ->
                        if (cause == null)
                            throw java.io.EOFException("Foreground event stream ended")
                    },
                    calibrations,
                )
                .onStart { emit("") }
                .conflate()
                .collect { emit(monitor.observe()) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Timber.d(failure, "Foreground event stream stopped")
        }
        // A ROM may disable the events buffer while the shell remains usable.
        while (monitor.available()) {
            emit(monitor.observe())
            delay(1_500)
        }
        permissions.update {
            if (tier == MonitorTier.ROOT) it.copy(rootAvailable = false)
            else it.copy(shizukuAvailable = false)
        }
    }

    private fun shizukuChanges() = callbackFlow {
        val received = Shizuku.OnBinderReceivedListener { trySend(Unit) }
        val dead = Shizuku.OnBinderDeadListener {
            permissions.update { it.copy(shizukuAvailable = false) }
            trySend(Unit)
        }
        val permission = Shizuku.OnRequestPermissionResultListener { _, _ -> trySend(Unit) }
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(received)
            Shizuku.addBinderDeadListener(dead)
            Shizuku.addRequestPermissionResultListener(permission)
        }
            .onFailure { Timber.d(it, "Shizuku listeners unavailable") }
        awaitClose {
            runCatching {
                Shizuku.removeBinderReceivedListener(received)
                Shizuku.removeBinderDeadListener(dead)
                Shizuku.removeRequestPermissionResultListener(permission)
            }
        }
    }
}
