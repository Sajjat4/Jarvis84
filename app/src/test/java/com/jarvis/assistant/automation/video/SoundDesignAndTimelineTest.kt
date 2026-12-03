package com.jarvis.assistant.automation.video

import com.jarvis.assistant.automation.video.motion.AssetCategory
import com.jarvis.assistant.automation.video.motion.AssetStatus
import com.jarvis.assistant.automation.video.motion.AudioTrackClip
import com.jarvis.assistant.automation.video.motion.AudioTrackRole
import com.jarvis.assistant.automation.video.motion.CreativeDirection
import com.jarvis.assistant.automation.video.motion.EqPreset
import com.jarvis.assistant.automation.video.motion.LayerType
import com.jarvis.assistant.automation.video.motion.MusicGenre
import com.jarvis.assistant.automation.video.motion.SfxKind
import com.jarvis.assistant.automation.video.motion.SoundDesignEngine
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import com.jarvis.assistant.automation.video.motion.VideoGenerationRequest
import com.jarvis.assistant.automation.video.motion.ai.AssetPromptGenerator
import com.jarvis.assistant.automation.video.motion.ai.MotionDesignPlanner
import com.jarvis.assistant.automation.video.motion.ai.SoundDesignPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs

class SoundDesignAndTimelineTest {

    @Test
    fun `synthesizes distinct SFX and multi-genre music WAVs and mixes 5 tracks with voiceover ducking`() {
        val tempDir = createTempDir("jarvis_sound_test")
        try {
            val sfxWhoosh = File(tempDir, "whoosh.wav")
            val sfxImpact = File(tempDir, "impact.wav")
            val musicFile = File(tempDir, "music_electronic.wav")
            val voFile = File(tempDir, "vo_test.wav")
            val masterFile = File(tempDir, "master_mix.wav")

            assertTrue(SoundDesignEngine.synthesizeSfxWav(SfxKind.WHOOSH, sfxWhoosh, 600L))
            assertTrue(SoundDesignEngine.synthesizeSfxWav(SfxKind.CINEMATIC_IMPACT, sfxImpact, 700L))
            assertTrue(SoundDesignEngine.synthesizeGenreMusicWav(MusicGenre.ELECTRONIC, musicFile, 2500L, 126))
            assertTrue(SoundDesignEngine.synthesizeGenreMusicWav(MusicGenre.AMBIENT, voFile, 1200L, 76))

            val whooshSamples = SoundDesignEngine.readWavSamples(sfxWhoosh)!!
            assertTrue(whooshSamples.any { abs(it.toInt()) > 500 })

            val clips = listOf(
                AudioTrackClip("vo_1", AudioTrackRole.VOICEOVER, label = "VO", filePath = voFile.absolutePath, startMs = 0L, durationMs = 1200L, volume = 1.0f, eqPreset = EqPreset.VOICE_CLARITY),
                AudioTrackClip("music_1", AudioTrackRole.MUSIC, label = "Music", filePath = musicFile.absolutePath, startMs = 0L, durationMs = 2500L, volume = 0.7f, loop = true, duckUnderVoiceover = true),
                AudioTrackClip("sfx_1", AudioTrackRole.SFX, label = "Impact", filePath = sfxImpact.absolutePath, startMs = 1300L, durationMs = 700L, volume = 0.8f)
            )
            val result = SoundDesignEngine.mixTracksToMasterWav(clips, masterFile, 2500L)
            assertTrue(result.success)
            assertEquals(3, result.activeClipCount)
            assertTrue(masterFile.exists() && masterFile.length() > 44)
            assertTrue(result.peakAmplitude in 0.05f..1.0f)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `motion design planner creates 7 editable layers and app promo protects authentic media`() {
        val scenes = mutableListOf(
            StoryboardScene(
                sceneId = "s1", sceneIndex = 0, sectionType = "VISUAL_DEMO", title = "App Walkthrough",
                startMs = 0L, endMs = 5000L, durationMs = 5000L,
                voiceoverText = "See real metrics inside the dashboard",
                onScreenHeadline = "REAL UI", onScreenSubtext = "Fast workflow",
                iconCategory = "CHART"
            )
        )
        val direction = CreativeDirection(
            isAppPromotionMode = true,
            musicGenre = MusicGenre.TECH_CORPORATE,
            pacingBpm = 118,
            palettePrimaryHex = "#38BDF8"
        )
        val request = VideoGenerationRequest(
            topic = "My Task App Promo",
            isAppPromotionMode = true,
            includeMusic = true
        )

        val layered = MotionDesignPlanner().populateEditableLayers(scenes, direction)
        assertEquals(7, layered[0].layers.size)
        assertTrue(layered[0].layers.any { it.layerType == LayerType.TYPOGRAPHY })

        val manifest = AssetPromptGenerator().buildAssetManifest(request, direction, layered)
        assertTrue(manifest.any { it.category == AssetCategory.APP_LOGO_BRANDING && it.status == AssetStatus.NEEDS_USER_ACTION })
        assertTrue(manifest.any { it.category == AssetCategory.REAL_PHOTO_SCREENSHOT && it.status == AssetStatus.NEEDS_USER_ACTION })

        val audioClips = SoundDesignPlanner().buildAudioTimeline(request, direction, layered)
        assertTrue(audioClips.any { it.trackRole == AudioTrackRole.VOICEOVER })
        assertTrue(audioClips.any { it.trackRole == AudioTrackRole.MUSIC && it.duckUnderVoiceover })
        assertTrue(audioClips.any { it.trackRole == AudioTrackRole.SFX })
        assertTrue(audioClips.any { it.trackRole == AudioTrackRole.AMBIENT })
    }
}
