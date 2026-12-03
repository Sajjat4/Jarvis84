package com.jarvis.assistant

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.jarvis.assistant.audio.OfflineModelDownloadState
import com.jarvis.assistant.audio.OfflineVoiceModelManager
import com.jarvis.assistant.teaching.ExternalHighlightBox
import com.jarvis.assistant.teaching.HighlightCategory
import com.jarvis.assistant.teaching.HighlightEngine
import com.jarvis.assistant.teaching.NormalizedRect01
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class UpgradeFixesVerificationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun highlightEngine_autoDismissesAndFadesOutCleanly() = runBlocking {
        val engine = HighlightEngine().apply {
            autoDismissDurationMs = 120L
            fadeOutDurationMs = 80L
        }

        engine.setExternalBoxes(
            listOf(
                ExternalHighlightBox(
                    id = "box_1",
                    normBounds = NormalizedRect01(0.1f, 0.2f, 0.5f, 0.35f),
                    category = HighlightCategory.VOCABULARY,
                    label = "Target"
                )
            )
        )
        assertEquals(1, engine.externalBoxes.value.size)
        assertFalse(engine.isFadingOut.value)

        // After display duration + fade duration, highlight clears automatically
        kotlinx.coroutines.delay(320L)
        assertTrue("Expected external boxes auto-dismissed", engine.externalBoxes.value.isEmpty())
        assertFalse(engine.isFadingOut.value)
        engine.clearAll()
    }

    @Test
    fun offlineVoiceModelManager_validatesAndInstallsLocalVoskDirectory() {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // Invalid model directory (missing am/final.mdl and graph)
        val badDir = tempFolder.newFolder("bad_vosk")
        File(badDir, "conf").mkdirs()
        File(badDir, "conf/mfcc.conf").writeText("--sample-frequency=16000")
        val badValidation = OfflineVoiceModelManager.validateVoskModelDirectory(badDir)
        assertFalse(badValidation.isValid)

        // Valid nested Vosk model directory
        val parentDir = tempFolder.newFolder("picked_folder")
        val nestedModel = File(parentDir, "vosk-model-small-en-in-0.4").apply { mkdirs() }
        File(nestedModel, "am").mkdirs()
        File(nestedModel, "conf").mkdirs()
        File(nestedModel, "graph").mkdirs()
        File(nestedModel, "am/final.mdl").writeBytes(ByteArray(262_144) { 7 })
        File(nestedModel, "conf/model.conf").writeText("--beam=10.0\n")
        File(nestedModel, "graph/Gr.fst").writeBytes(byteArrayOf(1, 2, 3, 4))

        val validResult = OfflineVoiceModelManager.validateVoskModelDirectory(parentDir)
        assertTrue("Expected nested Vosk folder to validate: ${validResult.errorReason}", validResult.isValid)
        assertEquals(nestedModel.canonicalPath, validResult.resolvedRoot?.canonicalPath)

        val installedResult = OfflineVoiceModelManager.installLocalModelDirectory(context, parentDir)
        assertTrue("Expected success result, got ${installedResult.exceptionOrNull()?.message}", installedResult.isSuccess)
        assertTrue(OfflineVoiceModelManager.isModelDownloaded(context))
    }

    @Test
    fun screenHighlightingFeature_isDisabledCleanly() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(com.jarvis.assistant.teaching.TeachingOverlayCoordinator.SCREEN_HIGHLIGHT_FEATURE_ENABLED)

        val shown = com.jarvis.assistant.ui.agent.ScreenHighlightOverlay.showPlan(
            context = context,
            plan = com.jarvis.assistant.vision.HighlightGeometryPolicy.HighlightPlan(
                lines = emptyList(),
                box = com.jarvis.assistant.vision.HighlightGeometryPolicy.SanitizedHighlightBox(
                    leftNorm = 100f,
                    topNorm = 100f,
                    rightNorm = 400f,
                    bottomNorm = 200f,
                    label = "test"
                ),
                caption = "test",
                totalSweepDurationMs = 200L,
                holdDurationMs = 1000L
            )
        )
        assertFalse("ScreenHighlightOverlay must not display overlays when feature is removed", shown)

        val highlightToolResult = com.jarvis.assistant.teaching.TeachingToolHandler.execute(
            context = context,
            toolName = "highlight_ranges",
            args = org.json.JSONObject("""{"study_text":"sample"}""")
        )
        assertFalse(highlightToolResult.optBoolean("success", true))
        assertTrue(highlightToolResult.optBoolean("disabled", false))
    }

    @Test
    fun screenInspectionPolicy_separatesScreenQueriesFromGeneralConversation() {
        val screenQuery = com.jarvis.assistant.vision.ScreenInspectionPolicy.classifyScreenShareUtterance(
            utterance = "এখানে কী লেখা আছে বলো তো?",
            isScreenShareActive = true,
            hasVisibleScreenMatch = true
        )
        assertEquals(
            com.jarvis.assistant.vision.ScreenInspectionPolicy.ScreenShareTurnIntent.SCREEN_GROUNDED_QUERY,
            screenQuery
        )

        val matchedVisibleScreen = com.jarvis.assistant.vision.ScreenInspectionPolicy.classifyScreenShareUtterance(
            utterance = "What is the price shown right there?",
            isScreenShareActive = true,
            hasVisibleScreenMatch = true
        )
        assertEquals(
            com.jarvis.assistant.vision.ScreenInspectionPolicy.ScreenShareTurnIntent.SCREEN_GROUNDED_QUERY,
            matchedVisibleScreen
        )

        val generalChat = com.jarvis.assistant.vision.ScreenInspectionPolicy.classifyScreenShareUtterance(
            utterance = "তুমি কেমন আছো?",
            isScreenShareActive = true,
            hasVisibleScreenMatch = false
        )
        assertEquals(
            com.jarvis.assistant.vision.ScreenInspectionPolicy.ScreenShareTurnIntent.GENERAL_CONVERSATION,
            generalChat
        )
    }

    @Test
    fun installedAppRegistry_refreshIndexRebuildsLaunchableCache() = runBlocking {
        val fakeDiscovery = object : com.jarvis.assistant.data.appintelligence.AppDiscoveryManager(
            ApplicationProvider.getApplicationContext()
        ) {
            override fun discoverAllLaunchableApps(): List<com.jarvis.assistant.data.appintelligence.InstalledAppRecord> {
                return listOf(
                    com.jarvis.assistant.data.appintelligence.InstalledAppRecord(
                        packageName = "com.example.demo",
                        appName = "Demo Reader",
                        normalizedName = "demoreader",
                        launchActivity = "com.example.demo.MainActivity",
                        aliases = listOf("demo reader", "demo"),
                        isSystemApp = false,
                        isEnabled = true,
                        isLaunchable = true,
                        isInstalled = true
                    )
                )
            }
        }
        val registry = com.jarvis.assistant.data.appintelligence.InstalledAppRegistry(
            persistence = null,
            discoveryManager = fakeDiscovery
        )
        val refreshed = registry.refreshIndex()
        assertEquals(1, refreshed.size)
        assertEquals("com.example.demo", registry.findByPackage("com.example.demo")?.packageName)
    }
}
