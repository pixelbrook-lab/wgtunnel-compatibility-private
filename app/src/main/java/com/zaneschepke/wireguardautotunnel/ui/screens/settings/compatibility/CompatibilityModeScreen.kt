package com.zaneschepke.wireguardautotunnel.ui.screens.settings.compatibility

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Apps
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.RadioButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.core.compatibility.CompatibilityHandlingMode
import com.zaneschepke.wireguardautotunnel.core.compatibility.CompatibilityPackageParser
import com.zaneschepke.wireguardautotunnel.core.compatibility.CompatibilityReadiness
import com.zaneschepke.wireguardautotunnel.core.compatibility.ForegroundAppAccessibilityService
import com.zaneschepke.wireguardautotunnel.ui.LocalNavController
import com.zaneschepke.wireguardautotunnel.ui.common.button.SurfaceRow
import com.zaneschepke.wireguardautotunnel.ui.common.button.ThemedSwitch
import com.zaneschepke.wireguardautotunnel.ui.common.label.GroupLabel
import com.zaneschepke.wireguardautotunnel.ui.common.text.DescriptionText
import com.zaneschepke.wireguardautotunnel.ui.navigation.Route
import com.zaneschepke.wireguardautotunnel.viewmodel.SettingsViewModel
import com.zaneschepke.wireguardautotunnel.viewmodel.SystemPrivilegeServiceViewModel
import org.koin.androidx.compose.koinViewModel
import org.orbitmvi.orbit.compose.collectAsState

@Composable
fun CompatibilityModeScreen(settingsViewModel: SettingsViewModel = koinViewModel(),
    privilegeViewModel: SystemPrivilegeServiceViewModel = koinViewModel()) {
    val nav = LocalNavController.current
    val settings by settingsViewModel.collectAsState()
    val privilege by privilegeViewModel.state.collectAsStateWithLifecycle()
    val accessibility by ForegroundAppAccessibilityService.isRunning.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { settingsViewModel.refreshShizuku(); privilegeViewModel.refresh() }
    if (settings.isLoading) return
    val count = CompatibilityPackageParser.parse(settings.settings.compatibilityPackages).size
    val smart = settings.compatibilityHandlingMode == CompatibilityHandlingMode.SMART_PAUSE
    val fast = settings.shizukuCompatibility
    val status = CompatibilityReadiness.status(settings.settings.compatibilityModeEnabled, count, smart,
        fast.monitorVerified, fast.monitorRunning, accessibility, privilege.usageAccessGranted)
    val statusText = stringResource(when (status) {
        CompatibilityReadiness.Status.DISABLED -> R.string.ux_compat_disabled
        CompatibilityReadiness.Status.CHOOSE_APPS -> R.string.ux_compat_choose_apps
        CompatibilityReadiness.Status.EXCLUDE_READY -> R.string.ux_compat_exclude_ready
        CompatibilityReadiness.Status.FAST_READY -> R.string.ux_compat_fast_ready
        CompatibilityReadiness.Status.VERIFYING -> R.string.ux_compat_verifying
        CompatibilityReadiness.Status.ACCESSIBILITY -> R.string.ux_compat_accessibility_ready
        CompatibilityReadiness.Status.USAGE_FALLBACK -> R.string.ux_compat_usage_ready
        CompatibilityReadiness.Status.MISSING -> R.string.ux_compat_missing
    })
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        SurfaceRow(title = stringResource(R.string.compatibility_mode),
            description = { DescriptionText(stringResource(R.string.ux_compat_steps)) },
            trailing = { ThemedSwitch(settings.settings.compatibilityModeEnabled, settingsViewModel::setCompatibilityModeEnabled) },
            onClick = { settingsViewModel.setCompatibilityModeEnabled(!settings.settings.compatibilityModeEnabled) })
        SurfaceRow(title = stringResource(R.string.compatibility_apps), leading = { Icon(Icons.Outlined.Apps, null) },
            description = { DescriptionText(if (count == 0) stringResource(R.string.no_compatibility_apps)
                else stringResource(R.string.compatibility_apps_count, count)) },
            onClick = { nav.push(Route.CompatibilityApps) })
        GroupLabel(stringResource(R.string.compatibility_handling_mode), Modifier.padding(horizontal = 16.dp))
        HandlingModeRow(!smart, stringResource(R.string.compatibility_handling_exclude_only),
            stringResource(R.string.compatibility_handling_exclude_only_desc)) {
            settingsViewModel.setCompatibilityHandlingMode(CompatibilityHandlingMode.EXCLUDE_ONLY)
        }
        HandlingModeRow(smart, stringResource(R.string.compatibility_handling_smart),
            stringResource(R.string.compatibility_handling_smart_desc)) {
            settingsViewModel.setCompatibilityHandlingMode(CompatibilityHandlingMode.SMART_PAUSE)
        }
        SurfaceRow(title = stringResource(R.string.ux_compat_status), description = { DescriptionText(statusText) })
        if (smart) {
            SurfaceRow(title = stringResource(R.string.ux_compat_setup), leading = { Icon(Icons.Outlined.Bolt, null) },
                description = { DescriptionText(stringResource(R.string.ux_compat_setup_desc)) },
                enabled = count > 0 && !privilege.permissionBusy && !privilege.authorizationInProgress && !privilege.pairingInProgress,
                onClick = {
                    settingsViewModel.enableCompatibilityPreparation()
                    privilegeViewModel.queueCompatibilitySetup()
                    nav.push(Route.SystemPrivilegeService)
                })
        }
        SurfaceRow(title = stringResource(R.string.ux_advanced), leading = { Icon(Icons.Outlined.Settings, null) },
            description = { DescriptionText(stringResource(R.string.ux_advanced_desc)) },
            onClick = { nav.push(Route.CompatibilityAdvanced) })
    }
}

@Composable
private fun HandlingModeRow(selected: Boolean, title: String, description: String, onClick: () -> Unit) {
    SurfaceRow(title = title, selected = selected, modifier = Modifier.semantics { this.selected = selected; role = Role.RadioButton }, leading = { RadioButton(selected, onClick = null) },
        description = { DescriptionText(description) }, onClick = onClick)
}
