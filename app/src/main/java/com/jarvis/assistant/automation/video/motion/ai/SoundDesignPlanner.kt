package com.jarvis.assistant.automation.video.motion.ai

import com.jarvis.assistant.automation.video.motion.AudioTrackClip
import com.jarvis.assistant.automation.video.motion.AudioTrackRole
import com.jarvis.assistant.automation.video.motion.CreativeDirection
import com.jarvis.assistant.automation.video.motion.EqPreset
import com.jarvis.assistant.automation.video.motion.SfxKind
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import com.jarvis.assistant.automation.video.motion.VideoGenerationRequest

/**
 * Plans the 5-track multi-layer audio timeline (Voiceover, Music, SFX, Ambient, Extra)
 * synchronized to scene boundaries, transitions, and voiceover ducking curves.
 */
class SoundDesignPlanner {

    fun buildAudioTimeline(
        request: VideoGenerationRequest,
        direction: CreativeDirection,
        scenes: List<StoryboardScene>
    ): MutableList<AudioTrackClip> {
        val clips = mutableListOf<AudioTrackClip>()
        val totalDurationMs = scenes.sumOf { it.durationMs }.coerceAtLeast(3000L)

        // Track 1: Voiceover clips per scene
        for (scene in scenes) {
            if (scene.voiceoverText.isNotBlank()) {
                clips.add(
                    AudioTrackClip(
                        clipId = "vo_${scene.sceneId}",
                        trackRole = AudioTrackRole.VOICEOVER,
                        sceneId = scene.sceneId,
                        label = "VO: ${scene.title}",
                        filePath = scene.audioFilePath,
                        startMs = scene.startMs,
                        durationMs = scene.durationMs,
                        volume = 1.05f,
                        fadeInMs = 50L,
                        fadeOutMs = 80L,
                        eqPreset = EqPreset.VOICE_CLARITY
                    )
                )
            }
        }

        // Track 2: Dynamic Genre Background Music with automatic voiceover ducking
        if (request.includeMusic) {
            clips.add(
                AudioTrackClip(
                    clipId = "music_main_bed",
                    trackRole = AudioTrackRole.MUSIC,
                    label = "${direction.musicGenre.displayName} (${direction.pacingBpm} BPM)",
                    startMs = 0L,
                    durationMs = totalDurationMs,
                    volume = 0.58f,
                    fadeInMs = 500L,
                    fadeOutMs = 1100L,
                    loop = true,
                    duckUnderVoiceover = true,
                    eqPreset = EqPreset.WARM_BASS
                )
            )
        }

        // Track 3: Scene Entry & Transition SFX
        for ((idx, scene) in scenes.withIndex()) {
            if (scene.sfxKind != SfxKind.NONE) {
                clips.add(
                    AudioTrackClip(
                        clipId = "sfx_entry_${scene.sceneId}",
                        trackRole = AudioTrackRole.SFX,
                        sceneId = scene.sceneId,
                        label = "${scene.sfxKind.displayName} (${scene.title})",
                        startMs = scene.startMs,
                        durationMs = 900L,
                        volume = 0.65f,
                        fadeInMs = 20L,
                        fadeOutMs = 150L,
                        eqPreset = EqPreset.CRISP_AIR
                    )
                )
            }
            if (idx < scenes.size - 1) {
                val transStart = (scene.endMs - scene.transitionSpec.durationMs).coerceAtLeast(0L)
                clips.add(
                    AudioTrackClip(
                        clipId = "sfx_trans_${scene.sceneId}",
                        trackRole = AudioTrackRole.SFX,
                        sceneId = scene.sceneId,
                        label = "Transition ${scene.transitionSpec.type.displayName}",
                        startMs = transStart,
                        durationMs = 650L,
                        volume = 0.50f,
                        fadeInMs = 15L,
                        fadeOutMs = 120L,
                        eqPreset = EqPreset.CRISP_AIR
                    )
                )
            }
        }

        // Track 4: Subtle Ambient Atmospheric Bed
        clips.add(
            AudioTrackClip(
                clipId = "ambient_atmosphere",
                trackRole = AudioTrackRole.AMBIENT,
                label = "Room / Studio Atmospheric Bed",
                startMs = 0L,
                durationMs = totalDurationMs,
                volume = 0.18f,
                fadeInMs = 600L,
                fadeOutMs = 800L,
                loop = true,
                duckUnderVoiceover = true,
                eqPreset = EqPreset.FLAT
            )
        )

        return clips
    }
}
