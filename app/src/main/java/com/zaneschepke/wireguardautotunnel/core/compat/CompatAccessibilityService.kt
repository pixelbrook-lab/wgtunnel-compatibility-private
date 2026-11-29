package com.zaneschepke.wireguardautotunnel.core.compat

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

class CompatAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() {
        super.onServiceConnected()
        connected.value = true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (!observing || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        val windows = runCatching { windows.orEmpty() }.getOrDefault(emptyList())
        val eventWindow = windows.firstOrNull { it.id == event.windowId }
        val transient = !event.isFullScreen || eventWindow?.type in overlayTypes
        val visible =
            if (eventWindow?.type == AccessibilityWindowInfo.TYPE_APPLICATION) setOf(pkg)
            else emptySet()
        _observation.value = ForegroundObservation(pkg, transient, visible)
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        reset()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        reset()
        super.onDestroy()
    }

    private fun reset() {
        connected.value = false
        _observation.value = null
    }

    companion object {
        internal val connected = MutableStateFlow(false)
        private val _observation = MutableStateFlow<ForegroundObservation?>(null)
        internal val observation = _observation.asStateFlow()
        @Volatile internal var observing = false
        private val overlayTypes =
            setOf(
                AccessibilityWindowInfo.TYPE_SYSTEM,
                AccessibilityWindowInfo.TYPE_INPUT_METHOD,
                AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
            )

        internal fun clearObservation() {
            _observation.value = null
        }
    }
}
