package com.jarvis.assistant.automation.intelligence

import android.graphics.Rect
import com.jarvis.assistant.data.appintelligence.InstalledAppRecord
import com.jarvis.assistant.vision.UiElementInfo
import com.jarvis.assistant.vision.VisualTaskOrchestrator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FilesAndOrchestratorFixesTest {

    private val orchestrator = VisualTaskOrchestrator()

    private fun element(
        text: String = "",
        desc: String = "",
        viewId: String = ""
    ) = UiElementInfo(
        id = 1,
        text = text,
        contentDescription = desc,
        className = "android.widget.TextView",
        viewId = viewId,
        bounds = Rect().apply { left = 0; top = 0; right = 400; bottom = 100 },
        isClickable = true,
        isCheckable = false,
        isChecked = false,
        isEditable = false,
        isScrollable = false
    )

    @Test
    fun filesByGoogleResolvesBothInCatalogAndInstalledApps() {
        val catalogHit = AppAliasResolver.lookupKnownCatalog("Files by Google")
        assertNotNull(catalogHit)
        assertEquals("com.google.android.apps.nbu.files", catalogHit!!.packageName)

        val bnHit = AppAliasResolver.lookupKnownCatalog("ফাইলস বাই গুগল")
        assertNotNull(bnHit)
        assertEquals("com.google.android.apps.nbu.files", bnHit!!.packageName)

        val installed = listOf(
            InstalledAppRecord(
                packageName = "com.google.android.apps.nbu.files",
                appName = "Files",
                normalizedName = AppAliasResolver.normalizeToken("Files"),
                aliases = AppAliasResolver.buildAliasesForApp("Files", "com.google.android.apps.nbu.files"),
                launchActivity = "com.google.android.apps.nbu.files.home.HomeActivity",
                category = "tools",
                versionName = "1.0",
                isInstalled = true,
                isLaunchable = true,
                lastUpdatedMs = 1000L
            )
        )
        val resolved = AppAliasResolver.resolveInstalled("open files by google", installed)
        assertTrue(resolved is AppResolutionResult.ExactMatch || resolved is AppResolutionResult.AliasMatch)
    }

    @Test
    fun googleAiStudioContextNeverTriggersOutsideBrowser() {
        val chromeOnAiStudioElements = listOf(
            element(text = "aistudio.google.com/prompts/new_chat", viewId = "com.android.chrome:id/url_bar"),
            element(text = "Google AI Studio")
        )
        // False trigger scenario from bug report: non-browser screen happened to contain AI Studio text
        assertFalse(
            orchestrator.isGoogleAiStudioContext(
                browserPackage = false,
                isExplicitBrowserUrlTarget = false,
                requestedInputLower = "hello",
                visibleUiTextLower = "google ai studio aistudio.google",
                elements = chromeOnAiStudioElements
            )
        )
        // Inside browser pointing at another URL bar site -> still false
        assertFalse(
            orchestrator.isGoogleAiStudioContext(
                browserPackage = true,
                isExplicitBrowserUrlTarget = false,
                requestedInputLower = "hello",
                visibleUiTextLower = "google ai studio",
                elements = listOf(element(text = "play.google.com/store", viewId = "com.android.chrome:id/url_bar"))
            )
        )
        // True ONLY in browser on aistudio.google.com when typing a prompt
        assertTrue(
            orchestrator.isGoogleAiStudioContext(
                browserPackage = true,
                isExplicitBrowserUrlTarget = false,
                requestedInputLower = "create a calculator",
                visibleUiTextLower = "google ai studio aistudio.google",
                elements = chromeOnAiStudioElements
            )
        )
    }

    @Test
    fun headerProfileGuardPreventsProfileDetourUnlessRequested() {
        assertTrue(
            orchestrator.isHeaderProfileTapGuardTriggered(
                targetName = "MD Ifat Shaik",
                targetLabel = "MD Ifat Shaik",
                targetTop = 100,
                screenHeight = 2400,
                hasActiveComposer = true,
                taskGoal = "Send message to Ifat on Messenger"
            )
        )
        assertFalse(
            orchestrator.isHeaderProfileTapGuardTriggered(
                targetName = "Audio call",
                targetLabel = "Audio call",
                targetTop = 100,
                screenHeight = 2400,
                hasActiveComposer = true,
                taskGoal = "Call Ifat on Messenger"
            )
        )
        assertFalse(
            orchestrator.isHeaderProfileTapGuardTriggered(
                targetName = "MD Ifat Shaik",
                targetLabel = "MD Ifat Shaik",
                targetTop = 100,
                screenHeight = 2400,
                hasActiveComposer = true,
                taskGoal = "Open Ifat's profile info details"
            )
        )
    }

    @Test
    fun playbackVoiceControlMatchesVoiceClipButtons() {
        assertTrue(
            orchestrator.isPlaybackOrVoiceControl(
                targetLabel = "Voice message 0:15 Click to play",
                targetName = "Voice message",
                description = null,
                packageName = "com.facebook.orca"
            )
        )
        assertFalse(
            orchestrator.isPlaybackOrVoiceControl(
                targetLabel = "Send",
                targetName = "Send",
                description = "Send message",
                packageName = "com.facebook.orca"
            )
        )
    }
}
