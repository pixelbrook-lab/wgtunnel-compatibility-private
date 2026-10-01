package com.zaneschepke.wireguardautotunnel.core.compatibility

import android.os.SystemClock

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

class ForegroundAppAccessibilityService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // ==================== Window Classification ====================

    private enum class WindowClassification {
        TRUSTED_ACTIVITY,   // Real foreground Activity — update confirmedForegroundPackage
        HOME,               // Default Home/Launcher — update confirmedForegroundPackage
        IME,                // Input method window — IGNORE
        SYSTEM_UI_OVERLAY,  // SystemUI (notification shade, quick settings, volume) — IGNORE
        SCREENSHOT_OVERLAY, // Screenshot editor/preview — IGNORE
        NOTIFICATION_OVERLAY, // Heads-up notification, bubble — IGNORE
        PERMISSION_DIALOG,  // System permission/install dialog — IGNORE
        CALL_OVERLAY,       // Incoming call heads-up/ringtone overlay — IGNORE
        TOAST,              // Toast message — IGNORE
        CHOOSER,            // System chooser/picker — IGNORE
        SYSTEM_PACKAGE,     // Other known system transient package — IGNORE
        UNKNOWN_TRANSIENT,  // Unknown window — conservative: IGNORE
    }

    /**
     * Classify an accessibility event to determine if it represents a real foreground transition.
     *
     * Uses multiple signals:
     * - event.className (window class name patterns)
     * - event.packageName (known system packages)
     * - rootInActiveWindow (real foreground activity underneath)
     * - Default home package resolution
     *
     * Principle: only TRUSTED_ACTIVITY and HOME update confirmedForegroundPackage.
     * Everything else is treated as a transient overlay and ignored.
     */
    private fun classifyWindow(
        eventPkg: String,
        className: String,
        rootPkg: String?
    ): WindowClassification {
        // --- IME detection (className pattern) ---
        if (className.contains("SoftInputWindow", ignoreCase = true) ||
            className.contains("InputMethod", ignoreCase = true)) {
            return WindowClassification.IME
        }

        // --- IME detection (package-based fallback) ---
        if (isImePackage(eventPkg)) {
            return WindowClassification.IME
        }

        // --- Home / Launcher ---
        val homePkg = getDefaultHomePackage(this)
        if (eventPkg == homePkg) {
            return WindowClassification.HOME
        }

        // --- Toast (className pattern) ---
        if (className.contains("Toast", ignoreCase = true) ||
            className.contains("StatusBar$") // Toast often reports through StatusBar
        ) {
            // Only classify as TOAST if rootPkg is still the real app
            if (rootPkg != null && rootPkg != eventPkg && rootPkg !in SYSTEM_PACKAGES) {
                return WindowClassification.TOAST
            }
        }

        // --- SystemUI ---
        if (eventPkg == "com.android.systemui") {
            // Check if this is a notification heads-up, quick settings, volume panel, etc.
            // SystemUI events with a real app underneath are overlays
            if (rootPkg != null && rootPkg != eventPkg && rootPkg !in SYSTEM_PACKAGES) {
                // Real app is underneath — this is a SystemUI overlay
                return classifySystemUiOverlay(className)
            }
            // SystemUI without a real app underneath (e.g., lock screen)
            return WindowClassification.SYSTEM_UI_OVERLAY
        }

        // --- Screenshot overlay ---
        if (className.contains("Screenshot", ignoreCase = true) ||
            className.contains("ScreenCapture", ignoreCase = true) ||
            eventPkg == "com.android.systemui" && className.contains("Screenshot", ignoreCase = true)) {
            return WindowClassification.SCREENSHOT_OVERLAY
        }

        // --- Permission dialog / package installer ---
        if (eventPkg == "com.android.permissioncontroller" ||
            eventPkg == "com.android.packageinstaller" ||
            eventPkg == "com.google.android.packageinstaller" ||
            className.contains("PermissionController", ignoreCase = true) ||
            className.contains("GrantPermissions", ignoreCase = true)) {
            return WindowClassification.PERMISSION_DIALOG
        }

        // --- Call overlay (heads-up incoming call) ---
        if (eventPkg == "com.android.phone" ||
            eventPkg == "com.android.server.telecom" ||
            className.contains("IncomingCall", ignoreCase = true) ||
            className.contains("InCallActivity", ignoreCase = true)) {
            // If there's a real app underneath, this is just an overlay
            if (rootPkg != null && rootPkg != eventPkg && rootPkg !in SYSTEM_PACKAGES) {
                return WindowClassification.CALL_OVERLAY
            }
            // Full-screen phone app — treat as trusted but let manager handle it
            return WindowClassification.TRUSTED_ACTIVITY
        }

        // --- Chooser / Picker ---
        if (className.contains("ChooserActivity", ignoreCase = true) ||
            className.contains("ResolverActivity", ignoreCase = true) ||
            className.contains("PickerActivity", ignoreCase = true)) {
            // If real app underneath, this is transient
            if (rootPkg != null && rootPkg != eventPkg && rootPkg !in SYSTEM_PACKAGES) {
                return WindowClassification.CHOOSER
            }
        }

        // --- Known system packages ---
        if (eventPkg in SYSTEM_PACKAGES) {
            return WindowClassification.SYSTEM_PACKAGE
        }

        // --- rootInActiveWindow analysis ---
        // If rootPkg is a real app and eventPkg differs, event is likely transient
        if (rootPkg != null && rootPkg != eventPkg && rootPkg !in SYSTEM_PACKAGES) {
            // root is a real app, event is an overlay
            Timber.i("CompatFix: OVERLAY_DETECTED eventPkg=$eventPkg rootPkg=$rootPkg " +
                    "className=$className")
            return WindowClassification.UNKNOWN_TRANSIENT
        }

        // --- Fallback: trust the event ---
        return WindowClassification.TRUSTED_ACTIVITY
    }

    private fun classifySystemUiOverlay(className: String): WindowClassification {
        if (className.contains("NotificationShade", ignoreCase = true) ||
            className.contains("StatusBarWindow", ignoreCase = true) ||
            className.contains("NotificationPanel", ignoreCase = true)) {
            return WindowClassification.SYSTEM_UI_OVERLAY
        }
        if (className.contains("VolumeDialog", ignoreCase = true) ||
            className.contains("VolumePanel", ignoreCase = true)) {
            return WindowClassification.SYSTEM_UI_OVERLAY
        }
        if (className.contains("Screenshot", ignoreCase = true)) {
            return WindowClassification.SCREENSHOT_OVERLAY
        }
        // Default SystemUI with real app underneath
        return WindowClassification.SYSTEM_UI_OVERLAY
    }

    private fun isImePackage(pkg: String): Boolean = pkg in KNOWN_IME_PACKAGES

    // ==================== Companion Object ====================

    companion object {
        /**
         * System packages that should never be confirmed as foreground UNLESS they are the
         * resolved default Home. Static storage avoids rebuilding the same immutable set if the
         * AccessibilityService is recreated by Android.
         */
        private val SYSTEM_PACKAGES by lazy {
            setOf(
                "com.android.systemui",
                "com.android.launcher",
                "com.miui.home",
                "com.miui.securitycenter",
                "com.android.settings",
                "com.android.vending",
                "com.google.android.packageinstaller",
                "com.android.packageinstaller",
                "com.android.quicksearchbox",
                "com.android.inputmethod.latin",
                "com.miui.personalassistant",
                "com.android.documentsui",
                "com.google.android.gms",
            )
        }

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        private val _currentForegroundPackage = MutableStateFlow<String?>(null)
        val currentForegroundPackage: StateFlow<String?> = _currentForegroundPackage.asStateFlow()

        private var enabledPackages: Set<String> = emptySet()
        private var compatibilityEnabled: Boolean = false

        // Fix 7: Preemptive Candidate Precision — evidence correlation state
        @Volatile private var pendingLabelTarget: String? = null
        @Volatile private var pendingLabelTimestamp: Long = 0L
        private const val EVIDENCE_WINDOW_MS = 500L
        private val RECENTS_LABEL_SUFFIX_REGEX by lazy {
            Regex("，(最近使用的应用|任务|最近使用)$")
        }
        private val KNOWN_IME_PACKAGES by lazy {
            setOf(
                "com.android.inputmethod.latin",
                "com.google.android.inputmethod.latin",
                "com.sohu.inputmethod.sogouoem",
                "com.iflytek.inputmethod.miui",
                "com.baidu.input_mi",
                "com.android.inputmethod.latin/com.android.inputmethod.latin spellchecker",
            )
        }

        // Fix E: Dynamic eventTypes mode
        private const val EVENT_BASE = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED
        private const val EVENT_RICH = EVENT_BASE or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_CLICKED or
                AccessibilityEvent.TYPE_VIEW_FOCUSED or
                AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED or
                AccessibilityEvent.TYPE_VIEW_SELECTED
        @Volatile private var currentEventMode: String = "BASE"

        // One-tap Wireless Debugging pairing capture. While the user explicitly runs the
        // one-tap flow, Settings' pairing sheet is read through Accessibility so WG Tunnel can
        // obtain the already-visible six-digit code and endpoint without forcing the user to
        // retype them. This is strictly session-scoped and is disabled immediately after one
        // endpoint/code pair is captured.
        private const val PAIRING_EVENT_TYPES =
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        private var pairingAutomation: PairingAutomationPolicy? = null
        @Volatile private var pairingSheetCaptureActive: Boolean = false
        @Volatile private var pairingSheetCaptureCallback: ((String, Int, String) -> Unit)? = null
        @Volatile private var lastPairingSheetFingerprint: String? = null

        // Cached default HOME package (lazy resolved)
        private var cachedHomePackage: String? = null
        private var homePackageResolved = false

        fun setEnabledPackages(packages: Set<String>) {
            enabledPackages = packages
            // packageNames is always null (all packages) — no filter update needed
        }

        /**
         * Called by CompatibilityModeManager when compatibility mode is enabled/disabled.
         * When OFF: rich probe, node scan, candidate label matching are all disabled.
         * Basic TYPE_WINDOW_STATE_CHANGED foreground logic continues.
         */
        fun setCompatibilityEnabled(enabled: Boolean) {
            compatibilityEnabled = enabled
            // When a privileged event source (Shizuku / embedded system event stream) takes over,
            // immediately return Accessibility to the BASE event mask. Merely ignoring rich events
            // in onAccessibilityEvent would still make Android deliver them and waste wakeups.
            if (!enabled) {
                instance?.serviceScope?.launch {
                    instance?.clearPendingEvidence()
                    instance?.switchEventMode("BASE")
                }
            }
            Timber.i("CompatFix: COMPATIBILITY_ENABLED_SET value=$enabled")
        }

        private var instance: ForegroundAppAccessibilityService? = null

        /**
         * Shows a temporary pairing-code input directly over Android Settings. This uses the
         * accessibility overlay window type and therefore needs no separate draw-over-other-apps
         * permission. The overlay is only used during an explicit one-tap pairing flow.
         */
        fun showPairingCodeOverlay(
            pairingPort: Int,
            onSubmit: (Int, String) -> Unit,
            onCancel: () -> Unit,
        ): Boolean {
            val service = instance ?: return false
            service.serviceScope.launch {
                service.showPairingCodeOverlayInternal(pairingPort, onSubmit, onCancel)
            }
            return true
        }

        fun hidePairingCodeOverlay() {
            instance?.serviceScope?.launch { instance?.removePairingCodeOverlay() }
        }

        /**
         * Starts a short-lived observer for Android's own Wireless Debugging pairing sheet.
         * Returns true only when the AccessibilityService is currently connected.
         *
         * The callback receives the endpoint and six-digit code that Android is already showing
         * to the user. The code itself is never written to logs.
         */
        fun beginPairingSheetCapture(onCaptured: (String, Int, String) -> Unit): Boolean {
            val service = instance ?: return false
            pairingSheetCaptureCallback = onCaptured
            lastPairingSheetFingerprint = null
            pairingSheetCaptureActive = true
            pairingAutomation = PairingAutomationPolicy(SystemClock.elapsedRealtime())
            service.serviceScope.launch { service.applyCurrentEventTypes() }
            Timber.i("SystemPrivilege PAIR_SHEET_CAPTURE_STARTED")
            return true
        }

        fun endPairingSheetCapture() {
            val wasActive = pairingSheetCaptureActive
            pairingSheetCaptureActive = false
            pairingAutomation = null
            pairingSheetCaptureCallback = null
            lastPairingSheetFingerprint = null
            instance?.serviceScope?.launch { instance?.applyCurrentEventTypes() }
            if (wasActive) Timber.i("SystemPrivilege PAIR_SHEET_CAPTURE_STOPPED")
        }

        fun isPairingSheetCaptureActive(): Boolean = pairingSheetCaptureActive

        fun getDefaultHomePackage(context: Context): String {
            if (homePackageResolved && cachedHomePackage != null) return cachedHomePackage!!
            return try {
                val intent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                }
                val resolveInfo = context.packageManager.resolveActivity(
                    intent, PackageManager.MATCH_DEFAULT_ONLY
                )
                val pkg = resolveInfo?.activityInfo?.packageName ?: "com.miui.home"
                cachedHomePackage = pkg
                homePackageResolved = true
                Timber.i("CompatFix: DEFAULT_HOME_RESOLVED pkg=$pkg")
                pkg
            } catch (e: Exception) {
                Timber.e(e, "CompatFix: DEFAULT_HOME_RESOLVE_FAILED fallback=com.miui.home")
                cachedHomePackage = "com.miui.home"
                homePackageResolved = true
                "com.miui.home"
            }
        }

        fun isAccessibilityServiceEnabled(context: Context): Boolean {
            return try {
                val serviceName = "${context.packageName}/${ForegroundAppAccessibilityService::class.java.canonicalName}"
                val enabledServices = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: return false
                enabledServices.split(":").any { it.equals(serviceName, ignoreCase = true) }
            } catch (e: Exception) {
                false
            }
        }
    }

    // ==================== Lifecycle ====================

    // ==================== Debug Event Probe ====================
    // Tracks recent events per package for warm-resume diagnostics
    private val recentProbeTimestamps = mutableMapOf<String, Long>()
    private val PROBE_DEDUP_MS = 30L

    private fun probeEvent(event: AccessibilityEvent, eventPkg: String) {
        // Fix D: When Compatibility Mode is OFF, skip all rich probe/node scan/candidate matching
        if (!compatibilityEnabled) return

        // Classify package before allocating dedup keys or reading event/source fields.
        val isCompat = eventPkg in enabledPackages
        val isLauncher =
            eventPkg == "com.miui.home" ||
                eventPkg.contains("launcher", ignoreCase = true) ||
                eventPkg.contains("quickstep", ignoreCase = true)
        val isRecents = eventPkg.contains("recents", ignoreCase = true)
        if (!isLauncher && !isRecents) return

        val now = android.os.SystemClock.elapsedRealtime()
        val probeKey = "$eventPkg:${event.eventType}"

        // Per-key dedup: skip if same relevant key within PROBE_DEDUP_MS.
        val lastTs = recentProbeTimestamps[probeKey] ?: 0L
        if (now - lastTs < PROBE_DEDUP_MS) return
        recentProbeTimestamps[probeKey] = now

        val evtTextItems =
            try {
                event.text
                    ?.mapNotNull { it?.toString()?.trim() }
                    ?.filter { it.isNotEmpty() }
            } catch (_: Exception) {
                null
            }
        val evtDesc =
            try {
                event.contentDescription?.toString()?.trim()
            } catch (_: Exception) {
                null
            }

        // Cache event.source once: retrieving it can cross the Accessibility binder boundary.
        val sourceNode =
            try {
                event.source
            } catch (_: Exception) {
                null
            }

        // Detailed probe logging only in debug builds to reduce production overhead.
        if (com.zaneschepke.wireguardautotunnel.BuildConfig.DEBUG) {
            val rootPkg =
                try {
                    rootInActiveWindow?.packageName?.toString()
                } catch (_: Exception) {
                    null
                }
            val srcPkg =
                try {
                    sourceNode?.packageName?.toString()
                } catch (_: Exception) {
                    null
                }
            val srcText =
                try {
                    sourceNode?.text?.toString()
                } catch (_: Exception) {
                    null
                }
            val srcDesc =
                try {
                    sourceNode?.contentDescription?.toString()
                } catch (_: Exception) {
                    null
                }
            val srcViewId =
                try {
                    sourceNode?.viewIdResourceName
                } catch (_: Exception) {
                    null
                }
            Timber.i(
                "CompatLaunchProbe EVENT uptime=$now type=${event.eventType} " +
                    "pkg=$eventPkg cls=${event.className} rootPkg=$rootPkg " +
                    "evtText=$evtTextItems evtDesc=$evtDesc " +
                    "srcPkg=$srcPkg srcText=$srcText srcDesc=$srcDesc srcViewId=$srcViewId " +
                    "winId=${event.windowId} changes=${event.contentChangeTypes}"
            )
        }

        if (!isCompat) {
            val isInteractionEvent =
                event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED ||
                    event.eventType == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
                    event.eventType == AccessibilityEvent.TYPE_VIEW_ACCESSIBILITY_FOCUSED ||
                    event.eventType == AccessibilityEvent.TYPE_VIEW_SELECTED
            processPreemptiveEvidence(
                evtTextItems = evtTextItems,
                evtDesc = evtDesc,
                sourceNode = sourceNode,
                eventType = event.eventType,
                isInteractionEvent = isInteractionEvent,
            )
        }
    }

    /**
     * Fix 7: Process preemptive evidence with two-phase correlation.
     *
     * Phase 1: Extract label evidence from event (desc/text/source/subtree)
     * Phase 2: If interaction event, try to correlate with pending label evidence
     *          OR extract label from interaction source directly.
     *
     * HIGH_CONFIDENCE = label evidence + interaction evidence on same target.
     * Only HIGH_CONFIDENCE triggers onPreemptiveEnter().
     */
    private fun processPreemptiveEvidence(
        evtTextItems: List<String>?,
        evtDesc: String?,
        sourceNode: AccessibilityNodeInfo?,
        eventType: Int,
        isInteractionEvent: Boolean,
    ) {
        if (enabledPackages.isEmpty()) return

        // When the embedded shell/root WindowManager event monitor is live, it is the preferred
        // early STARTING/RESUMING signal. Do not also stop VPN from heuristic Launcher/Recents
        // Accessibility evidence: MIUI can emit a click against an icon/container while dismissing
        // Recents, which previously caused a false second VPN stop immediately after a real restore.
        // Foreground confirmation/LEAVE detection still runs through Accessibility normally, and
        // this fallback automatically becomes active again as soon as the privileged monitor dies.
        if (SystemPrivilegeServiceManager.isPrivilegedCompatibilityMonitorActive()) {
            clearPendingEvidence()
            return
        }

        try {
            val pm = packageManager

            // Phase 1: Try to extract a target from this event. PackageManager labels are loaded
            // once per package and the source subtree is traversed at most once.
            val matched = extractTargetFromEvent(evtTextItems, evtDesc, sourceNode, pm)

            if (matched != null) {
                if (isInteractionEvent) {
                    Timber.i(
                        "CompatLaunchProbe PREEMPTIVE_HIGH_CONFIDENCE target=${matched.packageName} " +
                            "label=${matched.label} via=event_same eventType=$eventType"
                    )
                    CompatibilityModeManager.onPreemptiveEnter(matched.packageName)
                    clearPendingEvidence()
                    return
                } else {
                    pendingLabelTarget = matched.packageName
                    pendingLabelTimestamp = android.os.SystemClock.elapsedRealtime()
                    Timber.i(
                        "CompatLaunchProbe PREEMPTIVE_LABEL_EVIDENCE target=${matched.packageName} " +
                            "label=${matched.label} via=${matched.via} eventType=$eventType"
                    )
                    scheduleEvidenceTimeout(matched.packageName)
                    return
                }
            }

            // Phase 2: No label from this event — try correlation with pending evidence.
            if (isInteractionEvent) {
                val pendingTarget = pendingLabelTarget ?: return
                val age = android.os.SystemClock.elapsedRealtime() - pendingLabelTimestamp
                if (age <= EVIDENCE_WINDOW_MS) {
                    val sourceMatch = doesSourceMatchTarget(sourceNode, pendingTarget, pm)
                    if (sourceMatch) {
                        Timber.i(
                            "CompatLaunchProbe PREEMPTIVE_HIGH_CONFIDENCE target=$pendingTarget " +
                                "via=correlated eventType=$eventType evidenceAgeMs=$age"
                        )
                        CompatibilityModeManager.onPreemptiveEnter(pendingTarget)
                        clearPendingEvidence()
                        return
                    }
                }
                if (age > EVIDENCE_WINDOW_MS) {
                    Timber.i(
                        "CompatLaunchProbe PREEMPTIVE_LABEL_EXPIRED target=$pendingTarget " +
                            "evidenceAgeMs=$age"
                    )
                    clearPendingEvidence()
                }
            }
        } catch (e: Exception) {
            Timber.w(e, "CompatLaunchProbe PREEMPTIVE_CHECK_FAILED")
        }
    }

    private data class TargetLabel(
        val packageName: String,
        val label: String,
        val via: String,
    )

    /**
     * Extract a compatibility target from event fields/source.
     *
     * PackageManager lookups happen once per package per relevant event, and the source subtree is
     * traversed at most once even when multiple compatibility apps are configured.
     */
    private fun extractTargetFromEvent(
        evtTextItems: List<String>?,
        evtDesc: String?,
        sourceNode: AccessibilityNodeInfo?,
        pm: PackageManager,
    ): TargetLabel? {
        val labels =
            enabledPackages.mapNotNull { compatPkg ->
                try {
                    val appInfo = pm.getApplicationInfo(compatPkg, 0)
                    val label = pm.getApplicationLabel(appInfo).toString().trim()
                    label.takeIf { it.isNotEmpty() }?.let {
                        TargetLabel(packageName = compatPkg, label = it, via = "")
                    }
                } catch (_: Exception) {
                    null
                }
            }
        if (labels.isEmpty()) return null

        fun matchesCandidate(candidate: String?, label: String): Boolean {
            val value = candidate?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            return value.equals(label, ignoreCase = true) ||
                value
                    .replace(RECENTS_LABEL_SUFFIX_REGEX, "")
                    .trim()
                    .equals(label, ignoreCase = true)
        }

        val sourceMatches =
            if (sourceNode != null) {
                val labelToPkg = LinkedHashMap<String, String>(labels.size)
                labels.forEach { labelToPkg.putIfAbsent(it.label.lowercase(), it.packageName) }
                collectSubtreeMatches(
                    rootNode = sourceNode,
                    labelToPkg = labelToPkg,
                    maxNodes = 30,
                    maxDepth = 3,
                )
            } else {
                emptySet()
            }

        // Preserve the original matching priority exactly: configured-package order first, then
        // desc → text → source for each package.
        for (target in labels) {
            if (matchesCandidate(evtDesc, target.label)) {
                return target.copy(via = "desc")
            }
            if (evtTextItems?.any { matchesCandidate(it, target.label) } == true) {
                return target.copy(via = "text")
            }
            if (target.packageName in sourceMatches) {
                return target.copy(via = "source")
            }
        }

        return null
    }

    /**
     * Check if the interaction source node matches a target package.
     * Searches source's local subtree for the target's label.
     */
    private fun doesSourceMatchTarget(
        sourceNode: AccessibilityNodeInfo?,
        targetPkg: String,
        pm: PackageManager
    ): Boolean {
        if (sourceNode == null) return false
        val label = try {
            val appInfo = pm.getApplicationInfo(targetPkg, 0)
            pm.getApplicationLabel(appInfo).toString().trim()
        } catch (e: Exception) { return false }

        val result = searchSubtree(sourceNode,
            mapOf(label.lowercase() to targetPkg), maxNodes = 30, maxDepth = 3)
        return result != null
    }

    /**
     * Schedule a timeout to clear stale pending label evidence.
     * Event-driven: single timeout job, not polling.
     */
    private var evidenceTimeoutJob: Job? = null

    private fun scheduleEvidenceTimeout(target: String) {
        evidenceTimeoutJob?.cancel()
        evidenceTimeoutJob = serviceScope.launch {
            delay(EVIDENCE_WINDOW_MS)
            if (pendingLabelTarget == target) {
                Timber.i("CompatLaunchProbe PREEMPTIVE_LABEL_EXPIRED target=$target reason=timeout")
                clearPendingEvidence()
            }
        }
    }

    private fun clearPendingEvidence() {
        pendingLabelTarget = null
        pendingLabelTimestamp = 0L
        evidenceTimeoutJob?.cancel()
        evidenceTimeoutJob = null
    }

    private fun collectSubtreeMatches(
        rootNode: AccessibilityNodeInfo,
        labelToPkg: Map<String, String>,
        maxNodes: Int,
        maxDepth: Int,
    ): Set<String> {
        val matches = LinkedHashSet<String>()
        var nodesVisited = 0
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.addLast(rootNode to 0)
        try {
            while (queue.isNotEmpty() && nodesVisited < maxNodes) {
                val (node, depth) = queue.removeFirst()
                nodesVisited++
                if (depth > maxDepth) continue

                node.text
                    ?.toString()
                    ?.trim()
                    ?.lowercase()
                    ?.let(labelToPkg::get)
                    ?.let(matches::add)
                node.contentDescription
                    ?.toString()
                    ?.trim()
                    ?.lowercase()
                    ?.let(labelToPkg::get)
                    ?.let(matches::add)

                for (i in 0 until node.childCount) {
                    node.getChild(i)?.let { queue.addLast(it to depth + 1) }
                }
            }
        } catch (_: Exception) {
            // Node may become stale.
        }
        return matches
    }

    /**
     * BFS search within a local subtree (source node and its descendants).
     * Hard limits: maxNodes=30, maxDepth=3.
     */
    private fun searchSubtree(
        rootNode: AccessibilityNodeInfo,
        labelToPkg: Map<String, String>,
        maxNodes: Int,
        maxDepth: Int
    ): String? {
        var nodesVisited = 0
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.addLast(rootNode to 0)
        try {
            while (queue.isNotEmpty() && nodesVisited < maxNodes) {
                val (node, depth) = queue.removeFirst()
                nodesVisited++
                if (depth > maxDepth) continue
                val nodeText = node.text?.toString()?.trim()?.lowercase()
                if (nodeText != null) {
                    val pkg = labelToPkg[nodeText]
                    if (pkg != null) return pkg
                }
                val nodeDesc = node.contentDescription?.toString()?.trim()?.lowercase()
                if (nodeDesc != null) {
                    val pkg = labelToPkg[nodeDesc]
                    if (pkg != null) return pkg
                }
                for (i in 0 until node.childCount) {
                    val child = node.getChild(i) ?: continue
                    queue.addLast(child to depth + 1)
                }
            }
        } catch (_: Exception) {
            // Node may become stale
        }
        return null
    }

    private var pairingOverlayView: View? = null

    private fun showPairingCodeOverlayInternal(
        pairingPort: Int,
        onSubmit: (Int, String) -> Unit,
        onCancel: () -> Unit,
    ) {
        removePairingCodeOverlay()
        val windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        val inputMethodManager = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()

        val night =
            resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
                Configuration.UI_MODE_NIGHT_YES
        val backgroundColor = if (night) Color.rgb(40, 40, 40) else Color.WHITE
        val textColor = if (night) Color.WHITE else Color.rgb(25, 25, 25)
        val secondaryTextColor = if (night) Color.LTGRAY else Color.DKGRAY

        fun labeledNumberInput(
            label: String,
            initialValue: String = "",
            maxLength: Int,
            hintText: String,
        ): LinearLayout {
            val input =
                EditText(this).apply {
                    setText(initialValue)
                    hint = hintText
                    inputType = InputType.TYPE_CLASS_NUMBER
                    filters = arrayOf(InputFilter.LengthFilter(maxLength))
                    setSingleLine(true)
                    setTextColor(textColor)
                    setHintTextColor(secondaryTextColor)
                    textSize = 18f
                    minHeight = dp(48)
                    setPadding(dp(8), dp(4), dp(8), dp(4))
                }
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(
                    TextView(this@ForegroundAppAccessibilityService).apply {
                        text = label
                        setTextColor(textColor)
                        textSize = 13f
                        setPadding(0, dp(6), 0, 0)
                    }
                )
                addView(input)
                tag = input
            }
        }

        val portField =
            labeledNumberInput(
                label = getString(com.zaneschepke.wireguardautotunnel.R.string.system_privilege_pair_port_editable),
                initialValue = pairingPort.toString(),
                maxLength = 5,
                hintText = getString(com.zaneschepke.wireguardautotunnel.R.string.system_privilege_pair_port_hint),
            )
        val portInput = portField.tag as EditText

        val codeField =
            labeledNumberInput(
                label = getString(com.zaneschepke.wireguardautotunnel.R.string.system_privilege_pair_code),
                maxLength = 6,
                hintText = getString(com.zaneschepke.wireguardautotunnel.R.string.system_privilege_pair_code_hint),
            )
        val codeInput = codeField.tag as EditText

        val container =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(18), dp(14), dp(18), dp(12))
                background =
                    GradientDrawable().apply {
                        setColor(backgroundColor)
                        cornerRadius = dp(16).toFloat()
                    }
                elevation = dp(8).toFloat()

                addView(
                    TextView(this@ForegroundAppAccessibilityService).apply {
                        text = getString(com.zaneschepke.wireguardautotunnel.R.string.system_privilege_pair_overlay_title)
                        setTextColor(textColor)
                        textSize = 18f
                    }
                )
                addView(
                    TextView(this@ForegroundAppAccessibilityService).apply {
                        text =
                            getString(
                                com.zaneschepke.wireguardautotunnel.R.string.system_privilege_pair_overlay_desc_editable,
                            )
                        setTextColor(secondaryTextColor)
                        textSize = 14f
                        setPadding(0, dp(4), 0, dp(4))
                    }
                )
                addView(portField)
                addView(codeField)
                addView(
                    LinearLayout(this@ForegroundAppAccessibilityService).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.END
                        setPadding(0, dp(4), 0, 0)
                        addView(
                            Button(this@ForegroundAppAccessibilityService).apply {
                                text = getString(android.R.string.cancel)
                                setOnClickListener {
                                    removePairingCodeOverlay()
                                    onCancel()
                                }
                            }
                        )
                        addView(
                            Button(this@ForegroundAppAccessibilityService).apply {
                                text = getString(com.zaneschepke.wireguardautotunnel.R.string.system_privilege_pair_confirm)
                                setOnClickListener {
                                    val port = portInput.text?.toString()?.toIntOrNull()
                                    val code = codeInput.text?.toString().orEmpty()
                                    if (port == null || port !in 1..65535) {
                                        portInput.error =
                                            getString(
                                                com.zaneschepke.wireguardautotunnel.R.string.system_privilege_pair_port_error
                                            )
                                        return@setOnClickListener
                                    }
                                    if (code.length != 6 || code.any { !it.isDigit() }) {
                                        codeInput.error =
                                            getString(
                                                com.zaneschepke.wireguardautotunnel.R.string.system_privilege_pair_code_error
                                            )
                                        return@setOnClickListener
                                    }
                                    removePairingCodeOverlay()
                                    onSubmit(port, code)
                                }
                            }
                        )
                    }
                )
            }

        val params =
            WindowManager.LayoutParams(
                (resources.displayMetrics.widthPixels * 0.92f).toInt(),
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                // Keep WG Tunnel's editor away from Android's own bottom pairing sheet so the
                // system's six-digit code and pairing endpoint remain visible while typing.
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = dp(96)
                softInputMode =
                    WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                        WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE
            }

        runCatching {
            windowManager.addView(container, params)
            pairingOverlayView = container
            codeInput.postDelayed(
                {
                    if (pairingOverlayView === container) {
                        codeInput.requestFocus()
                        codeInput.setSelection(codeInput.text?.length ?: 0)
                        inputMethodManager.showSoftInput(codeInput, InputMethodManager.SHOW_IMPLICIT)
                    }
                },
                120L,
            )
            Timber.i("SystemPrivilege PAIR_OVERLAY_SHOWN port=$pairingPort position=TOP editablePort=true")
        }.onFailure {
            Timber.w(it, "SystemPrivilege PAIR_OVERLAY_SHOW_FAILED")
            pairingOverlayView = null
        }
    }

    private fun removePairingCodeOverlay() {
        val view = pairingOverlayView ?: return
        pairingOverlayView = null
        runCatching {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeViewImmediate(view)
        }.onFailure { Timber.w(it, "SystemPrivilege PAIR_OVERLAY_REMOVE_FAILED") }
    }


    private fun isSettingsPackage(packageName: String?): Boolean {
        if (packageName == null || (packageName != "com.android.settings" && !packageName.endsWith(".settings", true))) return false
        return runCatching {
            val flags = packageManager.getApplicationInfo(packageName, 0).flags
            flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        }.getOrDefault(false)
    }

    private fun collectPairingNodeTexts(
        root: AccessibilityNodeInfo?,
        texts: MutableSet<String>,
        maxNodes: Int = 220,
    ) {
        if (root == null) return
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(root to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < maxNodes) {
            val (node, depth) = queue.removeFirst()
            visited++
            runCatching {
                node.text
                    ?.toString()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let(texts::add)
                node.contentDescription
                    ?.toString()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let(texts::add)
            }
            if (depth >= 12) continue
            for (index in 0 until node.childCount) {
                runCatching { node.getChild(index) }
                    .getOrNull()
                    ?.let { queue.addLast(it to depth + 1) }
            }
        }
    }

    private fun advancePairingSettings(root: AccessibilityNodeInfo?, texts: Set<String>) {
        val policy = pairingAutomation ?: return
        val now = SystemClock.elapsedRealtime()
        if (policy.expired(now)) { endPairingSheetCapture(); return }
        if (root == null || !isSettingsPackage(root.packageName?.toString())) return
        val nodes = ArrayDeque<AccessibilityNodeInfo>()
        nodes.add(root)
        var scanned = 0
        var wireless: AccessibilityNodeInfo? = null
        var toggle: AccessibilityNodeInfo? = null
        var pairing: AccessibilityNodeInfo? = null
        var confirm: AccessibilityNodeInfo? = null
        val networkDialog = PairingAutomationPolicy.networkConfirmation(texts)
        while (nodes.isNotEmpty() && scanned++ < 150) {
            val node = nodes.removeFirst()
            val text = node.text?.toString().orEmpty().ifBlank { node.contentDescription?.toString().orEmpty() }
            if (node.isEnabled) {
                if (PairingAutomationPolicy.pairingEntry(text)) pairing = node
                if (PairingAutomationPolicy.wirelessEntry(text)) wireless = node
                if (node.isCheckable && !node.isChecked && PairingAutomationPolicy.wirelessToggle(text)) toggle = node
                if (networkDialog && text.trim().lowercase() in setOf("allow", "允许")) confirm = node
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let(nodes::addLast)
        }
        val action = when {
            confirm != null -> PairingAutomationPolicy.Action.CONFIRM_NETWORK to confirm
            pairing != null -> PairingAutomationPolicy.Action.OPEN_PAIRING to pairing
            toggle != null -> PairingAutomationPolicy.Action.ENABLE_WIRELESS to toggle
            wireless != null -> PairingAutomationPolicy.Action.OPEN_WIRELESS to wireless
            else -> return
        }
        var clickable = action.second ?: return
        repeat(3) {
            if (!clickable.isClickable) clickable.parent?.let { clickable = it }
        }
        if (clickable.isClickable && clickable.isEnabled && policy.permit(action.first, now)) {
            val clicked = clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            Timber.i("SystemPrivilege PAIR_SETTINGS_STEP action=${action.first} clicked=$clicked")
        }
    }

    private fun maybeCaptureWirelessDebuggingPairingSheet(
        event: AccessibilityEvent,
        eventPkg: String,
    ) {
        if (
            event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
                event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
                event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
                event.eventType != AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
        ) {
            return
        }

        val texts = LinkedHashSet<String>(48)

        // Use event text/source when the event itself belongs to Android Settings.
        if (isSettingsPackage(eventPkg)) {
            runCatching {
                event.text
                    ?.mapNotNull { it?.toString()?.trim() }
                    ?.filterTo(texts) { it.isNotEmpty() }
                event.contentDescription
                    ?.toString()
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?.let(texts::add)
                collectPairingNodeTexts(event.source, texts, maxNodes = 120)
            }
        }

        // IMPORTANT: an accessibility overlay can become rootInActiveWindow and hide the Settings
        // tree from that API. Scan interactive windows as well so the underlying
        // com.android.settings AdbWirelessDialog remains readable after our fallback overlay is
        // shown. This scan only runs during the explicit short-lived pairing session.
        val scannedWindowIds = HashSet<Int>(6)
        runCatching {
            for (window in windows) {
                val windowRoot = runCatching { window.root }.getOrNull() ?: continue
                val packageName =
                    runCatching { windowRoot.packageName?.toString() }.getOrNull()
                if (!isSettingsPackage(packageName)) continue
                if (!scannedWindowIds.add(window.id)) continue
                collectPairingNodeTexts(windowRoot, texts)
            }
        }

        // Fallback for OEMs that do not expose the dialog as a separate interactive window.
        val activeRoot =
            try {
                rootInActiveWindow
            } catch (_: Exception) {
                null
            }
        val activeRootPkg =
            runCatching { activeRoot?.packageName?.toString() }.getOrNull()
        if (isSettingsPackage(activeRootPkg)) {
            collectPairingNodeTexts(activeRoot, texts)
            advancePairingSettings(activeRoot, texts)
        }

        if (texts.isEmpty()) return
        val combined = texts.joinToString("\n")
        val lower = combined.lowercase()

        // Do not react to unrelated six-digit values in Settings. Require the explicit system
        // Wireless Debugging pairing sheet semantics first.
        val looksLikePairingSheet =
            "与设备配对" in combined ||
                "wlan 配对码" in lower ||
                ("配对码" in combined && "ip 地址" in lower) ||
                "pair with device" in lower ||
                "wi-fi pairing code" in lower ||
                "wifi pairing code" in lower ||
                ("pairing code" in lower &&
                    ("ip address" in lower || "ip address & port" in lower))
        if (!looksLikePairingSheet) return

        val endpointMatch =
            Regex("""(?<!\d)((?:\d{1,3}\.){3}\d{1,3})\s*:\s*(\d{1,5})(?!\d)""")
                .find(combined)
                ?: return
        val host = endpointMatch.groupValues[1]
        val port = endpointMatch.groupValues[2].toIntOrNull()?.takeIf { it in 1..65535 } ?: return
        if (
            host.split('.').size != 4 ||
                host.split('.').any { it.toIntOrNull()?.let { octet -> octet !in 0..255 } != false }
        ) {
            return
        }

        val code =
            Regex("""(?<!\d)(\d{6})(?!\d)""")
                .findAll(combined)
                .map { it.groupValues[1] }
                .firstOrNull()
                ?: return

        val fingerprint = "$host:$port:$code"
        if (fingerprint == lastPairingSheetFingerprint) return
        lastPairingSheetFingerprint = fingerprint

        val callback = pairingSheetCaptureCallback ?: return
        pairingSheetCaptureActive = false
        pairingSheetCaptureCallback = null
        applyCurrentEventTypes()

        // Never log the pairing code. The endpoint is enough for diagnostics.
        Timber.i(
            "SystemPrivilege PAIR_SHEET_CAPTURED host=$host port=$port codeDigits=${code.length}"
        )
        serviceScope.launch { callback(host, port, code) }
    }

    // ==================== Lifecycle ====================

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _isRunning.value = true
        Timber.i("CompatFix: AccessibilityService Connected")

        updateServiceFilter()
    }

    /**
     * Update service package filter to only receive events from relevant packages.
     * This reduces CPU overhead by ignoring events from unrelated apps.
     */
    private fun updateServiceFilter() {
        // Fix E: Start with BASE mode — minimal event types for foreground/LEAVE detection.
        // Pairing capture temporarily adds a few Settings-only text/content events.
        serviceInfo = serviceInfo.apply {
            eventTypes = effectiveEventTypes("BASE")
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            notificationTimeout = 0
            flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            packageNames = null
        }
        currentEventMode = "BASE"

        val et = serviceInfo.eventTypes
        Timber.i("CompatProbe SERVICE_CONFIG mode=BASE " +
                "eventTypes=0x${et.toString(16)} " +
                "flags=0x${serviceInfo.flags.toString(16)} " +
                "notifTimeout=${serviceInfo.notificationTimeout}")
    }

    private fun effectiveEventTypes(mode: String): Int {
        val base = if (mode == "RICH") EVENT_RICH else EVENT_BASE
        return if (pairingSheetCaptureActive) base or PAIRING_EVENT_TYPES else base
    }

    private fun applyCurrentEventTypes() {
        val newEventTypes = effectiveEventTypes(currentEventMode)
        if (serviceInfo.eventTypes == newEventTypes) return
        serviceInfo = serviceInfo.apply { eventTypes = newEventTypes }
        Timber.i(
            "CompatProbe ACCESSIBILITY_EVENTS_APPLIED mode=$currentEventMode " +
                "pairCapture=$pairingSheetCaptureActive eventTypes=0x${newEventTypes.toString(16)}"
        )
    }

    /**
     * Switch between BASE and RICH event modes.
     * Only updates serviceInfo when the effective event set actually changes.
     */
    private fun switchEventMode(targetMode: String) {
        if (targetMode != "BASE" && targetMode != "RICH") return
        val modeChanged = currentEventMode != targetMode
        currentEventMode = targetMode
        val newEventTypes = effectiveEventTypes(targetMode)
        if (!modeChanged && serviceInfo.eventTypes == newEventTypes) return
        serviceInfo = serviceInfo.apply {
            eventTypes = newEventTypes
        }
        Timber.i(
            "CompatProbe ACCESSIBILITY_MODE mode=$targetMode pairCapture=$pairingSheetCaptureActive " +
                "eventTypes=0x${newEventTypes.toString(16)}"
        )
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return

        val eventPkg = event.packageName?.toString() ?: return

        if (pairingSheetCaptureActive) {
            maybeCaptureWirelessDebuggingPairingSheet(event, eventPkg)
        }

        if (eventPkg == this.packageName) return

        // ALWAYS probe log for diagnostics (deduped, scoped to relevant packages)
        probeEvent(event, eventPkg)

        // Only TYPE_WINDOW_STATE_CHANGED drives the actual state machine
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return

        val className = event.className?.toString() ?: "null"

        // Read rootInActiveWindow once: this may cross the Accessibility binder boundary.
        val activeRoot =
            try {
                rootInActiveWindow
            } catch (_: Exception) {
                null
            }
        val rootPkg = activeRoot?.packageName?.toString()
        val activeWindowId = activeRoot?.windowId ?: 0

        // --- RAW EVENT LOG ---
        Timber.i("CompatFix: RAW_EVENT eventType=${event.eventType} " +
                "eventPkg=$eventPkg className=$className " +
                "rootPkg=$rootPkg activeWindowId=$activeWindowId")

        // --- CLASSIFY ---
        val classification = classifyWindow(eventPkg, className, rootPkg)

        // --- WINDOW CLASSIFICATION LOG ---
        val trusted = classification == WindowClassification.TRUSTED_ACTIVITY ||
                classification == WindowClassification.HOME
        Timber.i("CompatFix: WINDOW_CLASSIFICATION pkg=$eventPkg " +
                "classification=$classification trustedForeground=$trusted " +
                "className=$className rootPkg=$rootPkg")

        // --- DECISION ---
        if (!trusted) {
            // Transient overlay — do NOT update confirmedForegroundPackage
            val lastConfirmed = _currentForegroundPackage.value
            Timber.i("CompatFix: FG_EVENT_IGNORED pkg=$eventPkg " +
                    "reason=${classification.name} confirmedForeground=$lastConfirmed")
            return
        }

        // --- CONFIRMED FOREGROUND ---
        // For HOME: use the resolved home package
        // For TRUSTED_ACTIVITY: use rootPkg if available (more accurate), else eventPkg
        val confirmedPkg = when {
            classification == WindowClassification.HOME -> {
                getDefaultHomePackage(this)
            }
            rootPkg != null && rootPkg != eventPkg && rootPkg !in SYSTEM_PACKAGES -> {
                // rootPkg is the real activity underneath
                rootPkg
            }
            else -> eventPkg
        }

        // Skip if same as last confirmed
        val lastConfirmed = _currentForegroundPackage.value
        if (confirmedPkg == lastConfirmed) {
            return
        }

        _currentForegroundPackage.value = confirmedPkg
        Timber.i("CompatFix: FG_CONFIRMED oldPkg=$lastConfirmed newPkg=$confirmedPkg " +
                "source=accessibility classification=$classification " +
                "eventPkg=$eventPkg rootPkg=$rootPkg")

        // Fix E: Dynamic eventTypes — switch to RICH when in Home/Recents, BASE otherwise
        val isHomeOrRecents = confirmedPkg == getDefaultHomePackage(this) ||
                confirmedPkg.contains("launcher", ignoreCase = true) ||
                confirmedPkg.contains("quickstep", ignoreCase = true) ||
                confirmedPkg.contains("recents", ignoreCase = true)
        if (compatibilityEnabled && isHomeOrRecents) {
            switchEventMode("RICH")
        } else {
            switchEventMode("BASE")
        }

        // Notify CompatibilityModeManager
        CompatibilityModeManager.onForegroundAppDetected(confirmedPkg)
    }

    override fun onInterrupt() {
        Timber.w("CompatFix: AccessibilityService Interrupted")
    }

    override fun onDestroy() {
        removePairingCodeOverlay()
        clearPendingEvidence()
        serviceScope.cancel()
        super.onDestroy()
        instance = null
        _isRunning.value = false
        Timber.i("CompatFix: AccessibilityService Destroyed")
    }
}
