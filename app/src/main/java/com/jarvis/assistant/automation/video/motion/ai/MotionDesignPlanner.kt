package com.jarvis.assistant.automation.video.motion.ai

import com.jarvis.assistant.automation.video.motion.CreativeDirection
import com.jarvis.assistant.automation.video.motion.EasingType
import com.jarvis.assistant.automation.video.motion.LayerBlendMode
import com.jarvis.assistant.automation.video.motion.LayerType
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import com.jarvis.assistant.automation.video.motion.TimelineLayer

/**
 * Builds non-flattened editable multi-layer stacks (Background, Media Asset, Particles,
 * Vector/HUD, Typography, VFX Overlay, Captions) for every scene in the timeline.
 */
class MotionDesignPlanner {

    fun populateEditableLayers(
        scenes: MutableList<StoryboardScene>,
        direction: CreativeDirection
    ): MutableList<StoryboardScene> {
        for ((idx, scene) in scenes.withIndex()) {
            if (scene.layers.isNotEmpty()) continue
            val dur = scene.durationMs
            val primaryEasing = when {
                scene.sectionType == "HOOK" -> EasingType.SPRING_OVERSHOOT
                idx % 2 == 0 -> EasingType.CUBIC_BEZIER
                else -> EasingType.EASE_IN_OUT
            }

            scene.layers = mutableListOf(
                TimelineLayer(
                    layerId = "${scene.sceneId}_bg",
                    name = if (scene.useSourceVideoBackground) "Source Footage Track" else "Animated Background",
                    layerType = LayerType.BACKGROUND,
                    startOffsetMs = 0L,
                    endOffsetMs = dur,
                    opacity = 1.0f,
                    parallaxDepth = 0.25f,
                    easingType = EasingType.EASE_IN_OUT,
                    colorHex = direction.paletteBgHex,
                    trackType = com.jarvis.assistant.automation.video.motion.TimelineTrackType.MAIN_VIDEO,
                    zIndex = 0
                ),
                TimelineLayer(
                    layerId = "${scene.sceneId}_media",
                    name = "Scene Visual / Media Asset",
                    layerType = LayerType.MEDIA_ASSET,
                    startOffsetMs = 0L,
                    endOffsetMs = dur,
                    opacity = if (scene.useSourceVideoBackground) 0.88f else 0.92f,
                    parallaxDepth = 0.45f,
                    easingType = primaryEasing,
                    assetId = scene.mediaAssetId,
                    mediaFilePath = scene.mediaAssetPath,
                    trackType = com.jarvis.assistant.automation.video.motion.TimelineTrackType.IMAGES,
                    zIndex = 1
                ),
                TimelineLayer(
                    layerId = "${scene.sceneId}_particles",
                    name = "Particles (${scene.particlePreset.displayName})",
                    layerType = LayerType.PARTICLES,
                    startOffsetMs = 0L,
                    endOffsetMs = dur,
                    opacity = 0.85f,
                    blendMode = LayerBlendMode.ADDITIVE_GLOW,
                    parallaxDepth = 0.65f,
                    colorHex = direction.palettePrimaryHex,
                    trackType = com.jarvis.assistant.automation.video.motion.TimelineTrackType.GRAPHICS,
                    zIndex = 2
                ),
                TimelineLayer(
                    layerId = "${scene.sceneId}_hud",
                    name = "Vector / HUD (${scene.vectorOverlay.displayName})",
                    layerType = LayerType.VECTOR_HUD,
                    startOffsetMs = 120L,
                    endOffsetMs = dur,
                    opacity = 0.95f,
                    parallaxDepth = 0.85f,
                    easingType = primaryEasing,
                    colorHex = direction.paletteSecondaryHex,
                    trackType = com.jarvis.assistant.automation.video.motion.TimelineTrackType.GRAPHICS,
                    zIndex = 3
                ),
                TimelineLayer(
                    layerId = "${scene.sceneId}_type",
                    name = "Kinetic Typography",
                    layerType = LayerType.TYPOGRAPHY,
                    startOffsetMs = 180L,
                    endOffsetMs = dur,
                    opacity = 1.0f,
                    parallaxDepth = 1.0f,
                    textContent = scene.onScreenHeadline,
                    textAnimation = scene.textAnimationStyle,
                    easingType = primaryEasing,
                    colorHex = "#FFFFFF",
                    trackType = com.jarvis.assistant.automation.video.motion.TimelineTrackType.TEXT,
                    zIndex = 4
                ),
                TimelineLayer(
                    layerId = "${scene.sceneId}_vfx",
                    name = "VFX Post-Process (${scene.vfxEffects.size} fx)",
                    layerType = LayerType.VFX_OVERLAY,
                    startOffsetMs = 0L,
                    endOffsetMs = dur,
                    opacity = 0.80f,
                    blendMode = LayerBlendMode.SCREEN,
                    parallaxDepth = 1.0f,
                    trackType = com.jarvis.assistant.automation.video.motion.TimelineTrackType.VISUAL_EFFECTS,
                    zIndex = 5,
                    vfxPresetIds = scene.vfxPresetIds.toMutableList()
                ),
                TimelineLayer(
                    layerId = "${scene.sceneId}_captions",
                    name = "Subtitles / Captions",
                    layerType = LayerType.CAPTIONS,
                    visible = scene.showCaptions,
                    startOffsetMs = 0L,
                    endOffsetMs = dur,
                    opacity = 1.0f,
                    parallaxDepth = 0.0f,
                    textContent = scene.voiceoverText,
                    trackType = com.jarvis.assistant.automation.video.motion.TimelineTrackType.TEXT,
                    zIndex = 6
                )
            )
        }
        return scenes
    }
}
