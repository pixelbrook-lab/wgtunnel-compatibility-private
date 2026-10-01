package com.zaneschepke.wireguardautotunnel.ui.screens.settings.compatibility

import android.content.pm.PackageManager
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import android.content.Intent
import android.widget.Toast
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.graphics.drawable.toBitmap
import com.zaneschepke.wireguardautotunnel.core.compatibility.CompatibilityModeManager
import com.zaneschepke.wireguardautotunnel.core.compatibility.CompatibilityLaunchActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.viewmodel.SettingsViewModel
import org.koin.androidx.compose.koinViewModel
import org.orbitmvi.orbit.compose.collectAsState

data class AppInfo(
    val packageName: String,
    val appName: String,
)

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CompatibilityAppsScreen(viewModel: SettingsViewModel = koinViewModel()) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var launchApp by remember { mutableStateOf<AppInfo?>(null) }
    val settingsState by viewModel.collectAsState()

    var selectedPackages by remember { mutableStateOf(emptySet<String>()) }

    // Sync selected packages from settings when settings change
    LaunchedEffect(settingsState.settings.compatibilityPackages) {
        val packages = try {
            org.json.JSONArray(settingsState.settings.compatibilityPackages)
                .let { arr -> (0 until arr.length()).map { arr.getString(it) }.toSet() }
        } catch (e: Exception) {
            emptySet()
        }
        if (packages != selectedPackages) {
            selectedPackages = packages
        }
    }

    var searchQuery by remember { mutableStateOf("") }

    var installedApps by remember { mutableStateOf(emptyList<AppInfo>()) }
    LaunchedEffect(Unit) {
        installedApps = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val packages = pm.getInstalledApplications(PackageManager.GET_META_DATA)
        packages
            .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
            .map { appInfo ->
                AppInfo(
                    packageName = appInfo.packageName,
                    appName = pm.getApplicationLabel(appInfo).toString(),
                )
            }
            .sortedBy { it.appName.lowercase() }
    }
    }

    launchApp?.let { app ->
        AlertDialog(onDismissRequest = { launchApp = null },
            title = { Text(app.appName) },
            text = { Text(stringResource(R.string.ux_launch_desc)) },
            confirmButton = {
                TextButton(onClick = {
                    launchApp = null
                    scope.launch {
                        val intent = context.packageManager.getLaunchIntentForPackage(app.packageName)
                        val opened = intent != null && runCatching {
                            CompatibilityModeManager.launchAfterVpnPause(app.packageName) { context.startActivity(intent) }
                        }.getOrDefault(false)
                        if (!opened) Toast.makeText(context, R.string.ux_launch_failed, Toast.LENGTH_LONG).show()
                    }
                }) { Text(stringResource(R.string.ux_launch_compat)) }
            }, dismissButton = {
                Column {
                    TextButton(onClick = {
                        launchApp = null
                        val requested = runCatching {
                            val shortcut = ShortcutInfoCompat.Builder(context, "compat_${app.packageName}")
                                .setShortLabel(app.appName)
                                .setIcon(IconCompat.createWithBitmap(context.packageManager.getApplicationIcon(app.packageName).toBitmap(96, 96)))
                                .setIntent(Intent(context, CompatibilityLaunchActivity::class.java)
                                    .setAction(Intent.ACTION_VIEW).putExtra(CompatibilityLaunchActivity.EXTRA_PACKAGE, app.packageName))
                                .build()
                            ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
                        }.getOrDefault(false)
                        if (!requested) Toast.makeText(context, R.string.ux_shortcut_failed, Toast.LENGTH_LONG).show()
                    }) { Text(stringResource(R.string.ux_launch_shortcut)) }
                    TextButton(onClick = { launchApp = null }) { Text(stringResource(android.R.string.cancel)) }
                }
            })
    }

    val filteredApps =
        installedApps.filter { app ->
            searchQuery.isEmpty() ||
                app.appName.contains(searchQuery, ignoreCase = true) ||
                app.packageName.contains(searchQuery, ignoreCase = true)
        }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = stringResource(R.string.select_compatibility_apps),
            style = MaterialTheme.typography.headlineSmall,
        )

        Text(stringResource(R.string.ux_launch_desc), style = MaterialTheme.typography.bodySmall)

        TextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier.fillMaxWidth(),
            placeholder = { Text(stringResource(R.string.search)) },
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
            singleLine = true,
        )

        LazyColumn(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            items(filteredApps, key = { it.packageName }) { app ->
                val isSelected = app.packageName in selectedPackages
                Row(
                    modifier =
                        Modifier.fillMaxWidth()
                            .combinedClickable(onLongClick = { if (isSelected) launchApp = app }, onClick = {
                                val newPackages =
                                    if (isSelected) {
                                        selectedPackages - app.packageName
                                    } else {
                                        selectedPackages + app.packageName
                                    }
                                selectedPackages = newPackages
                                viewModel.setCompatibilityPackages(
                                    org.json.JSONArray(newPackages.toList()).toString()
                                )
                            })
                            .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Checkbox(
                        checked = isSelected,
                        onCheckedChange = { checked ->
                            val newPackages =
                                if (!checked) {
                                    selectedPackages - app.packageName
                                } else {
                                    selectedPackages + app.packageName
                                }
                            selectedPackages = newPackages
                            viewModel.setCompatibilityPackages(
                                org.json.JSONArray(newPackages.toList()).toString()
                            )
                        },
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = app.appName,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                        Text(
                            text = app.packageName,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.outline,
                        )
                    }
                }
            }
        }

        if (selectedPackages.isEmpty()) {
            Text(
                text = stringResource(R.string.no_compatibility_apps),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
        }
    }
}
