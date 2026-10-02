package com.zaneschepke.wireguardautotunnel.core.compatibility

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

/** Opt-in, package-scoped controlled shutdown; never describes force-stop as process freezing. */
object CompatibilityExitProtection {
    private const val KEY = "close_compatible_apps_before_vpn"
    fun enabled(context: Context) = context.getSharedPreferences("compatibility_exit", 0).getBoolean(KEY, false)
    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("compatibility_exit", 0).edit().putBoolean(KEY, enabled).apply()
    }
    suspend fun closeBackground(context: Context, packageName: String): Boolean {
        if (packageName == context.packageName || !packageName.matches(Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+"))) return false
        if (!enabled(context) || !ShizukuCommandClient.authorized()) return false
        val user = context.applicationInfo.uid / 100000
        // Recheck actual top activity inside the shell immediately before changing package state.
        // Foreground return aborts cleanup; explicit launches share the manager's launch mutex.
        val command = "if dumpsys activity activities | grep -E 'topResumedActivity=|mResumedActivity:' | grep -F '$packageName/' >/dev/null; " +
            "then exit 75; else am force-stop --user $user $packageName; fi"
        return try { withTimeoutOrNull(2500) { ShizukuCommandClient.execute(context, command)?.exitCode == 0 } ?: false }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { false }
    }
}
