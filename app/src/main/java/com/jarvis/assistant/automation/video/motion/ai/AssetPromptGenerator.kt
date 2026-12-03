package com.jarvis.assistant.automation.video.motion.ai

import com.jarvis.assistant.automation.video.motion.AssetCategory
import com.jarvis.assistant.automation.video.motion.AssetManifestItem
import com.jarvis.assistant.automation.video.motion.AssetStatus
import com.jarvis.assistant.automation.video.motion.CreativeDirection
import com.jarvis.assistant.automation.video.motion.LayerType
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import com.jarvis.assistant.automation.video.motion.VectorOverlayType
import com.jarvis.assistant.automation.video.motion.VideoGenerationRequest

/**
 * Performs dynamic per-scene Asset Requirement Analysis and creates the structured Asset Manifest.
 * In App Promotion Mode, authentic app logos & real screenshots take priority without fabrication.
 */
class AssetPromptGenerator {

    fun buildAssetManifest(
        request: VideoGenerationRequest,
        direction: CreativeDirection,
        scenes: List<StoryboardScene>
    ): MutableList<AssetManifestItem> {
        val (width, height) = request.aspectRatio.dimensionsFor(request.resolutionPreset)
        val resString = "${width}x${height}"
        val ratio = request.aspectRatio.ratioString
        val manifest = mutableListOf<AssetManifestItem>()

        val uploadMap = request.userUploadedAssets.filter { it.isSelected }.associateBy { it.id }

        if (direction.isAppPromotionMode && uploadMap.isEmpty()) {
            manifest.add(
                AssetManifestItem(
                    assetId = "asset_app_logo",
                    sceneId = scenes.firstOrNull()?.sceneId ?: "scene_01",
                    title = "Authentic App Logo / Brand Mark",
                    category = AssetCategory.APP_LOGO_BRANDING,
                    prompt = "Import authentic app icon/logo PNG with transparent background for '${request.topic}'.",
                    targetResolution = "512x512",
                    aspectRatio = "1:1",
                    requiresAlpha = true,
                    usageContext = "Hero Intro & CTA Branding Badge",
                    suggestedProvider = "Device Gallery / Photo Picker (Authentic Branding)",
                    status = AssetStatus.NEEDS_USER_ACTION,
                    isRequired = false
                )
            )
        }

        for ((idx, scene) in scenes.withIndex()) {
            val assetId = "asset_${scene.sceneId}_visual"
            val matchedUpload = scene.assignedPreUploadedId?.let { uploadMap[it] }

            if (matchedUpload != null) {
                val uploadLabel = matchedUpload.label.ifBlank { matchedUpload.displayName }
                val item = AssetManifestItem(
                    assetId = assetId,
                    sceneId = scene.sceneId,
                    title = "${scene.title} ($uploadLabel)",
                    category = AssetCategory.REAL_PHOTO_SCREENSHOT,
                    prompt = "User pre-uploaded asset '$uploadLabel' (${matchedUpload.uriString}) showcasing ${scene.onScreenHeadline}",
                    targetResolution = resString,
                    aspectRatio = ratio,
                    requiresAlpha = false,
                    usageContext = "Pre-Uploaded Asset ($uploadLabel)",
                    suggestedProvider = "User Gallery Selection",
                    status = AssetStatus.PLANNED,
                    isRequired = false,
                    isApproved = true
                )
                manifest.add(item)
                scene.mediaAssetId = assetId
                scene.layers.firstOrNull { it.layerType == LayerType.MEDIA_ASSET }?.assetId = assetId
                continue
            }

            val category = chooseCategoryForScene(scene, direction, idx)
            val isAuthenticAppScreen = ProductionValidator.isProtectedAuthenticAppAsset(category, direction.isAppPromotionMode)

            val suggestedProvider = when {
                isAuthenticAppScreen -> "Device Photo Picker / Real App Screenshot"
                category == AssetCategory.AI_GENERATED_IMAGE -> "OpenRouter AI Image / Vector Engine"
                else -> "OpenRouter AI Visual Engine"
            }

            val promptText = if (isAuthenticAppScreen) {
                "Import real screen capture of app feature for '${scene.title}' (${scene.onScreenHeadline}). Do NOT use fabricated mock UI."
            } else {
                buildDetailedVisualPrompt(scene, direction, ratio)
            }

            // Protected real-app slots wait for real user upload; all AI-driven scene slots are required
            val initialStatus = if (isAuthenticAppScreen) AssetStatus.NEEDS_USER_ACTION else AssetStatus.PLANNED

            val item = AssetManifestItem(
                assetId = assetId,
                sceneId = scene.sceneId,
                title = "${scene.title} (${scene.visualLayoutStyle.displayName})",
                category = category,
                prompt = promptText,
                targetResolution = resString,
                aspectRatio = ratio,
                requiresAlpha = false,
                usageContext = "${scene.sectionType} • ${scene.visualLayoutStyle.name}",
                suggestedProvider = suggestedProvider,
                status = initialStatus,
                isRequired = !isAuthenticAppScreen
            )
            manifest.add(item)

            scene.mediaAssetId = assetId
            scene.layers.firstOrNull { it.layerType == LayerType.MEDIA_ASSET }?.assetId = assetId
        }

        return manifest
    }

    private fun chooseCategoryForScene(
        scene: StoryboardScene,
        direction: CreativeDirection,
        index: Int
    ): AssetCategory {
        if (direction.isAppPromotionMode && scene.sectionType in listOf("VISUAL_DEMO", "MAIN_POINT")) {
            return AssetCategory.REAL_PHOTO_SCREENSHOT
        }
        return when {
            scene.vectorOverlay == VectorOverlayType.DATA_CHART -> AssetCategory.CHART_DATA_GRAPHIC
            scene.sectionType == "VISUAL_DEMO" -> AssetCategory.UI_MOCKUP_SCREEN
            scene.sectionType == "HOOK" -> AssetCategory.AI_GENERATED_IMAGE
            index % 3 == 0 -> AssetCategory.AI_GENERATED_IMAGE
            index % 3 == 1 -> AssetCategory.VECTOR_GRAPHIC
            else -> AssetCategory.CHART_DATA_GRAPHIC
        }
    }

    private fun buildDetailedVisualPrompt(
        scene: StoryboardScene,
        direction: CreativeDirection,
        aspectRatio: String
    ): String {
        return "${scene.visualPrompt}. " +
            "Layout style: ${scene.visualLayoutStyle.displayName}, headline concept: '${scene.onScreenHeadline}'. " +
            "Visual identity: ${direction.visualIdentity}, mood: ${direction.tone}. " +
            "Color palette: primary ${direction.palettePrimaryHex}, secondary ${direction.paletteSecondaryHex}, accent ${direction.paletteAccentHex}, bg ${direction.paletteBgHex}. " +
            "Aspect ratio $aspectRatio, crisp studio motion-graphics composition, zero watermarks."
    }
}
