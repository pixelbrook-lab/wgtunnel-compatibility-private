package com.zaneschepke.wireguardautotunnel.core.compat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import androidx.core.content.ContextCompat
import com.wgtunnel.backend.Tunnel
import com.wgtunnel.backend.model.BackendMode
import com.wgtunnel.backend.model.dns.TunnelDnsConfig
import com.wgtunnel.backend.state.ActiveTunnel
import com.wgtunnel.backend.state.BootstrapState
import com.wgtunnel.parser.ActiveConfig
import com.wgtunnel.parser.ActivePeer
import com.wgtunnel.parser.Config
import com.zaneschepke.networkmonitor.NetworkMonitor
import com.zaneschepke.wireguardautotunnel.domain.repository.GeneralSettingRepository
import com.zaneschepke.wireguardautotunnel.domain.repository.MonitoringSettingsRepository
import com.zaneschepke.wireguardautotunnel.lifecyle.AppVisibilityObserver
import com.zaneschepke.wireguardautotunnel.service.ServiceManager
import com.zaneschepke.wireguardautotunnel.service.tile.TunnelTileRefresher
import java.io.File
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

class KernelTunnelManager(
    private val context: Context,
    private val applicationScope: CoroutineScope,
    private val networkMonitor: NetworkMonitor,
    private val serviceManager: ServiceManager,
    private val compatRepository: CompatModeRepository,
    private val appVisibilityObserver: AppVisibilityObserver,
    private val monitoringSettingsRepository: MonitoringSettingsRepository,
    private val generalSettingRepository: GeneralSettingRepository,
) {
    private data class RunningSession(
        val tunnel: Tunnel,
        val config: Config,
        val mode: BackendMode.Vpn,
        val interfaceName: String,
        val startedAtMs: Long,
        val tunnelDnsConfig: TunnelDnsConfig?,
        val statsJob: Job,
        val networkJob: Job,
    )

    private data class PollPolicy(
        val screenOn: Boolean,
        val appForeground: Boolean,
        val statsEnabled: Boolean,
        val statsIntervalSec: Int,
        val showNotificationTransfer: Boolean,
    )

    private val mutex = Mutex()
    private val _activeTunnels = MutableStateFlow<Map<Int, ActiveTunnel>>(emptyMap())
    val activeTunnels: StateFlow<Map<Int, ActiveTunnel>> = _activeTunnels.asStateFlow()

    private val screenOn =
        MutableStateFlow(
            context.getSystemService(PowerManager::class.java)?.isInteractive != false,
        )

    @Volatile private var screenReceiverRegistered = false
    @Volatile private var currentSession: RunningSession? = null

    private fun ensureScreenReceiverRegistered() {
        if (screenReceiverRegistered) return
        synchronized(this) {
            if (screenReceiverRegistered) return
            val receiver =
                object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context, intent: Intent) {
                        val interactive =
                            when (intent.action) {
                                Intent.ACTION_SCREEN_OFF -> false
                                Intent.ACTION_SCREEN_ON -> true
                                else ->
                                    ctx.getSystemService(PowerManager::class.java)?.isInteractive !=
                                        false
                            }
                        screenOn.value = interactive
                    }
                }
            val filter =
                IntentFilter().apply {
                    addAction(Intent.ACTION_SCREEN_ON)
                    addAction(Intent.ACTION_SCREEN_OFF)
                }
            runCatching {
                ContextCompat.registerReceiver(
                    context,
                    receiver,
                    filter,
                    ContextCompat.RECEIVER_EXPORTED,
                )
                screenReceiverRegistered = true
            }
                .onFailure { Timber.w(it, "Could not register kernel tunnel screen receiver") }
        }
    }

    fun wgBinaryPath(): String? {
        val candidate = File(context.applicationInfo.nativeLibraryDir, "libwg.so")
        return candidate.takeIf { it.isFile && it.canExecute() }?.absolutePath
    }

    suspend fun probeKernelSupport(): Boolean =
        withContext(Dispatchers.IO) {
            if (wgBinaryPath() == null) return@withContext false
            runCatching {
                    val res = runRootCommand("test -d /sys/module/wireguard && echo OK")
                    res.success && res.stdout.trim() == "OK"
                }
                .getOrDefault(false)
        }

    fun isActive(tunnelId: Int): Boolean = _activeTunnels.value.containsKey(tunnelId)

    fun hasActiveTunnel(): Boolean = _activeTunnels.value.isNotEmpty()

    fun checkEligibility(config: Config, outerConfig: Config?): KernelEligibility =
        KernelTunnelPlanBuilder.checkEligibility(config, outerConfig)

    suspend fun start(
        tunnel: Tunnel,
        mode: BackendMode.Vpn,
        tunnelDnsConfig: TunnelDnsConfig?,
        outerConfig: Config?,
    ): Result<Unit> = mutex.withLock {
        runCatching {
            when (val eligibility = checkEligibility(mode.config, outerConfig)) {
                is KernelEligibility.Ineligible -> error(eligibility.reason)
                KernelEligibility.Eligible -> Unit
            }
            val wgBin =
                wgBinaryPath()
                    ?: error(
                        "Bundled libwg.so not found in ${context.applicationInfo.nativeLibraryDir}",
                    )
            val compatSettings = compatRepository.current()
            withContext(Dispatchers.IO) {
                val verify = runRootCommand("id -u && test -d /sys/module/wireguard")
                if (!verify.success || verify.stdout.trim() != "0") {
                    error(
                        "Root access or kernel WireGuard module (/sys/module/wireguard) is unavailable",
                    )
                }
            }

            ensureScreenReceiverRegistered()
            screenOn.value =
                context.getSystemService(PowerManager::class.java)?.isInteractive != false

            // 清理旧会话或残留规则
            stopInternal()

            val config = mode.config
            val resolvedEndpoints = resolvePeerEndpoints(config)
            val wgConf = KernelTunnelPlanBuilder.buildWgSetConf(config, resolvedEndpoints)
            val ifaceName = allocateWireGuardInterface(compatSettings.kernelInterfaceName)

            try {
                val applyConf =
                    withContext(Dispatchers.IO) {
                        runRootCommand(
                            command = "'$wgBin' setconf '$ifaceName' /dev/stdin",
                            stdin = wgConf,
                        )
                    }
                if (!applyConf.success) {
                    error(
                        "Failed to apply WireGuard config via libwg.so: ${applyConf.stderr.ifBlank { applyConf.stdout }}",
                    )
                }

                val (includedUids, excludedUids) = resolveSplitUids(config)
                val fallbackDns =
                    tunnelDnsConfig?.upstream?.firstNotNullOfOrNull { entry ->
                        KernelTunnelPlanBuilder.firstIpv4Dns(entry.substringBefore(':'))
                    }
                val routePlan =
                    KernelTunnelPlanBuilder.buildRoutePlan(
                        interfaceName = ifaceName,
                        config = config,
                        includedUids = includedUids,
                        excludedUids = excludedUids,
                        fallbackDnsIpv4 = fallbackDns,
                    )
                val setupScript = KernelTunnelPlanBuilder.buildSetupScript(routePlan)
                val setupResult = withContext(Dispatchers.IO) { runRootCommand(setupScript) }
                if (!setupResult.success) {
                    error(
                        "Failed to configure kernel tunnel routes: ${setupResult.stderr.ifBlank { setupResult.stdout }}",
                    )
                }
            } catch (failure: Throwable) {
                runCatching {
                    withContext(Dispatchers.IO) {
                        runRootCommand(KernelTunnelPlanBuilder.buildTeardownScript(ifaceName))
                    }
                }
                throw failure
            }

            val now = System.currentTimeMillis()
            val initialPeers =
                config.peers.mapIndexed { idx, peer ->
                    ActivePeer(
                        publicKey = peer.publicKey,
                        allowedIPs = peer.allowedIPs,
                        endpoint = resolvedEndpoints[idx] ?: peer.endpoint,
                        presharedKey = peer.presharedKey,
                        persistentKeepalive = peer.persistentKeepalive,
                    )
                }
            val initialActive =
                ActiveTunnel(
                    tunnel = tunnel,
                    mode = mode,
                    transportState = Tunnel.State.Starting,
                    bootstrapState = BootstrapState.Complete,
                    lastHealthChangeMs = now,
                    interfaceName = ifaceName,
                    activeConfig = ActiveConfig(config.`interface`, initialPeers),
                    uptime = now,
                    lastStatsAtMs = now,
                    tunnelDnsConfig = tunnelDnsConfig,
                )
            tunnel.updateState(Tunnel.State.Starting)
            _activeTunnels.value = mapOf(tunnel.id to initialActive)
            TunnelTileRefresher.refresh(context)
            runCatching { serviceManager.startKernelTunnelForegroundService() }
                .onFailure { Timber.w(it, "Could not start kernel tunnel foreground service") }

            val statsJob = startStatsLoop(tunnel, wgBin, ifaceName, config, now)
            val networkJob = startNetworkWatcher(wgBin, ifaceName, config)
            currentSession =
                RunningSession(
                    tunnel = tunnel,
                    config = config,
                    mode = mode,
                    interfaceName = ifaceName,
                    startedAtMs = now,
                    tunnelDnsConfig = tunnelDnsConfig,
                    statsJob = statsJob,
                    networkJob = networkJob,
                )
            Timber.i(
                "Kernel stealth WireGuard started: tunnelId=%d iface=%s allowlist=%s",
                tunnel.id,
                ifaceName,
                config.`interface`.allIncludedApps.isNotEmpty(),
            )
        }
    }

    suspend fun stop(tunnelId: Int): Result<Unit> = mutex.withLock {
        runCatching {
            if (
                currentSession?.tunnel?.id == tunnelId || _activeTunnels.value.containsKey(tunnelId)
            ) {
                stopInternal()
            }
        }
    }

    suspend fun stopAll(): Result<Unit> = mutex.withLock { runCatching { stopInternal() } }

    suspend fun updateTunnel(tunnel: Tunnel): Result<Unit> = mutex.withLock {
        runCatching {
            val existing = currentSession ?: return@runCatching
            if (existing.tunnel.id != tunnel.id) return@runCatching
            currentSession = existing.copy(tunnel = tunnel)
            _activeTunnels.value[tunnel.id]?.let { active ->
                _activeTunnels.value = mapOf(tunnel.id to active.copy(tunnel = tunnel))
            }
            Unit
        }
    }

    private suspend fun stopInternal() {
        val session = currentSession
        currentSession = null
        session?.statsJob?.cancel()
        session?.networkJob?.cancel()
        val ifaceName = session?.interfaceName
        if (ifaceName != null || _activeTunnels.value.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                runRootCommand(KernelTunnelPlanBuilder.buildTeardownScript(ifaceName))
            }
        }
        session?.tunnel?.updateState(Tunnel.State.Down)
        _activeTunnels.value = emptyMap()
        runCatching { serviceManager.stopKernelTunnelForegroundService() }
            .onFailure { Timber.w(it, "Could not stop kernel tunnel foreground service") }
        TunnelTileRefresher.refresh(context)
    }

    private suspend fun allocateWireGuardInterface(preferred: String): String =
        withContext(Dispatchers.IO) {
            val candidates = KernelTunnelPlanBuilder.candidateInterfaceNames(preferred)
            for (name in candidates) {
                val script =
                    """
                    if ip link show dev $name >/dev/null 2>&1; then
                      if ip -d link show dev $name 2>/dev/null | grep -q 'wireguard'; then
                        ip link del dev $name 2>/dev/null || true
                      else
                        exit 10
                      fi
                    fi
                    ip link add dev $name type wireguard
                    """
                        .trimIndent()
                val res = runRootCommand(script)
                if (res.success) return@withContext name
                if (res.exitCode != 10) {
                    Timber.w("Failed creating kernel wg interface %s: %s", name, res.stderr)
                }
            }
            error("Unable to allocate a free kernel WireGuard interface from $candidates")
        }

    private suspend fun resolvePeerEndpoints(config: Config): Map<Int, String> =
        withContext(Dispatchers.IO) {
            val result = mutableMapOf<Int, String>()
            config.peers.forEachIndexed { index, peer ->
                val host = peer.host?.trim()
                val port = peer.port
                if (!host.isNullOrBlank() && port != null && port in 1..65535) {
                    val resolvedHost = resolveHostAddress(host)
                    result[index] = KernelTunnelPlanBuilder.formatEndpoint(resolvedHost, port)
                }
            }
            result
        }

    private fun resolveHostAddress(host: String): String {
        val stripped = host.removePrefix("[").removeSuffix("]")
        if (stripped.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) || ':' in stripped) {
            return stripped
        }
        val addresses = InetAddress.getAllByName(stripped)
        val preferred =
            addresses.firstOrNull { it is Inet4Address }
                ?: addresses.firstOrNull { it is Inet6Address }
                ?: addresses.firstOrNull()
        return preferred?.hostAddress ?: stripped
    }

    private suspend fun resolveSplitUids(config: Config): Pair<Set<Int>, Set<Int>> =
        withContext(Dispatchers.IO) {
            val iface = config.`interface`
            val userIds = detectUserIds()
            val includedPkgs = iface.allIncludedApps.toSet()
            val excludedPkgs = iface.allExcludedApps.toSet()
            if (includedPkgs.isNotEmpty()) {
                val uids = resolvePackagesToUids(includedPkgs, userIds)
                uids to emptySet()
            } else {
                val uids = resolvePackagesToUids(excludedPkgs, userIds).toMutableSet()
                uids += Process.myUid()
                emptySet<Int>() to uids
            }
        }

    private fun detectUserIds(): List<Int> {
        val out = runCatching { runRootCommand("ls -1 /data/user 2>/dev/null") }.getOrNull()
        val parsed =
            out?.stdout
                ?.lineSequence()
                ?.mapNotNull { it.trim().toIntOrNull() }
                ?.distinct()
                ?.toList()
                .orEmpty()
        return if (parsed.isNotEmpty()) parsed else listOf(0)
    }

    private fun resolvePackagesToUids(packages: Set<String>, userIds: List<Int>): Set<Int> {
        val pm = context.packageManager
        val result = linkedSetOf<Int>()
        packages.forEach { pkg ->
            val appInfo =
                runCatching {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        pm.getApplicationInfo(pkg, PackageManager.ApplicationInfoFlags.of(0))
                    } else {
                        @Suppress("DEPRECATION") pm.getApplicationInfo(pkg, 0)
                    }
                }
                    .getOrNull() ?: return@forEach
            val appId = appInfo.uid % PER_USER_RANGE
            userIds.forEach { userId ->
                val fullUid = userId * PER_USER_RANGE + appId
                result += fullUid
                if (
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
                        appId in 10000..19999
                ) {
                    result += userId * PER_USER_RANGE + (appId + SDK_SANDBOX_UID_OFFSET)
                }
            }
        }
        return result
    }

    /**
     * 省电自适应状态采样循环：
     * 1. 启动首次握手期内快速采样，并在握手后自动归零未配置 Keepalive 的临时保活，避免息屏唤醒 5G 基带；
     * 2. 息屏状态（!screenOn）完全挂起，零 su 调用、零 CPU 唤醒，内核态隧道原生零拷贝维持转发；
     * 3. 亮屏且 WG 在前台时遵循用户配置的统计刷新频率；
     * 4. 亮屏且 WG 在后台时，仅当开启通知栏流量显示才放宽至 15 秒采样，否则单次刷新后静默零轮询。
     */
    private fun startStatsLoop(
        tunnel: Tunnel,
        wgBin: String,
        ifaceName: String,
        config: Config,
        startedAtMs: Long,
    ): Job =
        applicationScope.launch(Dispatchers.IO) {
            val pendingKeepaliveReset =
                KernelTunnelPlanBuilder.peersWithoutConfiguredKeepalive(config).toMutableSet()
            var hasInitialHandshake = false

            // 启动阶段先探测首次握手（最多 8 次，每次间隔 1.5s），拿到握手即刻切绿并归零临时保活
            for (attempt in 0 until 8) {
                if (!isActive) return@launch
                if (
                    sampleOnce(tunnel, wgBin, ifaceName, config, startedAtMs, pendingKeepaliveReset)
                ) {
                    hasInitialHandshake = true
                    break
                }
                delay(1_500L)
            }
            if (!hasInitialHandshake && isActive) {
                sampleOnce(tunnel, wgBin, ifaceName, config, startedAtMs, pendingKeepaliveReset)
            }

            combine(
                    screenOn,
                    appVisibilityObserver.isForeground,
                    monitoringSettingsRepository.flow,
                    generalSettingRepository.flow,
                ) { interactive, foreground, monitoring, general ->
                    PollPolicy(
                        screenOn = interactive,
                        appForeground = foreground,
                        statsEnabled = monitoring.tunnelStatisticsEnabled,
                        statsIntervalSec = monitoring.tunnelStatisticsPollInterval.coerceIn(1, 60),
                        showNotificationTransfer = general.isNotificationTransferEnabled,
                    )
                }
                .distinctUntilChanged()
                .collectLatest { policy ->
                    // 息屏后完全停止用户态轮询，零唤醒省电
                    if (!policy.screenOn) return@collectLatest

                    // 亮屏或切回前台先即时刷新一次最新状态
                    sampleOnce(tunnel, wgBin, ifaceName, config, startedAtMs, pendingKeepaliveReset)

                    val intervalMs =
                        when {
                            policy.appForeground && policy.statsEnabled ->
                                policy.statsIntervalSec * 1_000L
                            !policy.appForeground && policy.showNotificationTransfer ->
                                BACKGROUND_NOTIFICATION_POLL_MS
                            else -> return@collectLatest
                        }

                    while (isActive) {
                        delay(intervalMs)
                        sampleOnce(
                            tunnel,
                            wgBin,
                            ifaceName,
                            config,
                            startedAtMs,
                            pendingKeepaliveReset,
                        )
                    }
                }
        }

    private fun sampleOnce(
        tunnel: Tunnel,
        wgBin: String,
        ifaceName: String,
        config: Config,
        startedAtMs: Long,
        pendingKeepaliveReset: MutableSet<String>,
    ): Boolean {
        return try {
            val dump = runRootCommand("'$wgBin' show '$ifaceName' dump")
            if (!dump.success) {
                Timber.w("Kernel wg dump failed for %s: %s", ifaceName, dump.stderr)
                return false
            }
            val nowMs = System.currentTimeMillis()
            val nowSec = nowMs / 1000L
            val peers = KernelTunnelPlanBuilder.parseWgDump(dump.stdout, config.peers)

            // 首次握手完成后，立即为未配置 Keepalive 的 Peer 关闭临时保活，避免待机反复唤醒基带
            if (pendingKeepaliveReset.isNotEmpty()) {
                peers.forEach { peer ->
                    val pk = peer.publicKey.trim()
                    if (pk in pendingKeepaliveReset && (peer.lastHandshakeSeconds ?: 0L) > 0L) {
                        runCatching {
                            runRootCommand(
                                "'$wgBin' set '$ifaceName' peer '$pk' persistent-keepalive 0",
                            )
                        }
                        pendingKeepaliveReset.remove(pk)
                    }
                }
            }

            val latestHandshake = peers.mapNotNull { it.lastHandshakeSeconds }.maxOrNull() ?: 0L
            val hasConfiguredKeepalive =
                config.peers.any { (it.persistentKeepalive?.trim()?.toIntOrNull() ?: 0) > 0 }
            val isHealthy =
                when {
                    latestHandshake <= 0L -> false
                    hasConfiguredKeepalive -> (nowSec - latestHandshake) <= HANDSHAKE_HEALTHY_SEC
                    // 未配置 Keepalive 的按需省电隧道：空闲超过 180s 不重握手属正常行为，保持在线状态
                    else -> true
                }
            val transportState =
                when {
                    isHealthy -> Tunnel.State.Up.Healthy
                    (nowMs - startedAtMs) < INITIAL_HANDSHAKE_GRACE_MS -> Tunnel.State.Starting
                    else -> Tunnel.State.Up.HandshakeFailure
                }
            val current = _activeTunnels.value[tunnel.id]
            if (current != null && current.interfaceName == ifaceName) {
                val healthChanged = current.transportState != transportState
                if (healthChanged) {
                    tunnel.updateState(transportState)
                }
                val updated =
                    current.copy(
                        transportState = transportState,
                        lastHealthChangeMs =
                            if (healthChanged) nowMs else current.lastHealthChangeMs,
                        activeConfig = ActiveConfig(config.`interface`, peers),
                        lastStatsAtMs = nowMs,
                    )
                _activeTunnels.value = mapOf(tunnel.id to updated)
            }
            latestHandshake > 0L
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            Timber.w(failure, "Kernel wg stats poll failed")
            false
        }
    }

    private fun startNetworkWatcher(wgBin: String, ifaceName: String, config: Config): Job =
        applicationScope.launch(Dispatchers.IO) {
            val domainPeers =
                config.peers.mapIndexedNotNull { idx, peer ->
                    val host = peer.host?.trim()?.removePrefix("[")?.removeSuffix("]")
                    val port = peer.port
                    val isLiteral =
                        host == null ||
                            host.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) ||
                            ':' in host
                    if (!isLiteral && port != null) Triple(idx, peer.publicKey.trim(), host to port)
                    else null
                }
            if (domainPeers.isEmpty()) return@launch
            networkMonitor.connectivityStateFlow
                .filterNotNull()
                .distinctUntilChangedBy { it.activeNetwork.key() }
                .drop(1)
                .collect { state ->
                    if (!state.hasUsableNetwork()) return@collect
                    delay(1_000L)
                    domainPeers.forEach { (_, pubKey, hostPort) ->
                        runCatching {
                            val resolved = resolveHostAddress(hostPort.first)
                            val ep =
                                KernelTunnelPlanBuilder.formatEndpoint(resolved, hostPort.second)
                            runRootCommand(
                                "'$wgBin' set '$ifaceName' peer '$pubKey' endpoint '$ep'",
                            )
                        }
                            .onFailure {
                                Timber.d(it, "Could not refresh domain endpoint on network change")
                            }
                    }
                }
        }

    private data class CommandResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    ) {
        val success: Boolean
            get() = exitCode == 0
    }

    private fun runRootCommand(command: String, stdin: String? = null): CommandResult {
        val process = ProcessBuilder("su", "-c", command).start()
        return try {
            if (stdin != null) {
                process.outputStream.bufferedWriter().use { writer ->
                    writer.write(stdin)
                    writer.flush()
                }
            } else {
                process.outputStream.close()
            }
            val stdoutBuilder = StringBuilder()
            val stderrBuilder = StringBuilder()
            val outThread = Thread {
                runCatching {
                    process.inputStream.bufferedReader().use { stdoutBuilder.append(it.readText()) }
                }
            }
                .apply { start() }
            val errThread = Thread {
                runCatching {
                    process.errorStream.bufferedReader().use { stderrBuilder.append(it.readText()) }
                }
            }
                .apply { start() }
            val finished = process.waitFor(COMMAND_TIMEOUT_SEC, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                outThread.join(500)
                errThread.join(500)
                CommandResult(
                    -1,
                    stdoutBuilder.toString(),
                    "Command timed out after ${COMMAND_TIMEOUT_SEC}s",
                )
            } else {
                outThread.join(1_000)
                errThread.join(1_000)
                CommandResult(
                    process.exitValue(),
                    stdoutBuilder.toString(),
                    stderrBuilder.toString(),
                )
            }
        } finally {
            runCatching { process.destroy() }
        }
    }

    companion object {
        private const val PER_USER_RANGE = 100000
        private const val SDK_SANDBOX_UID_OFFSET = 10000
        private const val HANDSHAKE_HEALTHY_SEC = 180L
        private const val INITIAL_HANDSHAKE_GRACE_MS = 15_000L
        private const val BACKGROUND_NOTIFICATION_POLL_MS = 15_000L
        private const val COMMAND_TIMEOUT_SEC = 10L
    }
}
