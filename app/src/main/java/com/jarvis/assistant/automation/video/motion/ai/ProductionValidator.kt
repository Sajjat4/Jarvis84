package com.jarvis.assistant.automation.video.motion.ai

import com.jarvis.assistant.automation.video.motion.AssetCategory
import com.jarvis.assistant.automation.video.motion.AssetManifestItem
import com.jarvis.assistant.automation.video.motion.AssetStatus
import com.jarvis.assistant.automation.video.motion.CreativeDirection
import com.jarvis.assistant.automation.video.motion.MotionProjectBundle
import com.jarvis.assistant.automation.video.motion.StoryboardScene
import com.jarvis.assistant.automation.video.motion.VideoProjectMetadata
import java.io.File
import java.util.Locale

data class DiversityCheckResult(
    val isDiverseEnough: Boolean,
    val maxSimilarityScore: Double,
    val similarProjectTitle: String? = null,
    val overlapReasons: List<String> = emptyList()
)

data class ExportReadinessResult(
    val isReadyForFinalExport: Boolean,
    val missingRequiredAssets: List<AssetManifestItem> = emptyList(),
    val corruptAssets: List<AssetManifestItem> = emptyList(),
    val warnings: List<String> = emptyList()
)

/**
 * Validates Project Diversity (preventing repetitive identical storyboards across unrelated prompts)
 * and Export Dependency Readiness (ensuring required assets exist and are uncorrupted before MP4 export).
 */
object ProductionValidator {

    private const val DIVERSITY_SIMILARITY_THRESHOLD = 0.52

    fun buildProjectFingerprint(
        topic: String,
        direction: CreativeDirection,
        scenes: List<StoryboardScene>
    ): String {
        val sceneSig = scenes.joinToString("|") {
            "${it.sectionType}:${it.cameraMotion.name}:${it.transitionSpec.type.name}:${it.textAnimationStyle.name}:${it.particlePreset.name}"
        }
        return "${topic.lowercase(Locale.ROOT).trim()}::${direction.palettePrimaryHex}::${direction.musicGenre.name}::$sceneSig"
    }

    fun compareDiversity(
        newTopic: String,
        newDirection: CreativeDirection,
        newScenes: List<StoryboardScene>,
        previousProjects: List<Pair<VideoProjectMetadata, List<StoryboardScene>>>
    ): DiversityCheckResult {
        if (newDirection.allowMatchingIdentity || previousProjects.isEmpty()) {
            return DiversityCheckResult(isDiverseEnough = true, maxSimilarityScore = 0.0)
        }

        val newTextTokens = tokenizeScenes(newScenes)
        val newCompositions = newScenes.map {
            "${it.cameraMotion.name}_${it.transitionSpec.type.name}_${it.particlePreset.name}_${it.vectorOverlay.name}"
        }
        val normalizedNewTopic = tokenizeText(newTopic)

        var highestScore = 0.0
        var matchedTitle: String? = null
        val reasons = mutableListOf<String>()

        for ((prevMeta, prevScenes) in previousProjects) {
            if (prevScenes.isEmpty()) continue
            val prevTopicTokens = tokenizeText(prevMeta.topic)
            val topicSimilarity = jaccardSimilarity(normalizedNewTopic, prevTopicTokens)

            // Same topic explicitly requested again is allowed more structural overlap; unrelated prompts must differ strongly
            val prevTextTokens = tokenizeScenes(prevScenes)
            val narrationJaccard = jaccardSimilarity(newTextTokens, prevTextTokens)

            val prevComps = prevScenes.map {
                "${it.cameraMotion.name}_${it.transitionSpec.type.name}_${it.particlePreset.name}_${it.vectorOverlay.name}"
            }
            val compMatchRatio = positionalMatchRatio(newCompositions, prevComps)

            val prevPalette = prevMeta.creativeDirection?.palettePrimaryHex ?: prevMeta.visualTheme.primaryColorHex
            val samePalette = prevPalette.equals(newDirection.palettePrimaryHex, ignoreCase = true)

            val sameSceneCount = newScenes.size == prevScenes.size
            val weightedScore = (narrationJaccard * 0.50) +
                (compMatchRatio * 0.30) +
                (if (samePalette) 0.12 else 0.0) +
                (if (sameSceneCount) 0.08 else 0.0)

            // Adjust threshold if the user is asking for the exact same topic
            val adjustedScore = if (topicSimilarity > 0.75) weightedScore * 0.7 else weightedScore

            if (adjustedScore > highestScore) {
                highestScore = adjustedScore
                matchedTitle = prevMeta.title
                reasons.clear()
                if (narrationJaccard > 0.35) reasons.add("Narration/headline wording overlaps ${(narrationJaccard * 100).toInt()}% with '${prevMeta.title}'")
                if (compMatchRatio > 0.45) reasons.add("Scene composition & transitions repeat previous structure")
                if (samePalette) reasons.add("Color palette mirrors '${prevMeta.title}'")
            }
        }

        val isDiverse = highestScore < DIVERSITY_SIMILARITY_THRESHOLD
        return DiversityCheckResult(
            isDiverseEnough = isDiverse,
            maxSimilarityScore = highestScore,
            similarProjectTitle = matchedTitle,
            overlapReasons = reasons
        )
    }

    fun validateExportReadiness(bundle: MotionProjectBundle, availableStorageBytes: Long): ExportReadinessResult {
        val missingRequired = mutableListOf<AssetManifestItem>()
        val corrupt = mutableListOf<AssetManifestItem>()
        val warnings = mutableListOf<String>()

        if (bundle.scenes.isEmpty()) {
            warnings.add("Timeline has no scenes to render.")
            return ExportReadinessResult(false, missingRequired, corrupt, warnings)
        }

        for (asset in bundle.assetManifest) {
            if (asset.status == AssetStatus.SKIPPED_OPTIONAL) continue
            val isMediaRequired = asset.isRequired || asset.status == AssetStatus.FAILED
            val path = asset.localFilePath

            if (isMediaRequired) {
                if (asset.status != AssetStatus.READY || path.isNullOrBlank()) {
                    missingRequired.add(asset)
                } else if (!fileExistsNonEmpty(path)) {
                    corrupt.add(asset)
                }
            } else if (asset.status == AssetStatus.READY && !path.isNullOrBlank() && !fileExistsNonEmpty(path)) {
                corrupt.add(asset)
            }
        }

        // Check audio voiceover files if any audio asset is referenced
        val emptyAudioScenes = bundle.scenes.count { scene ->
            scene.voiceoverText.isNotBlank() && scene.audioFilePath.isNullOrBlank()
        }
        if (emptyAudioScenes > 0) {
            warnings.add("$emptyAudioScenes scene(s) do not have synthesized voiceover audio yet.")
        }

        if (availableStorageBytes in 0 until 25_000_000L) {
            warnings.add("Low device storage (<25 MB free). Free up space before 1080p/4K export.")
        }

        val ready = missingRequired.isEmpty() && corrupt.isEmpty() && availableStorageBytes !in 0 until 15_000_000L
        return ExportReadinessResult(
            isReadyForFinalExport = ready,
            missingRequiredAssets = missingRequired,
            corruptAssets = corrupt,
            warnings = warnings
        )
    }

    /**
     * Checks whether a given asset category represents a user-supplied real screen/brand image
     * in App Promotion Mode rather than something AI should fabricate.
     */
    fun isProtectedAuthenticAppAsset(category: AssetCategory, isAppPromotionMode: Boolean): Boolean {
        return isAppPromotionMode && (category == AssetCategory.REAL_PHOTO_SCREENSHOT || category == AssetCategory.APP_LOGO_BRANDING)
    }

    private fun fileExistsNonEmpty(path: String): Boolean {
        val f = File(path)
        return f.exists() && f.length() > 64L
    }

    private fun tokenizeScenes(scenes: List<StoryboardScene>): Set<String> {
        val allText = scenes.joinToString(" ") {
            "${it.title} ${it.onScreenHeadline} ${it.onScreenSubtext} ${it.voiceoverText}"
        }
        return tokenizeText(allText)
    }

    private fun tokenizeText(text: String): Set<String> {
        return text.lowercase(Locale.ROOT)
            .split(Regex("[\\s,.;:!?\"'()\\[\\]{}|/\\\\—–-]+"))
            .map { it.trim() }
            .filter { it.length > 2 }
            .toSet()
    }

    private fun jaccardSimilarity(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val intersection = a.intersect(b).size.toDouble()
        val union = a.union(b).size.toDouble()
        return if (union == 0.0) 0.0 else intersection / union
    }

    private fun positionalMatchRatio(a: List<String>, b: List<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val minSize = minOf(a.size, b.size)
        var matches = 0
        for (i in 0 until minSize) {
            if (a[i] == b[i]) matches++
        }
        return matches.toDouble() / maxOf(a.size, b.size).toDouble()
    }
}
