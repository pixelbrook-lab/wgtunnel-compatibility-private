package com.zaneschepke.networkmonitor.privilege

/**
 * Optional application-provided privileged shell executor.
 *
 * WG Tunnel installs an embedded ADB/root-backed implementation at runtime. Keeping the bridge in
 * the networkmonitor module avoids a reverse module dependency while allowing the existing
 * WifiDetectionMethod.SHIZUKU option to work without a separately installed Shizuku app.
 */
object PrivilegedShellBridge {
    @Volatile
    var executor: (suspend (String) -> String)? = null

    suspend fun execute(command: String): String? = executor?.invoke(command)
}
