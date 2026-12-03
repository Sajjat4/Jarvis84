package com.jarvis.assistant.automation.command

import com.jarvis.assistant.automation.accessibility.RecentsCardMatcher
import com.jarvis.assistant.automation.accessibility.RecentsNodeCandidate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StandbyAndRecentsMatcherTest {

    @Test
    fun closeAppFromMinimizeDoesNotTriggerJarvisStandby() {
        val phrases = listOf(
            "close YouTube from minimize",
            "remove Chrome from minimized",
            "মিনিমাইজ থেকে YouTube বন্ধ করো",
            "মিনিমাইজ থেকে সব অ্যাপ বন্ধ করো",
            "minimize theke Instagram close koro",
            "YouTube টা মিনিমাইজ থেকে কেটে দাও",
            "close all from minimize"
        )
        for (phrase in phrases) {
            assertFalse(
                "Expected standby=false for '$phrase'",
                StandbyAndCloseCommandMatcher.isExplicitStandbyOrMinimizeCommand(phrase)
            )
        }
    }

    @Test
    fun extractsTargetAppFromMinimizeAndRecentsCommands() {
        assertEquals("youtube", StandbyAndCloseCommandMatcher.extractCloseAppTarget("close YouTube from minimize"))
        assertEquals("chrome", StandbyAndCloseCommandMatcher.extractCloseAppTarget("remove Chrome from minimized"))
        assertEquals("youtube", StandbyAndCloseCommandMatcher.extractCloseAppTarget("মিনিমাইজ থেকে YouTube বন্ধ করো"))
        assertEquals("instagram", StandbyAndCloseCommandMatcher.extractCloseAppTarget("minimize theke Instagram close koro"))
        assertEquals("__ALL__", StandbyAndCloseCommandMatcher.extractCloseAppTarget("মিনিমাইজ থেকে সব অ্যাপ বন্ধ করো"))
        assertEquals("__ALL__", StandbyAndCloseCommandMatcher.extractCloseAppTarget("close all from minimize"))
    }

    @Test
    fun explicitJarvisStandbyCommandsTriggerStandbyAndNotCloseApp() {
        val standbyPhrases = listOf(
            "minimize",
            "go to background",
            "sleep jarvis",
            "hang up",
            "মিনিমাইজ হও",
            "ব্যাকগ্রাউন্ডে চলে যাও",
            "স্লিপ করো",
            "হ্যাং আপ করো"
        )
        for (phrase in standbyPhrases) {
            assertTrue(
                "Expected standby=true for '$phrase'",
                StandbyAndCloseCommandMatcher.isExplicitStandbyOrMinimizeCommand(phrase)
            )
            assertNull(
                "Expected closeAppTarget=null for '$phrase'",
                StandbyAndCloseCommandMatcher.extractCloseAppTarget(phrase)
            )
        }
    }

    @Test
    fun recentsCardMatcherMatchesLargeCardOrHeaderAssociatedSnapshot() {
        val nodes = listOf(
            RecentsNodeCandidate(
                index = 0,
                label = "YouTube",
                contentDescription = "YouTube",
                viewId = "com.android.systemui:id/title",
                packageName = "com.android.systemui",
                left = 200,
                top = 260,
                right = 500,
                bottom = 320,
                isClickable = true,
                supportsDismissAction = false
            ),
            RecentsNodeCandidate(
                index = 1,
                label = "",
                contentDescription = "",
                viewId = "com.android.systemui:id/snapshot",
                packageName = "com.android.systemui",
                left = 180,
                top = 340,
                right = 900,
                bottom = 1480,
                isClickable = true,
                supportsDismissAction = true
            )
        )
        val matched = RecentsCardMatcher.findMatchingCard(
            nodes = nodes,
            targetQuery = "youtube",
            resolvedPackage = "com.google.android.youtube",
            resolvedLabel = "YouTube",
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertNotNull(matched)
        assertEquals(1, matched!!.index)

        val swipeUp = RecentsCardMatcher.computeSwipeToDismiss(matched, 1080, 2400, attemptIndex = 0)
        assertTrue(swipeUp.endY < swipeUp.startY)

        val swipeSide = RecentsCardMatcher.computeSwipeToDismiss(matched, 1080, 2400, attemptIndex = 1)
        assertEquals(swipeSide.startY, swipeSide.endY, 1f)
    }

    @Test
    fun miuiTwoColumnRecentsGridDetectsLayoutAndSwipesOutwardHorizontally() {
        val leftCard = RecentsNodeCandidate(
            index = 0,
            label = "YouTube",
            contentDescription = "YouTube",
            viewId = "com.miui.home:id/task_view_thumbnail",
            packageName = "com.miui.home",
            left = 48,
            top = 360,
            right = 510,
            bottom = 1120,
            isClickable = true,
            supportsDismissAction = true
        )
        val rightCard = RecentsNodeCandidate(
            index = 1,
            label = "Chrome",
            contentDescription = "Chrome",
            viewId = "com.miui.home:id/task_view_thumbnail",
            packageName = "com.miui.home",
            left = 570,
            top = 360,
            right = 1032,
            bottom = 1120,
            isClickable = true,
            supportsDismissAction = true
        )
        val nodes = listOf(leftCard, rightCard)
        val layout = RecentsCardMatcher.detectRecentsLayout(nodes, screenWidth = 1080, screenHeight = 2400)
        assertEquals(com.jarvis.assistant.automation.accessibility.RecentsLayoutKind.GRID_2_COLUMN, layout)

        val leftSwipe = RecentsCardMatcher.computeSwipeToDismiss(leftCard, 1080, 2400, attemptIndex = 0, layoutKind = layout)
        assertEquals(leftSwipe.startY, leftSwipe.endY, 1f)
        assertTrue("Left-column MIUI card should swipe left outward", leftSwipe.endX < leftSwipe.startX)

        val rightSwipe = RecentsCardMatcher.computeSwipeToDismiss(rightCard, 1080, 2400, attemptIndex = 0, layoutKind = layout)
        assertEquals(rightSwipe.startY, rightSwipe.endY, 1f)
        assertTrue("Right-column MIUI card should swipe right outward", rightSwipe.endX > rightSwipe.startX)
    }
}
