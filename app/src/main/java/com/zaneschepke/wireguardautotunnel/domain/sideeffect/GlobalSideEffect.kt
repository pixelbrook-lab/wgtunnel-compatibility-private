package com.zaneschepke.wireguardautotunnel.domain.sideeffect

import android.net.Uri
import com.dokar.sonner.ToastType
import com.zaneschepke.wireguardautotunnel.domain.enums.TunnelMode
import com.zaneschepke.wireguardautotunnel.domain.model.TunnelConfig
import com.zaneschepke.wireguardautotunnel.util.StringValue
import java.io.File

sealed class GlobalSideEffect {

    data class Snackbar(
        val message: StringValue,
        val type: ToastType,
        val actionLabel: String? = null,
        val onAction: (() -> Unit)? = null,
        val durationMs: Long? = null,
    ) : GlobalSideEffect()

    data object PopBackStack : GlobalSideEffect()

    data class LaunchUrl(val url: String) : GlobalSideEffect()

    data class ExportFile(
        val uri: Uri?,
        val fileName: String,
        val mimeType: String,
        val successMessage: StringValue,
        val prepareFile: suspend (File) -> Unit,
        val onComplete: () -> Unit = {},
    ) : GlobalSideEffect()

    data class RequestVpnPermission(val pendingAction: VpnPermissionPendingAction) :
        GlobalSideEffect()

    data class RequestNotificationPermission(val pendingAction: NotificationPendingAction) :
        GlobalSideEffect()

    data class InstallApk(val apk: File) : GlobalSideEffect()
}

sealed interface VpnPermissionPendingAction {
    data class StartTunnel(val config: TunnelConfig) : VpnPermissionPendingAction

    data class SetAppMode(val mode: TunnelMode) : VpnPermissionPendingAction

    data object EnableAutoTunnel : VpnPermissionPendingAction
}

sealed class NotificationPendingAction {
    data class StartTunnel(val config: TunnelConfig) : NotificationPendingAction()

    data object EnableAutoTunnel : NotificationPendingAction()
}
