package com.jarvis.assistant.audio

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Log
import com.jarvis.assistant.JarvisApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

data class OfflineVoiceModelSpec(
    val id: String,
    val title: String,
    val subtitle: String,
    val sizeLabel: String,
    val downloadUrl: String
)

sealed class OfflineModelDownloadState {
    data object NotDownloaded : OfflineModelDownloadState()
    data class Downloading(
        val modelId: String,
        val modelTitle: String,
        val progressPercent: Int,
        val downloadedMb: Float,
        val totalMb: Float
    ) : OfflineModelDownloadState()

    data class Extracting(
        val modelId: String,
        val modelTitle: String
    ) : OfflineModelDownloadState()

    data class Ready(
        val modelId: String,
        val modelTitle: String,
        val diskSizeMb: Float
    ) : OfflineModelDownloadState()

    data class Error(val message: String) : OfflineModelDownloadState()
}

data class LocalVoskValidationResult(
    val isValid: Boolean,
    val resolvedRoot: File? = null,
    val modelTitle: String = "",
    val errorReason: String? = null
)

/**
 * Manages on-demand downloading, extraction, verification, and deletion of lightweight
 * offline Vosk acoustic wake-word models stored in internal app storage (`filesDir/vosk-model`).
 * Keeps APK size small while upgrading offline "Hey Jarvis" detection accuracy for
 * English, Banglish, and Bengali-accented speech.
 */
object OfflineVoiceModelManager {

    private const val TAG = "OfflineVoiceModelMgr"

    val availableModels: List<OfflineVoiceModelSpec> = listOf(
        OfflineVoiceModelSpec(
            id = "en-in-small",
            title = "Banglish & South Asian English (Recommended)",
            subtitle = "Optimized for Bengali/Banglish & Indian English accents for 'Hey Jarvis'",
            sizeLabel = "~36 MB",
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-small-en-in-0.4.zip"
        ),
        OfflineVoiceModelSpec(
            id = "en-us-small",
            title = "Standard English US (Compact)",
            subtitle = "Fast US English wake-word model for 'Hey Jarvis' & 'Jarvis'",
            sizeLabel = "~40 MB",
            downloadUrl = "https://alphacephei.com/vosk/models/vosk-model-small-en-us-0.15.zip"
        )
    )

    private val _state = MutableStateFlow<OfflineModelDownloadState>(OfflineModelDownloadState.NotDownloaded)
    val state: StateFlow<OfflineModelDownloadState> = _state.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeCall: Call? = null

    private val httpClient: OkHttpClient by lazy {
        com.jarvis.assistant.network.HttpClientProvider.newBuilder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    @Volatile
    private var lastStatusRefreshMs: Long = 0L

    fun refreshStatus(context: Context, force: Boolean = false) {
        if (activeJob?.isActive == true) return
        val now = System.currentTimeMillis()
        if (!force && now - lastStatusRefreshMs < 4_000L && _state.value !is OfflineModelDownloadState.Error) {
            return
        }
        val report = com.jarvis.assistant.wake.OfflineModelPersistenceManager.inspectExistingModel(context)
        val nextState = if (report.isValid) {
            OfflineModelDownloadState.Ready(
                modelId = report.modelId,
                modelTitle = report.modelTitle,
                diskSizeMb = report.diskSizeMb
            )
        } else {
            OfflineModelDownloadState.NotDownloaded
        }
        lastStatusRefreshMs = System.currentTimeMillis()
        if (_state.value != nextState) {
            _state.value = nextState
        }
    }

    fun isModelDownloaded(context: Context): Boolean {
        return com.jarvis.assistant.wake.OfflineModelPersistenceManager
            .inspectExistingModel(context)
            .isValid
    }

    private fun autoReArmWakeWordAfterInstall(appContext: Context, loaded: Boolean, reason: String) {
        com.jarvis.assistant.wake.OfflineModelPersistenceManager.reconcileAndPersistMetadata(appContext)
        com.jarvis.assistant.wake.WakeWordRuntimeController.refreshStatus(appContext)
        if (loaded) {
            runCatching {
                if (com.jarvis.assistant.wake.WakeWordRuntimeController.isBackgroundMonitoringEnabled(appContext) &&
                    !com.jarvis.assistant.background.JarvisConversationService.isSessionOn.value
                ) {
                    com.jarvis.assistant.wake.WakeWordRuntimeController.ensureBackgroundWakeWordRunning(
                        appContext,
                        reason
                    )
                }
                com.jarvis.assistant.background.JarvisConversationService.restartWakeWordIfStandby()
            }
        }
    }

    fun downloadAndInstall(
        context: Context,
        spec: OfflineVoiceModelSpec,
        scope: CoroutineScope,
        onInstalled: (() -> Unit)? = null
    ) {
        if (activeJob?.isActive == true) return
        val appContext = context.applicationContext

        activeJob = scope.launch(Dispatchers.IO) {
            val zipFile = File(appContext.cacheDir, "vosk_model_${spec.id}.zip")
            val tempExtractDir = File(appContext.filesDir, "vosk-model-tmp")
            val finalModelDir = File(appContext.filesDir, "vosk-model")

            try {
                _state.value = OfflineModelDownloadState.Downloading(
                    modelId = spec.id,
                    modelTitle = spec.title,
                    progressPercent = 0,
                    downloadedMb = 0f,
                    totalMb = 0f
                )

                if (zipFile.exists()) zipFile.delete()
                val request = Request.Builder().url(spec.downloadUrl).build()
                val call = httpClient.newCall(request)
                activeCall = call

                call.execute().use { response ->
                    if (!response.isSuccessful) {
                        throw IllegalStateException("Server returned HTTP ${response.code}")
                    }
                    val body = response.body ?: throw IllegalStateException("Empty download response")
                    val totalBytes = body.contentLength()

                    body.byteStream().use { input ->
                        FileOutputStream(zipFile).use { output ->
                            val buffer = ByteArray(16 * 1024)
                            var downloaded = 0L
                            var lastEmitAt = 0L
                            while (isActive) {
                                val read = input.read(buffer)
                                if (read == -1) break
                                output.write(buffer, 0, read)
                                downloaded += read

                                val now = System.currentTimeMillis()
                                if (now - lastEmitAt >= 120L || downloaded == totalBytes) {
                                    lastEmitAt = now
                                    val pct = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                                    _state.value = OfflineModelDownloadState.Downloading(
                                        modelId = spec.id,
                                        modelTitle = spec.title,
                                        progressPercent = pct,
                                        downloadedMb = downloaded / (1024f * 1024f),
                                        totalMb = if (totalBytes > 0L) totalBytes / (1024f * 1024f) else 0f
                                    )
                                }
                            }
                        }
                    }
                }

                if (!isActive) throw CancellationException("Download cancelled")

                _state.value = OfflineModelDownloadState.Extracting(spec.id, spec.title)
                tempExtractDir.deleteRecursively()
                tempExtractDir.mkdirs()

                extractZipSafely(zipFile, tempExtractDir)

                // Find the directory containing am/final.mdl (Vosk zips wrap inside a top-level folder)
                val resolvedModelRoot = findModelRoot(tempExtractDir)
                    ?: throw IllegalStateException("Downloaded archive did not contain a valid Vosk model (am/final.mdl missing)")

                VoskModelManager.unloadSpeechModel()
                finalModelDir.deleteRecursively()
                if (!resolvedModelRoot.renameTo(finalModelDir)) {
                    resolvedModelRoot.copyRecursively(finalModelDir, overwrite = true)
                    tempExtractDir.deleteRecursively()
                } else {
                    tempExtractDir.deleteRecursively()
                }
                zipFile.delete()

                val marker = File(finalModelDir, "am/final.mdl")
                if (!marker.exists() || marker.length() == 0L) {
                    throw IllegalStateException("Model installation verification failed")
                }

                val prefs = (appContext as? JarvisApp)?.preferences
                prefs?.offlineVoiceModelId = spec.id
                prefs?.offlineVoiceModelTitle = spec.title

                val sizeMb = computeDirectorySizeMb(finalModelDir)
                _state.value = OfflineModelDownloadState.Ready(
                    modelId = spec.id,
                    modelTitle = spec.title,
                    diskSizeMb = sizeMb
                )

                VoskModelManager.reloadFromDisk(appContext, scope) { loaded ->
                    autoReArmWakeWordAfterInstall(appContext, loaded, "wake_model_downloaded")
                    if (loaded) {
                        onInstalled?.invoke()
                    }
                }
                Log.i(TAG, "Offline voice model '${spec.id}' installed successfully (${String.format("%.1f", sizeMb)} MB)")
            } catch (e: CancellationException) {
                zipFile.delete()
                tempExtractDir.deleteRecursively()
                refreshStatus(appContext)
                Log.i(TAG, "Offline voice model download cancelled")
            } catch (e: Exception) {
                zipFile.delete()
                tempExtractDir.deleteRecursively()
                Log.e(TAG, "Offline voice model download failed: ${e.message}", e)
                _state.value = OfflineModelDownloadState.Error(
                    e.message ?: "Download failed. Check internet connection and try again."
                )
            } finally {
                activeCall = null
                activeJob = null
            }
        }
    }

    fun cancelDownload(context: Context) {
        try {
            activeCall?.cancel()
        } catch (_: Exception) {}
        activeJob?.cancel()
        activeJob = null
        activeCall = null
        refreshStatus(context.applicationContext)
    }

    fun deleteInstalledModel(context: Context) {
        cancelDownload(context)
        val appContext = context.applicationContext
        VoskModelManager.unloadSpeechModel()
        val modelDir = File(appContext.filesDir, "vosk-model")
        modelDir.deleteRecursively()
        val prefs = (appContext as? JarvisApp)?.preferences
        prefs?.offlineVoiceModelId = ""
        prefs?.offlineVoiceModelTitle = ""
        _state.value = OfflineModelDownloadState.NotDownloaded
        com.jarvis.assistant.wake.WakeWordRuntimeController.refreshStatus(appContext)
        Log.i(TAG, "Deleted downloaded offline voice model")
    }

    fun validateVoskModelDirectory(dir: File, displayNameHint: String? = null): LocalVoskValidationResult {
        if (!dir.exists() || !dir.isDirectory) {
            return LocalVoskValidationResult(
                isValid = false,
                errorReason = "Selected path is not a readable directory"
            )
        }
        val root = findModelRoot(dir)
            ?: return LocalVoskValidationResult(
                isValid = false,
                errorReason = "Invalid Vosk model structure: missing am/final.mdl"
            )
        val mdl = File(root, "am/final.mdl")
        if (!mdl.exists() || mdl.length() <= 0L) {
            return LocalVoskValidationResult(
                isValid = false,
                errorReason = "Invalid Vosk model: am/final.mdl is empty or missing"
            )
        }
        val hasConf = File(root, "conf/model.conf").let { it.exists() && it.length() > 0L } ||
            File(root, "conf/mfcc.conf").let { it.exists() && it.length() > 0L }
        if (!hasConf) {
            return LocalVoskValidationResult(
                isValid = false,
                errorReason = "Invalid Vosk model: missing conf/model.conf or conf/mfcc.conf"
            )
        }
        val graphDir = File(root, "graph")
        val hasGraph = graphDir.isDirectory && (
            File(graphDir, "HCLG.fst").exists() ||
                File(graphDir, "Gr.fst").exists() ||
                File(graphDir, "words.txt").exists() ||
                File(graphDir, "phones").isDirectory
            )
        if (!hasGraph) {
            return LocalVoskValidationResult(
                isValid = false,
                errorReason = "Invalid Vosk model: missing graph decoding files (HCLG.fst / Gr.fst / words.txt)"
            )
        }
        val cleanName = (displayNameHint?.takeIf { it.isNotBlank() } ?: root.name)
            .removeSuffix(".zip")
            .trim()
            .ifBlank { "Local Vosk Model" }
        return LocalVoskValidationResult(
            isValid = true,
            resolvedRoot = root,
            modelTitle = "Local: $cleanName"
        )
    }

    fun installLocalModelDirectory(
        context: Context,
        sourceDir: File,
        displayNameHint: String? = null
    ): Result<OfflineModelDownloadState.Ready> {
        val validation = validateVoskModelDirectory(sourceDir, displayNameHint)
        val resolvedRoot = validation.resolvedRoot
        if (!validation.isValid || resolvedRoot == null) {
            return Result.failure(IllegalArgumentException(validation.errorReason ?: "Invalid Vosk model"))
        }
        val appContext = context.applicationContext
        val finalModelDir = File(appContext.filesDir, "vosk-model")
        VoskModelManager.unloadSpeechModel()
        finalModelDir.deleteRecursively()
        val copied = if (resolvedRoot.parentFile == appContext.filesDir && resolvedRoot.renameTo(finalModelDir)) {
            true
        } else {
            resolvedRoot.copyRecursively(finalModelDir, overwrite = true)
        }
        if (!copied || !isModelDownloaded(appContext)) {
            return Result.failure(IllegalStateException("Failed to install local Vosk model files"))
        }
        val prefs = (appContext as? JarvisApp)?.preferences
        prefs?.offlineVoiceModelId = "local-imported"
        prefs?.offlineVoiceModelTitle = validation.modelTitle

        val sizeMb = computeDirectorySizeMb(finalModelDir)
        val ready = OfflineModelDownloadState.Ready(
            modelId = "local-imported",
            modelTitle = validation.modelTitle,
            diskSizeMb = sizeMb
        )
        _state.value = ready
        lastStatusRefreshMs = System.currentTimeMillis()
        return Result.success(ready)
    }

    fun importLocalZipUri(
        context: Context,
        zipUri: Uri,
        scope: CoroutineScope,
        onCompleted: ((Boolean, String) -> Unit)? = null
    ) {
        if (activeJob?.isActive == true) {
            onCompleted?.invoke(false, "Another model installation is already in progress.")
            return
        }
        val appContext = context.applicationContext
        activeJob = scope.launch(Dispatchers.IO) {
            val displayName = resolveUriDisplayName(appContext, zipUri) ?: "Local Model"
            val tempZip = File(appContext.cacheDir, "vosk_local_import.zip")
            val tempExtractDir = File(appContext.filesDir, "vosk-model-tmp")
            try {
                _state.value = OfflineModelDownloadState.Extracting("local-imported", displayName)
                if (tempZip.exists()) tempZip.delete()
                val inputStream = appContext.contentResolver.openInputStream(zipUri)
                    ?: throw IllegalStateException("Could not open selected archive file")
                inputStream.use { input ->
                    FileOutputStream(tempZip).use { output ->
                        input.copyTo(output, bufferSize = 32 * 1024)
                    }
                }
                if (!isZipArchiveHeader(tempZip)) {
                    throw IllegalArgumentException("Please select a valid Vosk model .zip archive (e.g. vosk-model-small-en-in-0.4.zip).")
                }
                tempExtractDir.deleteRecursively()
                tempExtractDir.mkdirs()
                val extractedCount = extractZipSafely(tempZip, tempExtractDir)
                if (extractedCount == 0) {
                    throw IllegalArgumentException("Selected file is not a valid Vosk model .zip archive.")
                }

                val result = installLocalModelDirectory(appContext, tempExtractDir, displayName)
                val ready = result.getOrElse { throw it }
                tempExtractDir.deleteRecursively()
                tempZip.delete()

                VoskModelManager.reloadFromDisk(appContext, scope) { loaded ->
                    autoReArmWakeWordAfterInstall(appContext, loaded, "wake_model_zip_imported")
                    scope.launch(Dispatchers.Main) {
                        if (loaded) {
                            onCompleted?.invoke(true, "Imported & activated: ${ready.modelTitle} (${String.format("%.1f", ready.diskSizeMb)} MB)")
                        } else {
                            onCompleted?.invoke(false, "Model files installed, but native load failed.")
                        }
                    }
                }
            } catch (e: CancellationException) {
                tempZip.delete()
                tempExtractDir.deleteRecursively()
                refreshStatus(appContext, force = true)
            } catch (e: Exception) {
                tempZip.delete()
                tempExtractDir.deleteRecursively()
                val msg = e.message ?: "Failed to import local ZIP model"
                Log.e(TAG, "Local ZIP import failed: $msg", e)
                _state.value = OfflineModelDownloadState.Error(msg)
                withContext(Dispatchers.Main) {
                    onCompleted?.invoke(false, msg)
                }
            } finally {
                activeJob = null
            }
        }
    }

    fun importLocalFolderTreeUri(
        context: Context,
        treeUri: Uri,
        scope: CoroutineScope,
        onCompleted: ((Boolean, String) -> Unit)? = null
    ) {
        if (activeJob?.isActive == true) {
            onCompleted?.invoke(false, "Another model installation is already in progress.")
            return
        }
        val appContext = context.applicationContext
        activeJob = scope.launch(Dispatchers.IO) {
            val tempDir = File(appContext.filesDir, "vosk-model-tmp")
            try {
                val rootDocId = DocumentsContract.getTreeDocumentId(treeUri)
                val rootDocUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDocId)
                val folderName = resolveUriDisplayName(appContext, rootDocUri)
                    ?: rootDocId.substringAfterLast('/').substringAfterLast(':').ifBlank { "Local Model" }
                _state.value = OfflineModelDownloadState.Extracting("local-imported", folderName)

                tempDir.deleteRecursively()
                tempDir.mkdirs()
                copyDocumentTreeRecursively(appContext, treeUri, rootDocId, tempDir)

                val result = installLocalModelDirectory(appContext, tempDir, folderName)
                val ready = result.getOrElse { throw it }
                tempDir.deleteRecursively()

                VoskModelManager.reloadFromDisk(appContext, scope) { loaded ->
                    autoReArmWakeWordAfterInstall(appContext, loaded, "wake_model_folder_imported")
                    scope.launch(Dispatchers.Main) {
                        if (loaded) {
                            onCompleted?.invoke(true, "Imported & activated: ${ready.modelTitle} (${String.format("%.1f", ready.diskSizeMb)} MB)")
                        } else {
                            onCompleted?.invoke(false, "Model files installed, but native load failed.")
                        }
                    }
                }
            } catch (e: CancellationException) {
                tempDir.deleteRecursively()
                refreshStatus(appContext, force = true)
            } catch (e: Exception) {
                tempDir.deleteRecursively()
                val msg = e.message ?: "Failed to import local model folder"
                Log.e(TAG, "Local folder import failed: $msg", e)
                _state.value = OfflineModelDownloadState.Error(msg)
                withContext(Dispatchers.Main) {
                    onCompleted?.invoke(false, msg)
                }
            } finally {
                activeJob = null
            }
        }
    }

    private fun copyDocumentTreeRecursively(
        context: Context,
        treeUri: Uri,
        parentDocId: String,
        destDir: File
    ) {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE
        )
        val canonicalDest = destDir.canonicalPath
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeCol = cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                val childId = cursor.getString(idCol) ?: continue
                val childName = cursor.getString(nameCol)?.takeIf { it.isNotBlank() } ?: continue
                if (childName == "." || childName == ".." || childName.contains('/') || childName.contains('\\')) {
                    continue
                }
                val mime = cursor.getString(mimeCol).orEmpty()
                val target = File(destDir, childName)
                val canonicalTarget = target.canonicalPath
                if (!canonicalTarget.startsWith(canonicalDest + File.separator)) {
                    throw SecurityException("Blocked unsafe path in folder: $childName")
                }
                if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                    target.mkdirs()
                    copyDocumentTreeRecursively(context, treeUri, childId, target)
                } else {
                    val fileUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                    context.contentResolver.openInputStream(fileUri)?.use { input ->
                        FileOutputStream(target).use { output ->
                            input.copyTo(output, bufferSize = 32 * 1024)
                        }
                    }
                }
            }
        }
    }

    private fun resolveUriDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }

    private fun isZipArchiveHeader(file: File): Boolean {
        if (!file.exists() || file.length() < 4L) return false
        return runCatching {
            file.inputStream().use { input ->
                val b0 = input.read()
                val b1 = input.read()
                b0 == 0x50 && b1 == 0x4B // 'P', 'K'
            }
        }.getOrDefault(false)
    }

    private fun extractZipSafely(zipFile: File, destDir: File): Int {
        val canonicalDest = destDir.canonicalPath
        var extractedEntries = 0
        ZipInputStream(BufferedInputStream(zipFile.inputStream())).use { zis ->
            var entry = zis.nextEntry
            val buffer = ByteArray(16 * 1024)
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                val canonicalOut = outFile.canonicalPath
                // Zip-Slip path traversal guard
                if (!canonicalOut.startsWith(canonicalDest + File.separator) && canonicalOut != canonicalDest) {
                    throw SecurityException("Blocked unsafe zip entry: ${entry.name}")
                }
                if (entry.isDirectory) {
                    outFile.mkdirs()
                } else {
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { fos ->
                        var count: Int
                        while (zis.read(buffer).also { count = it } != -1) {
                            fos.write(buffer, 0, count)
                        }
                    }
                    extractedEntries++
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return extractedEntries
    }

    private fun findModelRoot(searchDir: File): File? {
        if (File(searchDir, "am/final.mdl").exists()) return searchDir
        val children = searchDir.listFiles() ?: return null
        for (child in children) {
            if (child.isDirectory && File(child, "am/final.mdl").exists()) {
                return child
            }
        }
        return null
    }

    private fun computeDirectorySizeMb(dir: File): Float {
        if (!dir.exists()) return 0f
        var bytes = 0L
        dir.walkTopDown().forEach { f ->
            if (f.isFile) bytes += f.length()
        }
        return bytes / (1024f * 1024f)
    }
}
