package com.jarvis.assistant.automation.video.motion

/**
 * Context-Aware Animation Intelligence & Anti-Repetition Choreographer (Module 5).
 * Assigns each scene an AnimationFamily, KeyframeSpec curve, MotionPathSpec,
 * SfxLibraryPreset, and VfxPreset IDs based on scene purpose, emotion, and topic,
 * while tracking recent history so consecutive scenes or consecutive projects avoid stale repetition.
 */
object DynamicAnimationEngine {

    private val recentFamiliesHistory = ArrayDeque<AnimationFamily>(24)

    fun enrichSceneChoreography(
        scenes: MutableList<StoryboardScene>,
        topic: String,
        isVideoToVideo: Boolean = false,
        isAudioToVideo: Boolean = false
    ) {
        val usedInProject = mutableListOf<AnimationFamily>()
        val lowerTopic = topic.lowercase()

        val usedSfxIds = mutableListOf<String>()
        val usedVfxIds = mutableListOf<String>()

        for ((idx, scene) in scenes.withIndex()) {
            val chosen = selectContextAwareFamily(
                scene = scene,
                sceneIdx = idx,
                totalScenes = scenes.size,
                topicLower = lowerTopic,
                usedInProject = usedInProject,
                isVideoToVideo = isVideoToVideo
            )
            usedInProject.add(chosen)
            if (recentFamiliesHistory.size >= 24) recentFamiliesHistory.removeFirst()
            recentFamiliesHistory.addLast(chosen)

            scene.animationFamily = chosen
            scene.animationReason = buildRationale(chosen, scene, isVideoToVideo, isAudioToVideo)

            if (scene.sfxPresetId.isNullOrBlank()) {
                val sfxPreset = SfxLibraryCatalog.selectForSceneContext(
                    scene = scene,
                    recentPresetIds = usedSfxIds
                )
                scene.sfxPresetId = sfxPreset.id
                usedSfxIds.add(sfxPreset.id)
            }

            if (scene.vfxPresetIds.isEmpty()) {
                val vfxPicks = VfxLibraryCatalog.selectPresetsForScene(
                    scene = scene,
                    recentPresetIds = usedVfxIds,
                    maxCount = 3
                ).map { it.id }
                scene.vfxPresetIds = vfxPicks.toMutableList()
                usedVfxIds.addAll(vfxPicks)
            }

            // Enrich layered motion paths & non-linear keyframes
            for (layer in scene.layers) {
                layer.animationFamily = chosen
                if (layer.vfxPresetIds.isEmpty() && layer.layerType == LayerType.VFX_OVERLAY) {
                    layer.vfxPresetIds.addAll(scene.vfxPresetIds)
                }
                if (layer.keyframes.isEmpty() && layer.layerType in setOf(LayerType.MEDIA_ASSET, LayerType.TYPOGRAPHY, LayerType.VECTOR_HUD)) {
                    layer.keyframes = buildDefaultKeyframesForFamily(chosen, layer.layerType, idx)
                }
                if (layer.motionPath == null && layer.layerType == LayerType.MEDIA_ASSET &&
                    chosen in setOf(AnimationFamily.PATH_ANIMATION, AnimationFamily.PARALLAX, AnimationFamily.TRANSFORM_3D)
                ) {
                    val dir = if (idx % 2 == 0) 1f else -1f
                    layer.motionPath = MotionPathSpec(
                        enabled = true,
                        controlX = 0.04f * dir,
                        controlY = -0.04f,
                        endX = 0f,
                        endY = 0f,
                        curveType = "QUADRATIC"
                    )
                }
            }
        }
    }

    internal fun selectContextAwareFamily(
        scene: StoryboardScene,
        sceneIdx: Int,
        totalScenes: Int,
        topicLower: String,
        usedInProject: List<AnimationFamily>,
        isVideoToVideo: Boolean
    ): AnimationFamily {
        val candidates = when {
            isVideoToVideo && sceneIdx % 3 == 0 -> listOf(
                AnimationFamily.HOLOGRAPHIC_UI,
                AnimationFamily.KINETIC_TYPOGRAPHY,
                AnimationFamily.LIGHT_SWEEP,
                AnimationFamily.MASK_REVEAL
            )
            scene.sectionType == "HOOK" || sceneIdx == 0 -> listOf(
                AnimationFamily.KINETIC_TYPOGRAPHY,
                AnimationFamily.SCALE_ROTATION,
                AnimationFamily.PARTICLE_SYSTEM,
                AnimationFamily.GLITCH
            )
            scene.visualLayoutStyle == VisualLayoutStyle.DATA_DASHBOARD ||
                topicLower.contains("data") || topicLower.contains("stat") || topicLower.contains("%") -> listOf(
                AnimationFamily.DATA_VISUALIZATION,
                AnimationFamily.HOLOGRAPHIC_UI,
                AnimationFamily.MOTION_GRAPHICS_2D
            )
            scene.visualLayoutStyle == VisualLayoutStyle.SPLIT_COMPARISON -> listOf(
                AnimationFamily.MASK_REVEAL,
                AnimationFamily.PARALLAX,
                AnimationFamily.SHAPE_TRANSFORM
            )
            scene.visualLayoutStyle == VisualLayoutStyle.TIMELINE_NODES -> listOf(
                AnimationFamily.PATH_ANIMATION,
                AnimationFamily.OBJECT_REVEAL,
                AnimationFamily.TRANSFORM_3D
            )
            sceneIdx == totalScenes - 1 || scene.sectionType == "CTA" -> listOf(
                AnimationFamily.LIGHT_SWEEP,
                AnimationFamily.TRANSFORM_3D,
                AnimationFamily.PARTICLE_SYSTEM
            )
            else -> listOf(
                AnimationFamily.PARALLAX,
                AnimationFamily.MOTION_GRAPHICS_2D,
                AnimationFamily.MORPH,
                AnimationFamily.AUDIO_REACTIVE,
                AnimationFamily.CAMERA_MOVEMENT,
                AnimationFamily.OBJECT_REVEAL,
                AnimationFamily.LIQUID_TRANSITION
            )
        }

        val lastUsed = usedInProject.lastOrNull()
        val nonConsecutive = candidates.filter { it != lastUsed && it !in usedInProject.takeLast(2) }
            .ifEmpty { candidates.filter { it != lastUsed } }
            .ifEmpty { candidates }

        val fresh = nonConsecutive.minByOrNull { fam ->
            val projectUses = usedInProject.count { it == fam } * 3
            val recentUses = recentFamiliesHistory.count { it == fam }
            projectUses + recentUses
        }
        return fresh ?: candidates.first()
    }

    private fun buildDefaultKeyframesForFamily(
        family: AnimationFamily,
        layerType: LayerType,
        sceneIdx: Int
    ): MutableList<KeyframeSpec> {
        val dir = if (sceneIdx % 2 == 0) 1f else -1f
        return when (family) {
            AnimationFamily.SCALE_ROTATION -> mutableListOf(
                KeyframeSpec(0.0f, offsetX = 0f, offsetY = 0.03f, scaleX = 0.88f, scaleY = 0.88f, rotationDeg = -3f * dir, opacity = 0.1f, easing = EasingType.SPRING_OVERSHOOT),
                KeyframeSpec(0.24f, offsetX = 0f, offsetY = 0f, scaleX = 1.02f, scaleY = 1.02f, rotationDeg = 0f, opacity = 1.0f, easing = EasingType.EASE_IN_OUT),
                KeyframeSpec(0.88f, offsetX = 0f, offsetY = 0f, scaleX = 1.05f, scaleY = 1.05f, rotationDeg = 1.5f * dir, opacity = 1.0f, easing = EasingType.EASE_IN_OUT),
                KeyframeSpec(1.0f, offsetX = 0f, offsetY = -0.02f, scaleX = 1.0f, scaleY = 1.0f, rotationDeg = 0f, opacity = 0.85f, easing = EasingType.EASE_IN_OUT)
            )
            AnimationFamily.KINETIC_TYPOGRAPHY -> mutableListOf(
                KeyframeSpec(0.0f, offsetX = if (layerType == LayerType.TYPOGRAPHY) -0.06f * dir else 0f, offsetY = 0.02f, scaleX = 0.94f, scaleY = 0.94f, opacity = 0f, easing = EasingType.SPRING_OVERSHOOT),
                KeyframeSpec(0.22f, offsetX = 0f, offsetY = 0f, scaleX = 1.0f, scaleY = 1.0f, opacity = 1f, easing = EasingType.CUBIC_BEZIER),
                KeyframeSpec(1.0f, offsetX = 0f, offsetY = -0.01f, scaleX = 1.03f, scaleY = 1.03f, opacity = 1f, easing = EasingType.EASE_IN_OUT)
            )
            else -> mutableListOf(
                KeyframeSpec(0.0f, offsetX = 0f, offsetY = 0.02f, scaleX = 0.96f, scaleY = 0.96f, opacity = 0.2f, easing = EasingType.CUBIC_BEZIER),
                KeyframeSpec(0.20f, offsetX = 0f, offsetY = 0f, scaleX = 1.0f, scaleY = 1.0f, opacity = 1.0f, easing = EasingType.EASE_IN_OUT),
                KeyframeSpec(1.0f, offsetX = 0.01f * dir, offsetY = 0f, scaleX = 1.04f, scaleY = 1.04f, opacity = 1.0f, easing = EasingType.EASE_IN_OUT)
            )
        }
    }

    private fun buildRationale(
        family: AnimationFamily,
        scene: StoryboardScene,
        isVideoToVideo: Boolean,
        isAudioToVideo: Boolean
    ): String {
        val modeTag = when {
            isVideoToVideo -> "Overlaying live footage with "
            isAudioToVideo -> "Synchronized to speech cadence via "
            else -> "Selected for '${scene.sectionType}' beat via "
        }
        return "$modeTag${family.displayName} (${scene.cameraMotion.name} + ${scene.textAnimationStyle.displayName})"
    }

    fun clearHistory() {
        recentFamiliesHistory.clear()
    }
}
