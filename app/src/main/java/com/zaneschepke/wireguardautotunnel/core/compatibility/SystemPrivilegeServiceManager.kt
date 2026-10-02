package com.zaneschepke.wireguardautotunnel.core.compatibility

import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.os.Process as AndroidProcess
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.zaneschepke.networkmonitor.privilege.PrivilegedShellBridge
import com.zaneschepke.tunnel.util.RootShell
import com.zaneschepke.wireguardautotunnel.MainActivity
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.core.privilege.AdbPairingDiscovery
import com.zaneschepke.wireguardautotunnel.core.privilege.EmbeddedAdbConnectionManager
import com.zaneschepke.wireguardautotunnel.domain.repository.GeneralSettingRepository
import com.zaneschepke.wireguardautotunnel.service.SystemPrivilegeWatchdogService
import io.github.muntashirakon.adb.AdbStream
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * WG Tunnel's embedded system-privilege service.
 *
 * Unlike the old implementation this class does not require the Shizuku manager application. It
 * uses either an already-granted root shell or a local ADB client embedded in WG Tunnel. On
 * Android 11+ the first non-root setup still requires the user to complete Android's Wireless
 * Debugging pairing once; that platform security confirmation cannot be silently bypassed.
 *
 * After pairing, the ADB private key is kept in AndroidKeyStore. If offline persistence is enabled
 * the manager asks adbd to switch to a fixed TCP port using the ADB `tcpip:` service, allowing
 * 127.0.0.1 recovery during the same boot even after Wi-Fi is gone. This has the same LAN-exposure
 * trade-off as `adb tcpip`, so the UI presents it as an explicit opt-in.
 */
class SystemPrivilegeServiceManager(
    private val context: Context,
    private val settingsRepository: GeneralSettingRepository,
    private val compatibilityPreferences: CompatibilityPreferences,
    private val applicationScope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher,
) {
    enum class Mode {
        NONE,
        ROOT,
        ADB_WIRELESS,
        ADB_TCP,
    }

    data class State(
        // Kept for existing UI/facade compatibility. In embedded mode these mean “privileged
        // transport available” and “WG Tunnel owns/authorizes that transport”.
        val binderAvailable: Boolean = false,
        val permissionGranted: Boolean = false,
        val serverUid: Int? = null,
        val mode: Mode = Mode.NONE,
        val activityWatcherGranted: Boolean = false,
        val monitorRunning: Boolean = false,
        // True only after this monitor instance has delivered a real WindowManager activity event.
        // A live ADB/root shell by itself is not enough to disable Accessibility preemptive fallback.
        val monitorVerified: Boolean = false,
        val bootRecoveryEnabled: Boolean = true,
        val watchdogEnabled: Boolean = true,
        val offlinePersistenceEnabled: Boolean = false,
        val tcpPort: Int = DEFAULT_TCP_PORT,
        val pairedOnce: Boolean = false,
        val pairingInProgress: Boolean = false,
        val pairingDiscoveryActive: Boolean = false,
        val pairingAwaitingCode: Boolean = false,
        val pairingHost: String? = null,
        val pairingPort: Int? = null,
        val savedPairingPort: Int? = null,
        val pairingOverlayVisible: Boolean = false,
        val manualPairingSuggested: Boolean = false,
        val accessibilityEnabled: Boolean = false,
        val usageAccessGranted: Boolean = false,
        val batteryOptimizationIgnored: Boolean = false,
        val manualBootstrapRequired: Boolean = false,
        val shizukuAuthorized: Boolean = false,
        val permissionBusy: Boolean = false,
        val setupPending: Boolean = false,
        val authorizationInProgress: Boolean = false,
        val awaitingAccessibility: Boolean = false,
        val needsLocalNetworkPermission: Boolean = false,
        val permissionResult: String? = null,
        val lastAction: String? = null,
        val lastError: String? = null,
    ) {
        val commandReady: Boolean get() = ready || shizukuAuthorized
        val ready: Boolean get() = binderAvailable && permissionGranted && mode != Mode.NONE
        val runningAsRoot: Boolean get() = mode == Mode.ROOT
        val runningAsShell: Boolean get() = mode == Mode.ADB_WIRELESS || mode == Mode.ADB_TCP
        val offlineReady: Boolean get() = mode == Mode.ROOT || mode == Mode.ADB_TCP
    }

    private data class MonitorConfig(
        val compatibilityEnabled: Boolean,
        val privilegedEnabled: Boolean,
        val packages: Set<String>,
    ) {
        val shouldRun: Boolean
            get() = compatibilityEnabled && privilegedEnabled && packages.isNotEmpty()
    }

    private var authorizationJob: Job? = null
    private var pairingSessionGeneration = 0L
    private val permissionMutex = Mutex()

    private data class ShellResult(val stdout: String, val stderr: String, val exitCode: Int)

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val accessibilityComponent by lazy(LazyThreadSafetyMode.NONE) {
        ComponentName(context, ForegroundAppAccessibilityService::class.java).flattenToString()
    }

    @Volatile private var adbManager: EmbeddedAdbConnectionManager? = null
    private val pairingDiscovery by lazy(LazyThreadSafetyMode.NONE) { AdbPairingDiscovery(context) }
    @Volatile private var started = false
    @Volatile private var recovering = false
    @Volatile private var monitorConfig = MonitorConfig(false, false, emptySet())
    @Volatile private var externalFastMonitorActive = false

    private val monitorLock = Any()
    private val adbCommandMutex = Mutex()
    private var monitorJob: Job? = null
    private var monitorGeneration = 0L
    private var rootMonitorProcess: Process? = null
    private var adbMonitorStream: AdbStream? = null
    @Volatile private var stoppingMonitor = false
    private val activityEventLogParser = ActivityEventLogParser()

    private val _state = MutableStateFlow(loadState())
    val state: StateFlow<State> = _state.asStateFlow()

    fun start() {
        activeInstance = this
        if (started) return
        started = true
        ensureNotificationChannel()

        // Existing network-monitor “Shizuku” Wi-Fi detection now transparently uses this embedded
        // privileged shell first, so no second app is required for that feature either.
        PrivilegedShellBridge.executor = { command ->
            runPrivilegedShell(command)?.stdout
                ?: throw IllegalStateException("内置系统特权服务不可用")
        }

        applicationScope.launch {
            combine(settingsRepository.flow, compatibilityPreferences.handlingMode) { settings, handlingMode ->
                MonitorConfig(
                    compatibilityEnabled =
                        settings.compatibilityModeEnabled &&
                            handlingMode == CompatibilityHandlingMode.SMART_PAUSE,
                    privilegedEnabled = settings.shizukuCompatibilityEnabled,
                    packages = CompatibilityPackageParser.parse(settings.compatibilityPackages),
                )
            }
                .distinctUntilChanged()
                .collect { config ->
                    monitorConfig = config
                    reconcileMonitor()
                }
        }

        applicationScope.launch(ioDispatcher) {
            recoverConnection(reason = "app_start", allowRootPrompt = false)
            if (_state.value.watchdogEnabled) startWatchdogService()
        }
    }

    fun refresh() {
        applicationScope.launch(ioDispatcher) {
            refreshState("manual_refresh")
            if (!_state.value.ready && (_state.value.bootRecoveryEnabled || _state.value.watchdogEnabled)) {
                recoverConnection(reason = "manual_refresh", allowRootPrompt = false)
            }
        }
    }

    /**
     * Called by the optional Shizuku/Sui fast event source when it becomes preferred. Suspending
     * the embedded Root/ADB event stream avoids duplicate logcat readers and duplicate callbacks,
     * reducing work while preserving an automatic fallback if Shizuku disappears.
     */
    fun setExternalFastMonitorActive(active: Boolean) {
        if (externalFastMonitorActive == active) return
        externalFastMonitorActive = active
        Timber.i("SystemPrivilege EXTERNAL_FAST_MONITOR active=$active")
        reconcileMonitor()
    }

    /** Existing ViewModel/API name retained; now connects the embedded service instead. */
    fun requestShizukuPermission() = requestConnection()

    fun requestOneTapAuthorization() {
        if (authorizationJob?.isActive == true || _state.value.pairingInProgress) return
        queueCompatibilitySetup()
        if (ensureReadyForShell()) return
        authorizationJob = applicationScope.launch(ioDispatcher) {
            _state.value = _state.value.copy(authorizationInProgress = true)
            try {
                if (recoverConnection("one_tap_authorization", allowRootPrompt = true)) {
                    finishPendingCompatibilitySetup()
                    return@launch
                }
                if (!com.zaneschepke.wireguardautotunnel.util.permission.LocalNetworkPermissionHelper.isPermissionGranted(context)) {
                    _state.value = _state.value.copy(needsLocalNetworkPermission = true,
                        lastAction = "首次配对需确认 Android 本地网络权限")
                    return@launch
                }
                if (!isOwnAccessibilityEnabled()) {
                    _state.value = _state.value.copy(awaitingAccessibility = true,
                        lastAction = "请启用一次 WG Tunnel 无障碍；返回后自动继续配对")
                    openOwnAccessibilitySettings()
                    return@launch
                }
                val connected = withTimeoutOrNull(3000) {
                    ForegroundAppAccessibilityService.isRunning.filter { it }.first()
                } != null
                if (!connected) {
                    _state.value = _state.value.copy(awaitingAccessibility = true,
                        lastAction = "无障碍尚未连接，连接后返回本页会继续；也可使用手动配对")
                    return@launch
                }
                _state.value = _state.value.copy(awaitingAccessibility = false, needsLocalNetworkPermission = false)
                withContext(kotlinx.coroutines.Dispatchers.Main.immediate) { startOneTapPairing() }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { _state.value = _state.value.copy(lastError = e.message, lastAction = "一键授权未完成，可重试") }
            finally { _state.value = _state.value.copy(authorizationInProgress = false) }
        }
    }

    fun continueOneTapAuthorization() {
        if (_state.value.setupPending && (_state.value.awaitingAccessibility || _state.value.needsLocalNetworkPermission)) {
            requestOneTapAuthorization()
        }
    }

    fun requestConnection() {
        applicationScope.launch(ioDispatcher) {
            recoverConnection(reason = "manual_connect", allowRootPrompt = true)
        }
    }

    fun requestRootConnection() {
        applicationScope.launch(ioDispatcher) {
            if (RootShell.hasRootPermission() || RootShell.requestRootPermission()) {
                activateRoot("manual_root")
            } else {
                _state.value =
                    _state.value.copy(
                        lastAction = "未获得 Root 权限，可改用无线调试配对",
                        lastError = "Root permission denied",
                    )
            }
        }
    }

    /**
     * One-tap non-root bootstrap. WG Tunnel opens Android Wireless Debugging and discovers the
     * short-lived pairing endpoint via mDNS. Once found, the user normally only enters the
     * six-digit pairing code.
     */
    fun startOneTapPairing() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            _state.value =
                _state.value.copy(
                    lastAction = "当前 Android 版本不支持无线调试一键配对",
                    lastError = "Wireless debugging pairing requires Android 11+",
                )
            return
        }

        val generation = ++pairingSessionGeneration
        pairingDiscovery.stop()
        ForegroundAppAccessibilityService.hidePairingCodeOverlay()
        ForegroundAppAccessibilityService.endPairingSheetCapture()
        val accessibilityCaptureAvailable =
            ForegroundAppAccessibilityService.beginPairingSheetCapture(
                { host, port, code ->
                    if (generation == pairingSessionGeneration) submitCapturedSystemPairingSheet(host, port, code)
                },
            )
        _state.value =
            _state.value.copy(
                pairingDiscoveryActive = true,
                pairingAwaitingCode = false,
                pairingHost = null,
                pairingPort = _state.value.savedPairingPort,
                pairingOverlayVisible = false,
                manualPairingSuggested = false,
                lastAction =
                    if (accessibilityCaptureAvailable) {
                        "已打开无线调试，请点“使用配对码配对设备”；看到系统配对码后 WG Tunnel 会自动读取并配对"
                    } else {
                        "已打开无线调试，请点“使用配对码配对设备”；WG Tunnel 正在自动发现端口…"
                    },
                lastError = null,
            )

        openWirelessDebuggingSettings()
        pairingDiscovery.discover(
            onFound = found@ { endpoint ->
                if (generation != pairingSessionGeneration) return@found
                savePairingPort(endpoint.port)
                _state.value =
                    _state.value.copy(
                        pairingDiscoveryActive = false,
                        pairingAwaitingCode = true,
                        pairingHost = endpoint.host,
                        pairingPort = endpoint.port,
                        savedPairingPort = endpoint.port,
                        manualPairingSuggested = false,
                        lastAction = "已自动发现配对端口 ${endpoint.port}，可直接使用或修改后输入 6 位配对码",
                        lastError = null,
                    )
                // The preferred path is zero-input capture from Android's own pairing sheet.
                // Keep the existing editable overlay as a delayed fallback for OEMs whose
                // Settings UI does not expose the sheet text through Accessibility.
                notifyPairingCodeRequired(endpoint.port)
                applicationScope.launch {
                    delay(PAIRING_OVERLAY_FALLBACK_DELAY_MS)
                    val current = _state.value
                    if (
                        generation == pairingSessionGeneration && current.pairingAwaitingCode &&
                            !current.pairingInProgress &&
                            !current.pairingOverlayVisible
                    ) {
                        val overlayShown =
                            ForegroundAppAccessibilityService.showPairingCodeOverlay(
                                current.pairingPort ?: endpoint.port,
                                onSubmit = ::submitDiscoveredPairingCode,
                                onCancel = ::cancelOneTapPairing,
                            )
                        _state.value = _state.value.copy(pairingOverlayVisible = overlayShown)
                    }
                }
            },
            onError = failed@ { message ->
                if (generation != pairingSessionGeneration) return@failed
                // Accessible Settings code/endpoint remains useful even if mDNS is unavailable.
                if (!accessibilityCaptureAvailable) ForegroundAppAccessibilityService.endPairingSheetCapture()
                _state.value =
                    _state.value.copy(
                        pairingDiscoveryActive = false,
                        pairingAwaitingCode = accessibilityCaptureAvailable,
                        pairingOverlayVisible = false,
                        manualPairingSuggested = true,
                        lastAction = message,
                        lastError = message,
                    )
            },
        )

        applicationScope.launch {
            delay(60000)
            if (generation == pairingSessionGeneration && !_state.value.pairingInProgress &&
                (_state.value.pairingDiscoveryActive || _state.value.pairingAwaitingCode)) {
                cancelOneTapPairing()
                _state.value = _state.value.copy(lastAction = "自动配对等待超时，可重试或手动配对")
            }
        }
    }

    private fun submitCapturedSystemPairingSheet(
        host: String,
        port: Int,
        pairingCode: String,
    ) {
        if (!_state.value.pairingDiscoveryActive && !_state.value.pairingAwaitingCode) {
            return
        }
        val safePort = port.coerceIn(1, 65535)
        pairingDiscovery.stop()
        ForegroundAppAccessibilityService.hidePairingCodeOverlay()
        ForegroundAppAccessibilityService.endPairingSheetCapture()
        context.getSystemService(NotificationManager::class.java).cancel(PAIRING_NOTIFICATION_ID)
        savePairingPort(safePort)
        _state.value =
            _state.value.copy(
                pairingDiscoveryActive = false,
                pairingAwaitingCode = false,
                pairingOverlayVisible = false,
                pairingHost = host,
                pairingPort = safePort,
                savedPairingPort = safePort,
                manualPairingSuggested = false,
                lastAction = "已读取系统配对信息，正在自动配对…",
                lastError = null,
            )
        Timber.i("SystemPrivilege PAIR_AUTO_SUBMIT host=$host port=$safePort")
        pairWirelessDebugging(host, safePort, pairingCode)
    }

    fun submitDiscoveredPairingCode(port: Int, pairingCode: String) {
        val snapshot = _state.value
        val host = snapshot.pairingHost
        val safePort = port.coerceIn(1, 65535)
        if (host.isNullOrBlank()) {
            _state.value =
                snapshot.copy(
                    pairingAwaitingCode = false,
                    pairingOverlayVisible = false,
                    manualPairingSuggested = true,
                    pairingPort = safePort,
                    savedPairingPort = safePort,
                    lastAction = "自动发现的配对地址已失效，请保持系统配对窗口打开后重试",
                    lastError = "Pairing endpoint unavailable",
                )
            ForegroundAppAccessibilityService.hidePairingCodeOverlay()
            savePairingPort(safePort)
            return
        }
        savePairingPort(safePort)
        ForegroundAppAccessibilityService.hidePairingCodeOverlay()
        ForegroundAppAccessibilityService.endPairingSheetCapture()
        _state.value =
            snapshot.copy(
                pairingAwaitingCode = false,
                pairingOverlayVisible = false,
                pairingPort = safePort,
                savedPairingPort = safePort,
            )
        pairWirelessDebugging(host, safePort, pairingCode)
    }

    /** Backward-compatible helper for callers that only supply the code. */
    fun submitDiscoveredPairingCode(pairingCode: String) {
        val port = _state.value.pairingPort ?: _state.value.savedPairingPort
        if (port == null) {
            _state.value =
                _state.value.copy(
                    manualPairingSuggested = true,
                    lastAction = "请先输入配对端口",
                    lastError = "Pairing port required",
                )
            return
        }
        submitDiscoveredPairingCode(port, pairingCode)
    }

    /** Manual fallback intentionally asks only for port + code; WG Tunnel finds local hosts. */
    fun pairWirelessDebugging(port: Int, pairingCode: String) {
        val safePort = port.coerceIn(1, 65535)
        savePairingPort(safePort)
        _state.value = _state.value.copy(pairingPort = safePort, savedPairingPort = safePort)
        pairWirelessDebuggingInternal(localPairingHosts(), safePort, pairingCode)
    }

    fun cancelOneTapPairing() {
        pairingSessionGeneration++
        pairingDiscovery.stop()
        ForegroundAppAccessibilityService.hidePairingCodeOverlay()
        ForegroundAppAccessibilityService.endPairingSheetCapture()
        _state.value =
            _state.value.copy(
                pairingDiscoveryActive = false,
                pairingAwaitingCode = false,
                pairingOverlayVisible = false,
                pairingHost = null,
                pairingPort = _state.value.savedPairingPort,
                lastAction = "已取消无线调试配对",
            )
    }

    /** Called when the WG Tunnel pairing page becomes visible again. */
    fun onPairingUiResumed() {
        val current = _state.value
        // If the user entered Wireless debugging and immediately backed out before an endpoint was
        // discovered, stop that short-lived discovery session now. Previously the UI stayed gray
        // until the mDNS timeout even though the user had already returned to WG Tunnel.
        if (current.pairingDiscoveryActive && !current.pairingAwaitingCode && !current.pairingInProgress) {
            pairingDiscovery.stop()
            ForegroundAppAccessibilityService.endPairingSheetCapture()
            ForegroundAppAccessibilityService.hidePairingCodeOverlay()
            context.getSystemService(NotificationManager::class.java).cancel(PAIRING_NOTIFICATION_ID)
            _state.value =
                current.copy(
                    pairingDiscoveryActive = false,
                    pairingAwaitingCode = false,
                    pairingOverlayVisible = false,
                    pairingHost = null,
                    lastAction = "已退出无线调试，已停止本次配对等待，可立即重新点击一键配对",
                    lastError = null,
                )
            Timber.i("SystemPrivilege PAIR_DISCOVERY_CANCELLED reason=pairing_ui_resumed")
            return
        }

        if (!current.pairingAwaitingCode || current.pairingInProgress) return
        ForegroundAppAccessibilityService.endPairingSheetCapture()
        ForegroundAppAccessibilityService.hidePairingCodeOverlay()
        _state.value = current.copy(pairingOverlayVisible = false)
    }

    fun pairWirelessDebugging(host: String, port: Int, pairingCode: String) {
        val safeHost = host.trim().ifEmpty { "127.0.0.1" }
        val safePort = port.coerceIn(1, 65535)
        savePairingPort(safePort)
        _state.value = _state.value.copy(pairingPort = safePort, savedPairingPort = safePort)
        pairWirelessDebuggingInternal(listOf(safeHost), safePort, pairingCode)
    }

    private fun pairWirelessDebuggingInternal(
        hosts: List<String>,
        port: Int,
        pairingCode: String,
    ) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            _state.value =
                _state.value.copy(
                    lastAction = "当前 Android 版本不支持系统无线调试配对，可使用 Root 或现有 ADB TCP",
                    lastError = "Wireless debugging pairing requires Android 11+",
                )
            return
        }
        val safePort = port.coerceIn(1, 65535)
        val code = pairingCode.trim()
        if (code.length != 6 || code.any { !it.isDigit() }) {
            _state.value = _state.value.copy(lastAction = "配对码必须为 6 位数字", lastError = "Invalid pairing code")
            return
        }
        val candidates = hosts.map(String::trim).filter(String::isNotEmpty).distinct()
        if (candidates.isEmpty()) {
            _state.value = _state.value.copy(lastAction = "没有可用的本机配对地址", lastError = "No local pairing host")
            return
        }

        applicationScope.launch(ioDispatcher) {
            _state.value = _state.value.copy(pairingInProgress = true, lastAction = "正在完成无线调试配对…", lastError = null)
            notifyPairingProgress("正在与 Android 无线调试完成配对…")
            var paired = false
            try {
                var lastFailure: Throwable? = null
                for (candidate in candidates) {
                    try {
                        val manager = getOrCreateAdbManager(reset = true)
                        Timber.i("SystemPrivilege PAIR_ATTEMPT_START host=$candidate port=$safePort")
                        val result =
                            withTimeoutOrNull(PAIR_OPERATION_TIMEOUT_MS) {
                                runInterruptible(ioDispatcher) {
                                    manager.pair(candidate, safePort, code)
                                }
                            }
                        if (result == null) {
                            runCatching { manager.disconnect() }
                            lastFailure =
                                IllegalStateException("配对连接超时，请保持系统配对窗口打开后重试")
                            Timber.w(
                                "SystemPrivilege PAIR_ATTEMPT_TIMEOUT host=$candidate port=$safePort"
                            )
                            continue
                        }
                        if (result) {
                            paired = true
                            Timber.i("SystemPrivilege PAIR_SUCCEEDED host=$candidate port=$safePort")
                            break
                        }
                        lastFailure = IllegalStateException("系统返回配对失败")
                        Timber.w(
                            "SystemPrivilege PAIR_ATTEMPT_REJECTED host=$candidate port=$safePort"
                        )
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        lastFailure = e
                        Timber.i(
                            "SystemPrivilege PAIR_HOST_FAILED host=$candidate port=$safePort error=${e.message}"
                        )
                    }
                }
                if (!paired) {
                    throw IllegalStateException(
                        lastFailure?.message ?: "系统返回配对失败"
                    )
                }
                prefs.edit().putBoolean(KEY_PAIRED_ONCE, true).apply()
                _state.value =
                    _state.value.copy(
                        pairedOnce = true,
                        manualPairingSuggested = false,
                        pairingAwaitingCode = false,
                        pairingOverlayVisible = false,
                        lastAction = "配对成功，正在连接系统 ADB…",
                    )
                context.getSystemService(NotificationManager::class.java).cancel(PAIRING_NOTIFICATION_ID)
                if (!connectWirelessAdb("pair_success")) {
                    throw IllegalStateException("配对成功，但暂未发现无线调试连接端口")
                }
                if (_state.value.offlinePersistenceEnabled) {
                    enableOfflineTcpModeInternal()
                }
                notifyPairingResult(
                    success = true,
                    message = "系统特权服务已连接，可返回 WG Tunnel 继续使用。",
                )
            } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                Timber.w(e, "SystemPrivilege PAIR_FAILED")
                _state.value =
                    _state.value.copy(
                        manualBootstrapRequired = true,
                        manualPairingSuggested = !paired,
                        pairingAwaitingCode = false,
                        pairingOverlayVisible = false,
                        lastAction = if (paired) {
                            "配对已成功，但系统 ADB 连接尚未就绪，请重试连接"
                        } else {
                            "无线调试配对失败，请重新打开系统配对窗口后重试"
                        },
                        lastError = e.message,
                    )
                notifyPairingResult(
                    success = false,
                    message = e.message ?: "配对失败，请保持系统配对窗口打开后重试。",
                )
            } finally {
                ForegroundAppAccessibilityService.endPairingSheetCapture()
                _state.value = _state.value.copy(pairingInProgress = false)
            }
        }
    }

    private fun savePairingPort(port: Int) {
        val safePort = port.coerceIn(1, 65535)
        prefs.edit().putInt(KEY_LAST_PAIRING_PORT, safePort).apply()
    }

    private fun localPairingHosts(): List<String> =
        buildList {
            runCatching {
                val interfaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
                while (interfaces.hasMoreElements()) {
                    val networkInterface = interfaces.nextElement()
                    if (!networkInterface.isUp || networkInterface.isLoopback) continue
                    val addresses = networkInterface.inetAddresses
                    while (addresses.hasMoreElements()) {
                        val address = addresses.nextElement()
                        if (address is Inet4Address && !address.isLoopbackAddress) {
                            address.hostAddress?.let(::add)
                        }
                    }
                }
            }
            add("127.0.0.1")
        }.distinct()

    fun onBootCompleted() {
        applicationScope.launch(ioDispatcher) {
            if (_state.value.watchdogEnabled) startWatchdogService()
            if (_state.value.bootRecoveryEnabled) {
                val recovered = recoverConnection(reason = "boot", allowRootPrompt = false)
                if (!recovered) {
                    notifyManualRecovery(
                        "开机后未能自动恢复内置系统特权服务。请打开无线调试；如配对密钥仍有效，WG Tunnel 会自动连接，否则请进入“兼容模式 → 高级兼容模式”完成一次配对。"
                    )
                }
            } else {
                refreshState("boot_no_recovery")
            }
        }
    }

    fun setBootRecoveryEnabled(enabled: Boolean) = updatePreference(KEY_BOOT, enabled)

    fun setWatchdogEnabled(enabled: Boolean) {
        updatePreference(KEY_WATCHDOG, enabled)
        if (enabled) startWatchdogService() else SystemPrivilegeWatchdogService.stop(context)
    }

    fun setOfflinePersistenceEnabled(enabled: Boolean) {
        updatePreference(KEY_OFFLINE, enabled)
        if (enabled) {
            applicationScope.launch(ioDispatcher) {
                if (_state.value.mode == Mode.ADB_WIRELESS) {
                    enableOfflineTcpModeInternal()
                } else if (!_state.value.ready) {
                    recoverConnection("offline_enable", allowRootPrompt = false)
                }
            }
        }
    }

    fun setTcpPort(port: Int) {
        val safePort = port.coerceIn(1024, 65535)
        prefs.edit().putInt(KEY_TCP_PORT, safePort).apply()
        _state.value = _state.value.copy(tcpPort = safePort)
    }

    /** The user opts in once; a later successful Root/ADB/Shizuku connection completes this request. */
    fun queueCompatibilitySetup() {
        _state.value = _state.value.copy(setupPending = true, permissionResult = null)
        finishPendingCompatibilitySetup()
    }

    fun cancelCompatibilitySetup() {
        authorizationJob?.cancel()
        cancelOneTapPairing()
        _state.value = _state.value.copy(setupPending = false, awaitingAccessibility = false, needsLocalNetworkPermission = false)
    }

    fun finishPendingCompatibilitySetup() {
        if (!_state.value.setupPending || !ensureReadyForShell()) return
        applicationScope.launch(ioDispatcher) {
            permissionMutex.withLock {
                if (!_state.value.setupPending || !ensureReadyForShell()) return@withLock
                _state.value = _state.value.copy(setupPending = false, permissionBusy = true)
                try {
                    val usage = grantUsageAccessInternal()
                    val accessibility = enableOwnAccessibilityInternal()
                    val results = mutableListOf("使用情况访问：${if (usage) "已确认" else "未完成"}",
                        "无障碍：${if (accessibility) "已确认" else "未完成"}")
                    if (Build.VERSION.SDK_INT >= 33) {
                        results += changePermissionInternal(context.packageName,
                            PermissionCommandPolicy.Request(PermissionCommandPolicy.Kind.RUNTIME, "android.permission.POST_NOTIFICATIONS"), true)
                    }
                    results += changePermissionInternal(context.packageName,
                        PermissionCommandPolicy.Request(PermissionCommandPolicy.Kind.BATTERY), true)
                    refreshState("compatibility_setup")
                    _state.value = _state.value.copy(permissionResult = results.joinToString("\n"),
                        setupPending = !accessibility, awaitingAccessibility = !accessibility,
                        lastAction = if (accessibility) "兼容权限配置完成，请查看逐项结果"
                            else "请在系统设置启用 WG Tunnel 无障碍，返回后继续验证")
                    if (!accessibility) openOwnAccessibilitySettings()
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { _state.value = _state.value.copy(permissionResult = "配置未完成：${e.message}") }
                finally { _state.value = _state.value.copy(permissionBusy = false) }
            }
        }
    }

    fun changeAppPermission(packageName: String, request: PermissionCommandPolicy.Request, grant: Boolean) {
        applicationScope.launch(ioDispatcher) {
            permissionMutex.withLock {
                _state.value = _state.value.copy(permissionBusy = true, permissionResult = null)
                try {
                    val result = changePermissionInternal(packageName, request, grant)
                    _state.value = _state.value.copy(permissionResult = "$packageName\n$result")
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { _state.value = _state.value.copy(permissionResult = "操作未完成：${e.message}") }
                finally { _state.value = _state.value.copy(permissionBusy = false) }
            }
        }
    }

    private suspend fun changePermissionInternal(packageName: String, request: PermissionCommandPolicy.Request, grant: Boolean): String {
        require(PermissionCommandPolicy.validPackage(packageName))
        val pm = context.packageManager
        val info = pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
        val declared = info.requestedPermissions.orEmpty().toSet()
        val userId = AndroidProcess.myUid() / 100000
        when (request.kind) {
            PermissionCommandPolicy.Kind.RUNTIME -> {
                val permission = requireNotNull(request.permission)
                require(permission in declared) { "应用未声明此权限" }
                val protection = pm.getPermissionInfo(permission, 0)
                require(protection.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE == PermissionInfo.PROTECTION_DANGEROUS ||
                    protection.protectionLevel and PermissionInfo.PROTECTION_FLAG_DEVELOPMENT != 0) { "此权限不能通过普通 ADB 授予" }
            }
            PermissionCommandPolicy.Kind.USAGE_ACCESS -> require("android.permission.PACKAGE_USAGE_STATS" in declared)
            PermissionCommandPolicy.Kind.OVERLAY -> require("android.permission.SYSTEM_ALERT_WINDOW" in declared)
            PermissionCommandPolicy.Kind.BATTERY -> Unit
        }
        if (!ensureReadyForShell()) return "特权未连接，未执行操作"
        val result = runPrivilegedShell(PermissionCommandPolicy.command(packageName, request, grant, userId))
            ?: return "特权连接不可用，未确认操作"
        if (result.exitCode != 0) return "系统拒绝（${result.exitCode}）：${(result.stdout + result.stderr).take(1000)}"
        val verified = when (request.kind) {
            PermissionCommandPolicy.Kind.RUNTIME ->
                (pm.checkPermission(requireNotNull(request.permission), packageName) == PackageManager.PERMISSION_GRANTED) == grant
            PermissionCommandPolicy.Kind.USAGE_ACCESS, PermissionCommandPolicy.Kind.OVERLAY -> {
                val op = if (request.kind == PermissionCommandPolicy.Kind.USAGE_ACCESS) "GET_USAGE_STATS" else "SYSTEM_ALERT_WINDOW"
                val check = runPrivilegedShell("cmd appops get --user $userId ${shellQuote(packageName)} $op")
                check?.exitCode == 0 && Regex("${op}:\\s*${if (grant) "allow" else "default"}\\b").containsMatchIn(check.stdout)
            }
            PermissionCommandPolicy.Kind.BATTERY -> {
                val check = runPrivilegedShell("dumpsys deviceidle whitelist")
                check?.exitCode == 0 && (check.stdout.lineSequence().any { packageName in it.split(',') }) == grant
            }
        }
        return "${request.permission ?: request.kind.name}：${if (verified) "已回读确认" else "命令成功，但回读未确认"}（${if (grant) "授权" else "恢复默认/撤销"}）"
    }

    suspend fun enableOwnAccessibilityViaShizuku(): Boolean = permissionMutex.withLock {
        enableOwnAccessibilityInternal()
    }

    /** OEM/Android versions may reject the service details action; keep a public settings fallback. */
    private suspend fun openOwnAccessibilitySettings() =
        withContext(kotlinx.coroutines.Dispatchers.Main.immediate) {
            val details = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
                .putExtra(Intent.EXTRA_COMPONENT_NAME, accessibilityComponent)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try {
                context.startActivity(details)
            } catch (e: Exception) {
                if (e !is SecurityException && e !is android.content.ActivityNotFoundException) throw e
                Timber.i("Accessibility details unavailable; opening accessibility settings")
                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }

    private suspend fun enableOwnAccessibilityInternal(): Boolean {
        if (isOwnAccessibilityEnabled() && ForegroundAppAccessibilityService.isRunning.value) return true
        if (!ensureReadyForShell()) return false
        val component = accessibilityComponent
        val get = runPrivilegedShell("settings get secure enabled_accessibility_services") ?: return false
        if (get.exitCode != 0) return false
        val current = get.stdout.trim().takeUnless { it.isBlank() || it == "null" }.orEmpty()
        val services = current.split(':').filter { it.isNotBlank() }.toMutableSet()
        services += component
        val joined = services.joinToString(":")
        val result =
            runPrivilegedShell(
                "settings put secure enabled_accessibility_services ${shellQuote(joined)} && " +
                    "settings put secure accessibility_enabled 1"
            )
        refreshState("accessibility_grant")
        val connected = if (result?.exitCode == 0 && _state.value.accessibilityEnabled) {
            withTimeoutOrNull(3000) { ForegroundAppAccessibilityService.isRunning.filter { it }.first() } != null
        } else false
        val ok = connected
        _state.value =
            _state.value.copy(
                lastAction =
                    if (ok) "无障碍已通过内置系统特权服务开启"
                    else "自动开启无障碍失败，请在系统设置中确认",
            )
        return ok
    }

    suspend fun grantUsageAccessViaShizuku(): Boolean = permissionMutex.withLock {
        grantUsageAccessInternal()
    }

    private suspend fun grantUsageAccessInternal(): Boolean {
        if (!ensureReadyForShell()) return false
        val result = runPrivilegedShell("cmd appops set ${shellQuote(context.packageName)} GET_USAGE_STATS allow")
        refreshState("usage_access_grant")
        val ok = result?.exitCode == 0 && _state.value.usageAccessGranted
        _state.value =
            _state.value.copy(
                lastAction = if (ok) "应用使用情况/流量监控访问已授权" else "自动授权使用情况访问失败"
            )
        return ok
    }

    /**
     * Tests/activates same-boot offline recovery. Root does not need ADB persistence. In ADB mode
     * this uses the protocol-level `tcpip:<port>` service (the equivalent of `adb tcpip <port>`),
     * then reconnects to 127.0.0.1. No Wi-Fi is required after that connection is established.
     */
    suspend fun checkOfflineRecoveryCapability(): Boolean {
        if (_state.value.mode == Mode.ROOT) {
            _state.value = _state.value.copy(lastAction = "Root 模式无需 ADB TCP，离线可直接保持系统特权能力")
            return true
        }
        if (_state.value.mode == Mode.ADB_TCP && isAdbConnected()) {
            _state.value = _state.value.copy(lastAction = "内置 ADB TCP ${_state.value.tcpPort} 已连接，可在本次开机离开 Wi-Fi 后继续使用")
            return true
        }
        if (!_state.value.ready && !recoverConnection("offline_check", allowRootPrompt = false)) return false
        return enableOfflineTcpModeInternal()
    }

    fun openRecoveryNotificationNow() {
        applicationScope.launch(ioDispatcher) {
            notifyManualRecovery("请打开 Android 无线调试，然后返回 WG Tunnel 完成内置系统特权服务配对/恢复")
        }
    }

    private suspend fun recoverConnection(reason: String, allowRootPrompt: Boolean): Boolean {
        if (recovering) return _state.value.ready
        recovering = true
        try {
            refreshState("${reason}_precheck")
            if (_state.value.ready) {
                reconcileMonitor()
                return true
            }

            if (RootShell.hasRootPermission() || (allowRootPrompt && RootShell.requestRootPermission())) {
                activateRoot(reason)
                return true
            }

            // Same-boot offline mode is attempted before mDNS/Wi-Fi discovery.
            if (_state.value.offlinePersistenceEnabled && connectTcpAdb(reason)) {
                return true
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && connectWirelessAdb(reason)) {
                if (_state.value.offlinePersistenceEnabled) {
                    enableOfflineTcpModeInternal()
                }
                return true
            }

            _state.value =
                _state.value.copy(
                    binderAvailable = false,
                    permissionGranted = false,
                    serverUid = null,
                    mode = Mode.NONE,
                    activityWatcherGranted = false,
                    monitorRunning = false,
                    monitorVerified = false,
                    manualBootstrapRequired = true,
                    lastAction =
                        if (_state.value.pairedOnce) {
                            "未发现可用的系统 ADB。请确认无线调试已开启；无需重新安装其他应用。"
                        } else {
                            "首次使用需要完成 Android 无线调试配对"
                        },
                )
            stopMonitor("recovery_failed")
            return false
        } finally {
            recovering = false
        }
    }

    private fun activateRoot(reason: String) {
        stopMonitor("mode_switch_root")
        _state.value =
            _state.value.copy(
                binderAvailable = true,
                permissionGranted = true,
                serverUid = 0,
                mode = Mode.ROOT,
                activityWatcherGranted = true,
                monitorVerified = false,
                manualBootstrapRequired = false,
                lastAction = "内置系统特权服务已通过 Root 启动",
                lastError = null,
            )
        Timber.i("SystemPrivilege EMBEDDED_READY mode=ROOT reason=$reason")
        applicationScope.launch(ioDispatcher) { refreshState("root_ready"); finishPendingCompatibilitySetup() }
        reconcileMonitor()
        startSharedShizukuIfEnabled()
    }

    private suspend fun connectWirelessAdb(reason: String): Boolean {
        return try {
            val manager = getOrCreateAdbManager()
            if (!manager.isConnected) {
                manager.autoConnect(context, ADB_DISCOVERY_TIMEOUT_MS)
            }
            if (!manager.isConnected) return false
            activateAdb(Mode.ADB_WIRELESS, reason)
            true
        } catch (e: Exception) {
            Timber.i("SystemPrivilege ADB_WIRELESS_UNAVAILABLE reason=$reason error=${e.message}")
            false
        }
    }

    private suspend fun connectTcpAdb(reason: String): Boolean {
        return try {
            val manager = getOrCreateAdbManager(reset = true)
            runCatching { manager.connect("127.0.0.1", _state.value.tcpPort) }
            if (!manager.isConnected) return false
            activateAdb(Mode.ADB_TCP, reason)
            true
        } catch (e: Exception) {
            Timber.i("SystemPrivilege ADB_TCP_UNAVAILABLE port=${_state.value.tcpPort} reason=$reason error=${e.message}")
            false
        }
    }

    private fun activateAdb(mode: Mode, reason: String) {
        stopMonitor("mode_switch_adb")
        _state.value =
            _state.value.copy(
                binderAvailable = true,
                permissionGranted = true,
                serverUid = 2000,
                mode = mode,
                activityWatcherGranted = true,
                monitorVerified = false,
                manualBootstrapRequired = false,
                lastAction =
                    if (mode == Mode.ADB_TCP) {
                        "内置系统特权服务已连接 · ADB Shell · 离线 TCP ${_state.value.tcpPort}"
                    } else {
                        "内置系统特权服务已连接 · ADB Shell"
                    },
                lastError = null,
            )
        Timber.i("SystemPrivilege EMBEDDED_READY mode=$mode reason=$reason")
        applicationScope.launch(ioDispatcher) { refreshState("adb_ready"); finishPendingCompatibilitySetup() }
        reconcileMonitor()
        startSharedShizukuIfEnabled()
    }

    private suspend fun enableOfflineTcpModeInternal(): Boolean {
        if (_state.value.mode == Mode.ROOT) return true
        if (!isAdbConnected()) return false
        val port = _state.value.tcpPort
        return try {
            // `tcpip:<port>` intentionally restarts/reconfigures adbd and drops the current
            // wireless-debugging transport. Stop the long-lived activity monitor first so that
            // the expected disconnect is not misclassified as a real monitor/transport failure.
            stopMonitor("tcpip_switch")
            val manager = getOrCreateAdbManager()
            manager.openStream("tcpip:$port").use { stream ->
                // Consume the daemon response. The transport normally drops immediately afterwards.
                runCatching { stream.openInputStream().bufferedReader().readText() }
            }
            delay(700)
            repeat(3) { attempt ->
                if (connectTcpAdb("tcpip_reconnect_${attempt + 1}")) {
                    _state.value =
                        _state.value.copy(
                            lastAction = "离线持续运行已就绪：本次开机可通过 127.0.0.1:$port 自动恢复",
                            lastError = null,
                        )
                    Timber.i("SystemPrivilege OFFLINE_TCP_READY port=$port")
                    return true
                }
                delay(500L * (attempt + 1))
            }
            _state.value =
                _state.value.copy(
                    lastAction = "ADB TCP 切换后未能重新连接；无线调试连接仍可作为恢复方式",
                    lastError = "Unable to reconnect to adb tcpip $port",
                )
            false
        } catch (e: Exception) {
            Timber.w(e, "SystemPrivilege TCPIP_ENABLE_FAILED")
            _state.value = _state.value.copy(lastAction = "无法启用离线 ADB TCP：${e.message}", lastError = e.message)
            false
        }
    }

    private fun getOrCreateAdbManager(reset: Boolean = false): EmbeddedAdbConnectionManager {
        if (reset) {
            val old = adbManager
            adbManager = null
            // AbsAdbConnectionManager.close() also destroys the PrivateKey object. The embedded
            // pairing key is intentionally persistent, so reset only the transport socket here.
            runCatching { old?.disconnect() }
        }
        return adbManager ?: synchronized(this) {
            adbManager ?: EmbeddedAdbConnectionManager(context.applicationContext).also { adbManager = it }
        }
    }

    private fun isAdbConnected(): Boolean = runCatching { adbManager?.isConnected == true }.getOrDefault(false)

    private suspend fun refreshState(reason: String) {
        val current = _state.value
        val transportReady =
            when (current.mode) {
                Mode.ROOT -> RootShell.hasRootPermission()
                Mode.ADB_WIRELESS, Mode.ADB_TCP -> isAdbConnected()
                Mode.NONE -> false
            }
        val accessibility = isOwnAccessibilityEnabled()
        val usage = hasUsageAccess()
        val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val batteryIgnored = powerManager.isIgnoringBatteryOptimizations(context.packageName)

        _state.value =
            current.copy(
                binderAvailable = transportReady,
                permissionGranted = transportReady,
                serverUid = if (transportReady) current.serverUid else null,
                mode = if (transportReady) current.mode else Mode.NONE,
                activityWatcherGranted = transportReady && current.activityWatcherGranted,
                monitorRunning = if (transportReady) current.monitorRunning else false,
                monitorVerified = if (transportReady) current.monitorVerified else false,
                shizukuAuthorized = ShizukuCommandClient.authorized(),
                accessibilityEnabled = accessibility,
                usageAccessGranted = usage,
                batteryOptimizationIgnored = batteryIgnored,
                manualBootstrapRequired = !transportReady && current.manualBootstrapRequired,
                lastAction = if (reason == "manual_refresh") "状态已刷新" else current.lastAction,
            )
        if (!transportReady && current.mode != Mode.NONE) stopMonitor("transport_lost")
        Timber.i("SystemPrivilege REFRESH reason=$reason mode=${_state.value.mode} ready=${_state.value.ready} accessibility=$accessibility usage=$usage")
    }

    suspend fun startSharedShizuku(): String {
        val server = com.zaneschepke.wireguardautotunnel.core.shizukuserver.EmbeddedShizuku
        server.setEnabled(context, true)
        if (!_state.value.ready || _state.value.mode == Mode.NONE) {
            requestOneTapAuthorization()
            return context.getString(com.zaneschepke.wireguardautotunnel.R.string.embedded_prepare)
        }
        return server.start(context) { command -> runPrivilegedShell(command)?.exitCode == 0 }
    }

    private fun startSharedShizukuIfEnabled() {
        if (!com.zaneschepke.wireguardautotunnel.core.shizukuserver.EmbeddedShizuku.enabled(context)) return
        applicationScope.launch {
            runCatching { startSharedShizuku() }.onFailure { Timber.w(it, "Embedded Shizuku startup failed") }
        }
    }

    private fun ensureReadyForShell(): Boolean = _state.value.ready || ShizukuCommandClient.authorized()

    private suspend fun runPrivilegedShell(command: String): ShellResult? = withContext(ioDispatcher) {
        when (_state.value.mode) {
            Mode.ROOT -> runRootShell(command)
            Mode.ADB_WIRELESS, Mode.ADB_TCP -> runAdbShell(command)
            Mode.NONE -> {
                if (ShizukuCommandClient.authorized()) {
                    ShizukuCommandClient.execute(context, command)?.let { ShellResult(it.stdout, "", it.exitCode) }
                } else if (recoverConnection("shell_request", allowRootPrompt = false)) runPrivilegedShell(command)
                else null
            }
        }
    }

    private fun runRootShell(command: String): ShellResult? =
        try {
            val result = RootShell.run(command)
            ShellResult(
                stdout = result.stdout.joinToString("\n"),
                stderr = result.stderr.joinToString("\n"),
                exitCode = result.code,
            )
        } catch (e: Exception) {
            Timber.w(e, "SystemPrivilege ROOT_SHELL_FAILED")
            null
        }

    private suspend fun runAdbShell(command: String): ShellResult? =
        adbCommandMutex.withLock {
            val manager = adbManager ?: return@withLock null
            if (!manager.isConnected) return@withLock null
            try {
                // libadb-android 3.1.1 has two behaviors that make finite `shell:<command>`
                // unsuitable here:
                // 1) long A_OPEN destination strings can overflow its protocol buffer;
                // 2) AdbStream.read() may throw "Stream closed" when the remote command exits
                //    normally instead of returning EOF.
                //
                // Keep the ADB destination permanently tiny (`shell:`), write the command through
                // stdin, and stop reading as soon as our explicit exit marker is observed. This
                // also lets UTF-8 commands stay out of the A_OPEN destination payload.
                val marker = "__WGT_EXIT_${System.nanoTime()}__"
                val readyMarker = "__WGT_SHELL_READY_${System.nanoTime()}__"
                manager.openStream("shell:").use { stream ->
                    val input = stream.openInputStream().bufferedReader()
                    val output = stream.openOutputStream()

                    // Disable PTY echo and the prompt in a separate round-trip. Otherwise the
                    // command itself can be echoed and confused with real command output.
                    output.write(
                        "stty -echo 2>/dev/null; PS1=''; printf '\\n$readyMarker\\n'\n"
                            .toByteArray(Charsets.UTF_8)
                    )
                    output.flush()
                    if (!readUntilExactMarker(input, readyMarker)) {
                        throw IOException("ADB interactive shell did not become ready")
                    }

                    val wrapped =
                        "$command; __wgt_ec=\$?; printf '\\n$marker%s\\n' \"\$__wgt_ec\"; exit"
                    output.write((wrapped + "\n").toByteArray(Charsets.UTF_8))
                    output.flush()

                    val lines = mutableListOf<String>()
                    var exitCode: Int? = null
                    try {
                        while (true) {
                            val line = input.readLine() ?: break
                            val normalized = line.trimEnd('\r')
                            if (normalized.startsWith(marker)) {
                                exitCode = normalized.removePrefix(marker).trim().toIntOrNull() ?: 0
                                break
                            }
                            lines += normalized
                        }
                    } catch (e: IOException) {
                        // libadb 3.1.1 can surface a normal remote CLSE as IOException. It is only
                        // harmless when our explicit completion marker has already been received.
                        if (exitCode == null) throw e
                    }

                    if (exitCode == null) {
                        throw IOException("ADB shell closed before command completion marker")
                    }
                    ShellResult(lines.joinToString("\n").trimEnd(), "", exitCode)
                }
            } catch (e: Exception) {
                Timber.w(e, "SystemPrivilege ADB_SHELL_FAILED command=$command")
                applicationScope.launch(ioDispatcher) { handleTransportLost("adb_shell_failed") }
                null
            }
        }

    private fun readUntilExactMarker(reader: BufferedReader, marker: String): Boolean {
        return try {
            while (true) {
                val line = reader.readLine() ?: return false
                if (line.trimEnd('\r') == marker) return true
            }
            @Suppress("UNREACHABLE_CODE")
            false
        } catch (_: IOException) {
            false
        }
    }

    private fun reconcileMonitor() {
        val shouldRun = monitorConfig.shouldRun && _state.value.ready && !externalFastMonitorActive
        if (shouldRun) startMonitorIfNeeded() else stopMonitor("not_required")
    }

    private fun startMonitorIfNeeded() {
        synchronized(monitorLock) {
            if (monitorJob?.isActive == true) return
            stoppingMonitor = false
            val generation = ++monitorGeneration
            monitorJob = applicationScope.launch(ioDispatcher) { runActivityMonitor(generation) }
        }
    }

    private suspend fun runActivityMonitor(generation: Long) {
        try {
            when (_state.value.mode) {
                Mode.ROOT -> runRootActivityMonitor(generation)
                Mode.ADB_WIRELESS, Mode.ADB_TCP -> runAdbActivityMonitor(generation)
                Mode.NONE -> return
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (isCurrentMonitor(generation) && !stoppingMonitor) {
                Timber.w(e, "SystemPrivilege MONITOR_FAILED")
                _state.value =
                    _state.value.copy(
                        monitorRunning = false,
                        monitorVerified = false,
                        activityWatcherGranted = false,
                        lastError = e.message ?: "Activity monitor failed",
                    )
            }
        } finally {
            val current =
                synchronized(monitorLock) {
                    val isCurrent = generation == monitorGeneration
                    if (isCurrent) monitorJob = null
                    isCurrent
                }
            if (current) {
                CompatibilityModeManager.onPrivilegedMonitorStateChanged(
                    PRIVILEGED_MONITOR_SOURCE,
                    false,
                )
                rootMonitorProcess = null
                adbMonitorStream = null
                activityEventLogParser.clear()
                _state.value = _state.value.copy(monitorRunning = false, monitorVerified = false)
                if (!stoppingMonitor && monitorConfig.shouldRun && !externalFastMonitorActive) {
                    applicationScope.launch(ioDispatcher) {
                        delay(500)
                        handleTransportLost("monitor_exit")
                    }
                }
            }
        }
    }

    private fun runRootActivityMonitor(generation: Long) {
        activityEventLogParser.clear()
        val command = "exec ${ActivityEventLogParser.logcatShellCommandSince()}"
        val process = ProcessBuilder("su", "-c", command).redirectErrorStream(true).start()
        synchronized(monitorLock) {
            if (!isCurrentMonitor(generation)) {
                process.destroy()
                return
            }
            rootMonitorProcess = process
        }
        _state.value =
            _state.value.copy(
                monitorRunning = true,
                monitorVerified = false,
                activityWatcherGranted = true,
                lastError = null,
            )
        // The process is a passive filtered events buffer reader, not IActivityController. Mark the
        // source active immediately so UsageStats polling can sleep while we await the first event.
        CompatibilityModeManager.onPrivilegedMonitorStateChanged(
            PRIVILEGED_MONITOR_SOURCE,
            true,
        )
        Timber.i(
            "SystemPrivilege MONITOR_STARTED mode=ROOT source=wm_eventlog " +
                "targets=${monitorConfig.packages}"
        )
        process.inputStream.bufferedReader().use { reader ->
            while (true) {
                val line = reader.readLine() ?: break
                handleMonitorLine(line)
            }
        }
        process.waitFor()
    }

    private fun runAdbActivityMonitor(generation: Long) {
        val manager = adbManager ?: error("ADB manager unavailable")
        activityEventLogParser.clear()

        // Keep one long-lived interactive ADB shell and exec a *filtered* events-buffer logcat.
        // This is passive: it does not install IActivityController, does not poll dumpsys, and emits
        // data only when WindowManager writes one of the selected wm_* activity tags. Retaining the
        // writable side avoids transport-specific premature EOF in long-lived libadb shell streams.
        val stream = manager.openStream("shell:")
        val shellStdin = stream.openOutputStream()
        synchronized(monitorLock) {
            if (!isCurrentMonitor(generation)) {
                runCatching { shellStdin.close() }
                stream.close()
                return
            }
            adbMonitorStream = stream
        }

        val startedAt = SystemClock.elapsedRealtime()
        try {
            shellStdin.write(
                "exec ${ActivityEventLogParser.logcatShellCommandSince()}\n".toByteArray(Charsets.UTF_8)
            )
            shellStdin.flush()
            Timber.i(
                "SystemPrivilege MONITOR_COMMAND_SENT mode=${_state.value.mode} " +
                    "source=wm_eventlog generation=$generation"
            )

            _state.value =
                _state.value.copy(
                    monitorRunning = true,
                    monitorVerified = false,
                    activityWatcherGranted = true,
                    lastError = null,
                )
            CompatibilityModeManager.onPrivilegedMonitorStateChanged(
                PRIVILEGED_MONITOR_SOURCE,
                true,
            )
            Timber.i(
                "SystemPrivilege MONITOR_STARTED mode=${_state.value.mode} source=wm_eventlog " +
                    "targets=${monitorConfig.packages}"
            )
            stream.openInputStream().bufferedReader().use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    handleMonitorLine(line)
                }
            }
            Timber.w(
                "SystemPrivilege MONITOR_STREAM_EOF mode=${_state.value.mode} " +
                    "lifetimeMs=${SystemClock.elapsedRealtime() - startedAt}"
            )
        } finally {
            runCatching { shellStdin.close() }
            runCatching { stream.close() }
        }
    }

    private fun handleMonitorLine(rawLine: String) {
        val signal = activityEventLogParser.parse(rawLine) ?: return
        val event = signal.event.name
        val packageName = signal.packageName

        markMonitorVerified(event, packageName)

        val config = monitorConfig
        if (!config.shouldRun) return
        val target = packageName in config.packages

        when (signal.event) {
            ActivityEventLogParser.Event.STARTING -> {
                if (!target) return
                Timber.i(
                    "CompatEmbedded ACTIVITY_STARTING pkg=$packageName target=true " +
                        "source=wm_eventlog uptime=${SystemClock.elapsedRealtime()}"
                )
                CompatibilityModeManager.onPreemptiveEnter(packageName)
            }

            ActivityEventLogParser.Event.RESUMING -> {
                // Every RESUMING package matters for foreground-only LEAVE/restore. Non-target
                // packages are intentionally not info-logged to keep disk/log I/O low.
                if (target) {
                    Timber.i(
                        "CompatEmbedded ACTIVITY_RESUMING pkg=$packageName target=true " +
                            "source=wm_eventlog uptime=${SystemClock.elapsedRealtime()}"
                    )
                    CompatibilityModeManager.onPreemptiveEnter(packageName)
                }
                CompatibilityModeManager.onPrivilegedForegroundAppDetected(packageName)
            }
        }
    }

    private fun markMonitorVerified(event: String, packageName: String) {
        val current = _state.value
        if (current.monitorVerified) return
        _state.value = current.copy(monitorVerified = true)
        CompatibilityModeManager.onPrivilegedMonitorStateChanged(
            PRIVILEGED_MONITOR_SOURCE,
            true,
        )
        Timber.i(
            "SystemPrivilege MONITOR_FIRST_ACTIVITY_EVENT type=$event pkg=$packageName " +
                "mode=${current.mode}"
        )
        Timber.i("SystemPrivilege MONITOR_EVENT_STREAM_VERIFIED proof=activity_event")
    }

    private fun stopMonitor(reason: String) {
        CompatibilityModeManager.onPrivilegedMonitorStateChanged(
            PRIVILEGED_MONITOR_SOURCE,
            false,
        )
        val job: Job?
        val process: Process?
        val stream: AdbStream?
        synchronized(monitorLock) {
            stoppingMonitor = true
            monitorGeneration++
            job = monitorJob
            process = rootMonitorProcess
            stream = adbMonitorStream
            monitorJob = null
            rootMonitorProcess = null
            adbMonitorStream = null
        }
        if (job == null && process == null && stream == null) {
            _state.value = _state.value.copy(monitorRunning = false, monitorVerified = false)
            return
        }
        Timber.i("SystemPrivilege MONITOR_STOP reason=$reason")
        activityEventLogParser.clear()
        runCatching { stream?.close() }
        runCatching { process?.destroy() }
        job?.cancel()
        _state.value = _state.value.copy(monitorRunning = false, monitorVerified = false)
    }

    private fun isCurrentMonitor(generation: Long): Boolean =
        synchronized(monitorLock) { generation == monitorGeneration }

    private suspend fun handleTransportLost(reason: String) {
        if (stoppingMonitor) return
        stopMonitor(reason)
        val previous = _state.value
        _state.value =
            previous.copy(
                binderAvailable = false,
                permissionGranted = false,
                serverUid = null,
                mode = Mode.NONE,
                activityWatcherGranted = false,
                monitorRunning = false,
                monitorVerified = false,
                manualBootstrapRequired = true,
                lastAction = "内置系统特权连接已断开，正在自动恢复…",
            )
        if (previous.watchdogEnabled || previous.bootRecoveryEnabled) {
            if (!recoverConnection("transport_lost", allowRootPrompt = false)) {
                notifyManualRecovery("内置系统特权服务连接已断开，自动恢复失败；请打开无线调试后重试")
            }
        }
    }

    private fun updatePreference(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
        _state.value =
            when (key) {
                KEY_BOOT -> _state.value.copy(bootRecoveryEnabled = value)
                KEY_WATCHDOG -> _state.value.copy(watchdogEnabled = value)
                KEY_OFFLINE -> _state.value.copy(offlinePersistenceEnabled = value)
                else -> _state.value
            }
    }

    private fun loadState(): State =
        State(
            bootRecoveryEnabled = prefs.getBoolean(KEY_BOOT, true),
            watchdogEnabled = prefs.getBoolean(KEY_WATCHDOG, true),
            offlinePersistenceEnabled = prefs.getBoolean(KEY_OFFLINE, false),
            tcpPort = prefs.getInt(KEY_TCP_PORT, DEFAULT_TCP_PORT),
            pairedOnce = prefs.getBoolean(KEY_PAIRED_ONCE, false),
            savedPairingPort =
                prefs.getInt(KEY_LAST_PAIRING_PORT, 0).takeIf { it in 1..65535 },
            pairingPort =
                prefs.getInt(KEY_LAST_PAIRING_PORT, 0).takeIf { it in 1..65535 },
        )

    private fun isOwnAccessibilityEnabled(): Boolean {
        val enabled =
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
        return enabled.split(':').any { it.equals(accessibilityComponent, ignoreCase = true) }
    }

    private fun hasUsageAccess(): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName)
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), context.packageName)
            }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun startWatchdogService() {
        if (!_state.value.watchdogEnabled) return
        val intent = Intent(context, SystemPrivilegeWatchdogService::class.java)
        runCatching { ContextCompat.startForegroundService(context, intent) }
            .onFailure { Timber.w(it, "SystemPrivilege WATCHDOG_START_FAILED") }
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(CHANNEL_ID, "内置系统特权服务", NotificationManager.IMPORTANCE_DEFAULT)
        channel.description = "WG Tunnel 内置 ADB/Root 特权服务的开机恢复、断开恢复和首次配对提醒"
        nm.createNotificationChannel(channel)
    }

    private fun openWirelessDebuggingSettings() {
        val candidates =
            listOf(
                Intent(ACTION_WIRELESS_DEBUGGING_SETTINGS),
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
            )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val canHandle =
                runCatching { intent.resolveActivity(context.packageManager) != null }.getOrDefault(false)
            if (!canHandle) continue
            if (runCatching { context.startActivity(intent) }.isSuccess) return
        }
        _state.value =
            _state.value.copy(
                lastAction = "无法自动打开无线调试，请手动进入开发者选项 → 无线调试",
                lastError = "Unable to open Wireless debugging settings",
            )
    }

    private fun notifyPairingProgress(message: String) {
        ensureNotificationChannel()
        val notification =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("WG Tunnel 正在无线调试配对")
                .setContentText(message)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .build()
        context.getSystemService(NotificationManager::class.java)
            .notify(PAIRING_NOTIFICATION_ID, notification)
    }

    private fun notifyPairingResult(success: Boolean, message: String) {
        ensureNotificationChannel()
        val intent =
            Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_APPLICATION_PREFERENCES
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        val pending =
            PendingIntent.getActivity(
                context,
                0x5351,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val notification =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(
                    if (success) "WG Tunnel 配对完成" else "WG Tunnel 配对失败"
                )
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setContentIntent(pending)
                .setOngoing(false)
                .setAutoCancel(true)
                .build()
        context.getSystemService(NotificationManager::class.java)
            .notify(PAIRING_NOTIFICATION_ID, notification)
    }

    private fun notifyPairingCodeRequired(port: Int) {
        ensureNotificationChannel()
        val intent =
            Intent(context, MainActivity::class.java).apply {
                action = Intent.ACTION_APPLICATION_PREFERENCES
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
        val pending =
            PendingIntent.getActivity(
                context,
                0x5351,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val message = "已自动发现配对端口 $port。点此输入系统显示的 6 位配对码。"
        val notification =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("WG Tunnel 等待无线调试配对码")
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
        context.getSystemService(NotificationManager::class.java)
            .notify(PAIRING_NOTIFICATION_ID, notification)
    }

    private fun notifyManualRecovery(message: String) {
        ensureNotificationChannel()
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending =
            PendingIntent.getActivity(
                context,
                0x5350,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        val notification =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("WG Tunnel 需要恢复系统特权服务")
                .setContentText(message)
                .setStyle(NotificationCompat.BigTextStyle().bigText(message))
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
        context.getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification)
    }

    private fun hasLivePrivilegedCompatibilityMonitor(): Boolean {
        val snapshot = _state.value
        return snapshot.ready && snapshot.monitorRunning && snapshot.monitorVerified && snapshot.activityWatcherGranted
    }

    companion object {
        const val PRIVILEGED_MONITOR_SOURCE = "embedded"
        @Volatile private var activeInstance: SystemPrivilegeServiceManager? = null

        /**
         * True only after the current embedded root/ADB event stream has delivered at least one real
         * WindowManager STARTING/RESUMING event. A live shell alone is not considered enough for the
         * diagnostic verified bit. Accessibility remains a safe foreground fallback.
         */
        fun isPrivilegedCompatibilityMonitorActive(): Boolean =
            activeInstance?.hasLivePrivilegedCompatibilityMonitor() == true

        private const val PREFS = "system_privilege_service"
        private const val KEY_BOOT = "boot_recovery"
        private const val KEY_WATCHDOG = "watchdog"
        private const val KEY_OFFLINE = "offline_persistence"
        private const val KEY_TCP_PORT = "tcp_port"
        private const val KEY_PAIRED_ONCE = "paired_once"
        private const val KEY_LAST_PAIRING_PORT = "last_pairing_port"
        private const val DEFAULT_TCP_PORT = 5555
        private const val ADB_DISCOVERY_TIMEOUT_MS = 4_000L
        private const val PAIRING_OVERLAY_FALLBACK_DELAY_MS = 1_200L
        private const val PAIR_OPERATION_TIMEOUT_MS = 10_000L
        const val CHANNEL_ID = "system_privilege_service"
        const val NOTIFICATION_ID = 0x5350
        private const val PAIRING_NOTIFICATION_ID = 0x5351
        private const val ACTION_WIRELESS_DEBUGGING_SETTINGS = "android.settings.WIRELESS_DEBUGGING_SETTINGS"

        private fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
    }
}
