package com.zaneschepke.wireguardautotunnel.core.compatibility

object CompatibilityReadiness {
    enum class Status { DISABLED, CHOOSE_APPS, EXCLUDE_READY, FAST_READY, VERIFYING, ACCESSIBILITY, USAGE_FALLBACK, MISSING }
    fun status(enabled: Boolean, appCount: Int, smartPause: Boolean, verifiedEvents: Boolean,
        monitorRunning: Boolean, accessibilityRunning: Boolean, usageGranted: Boolean): Status = when {
        !enabled -> Status.DISABLED
        appCount == 0 -> Status.CHOOSE_APPS
        !smartPause -> Status.EXCLUDE_READY
        verifiedEvents && monitorRunning -> Status.FAST_READY
        accessibilityRunning -> Status.ACCESSIBILITY
        usageGranted -> Status.USAGE_FALLBACK
        monitorRunning -> Status.VERIFYING
        else -> Status.MISSING
    }
}
