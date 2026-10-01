package com.zaneschepke.wireguardautotunnel.ui.screens.settings.debug

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.zaneschepke.wireguardautotunnel.core.compatibility.ForegroundAppDetector
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.viewmodel.SettingsViewModel
import org.koin.androidx.compose.koinViewModel
import org.orbitmvi.orbit.compose.collectAsState

@Composable
fun DebugScreen(viewModel: SettingsViewModel = koinViewModel()) {
    val context = LocalContext.current
    val settingsState by viewModel.collectAsState()

    // Check UsageStats permission
    val hasUsageStatsPermission = remember {
        try {
            ForegroundAppDetector(context).hasUsageStatsPermission()
        } catch (e: Exception) {
            false
        }
    }

    Column(
        modifier =
            Modifier.fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text(
            text = stringResource(R.string.debug),
            style = MaterialTheme.typography.headlineSmall,
        )

        Card(
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = stringResource(R.string.app_state),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = "VPN Mode: ${settingsState.settings.tunnelMode}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Hide from Recents: ${settingsState.settings.hideFromRecents}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Compatibility Mode: ${settingsState.settings.compatibilityModeEnabled}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Compatibility Handling: ${settingsState.compatibilityHandlingMode}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Restore Delay: ${settingsState.settings.restoreDelayMs}ms",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Screen Recording Security: ${settingsState.settings.screenRecordingSecurityEnabled}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Always On VPN: ${settingsState.settings.isAlwaysOnVpnEnabled}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Remote Control: ${settingsState.settings.isRemoteControlEnabled}",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = stringResource(R.string.tunnel_monitoring),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = "Tunnel Active: ${settingsState.tunnelActive}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Global Tunnel Config: ${settingsState.globalTunnelConfig?.name ?: "None"}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    text = "Tunnels Count: ${settingsState.tunnels.size}",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
        }

        Card(
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text(
                    text = "Compatibility Mode Debug",
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = "Usage Stats Permission: ${if (hasUsageStatsPermission) "GRANTED" else "NOT GRANTED"}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (hasUsageStatsPermission) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
                Text(
                    text = "Compatibility Packages",
                    style = MaterialTheme.typography.titleMedium,
                )
                val packages =
                    try {
                        org.json.JSONArray(settingsState.settings.compatibilityPackages)
                            .let { arr -> (0 until arr.length()).map { arr.getString(it) } }
                    } catch (e: Exception) {
                        emptyList()
                    }
                if (packages.isEmpty()) {
                    Text(
                        text = stringResource(R.string.no_compatibility_apps),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.outline,
                    )
                } else {
                    packages.forEach { pkg ->
                        Text(
                            text = pkg,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
            }
        }
    }
}
