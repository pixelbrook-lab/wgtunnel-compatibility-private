package com.zaneschepke.wireguardautotunnel.core.shizukuserver

import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.zaneschepke.wireguardautotunnel.domain.repository.GeneralSettingRepository
import com.zaneschepke.wireguardautotunnel.domain.model.GeneralSettings
import com.zaneschepke.wireguardautotunnel.ui.theme.WireguardAutoTunnelTheme
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.core.compatibility.SystemPrivilegeServiceManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.android.ext.android.inject
import rikka.shizuku.Shizuku

class ShizukuManagerActivity : ComponentActivity() {
    private val privilege: SystemPrivilegeServiceManager by inject()
    private val settingsRepository: GeneralSettingRepository by inject()
    private var own by mutableStateOf(false)
    private var message by mutableStateOf("")
    private var apps by mutableStateOf<List<ClientApp>>(emptyList())
    private var busy by mutableStateOf(false)
    private var enabled by mutableStateOf(false)
    private val received = Shizuku.OnBinderReceivedListener { runOnUiThread { refresh() } }
    private val died = Shizuku.OnBinderDeadListener { runOnUiThread { refresh() } }
    private data class ClientApp(val uid: Int, val pkg: String, val label: String, val flags: Int)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        actionBar?.hide()
        setContent {
            val settings by settingsRepository.flow.collectAsStateWithLifecycle(initialValue = GeneralSettings())
            WireguardAutoTunnelTheme(theme = settings.theme) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(modifier = Modifier.safeDrawingPadding().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        item { Text(getString(R.string.embedded_title), style = MaterialTheme.typography.headlineSmall) }
                        item { Text(getString(if (own) R.string.embedded_running else R.string.embedded_stopped)) }
                        item { Text(getString(R.string.embedded_description)) }
                        item { Text(message) }
                        item {
                            Button(enabled = !busy, onClick = {
                                busy = true
                                lifecycleScope.launch {
                                    message = runCatching { privilege.startSharedShizuku() }.getOrElse { it.message ?: "Error" }
                                    busy = false; refresh()
                                }
                            }) { Text(getString(R.string.embedded_start)) }
                            TextButton(enabled = (own || enabled) && !busy, onClick = {
                                lifecycleScope.launch { message = runCatching { EmbeddedShizuku.stop(this@ShizukuManagerActivity); "" }.getOrElse { it.message ?: "Error" }; refresh() }
                            }) { Text(getString(R.string.embedded_stop)) }
                            TextButton(onClick = { refresh() }) { Text(getString(R.string.embedded_refresh)) }
                        }
                        items(apps, key = { it.pkg }) { app ->
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Column(Modifier.padding(12.dp)) {
                                    Text(app.label, style = MaterialTheme.typography.titleMedium)
                                    Text(app.pkg)
                                    Text(getString(when(app.flags) { EmbeddedShizuku.ALLOWED -> R.string.embedded_granted; EmbeddedShizuku.DENIED -> R.string.embedded_denied; else -> R.string.embedded_not_requested }))
                                    TextButton(enabled = own && !busy, onClick = {
                                        // Allowing occurs only via a requesting client's explicit confirmation.
                                        lifecycleScope.launch(Dispatchers.IO) {
                                            val result = runCatching {
                                                check(EmbeddedShizuku.isOwn(this@ShizukuManagerActivity))
                                                Shizuku.updateFlagsForUid(app.uid, EmbeddedShizuku.MASK, if (app.flags == EmbeddedShizuku.ALLOWED) EmbeddedShizuku.DENIED else 0)
                                                check(Shizuku.getFlagsForUid(app.uid, EmbeddedShizuku.MASK) == if (app.flags == EmbeddedShizuku.ALLOWED) EmbeddedShizuku.DENIED else 0)
                                            }
                                            withContext(Dispatchers.Main) { message = result.exceptionOrNull()?.message ?: getString(R.string.embedded_updated); refresh() }
                                        }
                                    }) { Text(getString(if (app.flags == EmbeddedShizuku.ALLOWED) R.string.embedded_revoke else R.string.embedded_reset)) }
                                }
                            }
                        }
                        item { TextButton(onClick = { finish() }) { Text(getString(R.string.embedded_back)) } }
                    }
                }
            }
        }
        Shizuku.addBinderReceivedListenerSticky(received)
        Shizuku.addBinderDeadListener(died)
        refresh()
    }
    override fun onResume() { super.onResume(); refresh() }
    override fun onDestroy() {
        Shizuku.removeBinderReceivedListener(received)
        Shizuku.removeBinderDeadListener(died)
        super.onDestroy()
    }
    private fun refresh() {
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) { runCatching {
                val running = EmbeddedShizuku.isOwn(this@ShizukuManagerActivity)
                val list = if (running) packageManager.getInstalledPackages(PackageManager.GET_PERMISSIONS).mapNotNull { info ->
                    val app = info.applicationInfo ?: return@mapNotNull null
                    if (info.packageName == packageName || info.packageName == "moe.shizuku.privileged.api" || info.requestedPermissions?.contains("moe.shizuku.manager.permission.API_V23") != true) return@mapNotNull null
                    ClientApp(app.uid, info.packageName, app.loadLabel(packageManager).toString(), Shizuku.getFlagsForUid(app.uid, EmbeddedShizuku.MASK))
                }.sortedBy { it.label.lowercase() } else emptyList()
                running to list
            } }
            enabled = EmbeddedShizuku.enabled(this@ShizukuManagerActivity)
            result.onSuccess { own = it.first; apps = it.second }
                .onFailure { own = false; apps = emptyList(); message = it.message ?: "Connection lost" }
        }
    }
}
