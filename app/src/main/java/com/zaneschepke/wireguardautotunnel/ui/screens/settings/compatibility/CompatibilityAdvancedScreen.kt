package com.zaneschepke.wireguardautotunnel.ui.screens.settings.compatibility

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.DataUsage
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.core.compatibility.CompatibilityExitProtection
import com.zaneschepke.wireguardautotunnel.core.compatibility.CompatibilityHandlingMode
import com.zaneschepke.wireguardautotunnel.core.compatibility.VpnDetectionDiagnostics
import com.zaneschepke.wireguardautotunnel.ui.LocalNavController
import com.zaneschepke.wireguardautotunnel.ui.common.button.SurfaceRow
import com.zaneschepke.wireguardautotunnel.ui.common.button.ThemedSwitch
import com.zaneschepke.wireguardautotunnel.ui.common.label.GroupLabel
import com.zaneschepke.wireguardautotunnel.ui.common.text.DescriptionText
import com.zaneschepke.wireguardautotunnel.ui.navigation.Route
import com.zaneschepke.wireguardautotunnel.viewmodel.SettingsViewModel
import org.koin.androidx.compose.koinViewModel
import org.orbitmvi.orbit.compose.collectAsState

@Composable
fun CompatibilityAdvancedScreen(
    settingsViewModel: SettingsViewModel = koinViewModel(),
) {
    val context = LocalContext.current
    var exitCleanup by remember { mutableStateOf(CompatibilityExitProtection.enabled(context)) }
    val navController = LocalNavController.current
    val settingsState by settingsViewModel.collectAsState()
    var showRestoreDelayDialog by remember { mutableStateOf(false) }
    var showDiagnostics by remember { mutableStateOf(false) }
    var diagnosticRequest by remember { mutableIntStateOf(0) }
    var diagnosticLoading by remember { mutableStateOf(false) }
    var diagnosticSnapshot by remember { mutableStateOf<VpnDetectionDiagnostics.Snapshot?>(null) }

    if (settingsState.isLoading) return

    LaunchedEffect(Unit) { settingsViewModel.refreshShizuku() }
    LaunchedEffect(showDiagnostics, diagnosticRequest) {
        if (showDiagnostics) {
            diagnosticLoading = true
            diagnosticSnapshot = VpnDetectionDiagnostics.capture(context.applicationContext)
            diagnosticLoading = false
        }
    }

    val restoreDelayOptions = listOf(0L, 500L, 1000L, 1500L, 2000L)
    val restoreDelayLabels = listOf(
        stringResource(R.string.restore_delay_off),
        stringResource(R.string.restore_delay_500ms),
        stringResource(R.string.restore_delay_1s),
        stringResource(R.string.restore_delay_1_5s),
        stringResource(R.string.restore_delay_2s),
    )
    val currentDelayMs = settingsState.settings.restoreDelayMs
    val currentDelayIndex = restoreDelayOptions.indexOf(currentDelayMs).coerceAtLeast(0)
    val shizukuState = settingsState.shizukuCompatibility
    val smartPause = settingsState.compatibilityHandlingMode == CompatibilityHandlingMode.SMART_PAUSE
    val shizukuStatus =
        when {
            !smartPause -> stringResource(R.string.shizuku_compat_not_needed_exclude_only)
            !shizukuState.binderAvailable -> stringResource(R.string.shizuku_compat_not_running)
            !shizukuState.permissionGranted -> stringResource(R.string.shizuku_compat_permission_required)
            !shizukuState.activityWatcherGranted -> stringResource(R.string.shizuku_compat_capability_missing)
            shizukuState.monitorVerified ->
                stringResource(R.string.shizuku_compat_monitoring, shizukuState.serverUid ?: -1)
            shizukuState.monitorRunning ->
                stringResource(R.string.shizuku_compat_verifying, shizukuState.serverUid ?: -1)
            else -> stringResource(R.string.shizuku_compat_connected, shizukuState.serverUid ?: -1)
        }

    if (showRestoreDelayDialog) {
        AlertDialog(
            onDismissRequest = { showRestoreDelayDialog = false },
            title = { Text(stringResource(R.string.restore_delay)) },
            text = {
                Column {
                    restoreDelayOptions.forEachIndexed { index, delayMs ->
                        SurfaceRow(
                            leading = {
                                RadioButton(
                                    selected = currentDelayMs == delayMs,
                                    onClick = null,
                                )
                            },
                            title = restoreDelayLabels[index],
                            onClick = {
                                settingsViewModel.setRestoreDelayMs(delayMs)
                                showRestoreDelayDialog = false
                            },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showRestoreDelayDialog = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }

    if (showDiagnostics) {
        AlertDialog(
            onDismissRequest = { showDiagnostics = false },
            title = { Text(stringResource(R.string.compatibility_vpn_diagnostics)) },
            text = {
                if (diagnosticLoading) {
                    CircularProgressIndicator()
                } else {
                    diagnosticSnapshot?.let { snapshot ->
                        Column {
                            DiagnosticLine(
                                stringResource(R.string.compatibility_diag_active_vpn),
                                if (snapshot.activeNetworkIsVpn) "YES" else "NO",
                            )
                            DiagnosticLine(
                                stringResource(R.string.compatibility_diag_visible_vpn),
                                "${snapshot.visibleVpnNetworkCount}/${snapshot.visibleNetworkCount}",
                            )
                            DiagnosticLine(
                                stringResource(R.string.compatibility_diag_transports),
                                snapshot.activeTransports.joinToString().ifBlank { "—" },
                            )
                            DiagnosticLine(
                                stringResource(R.string.compatibility_diag_interfaces),
                                snapshot.vpnLikeInterfaces.joinToString().ifBlank { "—" },
                            )
                            DiagnosticLine(
                                stringResource(R.string.compatibility_diag_dns),
                                snapshot.activeDnsServers.joinToString().ifBlank { "—" },
                            )
                            DiagnosticLine(
                                stringResource(R.string.compatibility_diag_proxy),
                                snapshot.activeProxy ?: "—",
                            )
                            Text(
                                text =
                                    if (
                                        !snapshot.activeNetworkIsVpn &&
                                            snapshot.visibleVpnNetworkCount > 0
                                    ) {
                                        stringResource(R.string.compatibility_diag_all_networks_warning)
                                    } else {
                                        stringResource(R.string.compatibility_diag_note)
                                    },
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(top = 12.dp),
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showDiagnostics = false }) {
                    Text(stringResource(android.R.string.ok))
                }
            },
            dismissButton = {
                TextButton(
                    enabled = !diagnosticLoading,
                    onClick = { diagnosticRequest++ },
                ) {
                    Text(stringResource(R.string.compatibility_diag_refresh))
                }
            },
        )
    }

    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
    ) {
        GroupLabel(
            stringResource(R.string.compatibility_advanced_settings),
            Modifier.padding(horizontal = 16.dp),
        )
        if (smartPause) SurfaceRow(
            title = stringResource(R.string.compatibility_exit_title),
            description = { DescriptionText(stringResource(R.string.compatibility_exit_description)) },
            trailing = { ThemedSwitch(exitCleanup, { enabled ->
                exitCleanup = enabled
                CompatibilityExitProtection.setEnabled(context, enabled)
            }) },
            onClick = {
                exitCleanup = !exitCleanup
                CompatibilityExitProtection.setEnabled(context, exitCleanup)
            },
        )
        SurfaceRow(
            leading = { Icon(Icons.Outlined.Restore, contentDescription = null) },
            title = stringResource(R.string.restore_delay),
            description = {
                DescriptionText(
                    if (smartPause) {
                        restoreDelayLabels[currentDelayIndex]
                    } else {
                        stringResource(R.string.compatibility_restore_delay_not_used)
                    }
                )
            },
            enabled = smartPause,
            onClick = { showRestoreDelayDialog = true },
        )
        SurfaceRow(
            leading = { Icon(Icons.Outlined.AdminPanelSettings, contentDescription = null) },
            trailing = {
                ThemedSwitch(
                    checked = settingsState.settings.shizukuCompatibilityEnabled,
                    onClick = { settingsViewModel.setShizukuCompatibilityEnabled(it) },
                    enabled = smartPause,
                )
            },
            title = stringResource(R.string.shizuku_compat_advanced),
            description = { DescriptionText(shizukuStatus) },
            enabled = smartPause,
            onClick = { settingsViewModel.setShizukuCompatibilityEnabled(!settingsState.settings.shizukuCompatibilityEnabled) },
        )
        SurfaceRow(
            leading = { Icon(Icons.Outlined.AdminPanelSettings, null) },
            title = stringResource(R.string.ux_root_compat),
            description = { DescriptionText(stringResource(R.string.ux_root_compat_desc)) },
            onClick = {
                runCatching { context.startActivity(Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://github.com/okhsunrog/vpnhide"))) }
            },
        )
        SurfaceRow(
            leading = { Icon(Icons.Outlined.DataUsage, contentDescription = null) },
            title = stringResource(R.string.compatibility_vpn_diagnostics),
            description = {
                DescriptionText(stringResource(R.string.compatibility_vpn_diagnostics_desc))
            },
            onClick = {
                showDiagnostics = true
                diagnosticRequest++
            },
        )
    }
}

@Composable
private fun DiagnosticLine(label: String, value: String) {
    Text(text = "$label：$value", style = MaterialTheme.typography.bodyMedium)
}
