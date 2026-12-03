package com.jarvis.assistant.automation.video

import com.jarvis.assistant.automation.video.motion.AssetCategory
import com.jarvis.assistant.automation.video.motion.AssetManifestItem
import com.jarvis.assistant.automation.video.motion.AssetStatus
import com.jarvis.assistant.automation.video.motion.CameraMotionType
import com.jarvis.assistant.automation.video.motion.CreativeDirection
import com.jarvis.assistant.automation.video.motion.MotionProjectBundle
import com.jarvis.assistant.automation.video.motion.MotionVisualTheme
import com.jarvis.assistant.automation.video.motion.ParticlePreset
import com.jarvis.assistant.automation.video.motion.PipelineStage
import com.jarvis.assistant.automation.video.motion.ResolutionPreset
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import com.jarvis.assistant.automation.video.motion.TransitionSpec
import com.jarvis.assistant.automation.video.motion.TransitionType15
import com.jarvis.assistant.automation.video.motion.VectorOverlayType
import com.jarvis.assistant.automation.video.motion.VideoAspectRatio
import com.jarvis.assistant.automation.video.motion.VideoProjectMetadata
import com.jarvis.assistant.automation.video.motion.VideoProjectStatus
import com.jarvis.assistant.automation.video.motion.ai.OpenRouterClient
import com.jarvis.assistant.automation.video.motion.ai.OpenRouterConfig
import com.jarvis.assistant.automation.video.motion.ai.ProductionValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OpenRouterAndValidatorTest {

    @Test
    fun `extracts fenced JSON cleanly and verifies isolated OpenRouter constants`() {
        val fenced = "Here is your plan:\n```json\n{\"conceptSummary\": \"Unique Concept\"}\n```"
        assertEquals("{\"conceptSummary\": \"Unique Concept\"}", OpenRouterClient.extractJsonBlock(fenced))

        assertTrue(OpenRouterConfig.DEFAULT_BASE_URL.startsWith("https://openrouter.ai/"))
        assertEquals(15, TransitionType15.entries.size)
        assertEquals(1920 to 1080, VideoAspectRatio.RATIO_16_9.dimensionsFor(ResolutionPreset.FHD_1080P))
        assertEquals(1080 to 1920, VideoAspectRatio.RATIO_9_16.dimensionsFor(ResolutionPreset.FHD_1080P))
    }

    @Test
    fun `diversity validator catches repeated unrelated storyboard and allows matching series mode`() {
        val prevScenes = listOf(
            StoryboardScene(
                sceneId = "s1", sceneIndex = 0, sectionType = "HOOK", title = "Intro AI",
                startMs = 0L, endMs = 5000L, durationMs = 5000L,
                voiceoverText = "Welcome to artificial intelligence motion revolution today",
                onScreenHeadline = "AI MOTION", onScreenSubtext = "Future Tech",
                iconCategory = "BRAIN", cameraMotion = CameraMotionType.ZOOM_IN,
                transitionSpec = TransitionSpec(TransitionType15.GLITCH),
                particlePreset = ParticlePreset.NEURAL_NETWORK,
                vectorOverlay = VectorOverlayType.HUD_RETICLE
            )
        )
        val prevMeta = VideoProjectMetadata(
            projectId = "p1", title = "AI Revolution", topic = "Artificial Intelligence",
            createdAtMs = 1L, updatedAtMs = 1L, status = VideoProjectStatus.COMPLETED,
            currentStage = PipelineStage.COMPLETED, progressPercent = 100, narrationStatusBn = "",
            aspectRatio = VideoAspectRatio.RATIO_16_9, targetDurationSec = 30, language = "en",
            visualTheme = MotionVisualTheme.MODERN_TECH,
            creativeDirection = CreativeDirection(palettePrimaryHex = "#00F0FF")
        )

        val repeatResult = ProductionValidator.compareDiversity(
            newTopic = "Organic Gardening Tips",
            newDirection = CreativeDirection(palettePrimaryHex = "#00F0FF", allowMatchingIdentity = false),
            newScenes = prevScenes,
            previousProjects = listOf(prevMeta to prevScenes)
        )
        assertFalse(repeatResult.isDiverseEnough)
        assertTrue(repeatResult.overlapReasons.isNotEmpty())

        val distinctScene = prevScenes[0].copy(
            title = "Soil Moisture Sensors",
            voiceoverText = "Healthy gardens start with balanced compost and morning watering schedules",
            onScreenHeadline = "ORGANIC SOIL",
            cameraMotion = CameraMotionType.TILT_2_5D_RIGHT,
            transitionSpec = TransitionSpec(TransitionType15.LIGHT_SWEEP),
            particlePreset = ParticlePreset.FLOATING_BOKEH,
            vectorOverlay = VectorOverlayType.DATA_CHART
        )
        val distinctRes = ProductionValidator.compareDiversity(
            newTopic = "Organic Gardening Tips",
            newDirection = CreativeDirection(palettePrimaryHex = "#22C55E", allowMatchingIdentity = false),
            newScenes = listOf(distinctScene),
            previousProjects = listOf(prevMeta to prevScenes)
        )
        assertTrue(distinctRes.isDiverseEnough)

        val seriesRes = ProductionValidator.compareDiversity(
            newTopic = "Episode 2",
            newDirection = CreativeDirection(palettePrimaryHex = "#00F0FF", allowMatchingIdentity = true),
            newScenes = prevScenes,
            previousProjects = listOf(prevMeta to prevScenes)
        )
        assertTrue(seriesRes.isDiverseEnough)
    }

    @Test
    fun `export readiness gate blocks missing required assets and allows satisfied dependencies`() {
        val tempFile = File.createTempFile("test_asset", ".png").apply {
            writeBytes(ByteArray(256) { 1 })
            deleteOnExit()
        }
        val meta = VideoProjectMetadata(
            projectId = "p2", title = "Promo", topic = "App Promo",
            createdAtMs = 1L, updatedAtMs = 1L, status = VideoProjectStatus.IN_PROGRESS,
            currentStage = PipelineStage.ASSET_COLLECT, progressPercent = 50, narrationStatusBn = "",
            aspectRatio = VideoAspectRatio.RATIO_9_16, targetDurationSec = 30, language = "en",
            visualTheme = MotionVisualTheme.CYBERPUNK_GLOW
        )
        val scene = StoryboardScene(
            sceneId = "s1", sceneIndex = 0, sectionType = "HOOK", title = "App Screen",
            startMs = 0L, endMs = 4000L, durationMs = 4000L,
            voiceoverText = "Try our app today", onScreenHeadline = "FAST", onScreenSubtext = "Sub",
            iconCategory = "ROCKET", audioFilePath = tempFile.absolutePath
        )
        val reqMissing = AssetManifestItem(
            assetId = "a_req", sceneId = "s1", title = "Real Screenshot",
            category = AssetCategory.REAL_PHOTO_SCREENSHOT, prompt = "Upload real screenshot",
            status = AssetStatus.NEEDS_USER_ACTION, isRequired = true
        )
        val bundle = MotionProjectBundle(
            metadata = meta,
            creativeDirection = CreativeDirection(isAppPromotionMode = true),
            scenes = mutableListOf(scene),
            assetManifest = mutableListOf(reqMissing)
        )

        val blocked = ProductionValidator.validateExportReadiness(bundle, 100_000_000L)
        assertFalse(blocked.isReadyForFinalExport)
        assertEquals(1, blocked.missingRequiredAssets.size)
        assertTrue(ProductionValidator.isProtectedAuthenticAppAsset(AssetCategory.REAL_PHOTO_SCREENSHOT, true))

        reqMissing.status = AssetStatus.READY
        reqMissing.localFilePath = tempFile.absolutePath
        val ready = ProductionValidator.validateExportReadiness(bundle, 100_000_000L)
        assertTrue(ready.isReadyForFinalExport)
    }
}
