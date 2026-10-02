package com.zaneschepke.wireguardautotunnel.ui.screens.settings.systemprivilege

import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.core.compatibility.PermissionCommandPolicy
import com.zaneschepke.wireguardautotunnel.ui.LocalNavController
import com.zaneschepke.wireguardautotunnel.ui.common.text.DescriptionText
import com.zaneschepke.wireguardautotunnel.ui.common.button.SurfaceRow
import com.zaneschepke.wireguardautotunnel.ui.navigation.Route
import com.zaneschepke.wireguardautotunnel.viewmodel.SystemPrivilegeServiceViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.koin.androidx.compose.koinViewModel

private data class PermissionApp(val packageName: String, val label: String)
private data class PermissionChoice(val request: PermissionCommandPolicy.Request, val label: String)

@Composable
fun OtherAppPermissionsScreen(viewModel: SystemPrivilegeServiceViewModel = koinViewModel()) {
    val context = LocalContext.current
    val nav = LocalNavController.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    var apps by remember { mutableStateOf<List<PermissionApp>?>(null) }
    var selectedPackage by rememberSaveable { mutableStateOf("") }
    var selectedPermission by rememberSaveable { mutableStateOf("") }
    var search by rememberSaveable { mutableStateOf("") }
    var showApps by remember { mutableStateOf(false) }
    var showPermissions by remember { mutableStateOf(false) }
    var choices by remember { mutableStateOf(emptyList<PermissionChoice>()) }
    var confirmation by remember { mutableStateOf<Boolean?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    val usageLabel = stringResource(R.string.ux_permission_usage)
    val overlayLabel = stringResource(R.string.ux_permission_overlay)
    val batteryLabel = stringResource(R.string.ux_permission_battery)
    fun id(choice: PermissionChoice) = choice.request.kind.name + ":" + choice.request.permission.orEmpty()
    val selectedApp = apps?.firstOrNull { it.packageName == selectedPackage }
    val selected = choices.firstOrNull { id(it) == selectedPermission }

    LaunchedEffect(Unit) {
        viewModel.refresh()
        apps = withContext(Dispatchers.IO) {
            runCatching {
                val pm = context.packageManager
                pm.getInstalledApplications(0).filter { it.packageName != context.packageName }
                    .map { PermissionApp(it.packageName, pm.getApplicationLabel(it).toString()) }
                    .sortedBy { it.label.lowercase() }
            }.getOrElse { loadError = it.message; emptyList() }
        }
    }
    LaunchedEffect(selectedPackage, usageLabel, overlayLabel, batteryLabel) {
        choices = emptyList()
        if (selectedPackage.isBlank()) return@LaunchedEffect
        choices = withContext(Dispatchers.IO) {
            runCatching {
                val pm = context.packageManager
                val permissions = pm.getPackageInfo(selectedPackage, PackageManager.GET_PERMISSIONS)
                    .requestedPermissions.orEmpty().toSet()
                buildList {
                    permissions.sorted().forEach { name ->
                        val info = runCatching { pm.getPermissionInfo(name, 0) }.getOrNull() ?: return@forEach
                        if ((info.protectionLevel and PermissionInfo.PROTECTION_MASK_BASE) == PermissionInfo.PROTECTION_DANGEROUS ||
                            (info.protectionLevel and PermissionInfo.PROTECTION_FLAG_DEVELOPMENT) != 0) {
                            add(PermissionChoice(PermissionCommandPolicy.Request(PermissionCommandPolicy.Kind.RUNTIME, name),
                                "${info.loadLabel(pm)}\n$name"))
                        }
                    }
                    if ("android.permission.PACKAGE_USAGE_STATS" in permissions)
                        add(PermissionChoice(PermissionCommandPolicy.Request(PermissionCommandPolicy.Kind.USAGE_ACCESS), usageLabel))
                    if ("android.permission.SYSTEM_ALERT_WINDOW" in permissions)
                        add(PermissionChoice(PermissionCommandPolicy.Request(PermissionCommandPolicy.Kind.OVERLAY), overlayLabel))
                    add(PermissionChoice(PermissionCommandPolicy.Request(PermissionCommandPolicy.Kind.BATTERY), batteryLabel))
                }
            }.getOrElse { loadError = it.message; emptyList() }
        }
    }
    if (showApps) AlertDialog(
        onDismissRequest = { showApps = false },
        title = { Text(stringResource(R.string.ux_permission_select_app)) },
        text = {
            Column {
                OutlinedTextField(search, { search = it }, singleLine = true,
                    label = { Text(stringResource(R.string.search)) })
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(apps.orEmpty().filter { it.label.contains(search, true) || it.packageName.contains(search, true) },
                        key = { it.packageName }) { app ->
                        SurfaceRow(title = app.label, description = { DescriptionText(app.packageName) }, onClick = {
                            selectedPackage = app.packageName
                            selectedPermission = ""
                            loadError = null
                            showApps = false
                        })
                    }
                }
            }
        }, confirmButton = { TextButton(onClick = { showApps = false }) { Text(stringResource(android.R.string.cancel)) } },
    )
    if (showPermissions) AlertDialog(
        onDismissRequest = { showPermissions = false },
        title = { Text(stringResource(R.string.ux_permission_select)) },
        text = {
            LazyColumn(Modifier.heightIn(max = 400.dp)) {
                items(choices, key = { id(it) }) { choice ->
                    SurfaceRow(title = choice.label,
                        leading = { RadioButton(selectedPermission == id(choice), onClick = null) },
                        onClick = { selectedPermission = id(choice); showPermissions = false })
                }
            }
        }, confirmButton = { TextButton(onClick = { showPermissions = false }) { Text(stringResource(android.R.string.cancel)) } },
    )
    confirmation?.let { grant ->
        val reviewedPackage = selectedPackage
        val reviewedChoice = selected
        AlertDialog(onDismissRequest = { confirmation = null },
            title = { Text(stringResource(if (grant) R.string.ux_permission_grant else R.string.ux_permission_revoke)) },
            text = { Text("${selectedApp?.label.orEmpty()}\n$reviewedPackage\n\n${reviewedChoice?.label.orEmpty()}") },
            confirmButton = { TextButton(enabled = reviewedChoice != null && state.commandReady && !state.permissionBusy,
                onClick = {
                    reviewedChoice?.let { viewModel.changeAppPermission(reviewedPackage, it.request, grant) }
                    confirmation = null
                }) { Text(stringResource(android.R.string.ok)) } },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text(stringResource(android.R.string.cancel)) } })
    }
    Surface(color = MaterialTheme.colorScheme.surface, contentColor = MaterialTheme.colorScheme.onSurface) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item { Text(stringResource(R.string.ux_permissions_note), modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        if (!state.commandReady) item {
            SurfaceRow(title = stringResource(R.string.ux_permission_connect),
                onClick = { nav.push(Route.SystemPrivilegeService) })
        }
        item { SurfaceRow(title = selectedApp?.label ?: stringResource(
            if (apps == null) R.string.ux_permission_loading else R.string.ux_permission_select_app),
            description = { if (selectedPackage.isNotBlank()) DescriptionText(selectedPackage) }, enabled = apps != null && !state.permissionBusy,
            onClick = { showApps = true }) }
        item { SurfaceRow(title = selected?.label ?: stringResource(R.string.ux_permission_select),
            enabled = choices.isNotEmpty() && !state.permissionBusy, onClick = { showPermissions = true }) }
        item { Text(stringResource(R.string.ux_permission_runtime_note), modifier = Modifier.padding(horizontal = 16.dp), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        item { Button(modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth().heightIn(min = 48.dp), colors = ButtonDefaults.buttonColors(
            disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant), enabled = selected != null && state.commandReady && !state.permissionBusy,
            onClick = { confirmation = true }) { Text(stringResource(R.string.ux_permission_grant)) } }
        item { OutlinedButton(modifier = Modifier.padding(horizontal = 16.dp).fillMaxWidth().heightIn(min = 48.dp), colors = ButtonDefaults.outlinedButtonColors(
            disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant), enabled = selected != null && state.commandReady && !state.permissionBusy,
            onClick = { confirmation = false }) { Text(stringResource(R.string.ux_permission_revoke)) } }
        if (state.permissionBusy) item { CircularProgressIndicator() }
        loadError?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
        state.permissionResult?.let { result -> item {
            Text(stringResource(R.string.ux_permission_result), style = MaterialTheme.typography.titleMedium)
            Text(result)
        } }
    }
    }
}
