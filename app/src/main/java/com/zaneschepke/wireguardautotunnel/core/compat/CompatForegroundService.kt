package com.zaneschepke.wireguardautotunnel.core.compat

import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.ServiceCompat
import com.zaneschepke.wireguardautotunnel.R
import com.zaneschepke.wireguardautotunnel.notification.AndroidNotificationService.NotificationChannels
import com.zaneschepke.wireguardautotunnel.notification.NotificationService
import com.zaneschepke.wireguardautotunnel.util.Constants
import java.io.FileDescriptor
import java.io.PrintWriter
import org.koin.android.ext.android.inject

/** Keeps the coordinator runnable after pausing the tunnel stops its VPN foreground service. */
class CompatForegroundService : Service() {
    private val notifications: NotificationService by inject()

    override fun onCreate() {
        super.onCreate()
        val notification =
            notifications.createNotification(
                channel = NotificationChannels.App,
                title = getString(R.string.compat_mode),
                description = getString(R.string.compat_monitor_notification),
                onGoing = true,
                showTimestamp = false,
            )
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            Constants.SPECIAL_USE_SERVICE_TYPE_ID,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>?) {
        val coordinator: CompatModeCoordinator by inject()
        writer.print(coordinator.diagnosticStatus())
    }

    companion object {
        private const val NOTIFICATION_ID = 128
    }
}
