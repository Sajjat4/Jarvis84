package com.jarvis.assistant.vision

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScreenInspectionPolicyTest {

    @Test
    fun `visual read and teach questions do not request accessibility when screen share is active`() {
        val visualQueries = listOf(
            "স্ক্রিনে এটা কি লেখা আছে আমাকে একটু পড়ে দাও",
            "এই লাইনটা কী বলছে একটু শিখিয়ে দাও",
            "ভিজ্যুয়ালি দেখে বলতো এটা কোন বিষয়?",
            "What is written on this line? Please explain and teach me.",
            "Read aloud this paragraph and help me understand"
        )

        visualQueries.forEach { query ->
            assertTrue("Expected visual/teach detection for: $query", ScreenInspectionPolicy.isVisualReadOrTeachRequest(query))
            assertFalse(
                "Must NOT request accessibility when Screen Share is active for: $query",
                ScreenInspectionPolicy.shouldRequestAccessibilityForInspectScreen(
                    accessibilityEnabled = false,
                    screenShareActive = true,
                    utterance = query
                )
            )
            assertFalse(
                "Must NOT start automation loop for read/teach query: $query",
                ScreenInspectionPolicy.shouldStartAutomationForInspectScreen(
                    isAutonomousTaskRunning = false,
                    utterance = query,
                    hasFollowUpWork = true
                )
            )
            assertTrue(
                "inspect_screen should stay read-only info tool for: $query",
                ScreenInspectionPolicy.isReadOnlyInfoTool(
                    toolName = "inspect_screen",
                    isAutonomousTaskRunning = false,
                    utterance = query
                )
            )
        }
    }

    @Test
    fun `explicit ui action requests still require accessibility and start automation when disabled`() {
        val actionQueries = listOf(
            "Install বাটনে ক্লিক করো",
            "Tap the Save button and type hello",
            "নিচে স্ক্রল করো তারপর ওপেন করো"
        )

        actionQueries.forEach { query ->
            assertFalse("Explicit UI action should not be visual-only: $query", ScreenInspectionPolicy.isVisualReadOrTeachRequest(query))
            assertTrue(
                "Should request accessibility when disabled even with Screen Share on for UI action: $query",
                ScreenInspectionPolicy.shouldRequestAccessibilityForInspectScreen(
                    accessibilityEnabled = false,
                    screenShareActive = true,
                    utterance = query
                )
            )
            assertTrue(
                "Should allow starting automation for UI action: $query",
                ScreenInspectionPolicy.shouldStartAutomationForInspectScreen(
                    isAutonomousTaskRunning = false,
                    utterance = query,
                    hasFollowUpWork = true
                )
            )
        }
    }

    @Test
    fun `inspect screen requests accessibility when both accessibility and screen share are off`() {
        assertTrue(
            ScreenInspectionPolicy.shouldRequestAccessibilityForInspectScreen(
                accessibilityEnabled = false,
                screenShareActive = false,
                utterance = "What is written here?"
            )
        )
        assertFalse(
            ScreenInspectionPolicy.shouldRequestAccessibilityForInspectScreen(
                accessibilityEnabled = true,
                screenShareActive = false,
                utterance = "Click Next"
            )
        )
    }

    @Test
    fun `highlight_screen_region is always read-only without triggering accessibility loop`() {
        assertTrue(
            ScreenInspectionPolicy.isReadOnlyInfoTool(
                toolName = "highlight_screen_region",
                isAutonomousTaskRunning = true,
                utterance = "এই লাইনটা বুঝিয়ে দাও"
            )
        )
    }

    @Test
    fun `slow web reading and video class question classifiers behave accurately`() {
        assertTrue(ScreenInspectionPolicy.isSlowReadAloudRequest("পেজটা আস্তে আস্তে পড়ে পড়ে শোনাও"))
        assertTrue(ScreenInspectionPolicy.isSlowReadAloudRequest("Read this page slowly line by line"))
        assertFalse(ScreenInspectionPolicy.isSlowReadAloudRequest("WhatsApp open koro"))

        assertTrue(ScreenInspectionPolicy.isVideoClassQuestion("স্যার এটা কীভাবে কাজ করছে?"))
        assertTrue(ScreenInspectionPolicy.isVideoClassQuestion("এটা একটু বুঝিয়ে দাও"))
        assertFalse(ScreenInspectionPolicy.isVideoClassQuestion("ভিডিওটা পজ করো"))
        assertFalse(ScreenInspectionPolicy.isVideoClassQuestion("Click next video"))
    }

    @Test
    fun `screen-first launch guard skips relaunching an app already in the foreground`() {
        assertTrue(
            ScreenInspectionPolicy.shouldSkipRedundantAppLaunch(
                requestedPackage = "com.facebook.orca",
                currentForegroundPackage = "com.facebook.orca",
                hasPlayStoreQuery = false
            )
        )
        assertFalse(
            ScreenInspectionPolicy.shouldSkipRedundantAppLaunch(
                requestedPackage = "com.facebook.orca",
                currentForegroundPackage = "com.android.chrome",
                hasPlayStoreQuery = false
            )
        )
        assertFalse(
            ScreenInspectionPolicy.shouldSkipRedundantAppLaunch(
                requestedPackage = "com.android.vending",
                currentForegroundPackage = "com.android.vending",
                hasPlayStoreQuery = true
            )
        )
    }
}
