package com.jarvis.assistant.automation.video.motion.assets

import android.content.Context
import android.graphics.BitmapFactory
import com.google.gson.GsonBuilder
import com.jarvis.assistant.automation.video.motion.AssetCategory
import com.jarvis.assistant.automation.video.motion.AssetManifestItem
import com.jarvis.assistant.automation.video.motion.AssetStatus
import com.jarvis.assistant.automation.video.motion.MotionProjectBundle
import com.jarvis.assistant.automation.video.motion.SfxLibraryCatalog
import com.jarvis.assistant.automation.video.motion.VfxLibraryCatalog
import com.jarvis.assistant.automation.video.motion.ai.AiSceneArtworkGenerator
import com.jarvis.assistant.automation.video.motion.ai.MotionGraphicsAIManager
import com.jarvis.assistant.automation.video.motion.ai.ProductionValidator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class ToolDefinitionSchema(
    val name: String,
    val purpose: String,
    val parameters: Map<String, String>,
    val outputFormat: String,
    val available: Boolean,
    val restrictions: String,
    val failureBehavior: String
)

data class ToolExecutionResult(
    val toolName: String,
    val success: Boolean,
    val resolutionStep: String,
    val message: String,
    val resolvedFilePath: String? = null,
    val searchResults: List<ExternalAssetSearchResult> = emptyList()
)

/**
 * Structured AI Tool Registry & Autonomous Asset Resolver.
 * Resolves exclusively via:
 * 1. Protected user authentic app media / pre-uploaded project media
 * 2. Configured external licensed stock media providers (Pexels, Pixabay) with prompt-derived queries
 * 3. OpenRouter AI raster image generation (when image-capable model is available)
 * 4. OpenRouter AI bespoke SVG+PNG vector composition (AiSceneArtworkGenerator)
 * Fails cleanly if AI/stock providers fail — zero hardcoded fallback or sample artwork.
 */
class AutonomousAssetToolRegistry(
    private val assetConfig: AssetProviderStore,
    private val openRouterConfigured: Boolean,
    private val pexelsProvider: ExternalAssetProvider = PexelsAssetProvider(assetConfig),
    private val pixabayProvider: ExternalAssetProvider = PixabayAssetProvider(assetConfig),
    private val downloadManager: AssetDownloadManager = AssetDownloadManager(assetConfig)
) {

    constructor(context: Context) : this(
        assetConfig = AssetProviderConfig.getInstance(context),
        openRouterConfigured = com.jarvis.assistant.automation.video.motion.ai.OpenRouterConfig.getInstance(context).hasApiKey()
    )

    private val providers: List<ExternalAssetProvider> = listOf(pexelsProvider, pixabayProvider)

    fun listToolDefinitions(): List<ToolDefinitionSchema> = listOf(
        ToolDefinitionSchema(
            name = "search_project_assets",
            purpose = "Search user pre-uploaded media and existing files inside the current project bundle.",
            parameters = mapOf("query" to "string", "sceneId" to "string"),
            outputFormat = "JSON list of matched project asset IDs & local paths",
            available = true,
            restrictions = "Read-only within current project sandbox",
            failureBehavior = "Returns empty list so resolver proceeds to licensed stock or OpenRouter AI"
        ),
        ToolDefinitionSchema(
            name = "search_internal_libraries",
            purpose = "Query 140+ SFX presets (SfxLibraryCatalog) and 140+ VFX presets (VfxLibraryCatalog).",
            parameters = mapOf("query" to "string", "kind" to "SFX|VFX"),
            outputFormat = "JSON list of preset IDs and categories",
            available = true,
            restrictions = "Bundled audio/VFX DSP effect parameters only",
            failureBehavior = "Returns empty list when no preset matches query"
        ),
        ToolDefinitionSchema(
            name = "search_external_media",
            purpose = "Search Pexels and Pixabay licensed stock photos, videos, and vectors ranked by relevance and aspect orientation.",
            parameters = mapOf("query" to "string", "mediaType" to "IMAGE|VIDEO|VECTOR", "orientation" to "landscape|portrait|square"),
            outputFormat = "Ranked JSON list of ExternalAssetSearchResult",
            available = providers.any { it.isConfigured() },
            restrictions = "Requires user-configured provider API key and non-blank prompt query; attribution recorded automatically",
            failureBehavior = "Proceeds to OpenRouter AI image/vector generation"
        ),
        ToolDefinitionSchema(
            name = "download_and_validate_asset",
            purpose = "Download remote licensed asset with retry, size budget check, magic-byte validation, SHA-256 deduplication, and attribution logging.",
            parameters = mapOf("externalId" to "string", "downloadUrl" to "string"),
            outputFormat = "Downloaded validated media file path + AttributionRecord",
            available = providers.any { it.isConfigured() },
            restrictions = "Max ${assetConfig.maxSingleAssetMb}MB per asset; cache cap ${assetConfig.maxCacheBudgetMb}MB",
            failureBehavior = "Deletes corrupted partials and falls through to OpenRouter AI visual generation"
        ),
        ToolDefinitionSchema(
            name = "generate_ai_image",
            purpose = "Generate bespoke scene raster artwork via configured OpenRouter image model.",
            parameters = mapOf("prompt" to "string", "aspectRatio" to "16:9|9:16|1:1"),
            outputFormat = "Validated PNG artwork",
            available = openRouterConfigured,
            restrictions = "Respects user OpenRouter quota and protected authentic asset lock",
            failureBehavior = "Falls through to OpenRouter AI dynamic vector composition"
        ),
        ToolDefinitionSchema(
            name = "generate_ai_vector_composition",
            purpose = "Use OpenRouter AI to compose prompt-specific bespoke SVG diagrams, icons, UI schematics, and metric charts rasterized to PNG.",
            parameters = mapOf("assetId" to "string", "prompt" to "string", "category" to "AssetCategory"),
            outputFormat = "Validated AI-authored .svg + .png composition",
            available = openRouterConfigured,
            restrictions = "Must never overwrite authentic protected App Logo/Screenshots; fails if OpenRouter unavailable",
            failureBehavior = "Marks asset FAILED cleanly without generating placeholder artwork"
        )
    )

    fun buildToolPromptSchemaJson(): String {
        val gson = com.jarvis.assistant.util.GsonProvider.pretty
        return gson.toJson(listToolDefinitions())
    }

    suspend fun searchExternalMediaAcrossProviders(
        query: String,
        mediaType: ExternalMediaType,
        orientation: String,
        minWidth: Int = 640,
        maxDurationSec: Int = 30
    ): List<ExternalAssetSearchResult> = withContext(Dispatchers.IO) {
        if (query.isBlank()) return@withContext emptyList()
        val all = mutableListOf<ExternalAssetSearchResult>()
        for (provider in providers) {
            if (!provider.isConfigured()) continue
            val res = provider.searchMedia(query, mediaType, orientation, minWidth, maxDurationSec)
            res.onSuccess { list -> all.addAll(list) }
        }
        all.sortedByDescending { it.relevanceScore }
    }

    /**
     * Executes the dynamic user/stock/AI resolution chain for a single manifest asset item.
     */
    suspend fun resolveAssetAutonomousChain(
        bundle: MotionProjectBundle,
        item: AssetManifestItem,
        imagesDir: File,
        aiManager: MotionGraphicsAIManager? = null,
        variationSalt: Long = System.nanoTime(),
        isCancelled: (() -> Boolean)? = null
    ): ToolExecutionResult = withContext(Dispatchers.IO) {
        if (!imagesDir.exists()) imagesDir.mkdirs()
        val scene = bundle.scenes.firstOrNull { it.sceneId == item.sceneId }

        // Protected authentic brand logo/screenshot guard
        if (ProductionValidator.isProtectedAuthenticAppAsset(item.category, bundle.creativeDirection.isAppPromotionMode)) {
            val existingOk = !item.localFilePath.isNullOrBlank() &&
                MediaFileValidator.validateMediaFileSignature(File(item.localFilePath!!)).isValid
            if (existingOk) {
                item.status = AssetStatus.READY
                item.resolutionStepUsed = "Step 1: Protected User Upload"
                return@withContext ToolExecutionResult("search_project_assets", true, item.resolutionStepUsed, "Using verified user upload", item.localFilePath)
            }
            item.status = AssetStatus.NEEDS_USER_ACTION
            return@withContext ToolExecutionResult("search_project_assets", false, "Protected Asset Gate", "Requires user logo or real screenshot via Photo Picker")
        }

        // Step 1: Project-existing asset
        if (item.status == AssetStatus.READY && !item.localFilePath.isNullOrBlank()) {
            val file = File(item.localFilePath!!)
            if (MediaFileValidator.validateMediaFileSignature(file).isValid) {
                item.fileHashSha256 = item.fileHashSha256 ?: MediaFileValidator.computeSha256(file)
                item.resolutionStepUsed = "Step 1: Existing Project Media"
                return@withContext ToolExecutionResult("search_project_assets", true, item.resolutionStepUsed, "Verified project file ready", file.absolutePath)
            }
        }

        // Step 2: External licensed providers (Pexels / Pixabay) when configured and query is derived from user prompt
        val prefersStockMedia = assetConfig.preferExternalStockOverProcedural && item.category in setOf(
            AssetCategory.REAL_PHOTO_SCREENSHOT,
            AssetCategory.STOCK_BROLL,
            AssetCategory.BACKGROUND_VIDEO,
            AssetCategory.AI_GENERATED_IMAGE
        )
        if (prefersStockMedia && providers.any { it.isConfigured() }) {
            val orientation = when (bundle.metadata.aspectRatio.ratioString) {
                "9:16" -> "portrait"
                "1:1" -> "square"
                else -> "landscape"
            }
            val query = extractStockQuery(item.title, item.prompt, bundle.metadata.topic)
            if (query.isNotBlank()) {
                val extMediaType = if (item.category == AssetCategory.BACKGROUND_VIDEO || item.category == AssetCategory.STOCK_BROLL) {
                    ExternalMediaType.VIDEO
                } else {
                    ExternalMediaType.IMAGE
                }
                val candidates = searchExternalMediaAcrossProviders(query, extMediaType, orientation)
                    .ifEmpty {
                        if (extMediaType == ExternalMediaType.VIDEO) {
                            searchExternalMediaAcrossProviders(query, ExternalMediaType.IMAGE, orientation)
                        } else emptyList()
                    }

                val topCandidate = candidates.firstOrNull()
                if (topCandidate != null) {
                    val dlRes = downloadManager.downloadAndValidateAsset(
                        searchResult = topCandidate,
                        targetDir = imagesDir,
                        baseFileName = item.assetId,
                        isCancelled = isCancelled
                    )
                    if (dlRes.isSuccess) {
                        val info = dlRes.getOrThrow()
                        item.localFilePath = info.file.absolutePath
                        item.fileHashSha256 = info.sha256
                        item.attribution = info.attribution
                        item.suggestedProvider = topCandidate.providerDisplayName
                        item.status = AssetStatus.READY
                        item.resolutionStepUsed = if (info.reusedFromCache) "Step 2: Cached Stock Download" else "Step 2: Licensed Stock Download (${topCandidate.providerDisplayName})"
                        if (!bundle.attributions.any { it.assetExternalId == info.attribution.assetExternalId && it.provider == info.attribution.provider }) {
                            bundle.attributions.add(info.attribution)
                        }
                        return@withContext ToolExecutionResult("download_and_validate_asset", true, item.resolutionStepUsed, "Downloaded & validated ${topCandidate.providerDisplayName}", info.file.absolutePath)
                    }
                }
            }
        }

        // Step 3: OpenRouter AI raster image generation when an image-generation model is available
        if (aiManager != null && aiManager.config.hasApiKey()) {
            val imgModelId = aiManager.modelRepository.findImageGenerationModel()
            if (imgModelId != null && item.category in setOf(
                    AssetCategory.AI_GENERATED_IMAGE,
                    AssetCategory.REAL_PHOTO_SCREENSHOT,
                    AssetCategory.STOCK_BROLL,
                    AssetCategory.BACKGROUND_VIDEO
                )
            ) {
                val outFile = File(imagesDir, "${item.assetId}.png")
                val imgRes = aiManager.client.generateImageBytes(imgModelId, item.prompt, item.aspectRatio)
                if (imgRes.isSuccess) {
                    val bytes = imgRes.getOrThrow()
                    if (bytes.size > 256) {
                        outFile.writeBytes(bytes)
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeFile(outFile.absolutePath, opts)
                        if (opts.outWidth > 0 && opts.outHeight > 0 && MediaFileValidator.validateMediaFileSignature(outFile).isValid) {
                            item.localFilePath = outFile.absolutePath
                            item.fileHashSha256 = MediaFileValidator.computeSha256(outFile)
                            item.suggestedProvider = "OpenRouter AI ($imgModelId)"
                            item.status = AssetStatus.READY
                            item.resolutionStepUsed = "Step 3: OpenRouter AI Image Generation"
                            return@withContext ToolExecutionResult("generate_ai_image", true, item.resolutionStepUsed, "Generated AI raster artwork", outFile.absolutePath)
                        } else {
                            outFile.delete()
                        }
                    }
                }
            }

            // Step 4: Dynamic OpenRouter AI Vector + SVG/PNG Scene Composition (zero hardcoded templates)
            val svgFile = File(imagesDir, "${item.assetId}.svg")
            val pngFile = File(imagesDir, "${item.assetId}.png")
            val vecRes = AiSceneArtworkGenerator.generateAiArtworkFiles(
                client = aiManager.client,
                modelRepository = aiManager.modelRepository,
                item = item,
                scene = scene,
                direction = bundle.creativeDirection,
                outputSvgFile = svgFile,
                outputPngFile = pngFile
            )
            if (vecRes.isSuccess && MediaFileValidator.validateMediaFileSignature(pngFile).isValid) {
                val modelUsed = vecRes.getOrThrow()
                item.localFilePath = pngFile.absolutePath
                item.fileHashSha256 = MediaFileValidator.computeSha256(pngFile)
                item.suggestedProvider = "OpenRouter AI Vector ($modelUsed)"
                item.status = AssetStatus.READY
                item.resolutionStepUsed = "Step 4: OpenRouter AI SVG+PNG Composition"
                return@withContext ToolExecutionResult("generate_ai_vector_composition", true, item.resolutionStepUsed, "Generated dynamic AI vector artwork", pngFile.absolutePath)
            }
        }

        item.status = AssetStatus.FAILED
        item.errorReason = "Dynamic AI asset generation failed or OpenRouter API is unavailable."
        ToolExecutionResult("resolve_asset_chain", false, "Failed", item.errorReason ?: "Failed")
    }

    fun searchInternalLibrariesJson(query: String, kind: String): String {
        val gson = com.jarvis.assistant.util.GsonProvider.shared
        return if (kind.equals("SFX", ignoreCase = true)) {
            gson.toJson(SfxLibraryCatalog.search(query).take(12))
        } else {
            gson.toJson(VfxLibraryCatalog.search(query).take(12))
        }
    }

    private fun extractStockQuery(title: String, prompt: String, topic: String): String {
        val raw = "$title $prompt $topic"
        val words = raw.replace(Regex("[^a-zA-Z0-9\\s]"), " ")
            .split(Regex("\\s+"))
            .filter { it.length >= 3 }
            .distinct()
            .take(4)
        return words.joinToString(" ")
    }
}
