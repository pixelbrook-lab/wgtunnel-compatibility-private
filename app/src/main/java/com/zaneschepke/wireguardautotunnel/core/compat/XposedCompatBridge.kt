package com.zaneschepke.wireguardautotunnel.core.compat

import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

internal const val COMPAT_PREFS = "compat_network_isolation"

class XposedCompatBridge(private val ownPackage: String) {
    private val ipc = Executors.newSingleThreadExecutor()
    private val scopeChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    private val connection = MutableStateFlow<XposedService?>(null)
    private val _status = MutableStateFlow(XposedCompatStatus())
    val status = _status.asStateFlow()

    fun bind(scope: CoroutineScope, repository: CompatModeRepository) {
        runCatching {
            XposedServiceHelper.registerListener(
                object : XposedServiceHelper.OnServiceListener {
                    override fun onServiceBind(service: XposedService) {
                        connection.value = service
                    }

                    override fun onServiceDied(service: XposedService) {
                        if (connection.compareAndSet(service, null))
                            _status.value = XposedCompatStatus()
                    }
                },
            )
        }
            .onFailure { Timber.w(it, "Unable to register Xposed service listener") }
        scope.launch {
            combine(connection, repository.settings, scopeChanged.onStart { emit(Unit) }) {
                    service,
                    settings,
                    _ ->
                    service to settings
                }
                .collect { (service, settings) ->
                    val snapshot =
                        if (service == null)
                            XposedCompatStatus(issue = XposedConnectionIssue.NO_CONNECTION)
                        else syncPreferences(service, settings)
                    if (connection.value === service) _status.value = snapshot
                }
        }
    }

    suspend fun requestScope(pkg: String) = requestScopes(setOf(pkg))

    suspend fun requestScopes(packages: Set<String>) {
        val service = connection.value ?: return
        val requested = packages.filter(::allowed)
        if (requested.isEmpty()) return
        remote {
            service.requestScope(
                requested,
                object : XposedService.OnScopeEventListener {
                    override fun onScopeRequestApproved(approved: List<String>) {
                        scopeChanged.tryEmit(Unit)
                    }

                    override fun onScopeRequestFailed(message: String) {
                        Timber.w("Xposed scope request failed: %s", message)
                        scopeChanged.tryEmit(Unit)
                    }
                },
            )
        }
    }

    fun refreshScope() {
        scopeChanged.tryEmit(Unit)
    }

    suspend fun refreshScopeNow(): XposedCompatStatus {
        val service = connection.value ?: return _status.value
        val latest = remote(timeoutMs = 800L) { service.scope.toSet() } ?: return _status.value
        val current = _status.value
        val updated = if (current.isActive) current.copy(scope = latest) else current
        if (connection.value === service && updated != current) {
            _status.value = updated
        }
        return _status.value
    }

    suspend fun removeScope(pkg: String) {
        val service = connection.value ?: return
        remote { service.removeScope(listOf(pkg)) }
        refreshScope()
    }

    private fun allowed(pkg: String) = pkg != ownPackage && pkg !in protectedPackages

    private suspend fun syncPreferences(
        service: XposedService,
        settings: CompatSettings,
    ): XposedCompatStatus {
        val framework =
            remote {
                XposedCompatStatus(
                    frameworkName = service.frameworkName,
                    apiVersion = service.apiVersion,
                )
            } ?: return XposedCompatStatus(issue = XposedConnectionIssue.SYNC_FAILED)

        if (framework.apiVersion < XposedService.API_102)
            return framework.copy(issue = XposedConnectionIssue.UNSUPPORTED)
        val properties =
            remote { service.frameworkProperties }
                ?: return framework.copy(issue = XposedConnectionIssue.SYNC_FAILED)
        if (properties and XposedService.PROP_CAP_REMOTE == 0L)
            return framework.copy(issue = XposedConnectionIssue.UNSUPPORTED)

        return remote {
            val eligible =
                settings.appRules
                    .filter { (pkg, rule) ->
                        allowed(pkg) && rule.policy == CompatAppPolicy.AUTO_ISOLATE
                    }
                    .keys
            val prefs = service.getRemotePreferences(COMPAT_PREFS)
            // libxposed nests these values in a map sent through Android Parcel.
            // Kotlin emptySet and map key views are not portable Parcel values.
            check(
                prefs
                    .edit()
                    .putBoolean("enabled", settings.permitsXposed)
                    .putBoolean("excludeProxyProps", settings.xposedExcludeProxyProps)
                    .putStringSet("eligiblePackages", HashSet(eligible))
                    .putStringSet("forcePausePackages", HashSet(settings.appRules.keys - eligible))
                    .commit(),
            )
            framework.copy(isActive = true, scope = service.scope.toSet())
        } ?: framework.copy(issue = XposedConnectionIssue.SYNC_FAILED)
    }

    private suspend fun <T> remote(timeoutMs: Long = 2_000L, block: () -> T): T? =
        try {
            withTimeoutOrNull(timeoutMs) {
                suspendCancellableCoroutine { continuation ->
                    val task = ipc.submit {
                        if (continuation.isActive) continuation.resumeWith(runCatching(block))
                    }
                    continuation.invokeOnCancellation { task.cancel(true) }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            Timber.w(failure, "Xposed service unavailable")
            null
        }

    companion object {
        internal val protectedPackages = setOf("android", "com.android.systemui", "system_server")
    }
}
