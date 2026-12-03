package com.jarvis.assistant.automation.ads

import com.jarvis.assistant.automation.command.CommandParser
import com.jarvis.assistant.automation.command.JarvisCommand
import com.jarvis.assistant.automation.intelligence.LoadingStateDetector
import com.jarvis.assistant.automation.intelligence.LoadingStateDetector.UiNodeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdAndLoadingDetectionTest {

    @Test
    fun `detects indeterminate ProgressBar and browser loading bar cleanly`() {
        val loadingNodes = listOf(
            UiNodeSnapshot(className = "android.widget.ProgressBar", viewId = "com.android.chrome:id/progress_bar", isProgressIndeterminate = true)
        )
        val assessment = LoadingStateDetector.assessSnapshots(loadingNodes, "com.android.chrome")
        assertTrue(assessment.isLoading)
        assertTrue(assessment.confidence >= 0.85f)

        // Media SeekBar must NOT trigger false loading
        val seekBarOnly = listOf(
            UiNodeSnapshot(className = "android.widget.SeekBar", viewId = "com.google.android.youtube:id/time_bar_scrubber", isProgressIndeterminate = false, progressPercent = 0.45f),
            UiNodeSnapshot(className = "android.widget.TextView", text = "Main Video Title Playing")
        )
        val seekAssessment = LoadingStateDetector.assessSnapshots(seekBarOnly, "com.google.android.youtube")
        assertFalse(seekAssessment.isLoading)
    }

    @Test
    fun `detects hydrating sparse WebView vs populated WebView`() {
        val hydrating = listOf(
            UiNodeSnapshot(className = "android.webkit.WebView"),
            UiNodeSnapshot(className = "android.widget.EditText", viewId = "com.android.chrome:id/url_bar", text = "https://example.com")
        )
        assertTrue(LoadingStateDetector.assessSnapshots(hydrating, "com.android.chrome").isLoading)

        val settled = listOf(
            UiNodeSnapshot(className = "android.webkit.WebView"),
            UiNodeSnapshot(className = "android.widget.TextView", text = "Welcome to Example Domain"),
            UiNodeSnapshot(className = "android.widget.TextView", text = "Documentation & Guides"),
            UiNodeSnapshot(className = "android.widget.Button", text = "Get Started Today")
        )
        assertFalse(LoadingStateDetector.assessSnapshots(settled, "com.android.chrome").isLoading)
    }

    @Test
    fun `skips clickable YouTube Skip Ad button and respects countdown lock`() {
        val countdownLocked = listOf(
            AdControlManager.AdNodeDescriptor(
                viewId = "com.google.android.youtube:id/skip_ad_button_text",
                text = "Skip in 5",
                contentDesc = "",
                className = "android.widget.TextView",
                isClickable = true,
                isVisible = true
            )
        )
        assertNull(AdControlManager.findSkipOrCloseCandidate(countdownLocked, "com.google.android.youtube"))
        assertTrue(AdControlManager.isYouTubeCountdownAdVisible(countdownLocked))

        val unlockedSkip = listOf(
            AdControlManager.AdNodeDescriptor(
                viewId = "com.google.android.youtube:id/skip_ad_button_text",
                text = "Skip Ad",
                contentDesc = "",
                className = "android.widget.Button",
                isClickable = true,
                isVisible = true
            )
        )
        val match = AdControlManager.findSkipOrCloseCandidate(unlockedSkip, "com.google.android.youtube")
        assertNotNull(match)
        assertTrue(match!!.isYouTube)
        assertEquals(0, match.nodeIndex)
    }

    @Test
    fun `dismisses browser ad overlay safely without clicking close tab button`() {
        val nodes = listOf(
            AdControlManager.AdNodeDescriptor(
                viewId = "com.android.chrome:id/close_tab",
                text = "",
                contentDesc = "Close",
                className = "android.widget.ImageButton",
                isClickable = true,
                isVisible = true
            ),
            AdControlManager.AdNodeDescriptor(
                viewId = "banner_label",
                text = "Sponsored Advertisement",
                contentDesc = "",
                className = "android.widget.TextView",
                isClickable = false,
                isVisible = true
            ),
            AdControlManager.AdNodeDescriptor(
                viewId = "overlay_dismiss",
                text = "Close Ad",
                contentDesc = "",
                className = "android.widget.Button",
                isClickable = true,
                isVisible = true
            )
        )
        val match = AdControlManager.findSkipOrCloseCandidate(nodes, "com.android.chrome")
        assertNotNull(match)
        assertEquals(2, match!!.nodeIndex)
        assertFalse(match.isYouTube)
    }

    @Test
    fun `parses manual and automatic ad control voice commands in English and Bengali`() {
        assertEquals(JarvisCommand.SkipAd, CommandParser.parse("Jarvis skip this ad").command)
        assertEquals(JarvisCommand.SkipAd, CommandParser.parse("অ্যাড স্কিপ করো").command)
        assertEquals(JarvisCommand.SetAutoAdSkip(true), CommandParser.parse("enable auto ad skip").command)
        assertEquals(JarvisCommand.SetAutoAdSkip(false), CommandParser.parse("অটো অ্যাড স্কিপ বন্ধ করো").command)
    }
}
