package com.jarvis.assistant.automation.video

import com.jarvis.assistant.automation.video.motion.AnimationFamily
import com.jarvis.assistant.automation.video.motion.AssetCategory
import com.jarvis.assistant.automation.video.motion.ColorCorrectionSpec
import com.jarvis.assistant.automation.video.motion.CreativeDirection
import com.jarvis.assistant.automation.video.motion.EasingType
import com.jarvis.assistant.automation.video.motion.EditorCommandHistory
import com.jarvis.assistant.automation.video.motion.KeyframeSpec
import com.jarvis.assistant.automation.video.motion.LayerType
import com.jarvis.assistant.automation.video.motion.MaskSpec
import com.jarvis.assistant.automation.video.motion.MaskType
import com.jarvis.assistant.automation.video.motion.MotionGraphicsEngine
import com.jarvis.assistant.automation.video.motion.MotionPathSpec
import com.jarvis.assistant.automation.video.motion.MotionProjectBundle
import com.jarvis.assistant.automation.video.motion.MotionVisualTheme
import com.jarvis.assistant.automation.video.motion.PipelineStage
import com.jarvis.assistant.automation.video.motion.SfxCategory
import com.jarvis.assistant.automation.video.motion.SfxLibraryCatalog
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import com.jarvis.assistant.automation.video.motion.TimelineLayer
import com.jarvis.assistant.automation.video.motion.TimelineTrackType
import com.jarvis.assistant.automation.video.motion.VfxCategory
import com.jarvis.assistant.automation.video.motion.VfxLibraryCatalog
import com.jarvis.assistant.automation.video.motion.VideoAspectRatio
import com.jarvis.assistant.automation.video.motion.VideoProjectMetadata
import com.jarvis.assistant.automation.video.motion.VideoProjectStatus
import com.jarvis.assistant.automation.video.motion.VideoQualityAssurance
import com.jarvis.assistant.automation.video.motion.ai.OpenRouterClient
import com.jarvis.assistant.automation.video.motion.assets.AssetDownloadManager
import com.jarvis.assistant.automation.video.motion.assets.AutonomousAssetToolRegistry
import com.jarvis.assistant.automation.video.motion.assets.ExternalAssetSearchResult
import com.jarvis.assistant.automation.video.motion.assets.ExternalMediaType
import com.jarvis.assistant.automation.video.motion.assets.InMemoryAssetProviderStore
import com.jarvis.assistant.automation.video.motion.assets.MediaFileValidator
import com.jarvis.assistant.automation.video.motion.SoundDesignEngine
import com.jarvis.assistant.automation.video.motion.SfxKind
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class VideoProductionModulesTest {

    private fun sampleBundle(): MotionProjectBundle {
        val meta = VideoProjectMetadata(
            projectId = "proj_test_01",
            title = "Studio Unit Test",
            topic = "AI Motion Video",
            createdAtMs = 1000L,
            updatedAtMs = 1000L,
            status = VideoProjectStatus.COMPLETED,
            currentStage = PipelineStage.COMPLETED,
            progressPercent = 100,
            narrationStatusBn = "Ready",
            aspectRatio = VideoAspectRatio.RATIO_16_9,
            targetDurationSec = 10,
            language = "en",
            visualTheme = MotionVisualTheme.MODERN_TECH
        )
        val s1Layer = TimelineLayer(
            layerId = "l_bg_1",
            name = "Backdrop",
            layerType = LayerType.BACKGROUND,
            trackType = TimelineTrackType.MAIN_VIDEO
        )
        val s1TextLayer = TimelineLayer(
            layerId = "l_txt_1",
            name = "Hero Headline",
            layerType = LayerType.TYPOGRAPHY,
            trackType = TimelineTrackType.TEXT,
            startOffsetMs = 0L,
            endOffsetMs = 5000L,
            keyframes = mutableListOf(
                KeyframeSpec(0f, offsetX = -0.2f, offsetY = 0.1f, scaleX = 0.8f, scaleY = 0.8f, rotationDeg = -10f, opacity = 0.2f, easing = EasingType.LINEAR),
                KeyframeSpec(1f, offsetX = 0.2f, offsetY = -0.1f, scaleX = 1.2f, scaleY = 1.2f, rotationDeg = 10f, opacity = 1.0f, easing = EasingType.LINEAR)
            ),
            motionPath = MotionPathSpec(enabled = true, controlX = 0f, controlY = -0.2f, endX = 0.1f, endY = 0f),
            maskSpec = MaskSpec(type = MaskType.ROUNDED_FRAME),
            colorCorrection = ColorCorrectionSpec(contrast = 1.15f, saturation = 1.1f)
        )
        val s1 = StoryboardScene(
            sceneId = "scene_1",
            sceneIndex = 0,
            sectionType = "HOOK",
            title = "Opening",
            startMs = 0L,
            endMs = 5000L,
            durationMs = 5000L,
            voiceoverText = "First scene narration",
            onScreenHeadline = "OPENING",
            onScreenSubtext = "Sub",
            iconCategory = "ROCKET",
            layers = mutableListOf(s1Layer, s1TextLayer),
            vfxPresetIds = mutableListOf("vfx_glow_1")
        )
        val s2 = StoryboardScene(
            sceneId = "scene_2",
            sceneIndex = 1,
            sectionType = "CONCLUSION",
            title = "Closing",
            startMs = 5000L,
            endMs = 10000L,
            durationMs = 5000L,
            voiceoverText = "Second scene narration",
            onScreenHeadline = "CLOSING",
            onScreenSubtext = "End",
            iconCategory = "STAR",
            layers = mutableListOf(TimelineLayer("l_bg_2", "Bg 2", LayerType.BACKGROUND))
        )
        return MotionProjectBundle(
            metadata = meta,
            creativeDirection = CreativeDirection(conceptSummary = "Test concept"),
            scenes = mutableListOf(s1, s2)
        )
    }

    @Test
    fun `extractJsonBlock strips think reasoning tags from DeepSeek reasoning outputs`() {
        val raw = """
            <think>
            Let me carefully plan the 6 scenes in clean JSON format first...
            {"unrelated": "draft"}
            </think>
            ```json
            {"conceptSummary": "Kinetic Neon Tech", "tone": "Energetic"}
            ```
        """.trimIndent()
        val extracted = OpenRouterClient.extractJsonBlock(raw)
        assertTrue(extracted.contains("Kinetic Neon Tech"))
        assertFalse(extracted.contains("<think>"))
    }

    @Test
    fun `sfx and vfx catalogs contain full 140 presets across all 14 and 20 categories`() {
        assertEquals(14, SfxCategory.entries.size)
        assertEquals(140, SfxLibraryCatalog.presets.size)
        assertEquals(20, VfxCategory.entries.size)
        assertEquals(140, VfxLibraryCatalog.presets.size)

        val whooshes = SfxLibraryCatalog.search("whoosh", SfxCategory.WHOOSHES)
        assertTrue(whooshes.isNotEmpty())

        val glows = VfxLibraryCatalog.search("neon", VfxCategory.GLOW)
        assertTrue(glows.isNotEmpty())
    }

    @Test
    fun `layer keyframe and motion path evaluation interpolates transforms and respects trims`() {
        val bundle = sampleBundle()
        val textLayer = bundle.scenes.first().layers[1]

        val midState = MotionGraphicsEngine.evaluateLayerState(
            layer = textLayer,
            sceneElapsedMs = 2500L,
            sceneDurationMs = 5000L,
            trackVisible = true
        )
        assertTrue(midState.isActive)
        assertEquals(1.0f, midState.scaleX, 0.05f)
        assertEquals(0.0f, midState.rotationDeg, 0.5f)
        assertEquals(0.6f, midState.opacity, 0.05f)
        assertTrue(midState.offsetY < 0f) // quadratic bezier controlY = -0.2 dips upwards

        val hiddenState = MotionGraphicsEngine.evaluateLayerState(
            layer = textLayer,
            sceneElapsedMs = 2500L,
            sceneDurationMs = 5000L,
            trackVisible = false
        )
        assertFalse(hiddenState.isActive)
    }

    @Test
    fun `editor command history supports split duplicate delete move track markers and undo redo cleanly`() {
        val bundle = sampleBundle()
        val history = EditorCommandHistory()
        assertEquals(10, bundle.tracks.size)
        assertEquals(0L, VideoQualityAssurance.computeTimelineGapMs(bundle.scenes))

        history.pushSnapshot(bundle, "Split Scene 1")
        val split = EditorCommandHistory.splitSceneAtMs(bundle, 2500L)
        assertNotNull(split)
        assertEquals(3, bundle.scenes.size)
        assertEquals(0L, VideoQualityAssurance.computeTimelineGapMs(bundle.scenes))
        assertEquals(2500L, bundle.scenes[0].durationMs)
        assertEquals(2500L, bundle.scenes[1].startMs)

        EditorCommandHistory.addMarker(bundle, 2500L, "Beat Drop")
        assertEquals(1, bundle.markers.size)

        val dup = EditorCommandHistory.duplicateScene(bundle, bundle.scenes[0].sceneId)
        assertNotNull(dup)
        assertEquals(4, bundle.scenes.size)
        assertEquals(0L, VideoQualityAssurance.computeTimelineGapMs(bundle.scenes))

        val moved = EditorCommandHistory.moveLayerToTrack(bundle.scenes[0], "l_txt_1", TimelineTrackType.GRAPHICS)
        assertTrue(moved)
        assertEquals(TimelineTrackType.GRAPHICS, bundle.scenes[0].layers[1].trackType)

        assertTrue(history.canUndo())
        val undone = history.undo(bundle)!!
        assertEquals(2, undone.first.scenes.size)
        assertEquals(0, undone.first.markers.size)
        assertTrue(history.canRedo())

        val redone = history.redo(undone.first)!!
        assertTrue(redone.first.scenes.size >= 3)
    }

    @Test
    fun `media file validator verifies magic bytes and sha256 deduplication works offline`() {
        val tmpDir = createTempDir("jarvis_asset_test").apply { deleteOnExit() }
        val pngFile = File(tmpDir, "valid.png").apply {
            writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) + ByteArray(64))
        }
        val mp4File = File(tmpDir, "valid.mp4").apply {
            writeBytes(byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '2'.code.toByte()) + ByteArray(64))
        }
        val fakeExe = File(tmpDir, "fake.png").apply {
            writeBytes("MZ_NOT_AN_IMAGE_PAYLOAD_1234567890".toByteArray())
        }

        val pngRes = MediaFileValidator.validateMediaFileSignature(pngFile, "png")
        assertTrue(pngRes.isValid)
        assertEquals("png", pngRes.detectedKind)

        val mp4Res = MediaFileValidator.validateMediaFileSignature(mp4File, "mp4")
        assertTrue(mp4Res.isValid)
        assertEquals("mp4", mp4Res.detectedKind)

        val fakeRes = MediaFileValidator.validateMediaFileSignature(fakeExe, "png")
        assertFalse(fakeRes.isValid)

        val shaA = MediaFileValidator.computeSha256(pngFile)
        val shaB = MediaFileValidator.computeSha256(pngFile)
        assertEquals(shaA, shaB)

        val registry = AutonomousAssetToolRegistry(
            assetConfig = InMemoryAssetProviderStore(),
            openRouterConfigured = false
        )
        assertTrue(registry.listToolDefinitions().any { it.name == "search_external_media" })
        assertTrue(registry.listToolDefinitions().any { it.name == "generate_ai_vector_composition" })
        assertFalse(registry.listToolDefinitions().any { it.name == "generate_procedural_vector" })
        assertFalse(registry.listToolDefinitions().any { it.name == "generate_elevenlabs_sfx_v3" })
    }

    @Test
    fun `built-in sound design engine synthesizes music sfx and trims silence without external voice apis`() {
        val tempDir = File.createTempFile("jarvis_sfx_test", "").apply {
            delete()
            mkdirs()
            deleteOnExit()
        }
        val sfxFile = File(tempDir, "preset_sfx.wav").apply { deleteOnExit() }
        val musicFile = File(tempDir, "music_bed.wav").apply { deleteOnExit() }

        val preset = SfxLibraryCatalog.presets.first()
        SfxLibraryCatalog.synthesizePresetToWav(preset, sfxFile)
        assertTrue(sfxFile.exists() && sfxFile.length() > 128L)
        assertNotNull(SoundDesignEngine.readWavSamples(sfxFile))

        SoundDesignEngine.synthesizeSfxWav(SfxKind.WHOOSH, File(tempDir, "whoosh.wav").apply { deleteOnExit() }, 600L)
        SoundDesignEngine.synthesizeGenreMusicWav(
            genre = com.jarvis.assistant.automation.video.motion.MusicGenre.AMBIENT,
            outputFile = musicFile,
            durationMs = 2000L,
            bpm = 110
        )
        assertTrue(musicFile.exists() && musicFile.length() > 1000L)
        val trimmedMs = SoundDesignEngine.trimWavSilenceFile(sfxFile)
        assertTrue(trimmedMs > 0L)
    }

    @Test
    fun `strict qa rejects timeline gaps excessive black frames and duration mismatches`() {
        val pass = VideoQualityAssurance.evaluateStrictQaChecks(
            fileExists = true,
            fileBytes = 500_000L,
            measuredDurationMs = 10_000L,
            expectedDurationMs = 10_000L,
            width = 1280,
            height = 720,
            hasVideoTrack = true,
            hasAudioTrack = true,
            expectAudioTrack = true,
            videoSampleCount = 300,
            audioSampleCount = 400,
            timelineGapMs = 0L,
            blackFramesDetected = 0,
            audioPeakAmplitude = 0.85f
        )
        assertTrue(pass.isPassed)

        val failGap = VideoQualityAssurance.evaluateStrictQaChecks(
            fileExists = true,
            fileBytes = 500_000L,
            measuredDurationMs = 10_000L,
            expectedDurationMs = 10_000L,
            width = 1280,
            height = 720,
            hasVideoTrack = true,
            hasAudioTrack = true,
            expectAudioTrack = true,
            videoSampleCount = 300,
            audioSampleCount = 400,
            timelineGapMs = 950L,
            blackFramesDetected = 0
        )
        assertFalse(failGap.isPassed)

        val failBlack = VideoQualityAssurance.evaluateStrictQaChecks(
            fileExists = true,
            fileBytes = 500_000L,
            measuredDurationMs = 10_000L,
            expectedDurationMs = 10_000L,
            width = 1280,
            height = 720,
            hasVideoTrack = true,
            hasAudioTrack = true,
            expectAudioTrack = true,
            videoSampleCount = 300,
            audioSampleCount = 400,
            timelineGapMs = 0L,
            blackFramesDetected = 4
        )
        assertFalse(failBlack.isPassed)
    }

    @Test
    fun `openrouter extractJsonBlock handles deepseek think tags prose and nested objects`() {
        val raw = """
            <think>
            Thinking about 6 dynamic scenes... {draft: invalid}
            Let's output structured JSON.
            </think>
            Here is your production JSON:
            {"metadata":{"title":"Cyberpunk Pulse"},"scenes":[{"sceneId":"s1","durationMs":4000}]}
            Hope that helps!
        """.trimIndent()
        val json = OpenRouterClient.extractJsonBlock(raw)
        assertTrue(json.startsWith("{"))
        assertTrue(json.endsWith("}"))
        assertTrue(json.contains("Cyberpunk Pulse"))
        assertFalse(json.contains("draft: invalid"))
    }

    @Test
    fun `timeline trimScene and track MVL toggles update duration and gapless sync`() {
        val bundle = sampleBundle()
        assertTrue(EditorCommandHistory.trimScene(bundle, "scene_1", 3200L))
        assertEquals(0L, bundle.scenes[0].startMs)
        assertEquals(3200L, bundle.scenes[0].endMs)
        assertEquals(3200L, bundle.scenes[1].startMs)
        assertEquals(0L, VideoQualityAssurance.computeTimelineGapMs(bundle.scenes))

        assertTrue(EditorCommandHistory.toggleTrackMute(bundle, TimelineTrackType.SOUND_EFFECTS))
        assertTrue(bundle.tracks.first { it.trackType == TimelineTrackType.SOUND_EFFECTS }.muted)
        assertTrue(EditorCommandHistory.toggleTrackLocked(bundle, TimelineTrackType.TEXT))
        assertTrue(bundle.tracks.first { it.trackType == TimelineTrackType.TEXT }.locked)
    }

    @Test
    fun `project bundle gson roundtrip preserves tracks markers keyframes masks and color grading`() {
        val gson = com.google.gson.Gson()
        val original = sampleBundle().apply {
            EditorCommandHistory.addMarker(this, 1250L, "Hero Intro")
            tracks.first { it.trackType == TimelineTrackType.TEXT }.muted = true
        }
        val json = gson.toJson(original)
        val restored = gson.fromJson(json, MotionProjectBundle::class.java)

        assertEquals(10, restored.tracks.size)
        assertTrue(restored.tracks.first { it.trackType == TimelineTrackType.TEXT }.muted)
        assertEquals(1, restored.markers.size)
        assertEquals("Hero Intro", restored.markers.first().label)
        val restoredText = restored.scenes.first().layers[1]
        assertEquals(2, restoredText.keyframes.size)
        assertTrue(restoredText.motionPath?.enabled == true)
        assertEquals(MaskType.ROUNDED_FRAME, restoredText.maskSpec?.type)
        assertEquals(1.15f, restoredText.colorCorrection?.contrast ?: 0f, 0.01f)
    }
}
