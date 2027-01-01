package com.zaneschepke.wireguardautotunnel.core.compat

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.util.AtomicFile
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
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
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
    private data class TemporaryKeepaliveWindow(
        val baselineHandshakeSec: Long,
        val armedAtMs: Long,
    )

    private data class RunningSession(
        val tunnel: Tunnel,
        val config: Config,
        val mode: BackendMode.Vpn,
        val resources: KernelTunnelResources,
        val routePlan: KernelTunnelRoutePlan,
        val startedAtMs: Long,
        val tunnelDnsConfig: TunnelDnsConfig?,
        val healthTracker: KernelHealthTracker,
        val temporaryKeepalives: ConcurrentHashMap<String, TemporaryKeepaliveWindow>,
        val statsJob: Job,
        val networkJob: Job,
    )

    private data class PollPolicy(
        val screenOn: Boolean,
        val appForeground: Boolean,
        val statsEnabled: Boolean,
        val statsIntervalSec: Int,
        val showNotificationTransfer: Boolean,
        val recoveryEnabled: Boolean,
    )

    private val mutex = Mutex()
    private val resourceJournal =
        AtomicFile(File(context.noBackupFilesDir, "kernel-tunnel-session"))
    private val appGuard =
        GuardSession(File(context.noBackupFilesDir, "selected-app-routing")) { script ->
            runRootCommand("sh -s", script).success
        }
    internal val guardStatus = appGuard.status

    private val dnsGuard = DnsGuardController { command, stdin ->
        val result = runRootCommand(command, stdin)
        result.success to result.stdout
    }
    internal val dnsGuardStatus: StateFlow<DnsGuardStatus> = dnsGuard.status

    internal suspend fun refreshDnsGuard(): DnsGuardStatus = dnsGuard.refresh()

    internal suspend fun setDnsGuardRunning(enable: Boolean): DnsGuardStatus =
        dnsGuard.setRunning(enable)

    internal suspend fun updateDnsGuardConfig(
        failClosed: Boolean,
        blockDohBypass: Boolean,
    ): DnsGuardStatus = dnsGuard.updateConfig(failClosed, blockDohBypass)

    internal fun hasGuard() = appGuard.hasRecord()

    internal suspend fun setAppProtection(enabled: Boolean) = mutex.withLock {
        withContext(Dispatchers.IO + NonCancellable) {
            if (!enabled) {
                appGuard.release()
                compatRepository.update { it.copy(protectSelectedApps = false) }
            } else {
                val plan = currentSession?.routePlan
                if (plan != null) {
                    require(SelectedAppGuard.eligible(plan))
                    appGuard.arm(plan)
                }
                try {
                    compatRepository.update { it.copy(protectSelectedApps = true) }
                } catch (failure: Throwable) {
                    if (plan != null) appGuard.release()
                    throw failure
                }
            }
        }
    }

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

    @Volatile private var verifiedAt: Long? = null

    suspend fun probeKernelSupport(): Boolean =
        withContext(Dispatchers.IO) {
            if (wgBinaryPath() == null) return@withContext false
            // Cache only successful probes. Every allocation still verifies access in its shell.
            val now = android.os.SystemClock.elapsedRealtime()
            if (verifiedAt?.let { now - it in 0L..30_000L } == true) return@withContext true
            runCatching {
                    val res = runRootCommand("id -u && test -d /sys/module/wireguard")
                    (res.success && res.stdout.trim() == "0").also { if (it) verifiedAt = now }
                }
                .getOrDefault(false)
        }

    fun isActive(tunnelId: Int): Boolean = _activeTunnels.value.containsKey(tunnelId)

    fun hasActiveTunnel(): Boolean = _activeTunnels.value.isNotEmpty()

    fun hasPendingCleanup(): Boolean = resourceJournal.baseFile.exists()

    suspend fun recoverOrphanedSession(): Result<Unit> = mutex.withLock {
        runCatching {
            if (currentSession == null) {
                withContext(Dispatchers.IO) { appGuard.reconcile() }
                stopInternal(
                    keepGuard = hasGuard() && compatRepository.current().protectSelectedApps,
                )
            }
        }
    }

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
            ensureScreenReceiverRegistered()
            screenOn.value =
                context.getSystemService(PowerManager::class.java)?.isInteractive != false

            // Keep the last allowlist blocked while resolving a replacement endpoint.
            stopInternal(keepGuard = compatSettings.protectSelectedApps)

            val config = mode.config
            val resolvedEndpoints = resolvePeerEndpoints(config, tunnel)
            val wgConf = KernelTunnelPlanBuilder.buildWgSetConf(config, resolvedEndpoints)
            try {
                val (resources, userIds) =
                    allocateWireGuardInterface(compatSettings.kernelInterfaceName, wgBin, wgConf)
                val ifaceName = resources.interfaceName
                val (includedUids, excludedUids) = resolveSplitUids(config, userIds)
                val fallbackDns =
                    tunnelDnsConfig?.upstream?.firstNotNullOfOrNull { entry ->
                        KernelTunnelPlanBuilder.firstIpv4Dns(entry.substringBefore(':'))
                    }
                val routePlan =
                    KernelTunnelPlanBuilder.buildRoutePlan(
                        resources = resources,
                        config = config,
                        includedUids = includedUids,
                        excludedUids = excludedUids,
                        fallbackDnsIpv4 = fallbackDns,
                    )
                withContext(Dispatchers.IO + NonCancellable) {
                    if (
                        compatSettings.protectSelectedApps && SelectedAppGuard.eligible(routePlan)
                    ) {
                        appGuard.arm(routePlan)
                    } else if (hasGuard()) {
                        appGuard.release()
                    }
                }
                val setupScript = KernelTunnelPlanBuilder.buildSetupScript(routePlan)
                val setupResult =
                    withContext(Dispatchers.IO) { runRootCommand("sh -s", setupScript) }
                if (!setupResult.success) {
                    error(
                        "Failed to configure kernel tunnel routes: ${setupResult.stderr.ifBlank { setupResult.stdout }}",
                    )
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
                serviceManager.startKernelTunnelForegroundService()

                val healthTracker = KernelHealthTracker()
                val temporaryKeepalives = ConcurrentHashMap<String, TemporaryKeepaliveWindow>()
                KernelTunnelPlanBuilder.peersWithoutConfiguredKeepalive(config).forEach { key ->
                    temporaryKeepalives[key] =
                        TemporaryKeepaliveWindow(baselineHandshakeSec = 0L, armedAtMs = now)
                }
                val statsJob =
                    startStatsLoop(
                        tunnel,
                        wgBin,
                        ifaceName,
                        config,
                        now,
                        healthTracker,
                        temporaryKeepalives,
                    )
                val networkJob =
                    startNetworkWatcher(
                        wgBin,
                        ifaceName,
                        config,
                        resolvedEndpoints,
                        healthTracker,
                        temporaryKeepalives,
                    )
                currentSession =
                    RunningSession(
                        tunnel = tunnel,
                        config = config,
                        mode = mode,
                        resources = resources,
                        routePlan = routePlan,
                        startedAtMs = now,
                        tunnelDnsConfig = tunnelDnsConfig,
                        healthTracker = healthTracker,
                        temporaryKeepalives = temporaryKeepalives,
                        statsJob = statsJob,
                        networkJob = networkJob,
                    )
                Timber.i("Kernel WireGuard started: tunnelId=%d iface=%s", tunnel.id, ifaceName)
            } catch (failure: Throwable) {
                runCatching { stopInternal(keepGuard = compatSettings.protectSelectedApps) }
                    .onFailure { cleanupFailure ->
                        failure.addSuppressed(cleanupFailure)
                        Timber.e(cleanupFailure, "Failed to roll back kernel tunnel startup")
                    }
                throw failure
            }
        }
            .onFailure { if (it is CancellationException) throw it }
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

    suspend fun stopAll(keepGuard: Boolean = false): Result<Unit> = mutex.withLock {
        runCatching { stopInternal(keepGuard) }
    }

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

    private suspend fun stopInternal(keepGuard: Boolean = false) =
        withContext(NonCancellable) {
            val session = currentSession
            session?.statsJob?.cancel()
            session?.networkJob?.cancel()
            session?.statsJob?.join()
            session?.networkJob?.join()

            val removed =
                withContext(Dispatchers.IO) {
                    val resources =
                        session?.resources ?: readResourceJournal() ?: return@withContext false
                    val result =
                        runRootCommand(KernelTunnelPlanBuilder.buildTeardownScript(resources))
                    check(result.success) { "Kernel tunnel cleanup failed; retry Stop" }
                    resourceJournal.delete()
                    check(!hasPendingCleanup()) {
                        "Unable to clear the kernel tunnel cleanup record"
                    }
                    true
                }
            val released = runCatching {
                if (keepGuard) appGuard.hold()
                else if (hasGuard()) withContext(Dispatchers.IO) { appGuard.release() }
            }
            if (!removed && session == null && _activeTunnels.value.isEmpty()) {
                released.getOrThrow()
                return@withContext
            }
            currentSession = null
            session?.tunnel?.updateState(Tunnel.State.Down)
            _activeTunnels.value = emptyMap()
            runCatching { serviceManager.stopKernelTunnelForegroundService() }
                .onFailure { Timber.w(it, "Could not stop kernel tunnel foreground service") }
            TunnelTileRefresher.refresh(context)
            released.getOrThrow()
        }

    private fun readResourceJournal(): KernelTunnelResources? {
        if (!hasPendingCleanup()) return null
        val fields = resourceJournal.openRead().bufferedReader().use { it.readLines() }
        check(fields.size in 3..4) { "Invalid kernel tunnel cleanup record" }
        return KernelTunnelResources(
            fields[0],
            fields[1],
            fields[2].toBooleanStrict(),
            fields.getOrNull(3)?.toBooleanStrict() ?: false,
        )
    }

    private fun writeResourceJournal(resources: KernelTunnelResources) {
        val output = resourceJournal.startWrite()
        try {
            val record =
                listOf(
                        resources.interfaceName,
                        resources.id,
                        resources.ipv6Mss,
                        resources.allocationPending,
                    )
                    .joinToString("\n", postfix = "\n")
            output.write(record.toByteArray())
            resourceJournal.finishWrite(output)
        } catch (failure: Throwable) {
            resourceJournal.failWrite(output)
            throw failure
        }
    }

    private suspend fun allocateWireGuardInterface(
        preferred: String,
        wgBin: String,
        wgConf: String,
    ): Pair<KernelTunnelResources, List<Int>> =
        withContext(Dispatchers.IO) {
            val candidates = KernelTunnelPlanBuilder.candidateInterfaceNames(preferred)
            val id = UUID.randomUUID().toString().replace("-", "").take(16)
            // Run read-only discovery in one shell. The pending journal must still be
            // written between the ownership checks and the first mutating command.
            val provisional = KernelTunnelResources(candidates.first(), id, false)
            val discovery =
                runRootCommand(
                    buildString {
                        appendLine(
                            "test -d /sys/module/wireguard && [ \"\$(id -u)\" = 0 ] || exit 1",
                        )
                        append(KernelTunnelPlanBuilder.buildResourceCheckScript(provisional))
                        appendLine("if v6=\$(ip6tables -w 3 -t mangle -S 2>/dev/null); then")
                        appendLine(
                            "  if printf '%s\\n' \"\$v6\" | grep -Fxq -- '-N ${provisional.mssChain}'; then exit 1; fi",
                        )
                        appendLine("  echo ipv6")
                        appendLine("fi")
                        appendLine("ls -1 /data/user 2>/dev/null || true")
                        for (candidate in candidates) {
                            appendLine(
                                "if [ -e /sys/class/net/$candidate ]; then echo used-$candidate; fi",
                            )
                        }
                    },
                )
            verifiedAt = if (discovery.success) android.os.SystemClock.elapsedRealtime() else null
            check(discovery.success) { "Could not reserve kernel routing resources" }
            val lines = discovery.stdout.lineSequence().map { it.trim() }.toSet()
            val ipv6Mss = "ipv6" in lines
            val userIds = lines.mapNotNull { it.toIntOrNull() }.ifEmpty { listOf(0) }
            for (name in candidates) {
                if ("used-$name" in lines) continue
                val resources = KernelTunnelResources(name, id, ipv6Mss)
                writeResourceJournal(resources.copy(allocationPending = true))
                val create =
                    runRootCommand(
                        "ip link add name $name type wireguard || exit 10\n" +
                            "if ! ip link set dev $name alias '${resources.interfaceAlias}'; then\n" +
                            "  ip link del dev $name && exit 10\n" +
                            "  exit 11\n" +
                            "fi\n" +
                            "${shellArg(wgBin)} setconf ${shellArg(name)} /dev/stdin || exit 12",
                        stdin = wgConf,
                    )
                check(create.exitCode != 12) { "Failed to apply WireGuard configuration" }
                if (create.success) {
                    writeResourceJournal(resources)
                    return@withContext resources to userIds
                }
                // Leave the journal for the caller's rollback if the shell itself was interrupted.
                check(create.exitCode == 10) {
                    "Kernel WireGuard interface creation was interrupted"
                }
                resourceJournal.delete()
                check(!hasPendingCleanup()) { "Unable to clear the kernel tunnel cleanup record" }
                Timber.w("Failed creating kernel WireGuard interface %s", name)
            }
            error("Unable to allocate a free kernel WireGuard interface from $candidates")
        }

    private suspend fun resolvePeerEndpoints(config: Config, tunnel: Tunnel): Map<Int, String> =
        withContext(Dispatchers.IO) {
            val result = mutableMapOf<Int, String>()
            config.peers.forEachIndexed { index, peer ->
                val host = peer.host?.trim()
                val port = peer.port
                if (!host.isNullOrBlank() && port != null && port in 1..65535) {
                    val resolvedHost =
                        resolveHostAddress(
                            host,
                            tunnel.ipStrategy is Tunnel.IpStrategy.PreferIpv6 &&
                                networkMonitor.connectivityStateFlow.value?.hasIpv6 != false,
                        )
                    result[index] = KernelTunnelPlanBuilder.formatEndpoint(resolvedHost, port)
                }
            }
            result
        }

    private fun resolveHostAddress(host: String, preferV6: Boolean): String {
        val stripped = host.removePrefix("[").removeSuffix("]")
        if (stripped.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$")) || ':' in stripped) {
            return stripped
        }
        val addresses = InetAddress.getAllByName(stripped)
        val preferred =
            addresses.firstOrNull { preferV6 && it is Inet6Address }
                ?: addresses.firstOrNull { it is Inet4Address }
                ?: addresses.firstOrNull { it is Inet6Address }
                ?: addresses.firstOrNull()
        return preferred?.hostAddress ?: stripped
    }

    private suspend fun resolveSplitUids(
        config: Config,
        userIds: List<Int>,
    ): Pair<Set<Int>, Set<Int>> =
        withContext(Dispatchers.IO) {
            val iface = config.`interface`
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
     * 1. 启动首次握手期及恢复重连期使用带基线时间戳的临时保活，完成新握手或超过 30 秒兜底立即归零；
     * 2. 息屏状态（!screenOn）先清零任何未完结的临时保活后完全挂起，零 su 调用、零 CPU 唤醒；
     * 3. 亮屏且 WG 在前台时遵循用户配置的统计刷新频率；
     * 4. 亮屏且 WG 在后台时，开启通知栏流量显示或启用无缝恢复/DDNS 时按 15 秒低频采样；
     * 5. 检测到单向发包无回包疑点或处于失败态时，临时将采样加速至 5 秒以便快速确认与自愈。
     */
    private fun startStatsLoop(
        tunnel: Tunnel,
        wgBin: String,
        ifaceName: String,
        config: Config,
        startedAtMs: Long,
        healthTracker: KernelHealthTracker,
        temporaryKeepalives: ConcurrentHashMap<String, TemporaryKeepaliveWindow>,
    ): Job =
        applicationScope.launch(Dispatchers.IO) {
            var hasInitialHandshake = false

            // Finish bootstrapping each peer independently, regardless of UI polling settings.
            for (attempt in 0 until 8) {
                if (!isActive) return@launch
                val res =
                    sampleOnce(
                        tunnel,
                        wgBin,
                        ifaceName,
                        config,
                        startedAtMs,
                        healthTracker,
                        temporaryKeepalives,
                    )
                hasInitialHandshake = hasInitialHandshake || res.hasHandshake
                if (hasInitialHandshake && temporaryKeepalives.isEmpty()) break
                delay(1_500L)
            }
            if (!hasInitialHandshake && isActive) {
                val graceRemaining =
                    startedAtMs + INITIAL_HANDSHAKE_GRACE_MS - System.currentTimeMillis()
                if (graceRemaining > 0)
                    delay(graceRemaining.coerceAtMost(INITIAL_HANDSHAKE_GRACE_MS))
                sampleOnce(
                    tunnel,
                    wgBin,
                    ifaceName,
                    config,
                    startedAtMs,
                    healthTracker,
                    temporaryKeepalives,
                )
            }
            if (temporaryKeepalives.isNotEmpty()) {
                disableBootstrapKeepalive(wgBin, ifaceName, temporaryKeepalives, forceAll = true)
            }
            launch {
                while (isActive) {
                    delay(RECOVERY_KEEPALIVE_MAX_MS)
                    if (temporaryKeepalives.isNotEmpty()) {
                        disableBootstrapKeepalive(
                            wgBin,
                            ifaceName,
                            temporaryKeepalives,
                            forceAll = false,
                        )
                    }
                }
            }

            combine(
                    screenOn,
                    appVisibilityObserver.isForeground,
                    monitoringSettingsRepository.flow,
                    generalSettingRepository.flow,
                    activeTunnels,
                ) { interactive, foreground, monitoring, general, activeMap ->
                    val recovery =
                        activeMap[tunnel.id]
                            ?.tunnel
                            ?.features
                            ?.filterIsInstance<Tunnel.Feature.Recovery>()
                            ?.firstOrNull()
                    val recoveryEnabled =
                        general.seamlessRecoveryEnabled || recovery?.dynamicDnsRecovery == true
                    PollPolicy(
                        screenOn = interactive,
                        appForeground = foreground,
                        statsEnabled = monitoring.tunnelStatisticsEnabled,
                        statsIntervalSec = monitoring.tunnelStatisticsPollInterval.coerceIn(1, 60),
                        showNotificationTransfer = general.isNotificationTransferEnabled,
                        recoveryEnabled = recoveryEnabled,
                    )
                }
                .distinctUntilChanged()
                .collectLatest { policy ->
                    // 息屏后立即清理任何残留临时保活并停止用户态轮询，零唤醒省电
                    if (!policy.screenOn) {
                        if (temporaryKeepalives.isNotEmpty()) {
                            disableBootstrapKeepalive(
                                wgBin,
                                ifaceName,
                                temporaryKeepalives,
                                forceAll = true,
                            )
                        }
                        return@collectLatest
                    }

                    // 亮屏或切回前台先即时刷新一次最新状态
                    var lastResult =
                        sampleOnce(
                            tunnel,
                            wgBin,
                            ifaceName,
                            config,
                            startedAtMs,
                            healthTracker,
                            temporaryKeepalives,
                        )

                    val baseIntervalMs =
                        when {
                            policy.appForeground && policy.statsEnabled ->
                                policy.statsIntervalSec * 1_000L
                            !policy.appForeground &&
                                (policy.showNotificationTransfer || policy.recoveryEnabled) ->
                                BACKGROUND_NOTIFICATION_POLL_MS
                            else -> return@collectLatest
                        }

                    while (isActive) {
                        val waitMs =
                            if (lastResult.probingNeeded) minOf(baseIntervalMs, PROBING_POLL_MS)
                            else baseIntervalMs
                        delay(waitMs)
                        lastResult =
                            sampleOnce(
                                tunnel,
                                wgBin,
                                ifaceName,
                                config,
                                startedAtMs,
                                healthTracker,
                                temporaryKeepalives,
                            )
                    }
                }
        }

    private data class SampleResult(
        val hasHandshake: Boolean,
        val probingNeeded: Boolean,
    )

    private fun sampleOnce(
        tunnel: Tunnel,
        wgBin: String,
        ifaceName: String,
        config: Config,
        startedAtMs: Long,
        healthTracker: KernelHealthTracker,
        temporaryKeepalives: ConcurrentHashMap<String, TemporaryKeepaliveWindow>,
    ): SampleResult {
        return try {
            val statDir = "/sys/class/net/$ifaceName/statistics"
            val cmd =
                "${shellArg(wgBin)} show ${shellArg(ifaceName)} dump && " +
                    "printf '\\n${KernelTunnelPlanBuilder.IFSTATS_SEPARATOR}\\n' && " +
                    "(cat $statDir/tx_packets $statDir/rx_packets $statDir/tx_errors $statDir/tx_dropped 2>/dev/null || true)"
            val dump = runRootCommand(cmd)
            if (!dump.success) {
                markStatsUnavailable(tunnel.id, ifaceName)
                Timber.w("Kernel wg dump failed for %s: %s", ifaceName, dump.stderr)
                return SampleResult(hasHandshake = false, probingNeeded = true)
            }
            val nowMs = System.currentTimeMillis()
            val (wgDumpText, ifaceCounters) = KernelTunnelPlanBuilder.splitStatsOutput(dump.stdout)
            if (wgDumpText.lineSequence().count { it.isNotBlank() } < 2) {
                markStatsUnavailable(tunnel.id, ifaceName)
                return SampleResult(hasHandshake = false, probingNeeded = true)
            }
            val peers = KernelTunnelPlanBuilder.parseWgDump(wgDumpText, config.peers)

            if (temporaryKeepalives.isNotEmpty()) {
                val peerHandshakes = peers.associate {
                    it.publicKey.trim() to (it.lastHandshakeSeconds ?: 0L)
                }
                disableBootstrapKeepalive(
                    wgBin,
                    ifaceName,
                    temporaryKeepalives,
                    peerHandshakes = peerHandshakes,
                    nowMs = nowMs,
                    forceAll = false,
                )
            }

            val latestHandshake = peers.mapNotNull { it.lastHandshakeSeconds }.maxOrNull() ?: 0L
            val hasConfiguredKeepalive =
                config.peers.any { (it.persistentKeepalive?.trim()?.toIntOrNull() ?: 0) > 0 }
            val decision =
                healthTracker.evaluate(
                    KernelHealthSample(
                        nowMs = nowMs,
                        startedAtMs = startedAtMs,
                        latestHandshakeSec = latestHandshake,
                        peerRxBytes = peers.sumOf { it.rxBytes ?: 0L },
                        peerTxBytes = peers.sumOf { it.txBytes ?: 0L },
                        ifaceCounters = ifaceCounters,
                        hasConfiguredKeepalive = hasConfiguredKeepalive,
                    ),
                )
            val transportState = decision.transportState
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
                _activeTunnels.update { map ->
                    val live = map[tunnel.id] ?: return@update map
                    mapOf(tunnel.id to updated.copy(tunnel = live.tunnel))
                }
            }
            SampleResult(
                hasHandshake = latestHandshake > 0L,
                probingNeeded = decision.probingNeeded,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            markStatsUnavailable(tunnel.id, ifaceName)
            Timber.w(failure, "Kernel wg stats poll failed")
            SampleResult(hasHandshake = false, probingNeeded = true)
        }
    }

    private fun disableBootstrapKeepalive(
        wgBin: String,
        ifaceName: String,
        temporaryKeepalives: ConcurrentHashMap<String, TemporaryKeepaliveWindow>,
        peerHandshakes: Map<String, Long> = emptyMap(),
        nowMs: Long = System.currentTimeMillis(),
        forceAll: Boolean = false,
    ) {
        val snapshot = temporaryKeepalives.entries.toList()
        for ((key, window) in snapshot) {
            val latestHandshake = peerHandshakes[key] ?: 0L
            val handshook = latestHandshake > window.baselineHandshakeSec
            val expired = (nowMs - window.armedAtMs) >= RECOVERY_KEEPALIVE_MAX_MS
            if (!forceAll && !handshook && !expired) continue
            val reset = runCatching {
                runRootCommand(
                    "${shellArg(wgBin)} set ${shellArg(ifaceName)} peer ${shellArg(key)} persistent-keepalive 0",
                )
            }
                .getOrNull()
            if (reset?.success == true) {
                temporaryKeepalives.remove(key, window)
            }
        }
    }

    private fun markStatsUnavailable(id: Int, ifaceName: String) {
        _activeTunnels.update { map ->
            val active = map[id] ?: return@update map
            if (active.interfaceName != ifaceName) return@update map
            mapOf(id to active.copy(lastStatsAtMs = 0L, transportState = Tunnel.State.Starting))
        }
    }

    private data class EndpointPolicy(
        val networkKey: String,
        val usable: Boolean,
        val preferV6: Boolean,
        val restoreV6: Boolean,
        val recovery: Tunnel.Feature.Recovery?,
        val failed: Boolean,
        val screenOn: Boolean,
    )

    private fun startNetworkWatcher(
        wgBin: String,
        ifaceName: String,
        config: Config,
        initial: Map<Int, String>,
        healthTracker: KernelHealthTracker,
        temporaryKeepalives: ConcurrentHashMap<String, TemporaryKeepaliveWindow>,
    ): Job =
        applicationScope.launch(Dispatchers.IO) {
            val domainPeers =
                config.peers.mapIndexedNotNull { i, peer ->
                    val host = peer.host?.trim() ?: return@mapIndexedNotNull null
                    val port = peer.port ?: return@mapIndexedNotNull null
                    if (':' in host || host.matches(Regex("^[0-9.]+$"))) null
                    else Triple(i, peer.publicKey.trim(), host to port)
                }
            if (domainPeers.isEmpty()) return@launch
            val onDemandKeys = KernelTunnelPlanBuilder.peersWithoutConfiguredKeepalive(config)
            val endpoints = initial.toMutableMap()
            var previous: EndpointPolicy? = null
            var retriedV6 = false
            combine(
                    networkMonitor.connectivityStateFlow.filterNotNull(),
                    activeTunnels,
                    screenOn,
                ) { state, map, interactive ->
                    val active = map.values.firstOrNull()
                    val strategy = active?.tunnel?.ipStrategy as? Tunnel.IpStrategy.PreferIpv6
                    EndpointPolicy(
                        state.activeNetwork.key(),
                        state.hasUsableNetwork(),
                        strategy != null && state.hasIpv6 != false,
                        strategy?.recoveryEnabled == true,
                        active
                            ?.tunnel
                            ?.features
                            ?.filterIsInstance<Tunnel.Feature.Recovery>()
                            ?.firstOrNull(),
                        active?.isHandshakeFailure() == true,
                        interactive,
                    )
                }
                .distinctUntilChanged()
                .collectLatest { policy ->
                    val last = previous
                    previous = policy
                    if (!policy.usable) return@collectLatest
                    val changed =
                        last == null ||
                            last.networkKey != policy.networkKey ||
                            last.preferV6 != policy.preferV6 ||
                            !last.usable
                    if (changed) {
                        retriedV6 = false
                        if (last != null) {
                            healthTracker.reset()
                        }
                    }
                    val ddns = policy.recovery?.dynamicDnsRecovery == true
                    val retry = policy.failed && policy.recovery?.seamlessRecovery == true
                    val restore =
                        policy.preferV6 &&
                            policy.restoreV6 &&
                            last?.failed == true &&
                            !policy.failed &&
                            !retriedV6
                    if (restore) retriedV6 = true
                    var immediate =
                        (last != null && changed) ||
                            restore ||
                            (policy.failed && (ddns || policy.preferV6))
                    var attempts = 0
                    while (isActive) {
                        val waitMs =
                            when {
                                immediate -> if (restore) 15000L else 1000L
                                !policy.screenOn -> break
                                retry && attempts < 3 ->
                                    policy.recovery!!.bounceDelaySeconds.coerceAtLeast(5) * 1000L
                                retry -> FAILED_SLOW_RETRY_MS
                                ddns -> 120000L
                                else -> break
                            }
                        delay(waitMs)
                        immediate = false
                        attempts++
                        for ((index, key, hostPort) in domainPeers) {
                            try {
                                val resolvedAll = InetAddress.getAllByName(hostPort.first)
                                val v4List =
                                    resolvedAll.filterIsInstance<Inet4Address>().mapNotNull {
                                        it.hostAddress
                                    }
                                val v6List =
                                    resolvedAll.filterIsInstance<Inet6Address>().mapNotNull {
                                        it.hostAddress
                                    }
                                val addr =
                                    selectEndpointAddress(
                                        currentEndpoint = endpoints[index],
                                        v4Addresses = v4List,
                                        v6Addresses = v6List,
                                        preferV6 = policy.preferV6,
                                        failed = policy.failed,
                                        attempt = attempts,
                                        forceRestoreV6 = restore,
                                    ) ?: continue
                                val ep =
                                    KernelTunnelPlanBuilder.formatEndpoint(addr, hostPort.second)
                                val endpointChanged = ep != endpoints[index]
                                if (!endpointChanged && !retry) continue
                                val armTempKeepalive =
                                    key in onDemandKeys && (retry || endpointChanged)
                                val cmd =
                                    if (armTempKeepalive) {
                                        "${shellArg(wgBin)} set ${shellArg(ifaceName)} peer ${shellArg(key)} " +
                                            "endpoint ${shellArg(ep)} persistent-keepalive ${KernelTunnelPlanBuilder.RECOVERY_HANDSHAKE_KEEPALIVE}"
                                    } else {
                                        "${shellArg(wgBin)} set ${shellArg(ifaceName)} peer ${shellArg(key)} endpoint ${shellArg(ep)}"
                                    }
                                val result = runRootCommand(cmd)
                                if (result.success) {
                                    endpoints[index] = ep
                                    if (armTempKeepalive) {
                                        val baselineHandshake =
                                            _activeTunnels.value.values
                                                .firstOrNull { it.interfaceName == ifaceName }
                                                ?.activeConfig
                                                ?.peers
                                                ?.firstOrNull { it.publicKey.trim() == key }
                                                ?.lastHandshakeSeconds ?: 0L
                                        temporaryKeepalives[key] =
                                            TemporaryKeepaliveWindow(
                                                baselineHandshakeSec = baselineHandshake,
                                                armedAtMs = System.currentTimeMillis(),
                                            )
                                    }
                                } else {
                                    Timber.w("Endpoint refresh failed")
                                }
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                Timber.w("Could not resolve tunnel endpoint")
                            }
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

    private fun shellArg(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private fun runRootCommand(command: String, stdin: String? = null): CommandResult {
        val process = ProcessBuilder("su", "-c", command).start()
        return try {
            // A large rule batch can fill the pipe. Keep the timeout active while writing.
            val writeFailed = java.util.concurrent.atomic.AtomicBoolean(false)
            val writer =
                if (stdin != null)
                    Thread {
                        runCatching {
                            process.outputStream.bufferedWriter().use { it.write(stdin) }
                        }
                            .onFailure { writeFailed.set(true) }
                    }
                        .apply { start() }
                else {
                    process.outputStream.close()
                    null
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
                writer?.join(1_000)
                outThread.join(1_000)
                errThread.join(1_000)
                CommandResult(
                    if (writer?.isAlive == true || writeFailed.get()) -1 else process.exitValue(),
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
        private const val INITIAL_HANDSHAKE_GRACE_MS =
            KernelHealthTracker.INITIAL_HANDSHAKE_GRACE_MS
        private const val BACKGROUND_NOTIFICATION_POLL_MS = 15_000L
        private const val PROBING_POLL_MS = 5_000L
        private const val RECOVERY_KEEPALIVE_MAX_MS = 30_000L
        private const val FAILED_SLOW_RETRY_MS = 60_000L
        private const val COMMAND_TIMEOUT_SEC = 10L
    }
}
