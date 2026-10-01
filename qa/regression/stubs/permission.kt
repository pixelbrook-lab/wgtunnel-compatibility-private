package com.zaneschepke.wireguardautotunnel.util.permission
object LocalNetworkPermissionHelper {
    var allowed=true
    fun isPermissionGranted(context: android.content.Context) = allowed
}
