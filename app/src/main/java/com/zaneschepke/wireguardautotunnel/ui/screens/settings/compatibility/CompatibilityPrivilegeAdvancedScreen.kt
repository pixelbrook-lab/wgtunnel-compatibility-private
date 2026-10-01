package com.zaneschepke.wireguardautotunnel.ui.screens.settings.compatibility

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.core.compatibility.CompatibilityHandlingMode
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
fun CompatibilityPrivilegeAdvancedScreen(
    settingsViewModel: SettingsViewModel = koinViewModel(),
) {
    val navController = LocalNavController.current
    val settingsState by settingsViewModel.collectAsState()

    LaunchedEffect(Unit) { settingsViewModel.refreshShizuku() }
    if (settingsState.isLoading) return

    val smartPause = settingsState.compatibilityHandlingMode == CompatibilityHandlingMode.SMART_PAUSE
    val privilege = settingsState.shizukuCompatibility
    val status =
        when {
            !smartPause -> stringResource(R.string.shizuku_compat_not_needed_exclude_only)
            !privilege.binderAvailable -> stringResource(R.string.shizuku_compat_not_running)
            !privilege.permissionGranted -> stringResource(R.string.shizuku_compat_permission_required)
            !privilege.activityWatcherGranted -> stringResource(R.string.shizuku_compat_capability_missing)
            privilege.monitorVerified ->
                stringResource(R.string.shizuku_compat_monitoring, privilege.serverUid ?: -1)
            privilege.monitorRunning ->
                stringResource(R.string.shizuku_compat_verifying, privilege.serverUid ?: -1)
            else -> stringResource(R.string.shizuku_compat_connected, privilege.serverUid ?: -1)
        }

    Column(modifier = Modifier.fillMaxSize()) {
        GroupLabel(
            stringResource(R.string.shizuku_compat_advanced),
            Modifier.padding(horizontal = 16.dp),
        )
        SurfaceRow(
            leading = { Icon(Icons.Outlined.Bolt, contentDescription = null) },
            trailing = {
                ThemedSwitch(
                    checked = settingsState.settings.shizukuCompatibilityEnabled,
                    onClick = { settingsViewModel.setShizukuCompatibilityEnabled(it) },
                    enabled = smartPause && privilege.ready,
                )
            },
            title = stringResource(R.string.shizuku_compat_advanced),
            description = { DescriptionText(status) },
            enabled = smartPause,
            onClick = {
                if (!settingsState.settings.shizukuCompatibilityEnabled) {
                    settingsViewModel.setShizukuCompatibilityEnabled(true)
                }
            },
        )
        SurfaceRow(
            leading = { Icon(Icons.Outlined.AdminPanelSettings, contentDescription = null) },
            title = stringResource(R.string.system_privilege_service),
            description = {
                DescriptionText(stringResource(R.string.system_privilege_service_compact_desc))
            },
            onClick = { navController.push(Route.SystemPrivilegeService) },
        )
    }
}
