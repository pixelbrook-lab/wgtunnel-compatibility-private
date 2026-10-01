package com.zaneschepke.wireguardautotunnel.core.compatibility

import org.junit.Assert.*
import org.junit.Test

class CompatibilityWorkflowTest {
    private fun status(enabled: Boolean = true, count: Int = 1, smart: Boolean = true,
        verified: Boolean = false, running: Boolean = false, accessibility: Boolean = false,
        usage: Boolean = false) = CompatibilityReadiness.status(enabled, count, smart, verified, running, accessibility, usage)

    @Test fun exclusionNeedsNoMonitoring() {
        assertEquals(CompatibilityReadiness.Status.EXCLUDE_READY, status(smart = false))
    }
    @Test fun accessibilityAloneIsReady() {
        assertEquals(CompatibilityReadiness.Status.ACCESSIBILITY, status(accessibility = true))
    }
    @Test fun usageAloneIsFallback() {
        assertEquals(CompatibilityReadiness.Status.USAGE_FALLBACK, status(usage = true))
    }
    @Test fun bindingIsNotVerification() {
        assertEquals(CompatibilityReadiness.Status.VERIFYING, status(running = true))
        assertEquals(CompatibilityReadiness.Status.USAGE_FALLBACK, status(running = true, usage = true))
    }
    @Test fun staleVerificationCannotShowReady() {
        assertEquals(CompatibilityReadiness.Status.MISSING, status(verified = true))
        assertEquals(CompatibilityReadiness.Status.FAST_READY, status(verified = true, running = true))
    }
    @Test fun prerequisitesOverrideReadiness() {
        assertEquals(CompatibilityReadiness.Status.DISABLED, status(enabled = false, verified = true, running = true))
        assertEquals(CompatibilityReadiness.Status.CHOOSE_APPS, status(count = 0, accessibility = true))
    }
    @Test fun runtimeGrantTargetsCurrentUser() {
        val request = PermissionCommandPolicy.Request(PermissionCommandPolicy.Kind.RUNTIME, "android.permission.CAMERA")
        assertEquals("pm grant --user 10 'com.example.target' 'android.permission.CAMERA'",
            PermissionCommandPolicy.command("com.example.target", request, true, 10))
        assertTrue(PermissionCommandPolicy.command("com.example.target", request, false, 10).startsWith("pm revoke --user 10"))
    }
    @Test fun specialRevokeRestoresDefault() {
        assertEquals("cmd appops set --user 0 'com.example.target' SYSTEM_ALERT_WINDOW default",
            PermissionCommandPolicy.command("com.example.target", PermissionCommandPolicy.Request(PermissionCommandPolicy.Kind.OVERLAY), false, 0))
    }
    @Test fun batteryCommandsNeverAcceptShellSyntax() {
        assertEquals("dumpsys deviceidle whitelist +com.example.target",
            PermissionCommandPolicy.command("com.example.target", PermissionCommandPolicy.Request(PermissionCommandPolicy.Kind.BATTERY), true, 0))
        listOf("com.example;id", "com.example\nreboot", "com.example'", "com..example", "com.1example").forEach {
            assertFalse(it, PermissionCommandPolicy.validPackage(it))
        }
    }
    @Test(expected = IllegalArgumentException::class) fun rejectsPermissionInjection() {
        PermissionCommandPolicy.command("com.example.target",
            PermissionCommandPolicy.Request(PermissionCommandPolicy.Kind.RUNTIME, "android.permission.CAMERA';id"), true, 0)
    }
    @Test(expected = IllegalArgumentException::class) fun rejectsNegativeUser() {
        PermissionCommandPolicy.command("com.example.target", PermissionCommandPolicy.Request(PermissionCommandPolicy.Kind.BATTERY), true, -1)
    }
    @Test fun automationIsBoundedAndEachActionRunsOnce() {
        val policy = PairingAutomationPolicy(1000)
        assertFalse(policy.permit(PairingAutomationPolicy.Action.OPEN_WIRELESS, 999))
        assertTrue(policy.permit(PairingAutomationPolicy.Action.OPEN_WIRELESS, 1001))
        assertFalse(policy.permit(PairingAutomationPolicy.Action.OPEN_WIRELESS, 1002))
        assertFalse(policy.permit(PairingAutomationPolicy.Action.OPEN_PAIRING, 61001))
        assertTrue(policy.expired(61001))
    }
    @Test fun genericAllowDialogIsNotWirelessConsent() {
        assertFalse(PairingAutomationPolicy.networkConfirmation(listOf("Allow", "Camera permission")))
        assertTrue(PairingAutomationPolicy.networkConfirmation(listOf("Allow wireless debugging on this network?", "Allow")))
        assertFalse(PairingAutomationPolicy.pairingEntry("Pair device with pairing code malicious"))
        assertTrue(PairingAutomationPolicy.pairingEntry("使用配对码配对设备"))
    }
    @Test fun payloadCannotSpoofEventTag() {
        val parser = ActivityEventLogParser()
        assertNull(parser.parse("I/unknown: [0,1,2,com.example/.Activity,wm_resume_activity]"))
        assertNull(parser.parse("I/fake_wm_resume_activity: [0,1,2,com.example/.Activity]"))
    }
    @Test fun warmTaskUsesObservedCacheAndRemovalClearsIt() {
        val parser = ActivityEventLogParser()
        assertNull(parser.parse("I/wm_task_to_front: [0,7]"))
        assertEquals("com.example", parser.parse("I/wm_create_activity: [0,12,7,com.example/.Activity]")?.packageName)
        assertEquals(ActivityEventLogParser.Event.STARTING, parser.parse("I/wm_task_to_front: [0,7]")?.event)
        parser.parse("I/wm_task_removed: [7,0]")
        assertNull(parser.parse("I/wm_task_to_front: [0,7]"))
    }
    @Test fun taskCacheIsBounded() {
        val parser = ActivityEventLogParser()
        for (task in 1..129) parser.parse("I/wm_create_activity: [0,12,$task,com.example/.Activity]")
        assertNull(parser.parse("I/wm_task_to_front: [0,1]"))
        assertNotNull(parser.parse("I/wm_task_to_front: [0,129]"))
        parser.clear()
        assertNull(parser.parse("I/wm_task_to_front: [0,129]"))
    }
    @Test fun restartAndResumeAreForegroundConfirmationAccordingToAosp() {
        val parser = ActivityEventLogParser()
        assertEquals(ActivityEventLogParser.Event.RESUMING, parser.parse("I/wm_restart_activity: [0,1,7,com.example/.Activity]")?.event)
        assertEquals(ActivityEventLogParser.Event.RESUMING, parser.parse("I/wm_resume_activity: [0,1,7,com.example/.Activity]")?.event)
    }
}
