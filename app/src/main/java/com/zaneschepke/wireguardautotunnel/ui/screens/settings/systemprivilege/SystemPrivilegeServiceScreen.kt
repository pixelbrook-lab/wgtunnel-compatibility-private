package com.zaneschepke.wireguardautotunnel.ui.screens.settings.systemprivilege

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.BatterySaver
import androidx.compose.material.icons.outlined.CloudOff
import androidx.compose.material.icons.outlined.NotificationsActive
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.SettingsEthernet
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zaneschepke.wireguardautotunnel.ui.LocalNavController
import com.zaneschepke.wireguardautotunnel.ui.navigation.Route
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.core.compatibility.SystemPrivilegeServiceManager
import com.zaneschepke.wireguardautotunnel.ui.common.button.SurfaceRow
import com.zaneschepke.wireguardautotunnel.ui.common.button.ThemedSwitch
import com.zaneschepke.wireguardautotunnel.ui.common.label.GroupLabel
import com.zaneschepke.wireguardautotunnel.ui.common.text.DescriptionText
import com.zaneschepke.wireguardautotunnel.util.permission.LocalNetworkPermissionHelper
import com.zaneschepke.wireguardautotunnel.viewmodel.SystemPrivilegeServiceViewModel
import org.koin.androidx.compose.koinViewModel

@Composable
fun SystemPrivilegeServiceScreen(
    viewModel: SystemPrivilegeServiceViewModel = koinViewModel(),
) {
    val nav = LocalNavController.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    var showCodeDialog by remember { mutableStateOf(false) }
    var showManualPairDialog by remember { mutableStateOf(false) }
    var showMaintenance by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        viewModel.refresh()
        if (state.setupPending) viewModel.requestOneTapAuthorization()
    }
    LaunchedEffect(state.pairingAwaitingCode, state.manualPairingSuggested, state.pairingOverlayVisible) {
        if (state.pairingAwaitingCode && state.manualPairingSuggested && !state.pairingOverlayVisible) {
            showCodeDialog = true
        }
    }

    DisposableEffect(lifecycleOwner) {
        val observer =
            LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    viewModel.onPairingUiResumed()
                    viewModel.refresh()
                    viewModel.continueOneTapAuthorization()
                }
            }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val localNetworkPermissionLauncher =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) viewModel.requestOneTapAuthorization() else viewModel.cancelCompatibilitySetup()
        }

    LaunchedEffect(state.needsLocalNetworkPermission) {
        if (state.needsLocalNetworkPermission) {
            localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
        }
    }

    if (showCodeDialog && state.pairingAwaitingCode) {
        WirelessDebugCodeDialog(
            pairingPort = state.pairingPort ?: state.savedPairingPort,
            inProgress = state.pairingInProgress,
            onDismiss = {
                if (!state.pairingInProgress) {
                    showCodeDialog = false
                    viewModel.cancelCompatibilitySetup()
                }
            },
            onPair = { port, code ->
                viewModel.submitDiscoveredPairingCode(port, code)
                showCodeDialog = false
            },
        )
    }

    if (showManualPairDialog) {
        WirelessDebugManualPairDialog(
            pairingPort = state.savedPairingPort ?: state.pairingPort,
            inProgress = state.pairingInProgress,
            onDismiss = { if (!state.pairingInProgress) showManualPairDialog = false },
            onPair = { port, code ->
                viewModel.pairWirelessDebugging(port, code)
                showManualPairDialog = false
            },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        SurfaceRow(
            leading = { Icon(Icons.Outlined.AdminPanelSettings, null) },
            title = stringResource(R.string.embedded_title),
            description = { DescriptionText(stringResource(R.string.embedded_menu_description)) },
            onClick = { context.startActivity(Intent(context, com.zaneschepke.wireguardautotunnel.core.shizukuserver.ShizukuManagerActivity::class.java)) },
        )
        GroupLabel(stringResource(R.string.system_privilege_status), Modifier.padding(horizontal = 16.dp))
        SurfaceRow(
            leading = { Icon(Icons.Outlined.AdminPanelSettings, null) },
            title = stringResource(if (state.commandReady) R.string.ux_permission_ready else R.string.ux_permission_connect),
            description = { DescriptionText(state.lastAction ?: stringResource(R.string.ux_authorization_initial)) },
            onClick = { viewModel.refresh() },
        )
        SurfaceRow(
            leading = { Icon(Icons.Outlined.Security, null) },
            title = stringResource(if (state.authorizationInProgress || state.permissionBusy || state.pairingInProgress)
                R.string.ux_authorizing else R.string.ux_one_tap_authorize),
            description = { DescriptionText(stringResource(R.string.ux_one_tap_authorize_desc)) },
            enabled = !state.authorizationInProgress && !state.permissionBusy && !state.pairingInProgress,
            onClick = { viewModel.requestOneTapAuthorization() },
        )
        DescriptionText(stringResource(R.string.ux_authorization_initial), Modifier.padding(horizontal = 16.dp))
        if (state.setupPending || state.pairingDiscoveryActive || state.pairingAwaitingCode) {
            TextButton(onClick = { viewModel.cancelCompatibilitySetup() }) { Text(stringResource(android.R.string.cancel)) }
        }
        state.permissionResult?.let {
            GroupLabel(stringResource(R.string.ux_permission_result), Modifier.padding(horizontal = 16.dp))
            Text(it, Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodyMedium)
        }
        SurfaceRow(
            leading = { Icon(Icons.Outlined.AdminPanelSettings, null) },
            title = stringResource(R.string.ux_permissions),
            description = { DescriptionText(stringResource(R.string.ux_permissions_desc)) },
            onClick = { nav.push(Route.OtherAppPermissions) },
        )
        SurfaceRow(
            leading = { Icon(Icons.Outlined.SettingsEthernet, null) },
            title = stringResource(R.string.ux_advanced),
            description = { DescriptionText(stringResource(R.string.system_privilege_more_desc)) },
            trailing = { Icon(if (showMaintenance) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, null) },
            onClick = { showMaintenance = !showMaintenance },
        )
        if (showMaintenance) {
            SurfaceRow(leading = { Icon(Icons.Outlined.Refresh, null) },
                title = stringResource(R.string.system_privilege_connect),
                onClick = { viewModel.requestConnection() })
        Column {
            GroupLabel(
                stringResource(R.string.system_privilege_recovery),
                Modifier.padding(horizontal = 16.dp),
            )
            SurfaceRow(
                leading = { Icon(Icons.Outlined.RestartAlt, null) },
                title = stringResource(R.string.system_privilege_boot_recovery),
                description = {
                    DescriptionText(stringResource(R.string.system_privilege_boot_recovery_desc))
                },
                trailing = {
                    ThemedSwitch(
                        state.bootRecoveryEnabled,
                        { viewModel.setBootRecoveryEnabled(it) },
                    )
                },
                onClick = { viewModel.setBootRecoveryEnabled(!state.bootRecoveryEnabled) },
            )
            SurfaceRow(
                leading = { Icon(Icons.Outlined.NotificationsActive, null) },
                title = stringResource(R.string.system_privilege_watchdog),
                description = {
                    DescriptionText(stringResource(R.string.system_privilege_watchdog_desc))
                },
                trailing = {
                    ThemedSwitch(state.watchdogEnabled, { viewModel.setWatchdogEnabled(it) })
                },
                onClick = { viewModel.setWatchdogEnabled(!state.watchdogEnabled) },
            )
            SurfaceRow(
                leading = { Icon(Icons.Outlined.CloudOff, null) },
                title = stringResource(R.string.system_privilege_offline_persistence),
                description = {
                    DescriptionText(
                        stringResource(
                            R.string.system_privilege_offline_persistence_desc,
                            state.tcpPort,
                        )
                    )
                },
                trailing = {
                    ThemedSwitch(
                        state.offlinePersistenceEnabled,
                        { viewModel.setOfflinePersistenceEnabled(it) },
                    )
                },
                onClick = {
                    viewModel.setOfflinePersistenceEnabled(!state.offlinePersistenceEnabled)
                },
            )
        }

                SurfaceRow(
                    leading = { Icon(Icons.Outlined.SettingsEthernet, null) },
                    title = stringResource(R.string.system_privilege_pair_manual),
                    description = {
                        val savedPairingPort = state.savedPairingPort
                        DescriptionText(
                            if (savedPairingPort != null) {
                                stringResource(
                                    R.string.system_privilege_pair_manual_saved_desc,
                                    savedPairingPort,
                                )
                            } else {
                                stringResource(R.string.system_privilege_pair_manual_desc)
                            }
                        )
                    },
                    onClick = { showManualPairDialog = true },
                )
                SurfaceRow(
                    leading = { Icon(Icons.Outlined.AdminPanelSettings, null) },
                    title = stringResource(R.string.system_privilege_root_start),
                    description = {
                        DescriptionText(stringResource(R.string.system_privilege_root_start_desc))
                    },
                    onClick = { viewModel.requestRootConnection() },
                )
                SurfaceRow(
                    leading = { Icon(Icons.Outlined.Refresh, null) },
                    title = stringResource(R.string.system_privilege_refresh),
                    description = {
                        DescriptionText(stringResource(R.string.system_privilege_refresh_desc))
                    },
                    onClick = { viewModel.refresh() },
                )
                SurfaceRow(
                    leading = { Icon(Icons.Outlined.Warning, null) },
                    title = stringResource(R.string.system_privilege_offline_warning),
                    description = {
                        DescriptionText(stringResource(R.string.system_privilege_offline_warning_desc))
                    },
                    enabled = false,
                    onClick = {},
                )
                SurfaceRow(
                    leading = { Icon(Icons.Outlined.SettingsEthernet, null) },
                    title = stringResource(R.string.system_privilege_check_tcp),
                    description = {
                        DescriptionText(
                            stringResource(R.string.system_privilege_check_tcp_desc, state.tcpPort)
                        )
                    },
                    enabled = state.ready,
                    onClick = { viewModel.checkOfflineRecovery() },
                )
                SurfaceRow(
                    leading = { Icon(Icons.Outlined.Warning, null) },
                    title = stringResource(R.string.system_privilege_manual_recovery),
                    description = {
                        DescriptionText(stringResource(R.string.system_privilege_manual_recovery_desc))
                    },
                    onClick = { viewModel.notifyManualRecovery() },
                )
                SurfaceRow(
                    leading = { Icon(Icons.Outlined.Security, null) },
                    title = stringResource(R.string.system_privilege_wireless_debugging),
                    description = {
                        DescriptionText(stringResource(R.string.system_privilege_wireless_debugging_desc))
                    },
                    onClick = {
                        val intent = Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                        runCatching { context.startActivity(intent) }
                            .onFailure { context.startActivity(Intent(Settings.ACTION_SETTINGS)) }
                    },
                )
        }
    }
}

@Composable
private fun WirelessDebugCodeDialog(
    pairingPort: Int?,
    inProgress: Boolean,
    onDismiss: () -> Unit,
    onPair: (Int, String) -> Unit,
) {
    var port by remember(pairingPort) { mutableStateOf(pairingPort?.toString().orEmpty()) }
    var code by remember { mutableStateOf("") }
    val parsedPort = port.toIntOrNull()
    val valid =
        parsedPort != null &&
            parsedPort in 1..65535 &&
            code.length == 6 &&
            code.all(Char::isDigit)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.system_privilege_pair_code_only_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.system_privilege_pair_code_editable_desc))
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter(Char::isDigit).take(5) },
                    label = { Text(stringResource(R.string.system_privilege_pair_port_editable)) },
                    supportingText = {
                        Text(stringResource(R.string.system_privilege_pair_port_saved_hint))
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.filter(Char::isDigit).take(6) },
                    label = { Text(stringResource(R.string.system_privilege_pair_code)) },
                    placeholder = { Text(stringResource(R.string.system_privilege_pair_code_hint)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid && !inProgress,
                onClick = { onPair(parsedPort!!, code) },
            ) {
                Text(stringResource(R.string.system_privilege_pair_confirm))
            }
        },
        dismissButton = {
            TextButton(enabled = !inProgress, onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}

@Composable
private fun WirelessDebugManualPairDialog(
    pairingPort: Int?,
    inProgress: Boolean,
    onDismiss: () -> Unit,
    onPair: (Int, String) -> Unit,
) {
    var port by remember(pairingPort) { mutableStateOf(pairingPort?.toString().orEmpty()) }
    var code by remember { mutableStateOf("") }
    val parsedPort = port.toIntOrNull()
    val valid =
        parsedPort != null &&
            parsedPort in 1..65535 &&
            code.length == 6 &&
            code.all(Char::isDigit)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.system_privilege_pair_manual)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.system_privilege_pair_manual_help))
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.filter(Char::isDigit).take(5) },
                    label = { Text(stringResource(R.string.system_privilege_pair_port)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
                OutlinedTextField(
                    value = code,
                    onValueChange = { code = it.filter(Char::isDigit).take(6) },
                    label = { Text(stringResource(R.string.system_privilege_pair_code)) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = valid && !inProgress,
                onClick = { onPair(parsedPort!!, code) },
            ) {
                Text(stringResource(R.string.system_privilege_pair_confirm))
            }
        },
        dismissButton = {
            TextButton(enabled = !inProgress, onClick = onDismiss) {
                Text(stringResource(android.R.string.cancel))
            }
        },
    )
}
