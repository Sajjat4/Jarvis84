package com.jarvis.assistant.automation.video.motion

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import com.jarvis.assistant.automation.video.motion.ai.AiSceneArtworkGenerator
import com.jarvis.assistant.automation.video.motion.ai.MotionGraphicsAIManager
import com.jarvis.assistant.automation.video.motion.ai.ProductionValidator
import com.jarvis.assistant.automation.video.motion.assets.AutonomousAssetToolRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Autonomous Asset Production, Pre-Uploaded Batch Import, OpenRouter AI Visual Generation,
 * SHA-256 Dedupe, Hot-Swap Binding, and Clipboard Dispatch.
 */
class ExternalAssetDispatcher(private val context: Context) {

    companion object {
        private const val TAG = "ExternalAssetDispatch"
    }

    val toolRegistry = AutonomousAssetToolRegistry(context)

    data class AssetImportResult(
        val success: Boolean,
        val needsOverwriteConfirmation: Boolean = false,
        val updatedItem: AssetManifestItem? = null,
        val errorMessage: String? = null
    )

    suspend fun prepareAutomatedAssets(
        bundle: MotionProjectBundle,
        imagesDir: File,
        aiManager: MotionGraphicsAIManager? = null
    ): List<AssetManifestItem> = withContext(Dispatchers.IO) {
        if (!imagesDir.exists()) imagesDir.mkdirs()

        val direction = bundle.creativeDirection
        val preUploadMap = bundle.preUploadedAssets.filter { it.isSelected }.associateBy { it.id }

        for ((itemIdx, item) in bundle.assetManifest.withIndex()) {
            val scene = bundle.scenes.firstOrNull { it.sceneId == item.sceneId }

            // 1. Auto-import matching user Pre-Uploaded Asset first!
            val preUpload = scene?.assignedPreUploadedId?.let { preUploadMap[it] }
            if (preUpload != null) {
                val res = importAssetFromUri(
                    bundle = bundle,
                    assetId = item.assetId,
                    uri = Uri.parse(preUpload.uriString),
                    assetsDir = imagesDir,
                    confirmOverwriteApproved = true
                )
                if (res.success) {
                    item.isApproved = true
                    item.resolutionStepUsed = "Step 1: User Pre-Uploaded Media"
                    preUpload.localCachedPath = item.localFilePath
                    continue
                }
            }

            // 2. Skip already-valid imported files
            if (item.status == AssetStatus.READY && !item.localFilePath.isNullOrBlank() && File(item.localFilePath!!).length() > 64) {
                bindAssetToScene(bundle, item)
                continue
            }

            item.status = AssetStatus.GENERATING
            val baseSalt = itemIdx.toLong() * 31L + bundle.metadata.projectId.hashCode().toLong()
            val exec = toolRegistry.resolveAssetAutonomousChain(
                bundle = bundle,
                item = item,
                imagesDir = imagesDir,
                aiManager = aiManager,
                variationSalt = baseSalt
            )

            if (exec.success && !item.localFilePath.isNullOrBlank()) {
                val outFile = File(item.localFilePath!!)
                if (outFile.exists()) {
                    item.fileHashSha256 = computeSha256(outFile)
                }
                bindAssetToScene(bundle, item)
            } else if (!ProductionValidator.isProtectedAuthenticAppAsset(item.category, direction.isAppPromotionMode)) {
                item.status = AssetStatus.FAILED
                item.errorReason = exec.message
            }
        }

        // Attach extra selected user pre-uploaded images (not mapped to primary slot) as secondary PiP/split visuals
        val mappedPrimaryIds = bundle.scenes.mapNotNull { it.assignedPreUploadedId }.toSet()
        val extraUploads = bundle.preUploadedAssets.filter { it.isSelected && it.id !in mappedPrimaryIds }
        if (extraUploads.isNotEmpty() && bundle.scenes.isNotEmpty()) {
            extraUploads.forEachIndexed { idx, extra ->
                val cachedFile = File(imagesDir, "extra_upload_${extra.id}.jpg")
                val cachedOk = if (!extra.localCachedPath.isNullOrBlank() && File(extra.localCachedPath!!).exists()) {
                    true
                } else {
                    copyImageUriToFile(Uri.parse(extra.uriString), cachedFile)?.also {
                        extra.localCachedPath = it.absolutePath
                    } != null
                }
                if (cachedOk && !extra.localCachedPath.isNullOrBlank()) {
                    val targetScene = bundle.scenes[idx % bundle.scenes.size]
                    if (extra.localCachedPath !in targetScene.secondaryMediaPaths) {
                        targetScene.secondaryMediaPaths.add(extra.localCachedPath!!)
                    }
                }
            }
        }

        bundle.assetManifest
    }

    private fun copyImageUriToFile(uri: Uri, targetFile: File): File? {
        return try {
            targetFile.parentFile?.mkdirs()
            val input = context.contentResolver.openInputStream(uri) ?: return null
            input.use { inp ->
                FileOutputStream(targetFile).use { out -> inp.copyTo(out) }
            }
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(targetFile.absolutePath, opts)
            if (opts.outWidth > 0 && opts.outHeight > 0) targetFile else {
                targetFile.delete()
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    suspend fun regenerateAsset(
        bundle: MotionProjectBundle,
        assetId: String,
        imagesDir: File,
        confirmOverwriteApproved: Boolean = false,
        aiManager: MotionGraphicsAIManager? = null
    ): AssetImportResult = withContext(Dispatchers.IO) {
        val item = bundle.assetManifest.firstOrNull { it.assetId == assetId }
            ?: return@withContext AssetImportResult(false, errorMessage = "Asset $assetId not found.")

        if (item.isApproved && !confirmOverwriteApproved) {
            return@withContext AssetImportResult(
                success = false,
                needsOverwriteConfirmation = true,
                updatedItem = item,
                errorMessage = "Asset '${item.title}' is marked Approved. Confirm before replacing."
            )
        }

        if (ProductionValidator.isProtectedAuthenticAppAsset(item.category, bundle.creativeDirection.isAppPromotionMode)) {
            return@withContext AssetImportResult(
                success = false,
                updatedItem = item,
                errorMessage = "Protected real app asset cannot be fabricated. Please import from Photo Picker."
            )
        }

        if (aiManager == null || !aiManager.config.hasApiKey()) {
            return@withContext AssetImportResult(
                success = false,
                updatedItem = item,
                errorMessage = "OpenRouter API Key required to regenerate AI visuals."
            )
        }

        if (!imagesDir.exists()) imagesDir.mkdirs()
        val scene = bundle.scenes.firstOrNull { it.sceneId == item.sceneId }
        val ts = System.currentTimeMillis()
        val outFile = File(imagesDir, "${item.assetId}_$ts.png")
        val svgFile = File(imagesDir, "${item.assetId}_$ts.svg")
        var ok = false
        var lastError: String? = null

        val imgModelId = aiManager.modelRepository.findImageGenerationModel()
        if (imgModelId != null && item.category in setOf(
                AssetCategory.AI_GENERATED_IMAGE,
                AssetCategory.REAL_PHOTO_SCREENSHOT,
                AssetCategory.STOCK_BROLL,
                AssetCategory.BACKGROUND_VIDEO
            )
        ) {
            aiManager.client.generateImageBytes(imgModelId, item.prompt, item.aspectRatio).onSuccess { bytes ->
                if (bytes.size > 256) {
                    outFile.writeBytes(bytes)
                    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(outFile.absolutePath, opts)
                    ok = opts.outWidth > 0 && opts.outHeight > 0
                    if (ok) {
                        item.suggestedProvider = "OpenRouter AI ($imgModelId)"
                        item.resolutionStepUsed = "Step 3: OpenRouter AI Image Regeneration"
                    }
                }
            }.onFailure { err ->
                lastError = err.message
            }
        }
        if (!ok) {
            val vecRes = AiSceneArtworkGenerator.generateAiArtworkFiles(
                client = aiManager.client,
                modelRepository = aiManager.modelRepository,
                item = item,
                scene = scene,
                direction = bundle.creativeDirection,
                outputSvgFile = svgFile,
                outputPngFile = outFile
            )
            vecRes.onSuccess { modelUsed ->
                ok = outFile.exists() && outFile.length() > 64L
                if (ok) {
                    item.suggestedProvider = "OpenRouter AI Vector ($modelUsed)"
                    item.resolutionStepUsed = "Step 4: OpenRouter AI SVG+PNG Regeneration"
                }
            }.onFailure { err ->
                lastError = err.message
            }
        }

        if (!ok || !outFile.exists()) {
            item.status = AssetStatus.FAILED
            item.errorReason = lastError ?: "AI graphic generation failed."
            return@withContext AssetImportResult(false, updatedItem = item, errorMessage = item.errorReason)
        }

        item.localFilePath = outFile.absolutePath
        item.fileHashSha256 = computeSha256(outFile)
        item.status = AssetStatus.READY
        item.isApproved = false
        item.errorReason = null
        bindAssetToScene(bundle, item)

        AssetImportResult(success = true, updatedItem = item)
    }

    /**
     * Batch-imports multiple selected gallery images sequentially onto timeline scene asset slots.
     */
    suspend fun importMultipleAssetsIntoScenes(
        bundle: MotionProjectBundle,
        uris: List<Uri>,
        assetsDir: File
    ): Int = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext 0
        var imported = 0
        val targets = bundle.assetManifest.filter {
            it.sceneId.isNotBlank() && it.category != AssetCategory.APP_LOGO_BRANDING
        }
        uris.forEachIndexed { idx, uri ->
            val targetItem = targets.getOrNull(idx) ?: return@forEachIndexed
            val res = importAssetFromUri(bundle, targetItem.assetId, uri, assetsDir, confirmOverwriteApproved = true)
            if (res.success) imported++
        }
        imported
    }

    suspend fun importAssetFromUri(
        bundle: MotionProjectBundle,
        assetId: String,
        uri: Uri,
        assetsDir: File,
        confirmOverwriteApproved: Boolean = false
    ): AssetImportResult = withContext(Dispatchers.IO) {
        val item = bundle.assetManifest.firstOrNull { it.assetId == assetId }
            ?: return@withContext AssetImportResult(false, errorMessage = "Asset $assetId not found.")

        if (item.isApproved && !confirmOverwriteApproved) {
            return@withContext AssetImportResult(
                success = false,
                needsOverwriteConfirmation = true,
                updatedItem = item,
                errorMessage = "Asset '${item.title}' is already Approved. Confirm overwrite?"
            )
        }

        if (!assetsDir.exists()) assetsDir.mkdirs()

        val mime = context.contentResolver.getType(uri)?.lowercase().orEmpty()
        val ext = when {
            mime.contains("png") -> "png"
            mime.contains("webp") -> "webp"
            mime.contains("mp4") -> "mp4"
            mime.contains("wav") -> "wav"
            mime.contains("mpeg") || mime.contains("mp3") -> "mp3"
            else -> "jpg"
        }

        val targetFile = File(assetsDir, "${assetId}_${System.currentTimeMillis()}.$ext")
        try {
            val inputStream = context.contentResolver.openInputStream(uri)
                ?: return@withContext AssetImportResult(false, errorMessage = "Unable to open selected file stream.")
            inputStream.use { input ->
                FileOutputStream(targetFile).use { output ->
                    input.copyTo(output)
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Import failed for $assetId: ${e.message}", e)
            return@withContext AssetImportResult(false, errorMessage = "Import error: ${e.message}")
        }

        if (!targetFile.exists() || targetFile.length() <= 64L) {
            targetFile.delete()
            return@withContext AssetImportResult(false, errorMessage = "Imported file is empty or unreadable.")
        }

        if (ext in listOf("png", "jpg", "webp")) {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(targetFile.absolutePath, opts)
            if (opts.outWidth <= 0 || opts.outHeight <= 0) {
                targetFile.delete()
                item.status = AssetStatus.FAILED
                item.errorReason = "Corrupted or unsupported image file."
                return@withContext AssetImportResult(false, errorMessage = item.errorReason)
            }
        }

        val hash = computeSha256(targetFile)
        item.localFilePath = targetFile.absolutePath
        item.fileHashSha256 = hash
        item.status = AssetStatus.READY
        item.errorReason = null
        bindAssetToScene(bundle, item)

        AssetImportResult(success = true, updatedItem = item)
    }

    fun bindAssetToScene(bundle: MotionProjectBundle, item: AssetManifestItem) {
        val scene = bundle.scenes.firstOrNull { it.sceneId == item.sceneId } ?: return
        scene.mediaAssetId = item.assetId
        scene.mediaAssetPath = item.localFilePath
        scene.layers.firstOrNull { it.layerType == LayerType.MEDIA_ASSET }?.apply {
            assetId = item.assetId
            mediaFilePath = item.localFilePath
        }
    }

    fun copyPromptToClipboard(promptText: String) {
        val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cb.setPrimaryClip(ClipData.newPlainText("JARVIS Motion Prompt", promptText))
    }

    private fun computeSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val read = input.read(buf)
                if (read <= 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
