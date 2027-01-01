package com.zaneschepke.wireguardautotunnel.ui.screens.settings.compat

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.RemoveCircleOutline
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.core.compat.CompatAppPolicy
import com.zaneschepke.wireguardautotunnel.core.compat.CompatAppRule
import com.zaneschepke.wireguardautotunnel.core.compat.CompatDetectionMode
import com.zaneschepke.wireguardautotunnel.core.compat.CompatModeCoordinator
import com.zaneschepke.wireguardautotunnel.core.compat.CompatPausePhase
import com.zaneschepke.wireguardautotunnel.core.compat.CompatSettings
import com.zaneschepke.wireguardautotunnel.core.compat.DnsGuardIssue
import com.zaneschepke.wireguardautotunnel.core.compat.EffectiveAppMode
import com.zaneschepke.wireguardautotunnel.core.compat.GuardStatus
import com.zaneschepke.wireguardautotunnel.core.compat.MonitorTier
import com.zaneschepke.wireguardautotunnel.core.compat.PauseBackgroundGuard
import com.zaneschepke.wireguardautotunnel.core.compat.XposedConnectionIssue
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelMode
import com.zaneschepke.wireguardautotunnel.ui.common.button.SurfaceRow
import com.zaneschepke.wireguardautotunnel.ui.common.button.ThemedSwitch
import com.zaneschepke.wireguardautotunnel.ui.common.label.GroupLabel
import com.zaneschepke.wireguardautotunnel.ui.common.sheet.CustomBottomSheet
import com.zaneschepke.wireguardautotunnel.ui.common.sheet.SheetOption
import com.zaneschepke.wireguardautotunnel.ui.common.text.DescriptionText
import com.zaneschepke.wireguardautotunnel.ui.screens.tunnels.splittunnel.components.AppSearchField
import com.zaneschepke.wireguardautotunnel.viewmodel.CompatModeViewModel
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import org.orbitmvi.orbit.compose.collectAsState

@Composable
fun CompatModeSummary(coordinator: CompatModeCoordinator = koinInject()) {
    val runtime by coordinator.state.collectAsStateWithLifecycle()
    val summary =
        if (!runtime.settings.enabled) stringResource(R.string.compat_off)
        else
            stringResource(
                R.string.compat_summary,
                stringResource(runtime.settings.detectionMode.label()),
                stringResource(runtime.plan.activeMonitorTier.label()),
                runtime.settings.appRules.size,
            )
    DescriptionText(summary)
}

@Composable
fun CompatModeScreen(viewModel: CompatModeViewModel = koinViewModel()) {
    val context = LocalContext.current
    val ui by viewModel.collectAsState()
    val runtime = ui.runtime
    val settings = runtime.settings
    val caps = runtime.capabilities
    val plan = runtime.plan
    val protection by viewModel.guardStatus.collectAsStateWithLifecycle()
    val changeFailed by viewModel.guardFailed.collectAsStateWithLifecycle()
    val dnsGuard by viewModel.dnsGuardStatus.collectAsStateWithLifecycle()
    var search by rememberSaveable { mutableStateOf("") }
    var showSystem by rememberSaveable { mutableStateOf(false) }
    var sheet by rememberSaveable { mutableStateOf<String?>(null) }
    var rulePackage by rememberSaveable { mutableStateOf<String?>(null) }

    LifecycleResumeEffect(Unit) {
        viewModel.refresh()
        onPauseOrDispose {}
    }

    val appRows =
        remember(ui.packages, settings.appRules, search, showSystem) {
            ui.packages
                .filter {
                    (showSystem || !it.isSystem || it.packageName in settings.appRules) &&
                        (it.name.contains(search, ignoreCase = true) ||
                            it.packageName.contains(search, ignoreCase = true))
                }
                .sortedWith(
                    compareBy({ it.packageName !in settings.appRules }, { it.name.lowercase() }),
                )
        }
    val pending =
        plan.effectiveAppModes
            .filterValues { it == EffectiveAppMode.PAUSE_FALLBACK_PENDING_SCOPE }
            .keys
    val names =
        runtime.pause.packages.joinToString { pkg ->
            ui.packages.find { it.packageName == pkg }?.name ?: pkg
        }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        item {
            CompatSwitch(
                stringResource(R.string.compat_enable),
                settings.enabled,
                Icons.Outlined.Build,
            ) {
                viewModel.update { current -> current.copy(enabled = it) }
            }
            if (settings.enabled) {
                val monitorLabel =
                    if (
                        plan.effectiveAppModes.isNotEmpty() &&
                            plan.activeMonitorTier == MonitorTier.NONE &&
                            runtime.mode != TunnelMode.PROXY
                    )
                        R.string.compat_all_continuous
                    else plan.activeMonitorTier.label()
                val detail =
                    when (runtime.pause.phase) {
                        CompatPausePhase.IDLE -> stringResource(R.string.compat_idle)
                        CompatPausePhase.PAUSED -> stringResource(R.string.compat_paused, names)
                        CompatPausePhase.OVERLAY -> stringResource(R.string.compat_overlay)
                        CompatPausePhase.WAITING_FOR_PROCESS ->
                            stringResource(R.string.compat_waiting_process)
                        CompatPausePhase.RESUMING ->
                            stringResource(R.string.compat_resuming, runtime.pause.seconds)
                    }
                SurfaceRow(
                    title = stringResource(monitorLabel),
                    description = { DescriptionText(detail) },
                )
            }
            when (runtime.mode) {
                TunnelMode.VPN -> Unit
                TunnelMode.PROXY ->
                    SurfaceRow(title = stringResource(R.string.compat_proxy_standby))
                TunnelMode.LOCK_DOWN ->
                    SurfaceRow(title = stringResource(R.string.compat_lockdown_warning))
            }
        }
        item {
            GroupLabel(
                stringResource(R.string.compat_permissions),
                Modifier.padding(horizontal = 16.dp),
            )
            SurfaceRow(
                leading = { Icon(Icons.Outlined.AdminPanelSettings, null) },
                title = stringResource(R.string.compat_permission_mode),
                description = { DescriptionText(stringResource(settings.detectionMode.label())) },
                onClick = { sheet = "mode" },
            )
            PermissionRow(R.string.compat_root, Icons.Outlined.Key, caps.rootAvailable) {
                viewModel.requestRoot()
            }
            PermissionRow(
                R.string.compat_shizuku,
                Icons.Outlined.AdminPanelSettings,
                caps.shizukuAvailable,
            ) {
                viewModel.requestShizuku()
            }
            PermissionRow(
                R.string.compat_accessibility,
                Icons.Outlined.Visibility,
                caps.accessibilityConnected,
            ) {
                runCatching {
                    context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
            if (plan.activeMonitorTier == MonitorTier.ACCESSIBILITY) {
                SurfaceRow(
                    title = stringResource(R.string.compat_guard_limited),
                    description = {
                        DescriptionText(stringResource(R.string.compat_accessibility_description))
                    },
                )
            }
            SurfaceRow(
                leading = { Icon(Icons.Outlined.Timer, null) },
                title = stringResource(R.string.compat_resume_delay),
                description = {
                    DescriptionText(
                        stringResource(R.string.compat_seconds, settings.resumeDelaySeconds),
                    )
                },
                onClick = { sheet = "delay" },
            )
            CompatSwitch(
                stringResource(R.string.compat_dynamic_exclusion),
                settings.excludeCompatAppsFromTunnel,
                Icons.Outlined.AccountTree,
            ) {
                viewModel.update { current -> current.copy(excludeCompatAppsFromTunnel = it) }
            }
        }
        item {
            GroupLabel(
                stringResource(R.string.compat_kernel_stealth_group),
                Modifier.padding(horizontal = 16.dp),
            )
            val kernelReady = caps.rootAvailable && caps.kernelWireGuardAvailable
            val kernelHelp =
                when {
                    plan.kernelStealthActive -> R.string.compat_kernel_stealth_active_help
                    settings.kernelStealthTunnelEnabled &&
                        (settings.detectionMode == CompatDetectionMode.SHIZUKU_ONLY ||
                            settings.detectionMode == CompatDetectionMode.ACCESSIBILITY_ONLY) ->
                        R.string.compat_kernel_stealth_mode_disabled
                    !caps.rootAvailable -> R.string.compat_kernel_stealth_need_root
                    !caps.kernelWireGuardAvailable -> R.string.compat_kernel_stealth_unsupported
                    !settings.enabled || !settings.kernelStealthTunnelEnabled ->
                        R.string.compat_kernel_stealth_off_help
                    else -> R.string.compat_kernel_stealth_standby_help
                }
            SurfaceRow(
                leading = { Icon(Icons.Outlined.Security, null) },
                title =
                    if (plan.kernelStealthActive) {
                        stringResource(R.string.compat_kernel_stealth_active_title)
                    } else if (kernelReady) {
                        stringResource(
                            R.string.compat_kernel_stealth_ready_title,
                            settings.kernelInterfaceName,
                        )
                    } else {
                        stringResource(R.string.compat_kernel_stealth_unavailable_title)
                    },
                description = { DescriptionText(stringResource(kernelHelp)) },
                onClick = { viewModel.refresh() },
            )
            CompatSwitch(
                stringResource(R.string.compat_kernel_stealth_enable),
                settings.kernelStealthTunnelEnabled,
                Icons.Outlined.Security,
            ) {
                viewModel.update { current -> current.copy(kernelStealthTunnelEnabled = it) }
            }
            SurfaceRow(
                leading = { Icon(Icons.Outlined.Settings, null) },
                title = stringResource(R.string.compat_kernel_interface_name),
                description = {
                    DescriptionText(
                        stringResource(
                            R.string.compat_kernel_interface_detail,
                            settings.kernelInterfaceName,
                        ),
                    )
                },
                enabled = settings.kernelStealthTunnelEnabled,
                onClick = { sheet = "kernel_iface" },
            )
            val protectionMessage =
                when {
                    changeFailed || protection == GuardStatus.ERROR -> R.string.app_guard_error
                    protection == GuardStatus.HELD -> R.string.app_guard_held
                    protection == GuardStatus.ACTIVE -> R.string.app_guard_active
                    settings.protectSelectedApps -> R.string.app_guard_pending
                    else -> R.string.app_guard_detail
                }
            val canChange =
                settings.kernelStealthTunnelEnabled ||
                    settings.protectSelectedApps ||
                    protection != GuardStatus.OFF
            SurfaceRow(
                leading = { Icon(Icons.Outlined.Security, null) },
                title = stringResource(R.string.app_guard_title),
                description = { DescriptionText(stringResource(protectionMessage)) },
                enabled = canChange,
                onClick = { viewModel.updateProtection(!settings.protectSelectedApps) },
                trailing = {
                    ThemedSwitch(
                        checked = settings.protectSelectedApps,
                        onClick = { viewModel.updateProtection(it) },
                        enabled = canChange,
                    )
                },
            )
            if (protection == GuardStatus.HELD || protection == GuardStatus.ERROR || changeFailed) {
                SurfaceRow(
                    title = stringResource(R.string.app_guard_release),
                    onClick = { viewModel.updateProtection(false) },
                )
            }
            val dnsGuardTitle =
                when {
                    dnsGuard.busy -> stringResource(R.string.dns_guard_updating)
                    dnsGuard.issue == DnsGuardIssue.NOT_EXECUTABLE ->
                        stringResource(R.string.dns_guard_permission_title)
                    dnsGuard.issue != null -> stringResource(R.string.dns_guard_unready_title)
                    dnsGuard.actionFailed -> stringResource(R.string.dns_guard_action_failed)
                    !dnsGuard.probed -> stringResource(R.string.dns_guard_checking)
                    dnsGuard.rootUnavailable -> stringResource(R.string.dns_guard_need_root_title)
                    !dnsGuard.installed -> stringResource(R.string.dns_guard_not_installed_title)
                    dnsGuard.active ->
                        stringResource(
                            R.string.dns_guard_active_title,
                            dnsGuard.wgIface.ifEmpty { settings.kernelInterfaceName },
                            dnsGuard.upstreamDns.ifEmpty { "-" },
                        )
                    dnsGuard.running -> stringResource(R.string.dns_guard_standby_title)
                    else -> stringResource(R.string.dns_guard_stopped_title)
                }
            val dnsGuardDetail =
                when {
                    dnsGuard.issue == DnsGuardIssue.NOT_EXECUTABLE ->
                        stringResource(R.string.dns_guard_permission_detail)
                    dnsGuard.issue != null -> stringResource(R.string.dns_guard_unready_detail)
                    dnsGuard.actionFailed -> stringResource(R.string.dns_guard_action_failed_detail)
                    dnsGuard.rootUnavailable -> stringResource(R.string.dns_guard_need_root_detail)
                    !dnsGuard.probed -> stringResource(R.string.dns_guard_checking_detail)
                    !dnsGuard.installed -> stringResource(R.string.dns_guard_not_installed_detail)
                    dnsGuard.active ->
                        stringResource(
                            R.string.dns_guard_active_detail,
                            dnsGuard.managedUidRanges,
                            dnsGuard.tunneledQueries,
                            dnsGuard.failClosedQueries,
                            dnsGuard.errors,
                        )
                    dnsGuard.running -> stringResource(R.string.dns_guard_standby_detail)
                    else -> stringResource(R.string.dns_guard_stopped_detail)
                }
            SurfaceRow(
                leading = { Icon(Icons.Outlined.Dns, null) },
                title = dnsGuardTitle,
                description = { DescriptionText(dnsGuardDetail) },
                enabled = !dnsGuard.busy,
                onClick = { viewModel.refreshDnsGuard() },
            )
            if (dnsGuard.installed) {
                SurfaceRow(
                    leading = { Icon(Icons.Outlined.Dns, null) },
                    title = stringResource(R.string.dns_guard_enable_title),
                    description = {
                        DescriptionText(
                            stringResource(
                                R.string.dns_guard_enable_detail,
                                dnsGuard.version.ifEmpty { "v1" },
                            ),
                        )
                    },
                    enabled = !dnsGuard.busy,
                    onClick = { viewModel.setDnsGuardRunning(!dnsGuard.running) },
                    trailing = {
                        ThemedSwitch(
                            checked = dnsGuard.running,
                            onClick = { viewModel.setDnsGuardRunning(it) },
                            enabled = !dnsGuard.busy,
                        )
                    },
                )
                SurfaceRow(
                    leading = { Icon(Icons.Outlined.Security, null) },
                    title = stringResource(R.string.dns_guard_fail_closed_title),
                    description = {
                        DescriptionText(stringResource(R.string.dns_guard_fail_closed_detail))
                    },
                    enabled = !dnsGuard.busy,
                    onClick = {
                        viewModel.updateDnsGuardConfig(
                            !dnsGuard.failClosed,
                            dnsGuard.blockDohBypass,
                        )
                    },
                    trailing = {
                        ThemedSwitch(
                            checked = dnsGuard.failClosed,
                            onClick = {
                                viewModel.updateDnsGuardConfig(it, dnsGuard.blockDohBypass)
                            },
                            enabled = !dnsGuard.busy,
                        )
                    },
                )
                SurfaceRow(
                    leading = { Icon(Icons.Outlined.Security, null) },
                    title = stringResource(R.string.dns_guard_block_doh_title),
                    description = {
                        DescriptionText(stringResource(R.string.dns_guard_block_doh_detail))
                    },
                    enabled = !dnsGuard.busy,
                    onClick = {
                        viewModel.updateDnsGuardConfig(
                            dnsGuard.failClosed,
                            !dnsGuard.blockDohBypass,
                        )
                    },
                    trailing = {
                        ThemedSwitch(
                            checked = dnsGuard.blockDohBypass,
                            onClick = { viewModel.updateDnsGuardConfig(dnsGuard.failClosed, it) },
                            enabled = !dnsGuard.busy,
                        )
                    },
                )
            }
        }
        item {
            GroupLabel(
                stringResource(R.string.compat_continuous),
                Modifier.padding(horizontal = 16.dp),
            )
            val framework = caps.xposedStatus
            val frameworkHelp =
                when {
                    framework.issue == XposedConnectionIssue.UNSUPPORTED ->
                        R.string.compat_xposed_unsupported
                    framework.issue == XposedConnectionIssue.SYNC_FAILED ->
                        R.string.compat_xposed_sync_failed
                    !framework.isActive -> R.string.compat_xposed_help
                    !settings.enabled || !settings.xposedCompatEnabled ->
                        R.string.compat_xposed_switch_off
                    settings.detectionMode == CompatDetectionMode.SHIZUKU_ONLY ||
                        settings.detectionMode == CompatDetectionMode.ACCESSIBILITY_ONLY ->
                        R.string.compat_xposed_mode_disabled
                    else -> R.string.compat_xposed_scope_help
                }
            SurfaceRow(
                leading = { Icon(Icons.Outlined.Extension, null) },
                title =
                    when {
                        framework.isActive ->
                            stringResource(
                                R.string.compat_framework_status,
                                framework.frameworkName,
                                framework.apiVersion,
                                framework.scope.size,
                            )
                        framework.issue == XposedConnectionIssue.SYNC_FAILED ->
                            stringResource(R.string.compat_xposed_sync_title)
                        framework.issue == XposedConnectionIssue.UNSUPPORTED ->
                            stringResource(R.string.compat_xposed_unsupported_title)
                        else -> stringResource(R.string.compat_xposed_inactive)
                    },
                description = { DescriptionText(stringResource(frameworkHelp)) },
                onClick = { viewModel.refresh() },
            )
            CompatSwitch(
                stringResource(R.string.compat_continuous),
                settings.xposedCompatEnabled,
                Icons.Outlined.Extension,
            ) {
                viewModel.update { current -> current.copy(xposedCompatEnabled = it) }
            }
            CompatSwitch(
                stringResource(R.string.compat_proxy_props),
                settings.xposedExcludeProxyProps,
                Icons.Outlined.Visibility,
                enabledForChange = settings.xposedCompatEnabled,
            ) {
                viewModel.update { current -> current.copy(xposedExcludeProxyProps = it) }
            }
            SurfaceRow(
                leading = { Icon(Icons.Outlined.Apps, null) },
                title = stringResource(R.string.compat_prefer_continuous_for_all),
                description = {
                    DescriptionText(
                        stringResource(R.string.compat_prefer_continuous_for_all_detail),
                    )
                },
                enabled =
                    settings.appRules.values.any { it.policy != CompatAppPolicy.AUTO_ISOLATE },
                onClick = { viewModel.update { it.preferContinuousForAll() } },
            )
            if (pending.isNotEmpty()) {
                SurfaceRow(
                    title = stringResource(R.string.compat_sync_scope),
                    description = {
                        DescriptionText(stringResource(R.string.compat_pending_count, pending.size))
                    },
                    onClick = { viewModel.requestScopes(pending) },
                )
            }
        }
        item {
            GroupLabel(stringResource(R.string.compat_apps), Modifier.padding(horizontal = 16.dp))
            AppSearchField(query = search, onQueryChange = { search = it })
            CompatSwitch(
                stringResource(R.string.compat_show_system),
                showSystem,
                Icons.Outlined.Apps,
            ) {
                showSystem = it
            }
        }
        items(appRows, key = { it.packageName }) { app ->
            val pkg = app.packageName
            val selected = pkg in settings.appRules
            val toggle = {
                viewModel.update { current ->
                    val rules = current.appRules
                    current.copy(
                        appRules =
                            if (pkg in rules) rules - pkg else rules + (pkg to CompatAppRule()),
                    )
                }
                Unit
            }
            SurfaceRow(
                title = app.name,
                description = {
                    DescriptionText(pkg)
                    plan.effectiveAppModes[pkg]?.let { DescriptionText(stringResource(it.label())) }
                },
                onClick = toggle,
                trailing = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (selected)
                            IconButton(
                                onClick = {
                                    rulePackage = pkg
                                    sheet = "rule"
                                },
                            ) {
                                Icon(
                                    Icons.Outlined.Settings,
                                    contentDescription = stringResource(R.string.compat_rule),
                                )
                            }
                        Checkbox(checked = selected, onCheckedChange = { toggle() })
                    }
                },
            )
        }
    }

    when (sheet) {
        "mode" ->
            CompatOptions(
                stringResource(R.string.compat_permission_mode),
                CompatDetectionMode.entries,
                settings.detectionMode,
                { stringResource(it.label()) },
                { viewModel.update { current -> current.copy(detectionMode = it) } },
                description = { stringResource(it.detail()) },
            ) {
                sheet = null
            }
        "delay" ->
            CompatOptions(
                stringResource(R.string.compat_resume_delay),
                CompatSettings.resumeDelays,
                settings.resumeDelaySeconds,
                { stringResource(R.string.compat_seconds, it) },
                { viewModel.update { current -> current.copy(resumeDelaySeconds = it) } },
            ) {
                sheet = null
            }
        "kernel_iface" ->
            CompatOptions(
                stringResource(R.string.compat_kernel_interface_name),
                CompatSettings.kernelInterfacePresets,
                settings.kernelInterfaceName,
                { it },
                { viewModel.update { current -> current.copy(kernelInterfaceName = it) } },
            ) {
                sheet = null
            }
        "rule" ->
            rulePackage?.let { pkg ->
                val rule = settings.appRules[pkg] ?: return@let
                val options = mutableListOf<SheetOption>()
                for (policy in CompatAppPolicy.entries) {
                    options +=
                        SheetOption(
                            when (policy) {
                                CompatAppPolicy.AUTO_ISOLATE -> Icons.Outlined.Extension
                                CompatAppPolicy.SPLIT_ONLY -> Icons.Outlined.AccountTree
                                CompatAppPolicy.FORCE_PAUSE -> Icons.Outlined.Pause
                            },
                            stringResource(policy.label()),
                            {
                                viewModel.update { current ->
                                    current.updateRule(pkg) { it.copy(policy = policy) }
                                }
                            },
                            selected = rule.policy == policy,
                            description = stringResource(policy.detail()),
                            section =
                                if (policy == CompatAppPolicy.entries.first())
                                    stringResource(R.string.compat_rule_connection)
                                else null,
                        )
                }
                val continuous =
                    plan.effectiveAppModes[pkg] == EffectiveAppMode.KERNEL_STEALTH_BYPASS ||
                        plan.effectiveAppModes[pkg] == EffectiveAppMode.XPOSED_CONTINUOUS_COMPAT ||
                        plan.effectiveAppModes[pkg] == EffectiveAppMode.SPLIT_ONLY_CONTINUOUS
                if (!continuous) {
                    for (guard in PauseBackgroundGuard.entries) {
                        options +=
                            SheetOption(
                                if (guard == PauseBackgroundGuard.FORCE_STOP_BEFORE_RESUME)
                                    Icons.Outlined.RemoveCircleOutline
                                else Icons.Outlined.Timer,
                                stringResource(guard.label()),
                                {
                                    viewModel.update { current ->
                                        current.updateRule(pkg) { it.copy(backgroundGuard = guard) }
                                    }
                                },
                                selected = rule.backgroundGuard == guard,
                                description = stringResource(guard.detail()),
                                section =
                                    if (guard == PauseBackgroundGuard.entries.first())
                                        stringResource(R.string.compat_rule_recovery)
                                    else null,
                            )
                    }
                }
                if (rule.policy != CompatAppPolicy.AUTO_ISOLATE && pkg in caps.xposedStatus.scope) {
                    options +=
                        SheetOption(
                            Icons.Outlined.Settings,
                            stringResource(R.string.compat_remove_scope),
                            { viewModel.removeScope(pkg) },
                        )
                }
                CustomBottomSheet(
                    options,
                    title = ui.packages.firstOrNull { it.packageName == pkg }?.name ?: pkg,
                    onDismiss = { sheet = null },
                )
            }
    }
}

private fun CompatSettings.updateRule(
    pkg: String,
    update: (CompatAppRule) -> CompatAppRule,
): CompatSettings {
    val rule = appRules[pkg] ?: return this
    return copy(appRules = appRules + (pkg to update(rule)))
}

@Composable
private fun PermissionRow(id: Int, icon: ImageVector, available: Boolean, action: () -> Unit) {
    SurfaceRow(
        leading = { Icon(icon, null) },
        title = stringResource(id),
        description = {
            DescriptionText(
                stringResource(
                    if (available) R.string.compat_ready else R.string.compat_unavailable,
                ),
            )
        },
        onClick = action,
    )
}

@Composable
private fun CompatSwitch(
    title: String,
    enabled: Boolean,
    icon: ImageVector,
    enabledForChange: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    SurfaceRow(
        leading = { Icon(icon, null) },
        title = title,
        enabled = enabledForChange,
        onClick = { onChange(!enabled) },
        trailing = {
            ThemedSwitch(
                checked = enabled && enabledForChange,
                onClick = onChange,
                enabled = enabledForChange,
            )
        },
    )
}

@Composable
private fun <T> CompatOptions(
    title: String,
    options: List<T>,
    selected: T,
    label: @Composable (T) -> String,
    onSelect: (T) -> Unit,
    description: @Composable (T) -> String? = { null },
    onDismiss: () -> Unit,
) {
    CustomBottomSheet(
        title = title,
        options =
            options.map { option ->
                SheetOption(
                    Icons.Outlined.Settings,
                    label(option),
                    {
                        onSelect(option)
                        onDismiss()
                    },
                    selected = option == selected,
                    description = description(option),
                )
            },
        onDismiss = onDismiss,
    )
}

private fun CompatDetectionMode.label(): Int =
    when (this) {
        CompatDetectionMode.AUTO_TIERED -> R.string.compat_mode_auto
        CompatDetectionMode.ROOT_ONLY -> R.string.compat_mode_root
        CompatDetectionMode.SHIZUKU_ONLY -> R.string.compat_mode_shizuku
        CompatDetectionMode.ACCESSIBILITY_ONLY -> R.string.compat_mode_accessibility
    }

private fun MonitorTier.label(): Int =
    when (this) {
        MonitorTier.NONE -> R.string.compat_standby
        MonitorTier.ROOT -> R.string.compat_root_monitor
        MonitorTier.SHIZUKU -> R.string.compat_shizuku_monitor
        MonitorTier.ACCESSIBILITY -> R.string.compat_accessibility_monitor
        MonitorTier.UNAVAILABLE -> R.string.compat_unavailable
    }

private fun EffectiveAppMode.label(): Int =
    when (this) {
        EffectiveAppMode.KERNEL_STEALTH_BYPASS -> R.string.compat_effective_kernel_stealth
        EffectiveAppMode.XPOSED_CONTINUOUS_COMPAT -> R.string.compat_effective_continuous
        EffectiveAppMode.SPLIT_ONLY_CONTINUOUS -> R.string.compat_effective_split_only
        EffectiveAppMode.PAUSE_FALLBACK_PENDING_SCOPE -> R.string.compat_effective_pending
        EffectiveAppMode.PAUSE_FORCED -> R.string.compat_effective_forced
        EffectiveAppMode.PAUSE_DEGRADED -> R.string.compat_effective_pause
    }

private fun CompatAppPolicy.label(): Int =
    when (this) {
        CompatAppPolicy.AUTO_ISOLATE -> R.string.compat_policy_auto
        CompatAppPolicy.SPLIT_ONLY -> R.string.compat_policy_split_only
        CompatAppPolicy.FORCE_PAUSE -> R.string.compat_policy_pause
    }

private fun PauseBackgroundGuard.label(): Int =
    when (this) {
        PauseBackgroundGuard.NONE -> R.string.compat_guard_none
        PauseBackgroundGuard.FORCE_STOP_BEFORE_RESUME -> R.string.compat_guard_stop
        PauseBackgroundGuard.HOLD_WHILE_PROCESS_ALIVE -> R.string.compat_guard_hold
    }

private fun CompatDetectionMode.detail(): Int =
    when (this) {
        CompatDetectionMode.AUTO_TIERED -> R.string.compat_mode_auto_detail
        CompatDetectionMode.ROOT_ONLY -> R.string.compat_mode_root_detail
        CompatDetectionMode.SHIZUKU_ONLY -> R.string.compat_mode_shizuku_detail
        CompatDetectionMode.ACCESSIBILITY_ONLY -> R.string.compat_mode_accessibility_detail
    }

private fun CompatAppPolicy.detail(): Int =
    when (this) {
        CompatAppPolicy.AUTO_ISOLATE -> R.string.compat_policy_auto_detail
        CompatAppPolicy.SPLIT_ONLY -> R.string.compat_policy_split_only_detail
        CompatAppPolicy.FORCE_PAUSE -> R.string.compat_policy_pause_detail
    }

private fun PauseBackgroundGuard.detail(): Int =
    when (this) {
        PauseBackgroundGuard.NONE -> R.string.compat_guard_none_detail
        PauseBackgroundGuard.FORCE_STOP_BEFORE_RESUME -> R.string.compat_guard_stop_detail
        PauseBackgroundGuard.HOLD_WHILE_PROCESS_ALIVE -> R.string.compat_guard_hold_detail
    }
