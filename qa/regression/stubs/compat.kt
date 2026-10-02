package com.zaneschepke.wireguardautotunnel.core.compatibility
import kotlinx.coroutines.flow.MutableStateFlow
enum class CompatibilityHandlingMode { SMART_PAUSE, EXCLUDE_ONLY }
class CompatibilityPreferences { val handlingMode=MutableStateFlow(CompatibilityHandlingMode.SMART_PAUSE) }
object CompatibilityPackageParser { fun parse(raw: String)=raw.split(",").filter { it.isNotBlank() }.toSet() }
class ForegroundAppDetector { fun hasUsageStatsPermission()=false; fun detectForegroundPackage(): String?=null }
object ForegroundAppAccessibilityService {
 val isRunning=MutableStateFlow(false)
 fun endPairingSheetCapture() {}
 fun setCompatibilityEnabled(enabled: Boolean) {}
 fun setEnabledPackages(packages: Set<String>) {}
}

// Binder-backed cleanup is verified on-device; portable regressions keep it disabled.
object CompatibilityExitProtection {
 fun enabled(context: android.content.Context) = false
 suspend fun closeBackground(context: android.content.Context, packageName: String) = false
}
