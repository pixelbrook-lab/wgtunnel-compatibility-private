package com.zaneschepke.wireguardautotunnel.core.compatibility

import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Build
import android.os.Process
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber

/**
 * Foreground-only fallback detector used when Accessibility is unavailable.
 *
 * Compatibility must never be driven by "process still exists", recent-task state, or a broad
 * lastTimeUsed heuristic. Those signals can point at an app that has already gone to background and
 * would incorrectly keep the VPN paused while the user is using another app.
 *
 * Therefore this detector deliberately accepts only real foreground lifecycle events from
 * UsageEvents. Accessibility / the privileged Activity monitor remain the preferred real-time
 * sources; this class is only a low-frequency fallback.
 */
class ForegroundAppDetector(private val context: Context) {

    private val usageStatsManager =
        context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager

    private val _currentForegroundPackage = MutableStateFlow<String?>(null)
    val currentForegroundPackage: StateFlow<String?> = _currentForegroundPackage.asStateFlow()

    fun hasUsageStatsPermission(): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager
            ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName,
            )
        } else {
            appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName,
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /**
     * Returns the package from the newest ACTIVITY_RESUMED / MOVE_TO_FOREGROUND event.
     *
     * No queryUsageStats() and no running-process fallback are used by design. A stale/null result
     * is safer than treating a background compatibility app as foreground and disconnecting VPN.
     */
    fun detectForegroundPackage(): String? {
        if (usageStatsManager == null) {
            Timber.w("ForegroundApp: UsageStatsManager not available")
            return null
        }
        if (!hasUsageStatsPermission()) {
            Timber.w("ForegroundApp: usage stats permission not granted")
            return null
        }

        return try {
            val now = System.currentTimeMillis()
            val events = usageStatsManager.queryEvents(now - EVENT_WINDOW_MS, now)
            val event = UsageEvents.Event()
            var newestPackage: String? = null
            var newestTimestamp = Long.MIN_VALUE

            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                // ACTIVITY_RESUMED and the deprecated MOVE_TO_FOREGROUND share event type 1.
                if (event.eventType == FOREGROUND_EVENT_TYPE && event.timeStamp >= newestTimestamp) {
                    newestPackage = event.packageName
                    newestTimestamp = event.timeStamp
                }
            }

            if (newestPackage != null) {
                _currentForegroundPackage.value = newestPackage
                Timber.d(
                    "ForegroundApp: foreground-only UsageEvents pkg=$newestPackage ageMs=${now - newestTimestamp}"
                )
            }
            newestPackage
        } catch (e: SecurityException) {
            Timber.e(e, "ForegroundApp: security exception reading UsageEvents")
            null
        } catch (e: Exception) {
            Timber.e(e, "ForegroundApp: failed to read foreground UsageEvents")
            null
        }
    }

    companion object {
        // Polling runs once per second. A 30-second window is enough to survive sparse event delivery
        // without falling back to background/process heuristics.
        private const val EVENT_WINDOW_MS = 30_000L
        private const val FOREGROUND_EVENT_TYPE = 1
    }
}
