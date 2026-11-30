package com.zaneschepke.wireguardautotunnel.core.compat

import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.zaneschepke.wireguardautotunnel.core.tunnel.AppProvider
import com.zaneschepke.wireguardautotunnel.core.tunnel.TunnelProvider
import com.zaneschepke.wireguardautotunnel.notification.NotificationService
import com.zaneschepke.wireguardautotunnel.util.Constants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject
import timber.log.Timber

/**
 * Keeps the process alive and maintains the tunnel notification while a kernel-mode stealth
 * WireGuard tunnel is running, without creating an Android VpnService or tun0 interface.
 */
class KernelTunnelForegroundService : Service() {
    private val appProvider: AppProvider by inject()
    private val notificationService: NotificationService by inject()
    private val tunnelProvider: TunnelProvider by inject()
    private val kernelManager: KernelTunnelManager by inject()

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var observerJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        ServiceCompat.startForeground(
            this,
            appProvider.vpnNotificationId,
            appProvider.vpnInitNotification,
            Constants.SPECIAL_USE_SERVICE_TYPE_ID,
        )
        observerJob = serviceScope.launch {
            kernelManager.recoverOrphanedSession().onFailure {
                Timber.e(it, "Could not remove a kernel tunnel left by the previous service")
            }
            tunnelProvider.backendStatus
                .distinctUntilChangedBy { appProvider.persistentNotificationKey(it) }
                .collectLatest { status ->
                    if (!kernelManager.hasActiveTunnel()) {
                        stopSelf()
                        return@collectLatest
                    }
                    runCatching {
                        val notification = appProvider.buildVpnPersistentNotification(status)
                        notificationService.show(appProvider.vpnNotificationId, notification)
                    }
                        .onFailure { Timber.w(it, "Could not refresh kernel tunnel notification") }
                }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        observerJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
