package com.zaneschepke.wireguardautotunnel.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.zaneschepke.wireguardautotunnel.MainActivity
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.core.compatibility.SystemPrivilegeServiceManager
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber

/** Lightweight START_STICKY keeper. It performs no polling; embedded Root/ADB connection events do the work. */
class SystemPrivilegeWatchdogService : Service(), KoinComponent {
    private val manager: SystemPrivilegeServiceManager by inject()

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(SystemPrivilegeServiceManager.NOTIFICATION_ID + 1, buildNotification())
        manager.refresh()
        Timber.i("SystemPrivilege WATCHDOG_STARTED")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        manager.refresh()
        return START_STICKY
    }

    override fun onDestroy() {
        Timber.i("SystemPrivilege WATCHDOG_DESTROYED")
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "系统特权服务保活",
            NotificationManager.IMPORTANCE_MIN,
        ).apply { description = "保持 WG Tunnel 的系统特权服务状态监听；不进行高频轮询" }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val pending = PendingIntent.getActivity(
            this,
            0x5351,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("WG Tunnel 系统特权服务")
            .setContentText("后台保活已启用；服务异常时会提醒恢复")
            .setContentIntent(pending)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "system_privilege_watchdog"
        fun stop(context: Context) {
            context.stopService(Intent(context, SystemPrivilegeWatchdogService::class.java))
        }
    }
}
