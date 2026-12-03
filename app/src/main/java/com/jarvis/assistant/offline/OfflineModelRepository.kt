package com.jarvis.assistant.offline

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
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
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

/**
 * Manages resumable downloads, archive extraction (.tar.bz2 / .zip), SAF local imports
 * (.litertlm / .task / .gguf / mmproj*.gguf / Whisper / Neural TTS packs), activation,
 * and deletion of offline AI models & voice packs inside app-private storage (`filesDir/offline_ai`).
 */
object OfflineModelRepository {
    private const val TAG = "OfflineModelRepository"
    private val gson get() = com.jarvis.assistant.util.GsonProvider.shared
    private val lock = Any()

    private val _installedAssets = MutableStateFlow<List<InstalledOfflineAsset>>(emptyList())
    val installedAssets: StateFlow<List<InstalledOfflineAsset>> = _installedAssets.asStateFlow()

    private val _downloadState = MutableStateFlow<OfflineAssetDownloadState>(OfflineAssetDownloadState.Idle)
    val downloadState: StateFlow<OfflineAssetDownloadState> = _downloadState.asStateFlow()

    @Volatile
    private var activeJob: Job? = null

    @Volatile
    private var activeCall: Call? = null

    private val httpClient: OkHttpClient by lazy {
        com.jarvis.assistant.network.HttpClientProvider.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }

    fun initialize(context: Context) {
        reloadFromStorage(context.applicationContext)
    }

    fun getRootDir(context: Context): File {
        val dir = File(context.applicationContext.filesDir, "offline_ai")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun reloadFromStorage(context: Context): List<InstalledOfflineAsset> {
        val appContext = context.applicationContext
        val prefs = (appContext as? JarvisApp)?.preferences
        val raw = prefs?.installedOfflineAssetsJson ?: "[]"
        val type = object : TypeToken<List<InstalledOfflineAsset>>() {}.type
        val parsed: List<InstalledOfflineAsset> = try {
            gson.fromJson(raw, type) ?: emptyList()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to parse installed offline assets JSON: ${e.message}")
            emptyList()
        }
        val valid = parsed.filter { asset ->
            val target = File(asset.localPath)
            target.exists() && (target.isFile && target.length() > 0L || (target.isDirectory && (target.listFiles()?.isNotEmpty() == true)))
        }.toMutableList()

        val root = getRootDir(appContext)
        val knownPaths = valid.map { File(it.localPath).absolutePath }.toMutableSet()
        val llmsDir = File(root, "llms")
        val mmprojCandidate = llmsDir.listFiles()
            ?.firstOrNull { it.isFile && it.name.contains("mmproj", ignoreCase = true) && it.name.endsWith(".gguf", ignoreCase = true) && it.length() > 0L }

        if (mmprojCandidate != null) {
            for (i in valid.indices) {
                val existing = valid[i]
                if (existing.backendType == OfflineBackendType.GGUF_LLAMA && existing.projectorPath.isBlank()) {
                    valid[i] = existing.copy(
                        projectorPath = mmprojCandidate.absolutePath,
                        supportsVision = true
                    )
                }
            }
        }

        llmsDir.listFiles()?.forEach { file ->
            if (!file.isFile) return@forEach
            val lower = file.name.lowercase()
            if (lower.endsWith(".part") || lower.contains("mmproj")) return@forEach
            val backend = OfflineModelCatalog.inferBackendFromFileName(file.name) ?: return@forEach
            if (file.length() < 1024L * 1024L) return@forEach
            if (knownPaths.add(file.absolutePath)) {
                val spec = OfflineModelCatalog.allModels.firstOrNull {
                    it.primaryFileName.equals(file.name, ignoreCase = true)
                }
                val isVision = spec?.supportsVision ?: (
                    lower.contains("e2b") || lower.contains("e4b") ||
                        lower.contains("vl") || lower.contains("vision") ||
                        lower.contains("gemma-4") ||
                        (backend == OfflineBackendType.GGUF_LLAMA && mmprojCandidate != null)
                    )
                valid.add(
                    InstalledOfflineAsset(
                        id = spec?.id ?: "disk_${lower.replace(Regex("[^a-z0-9]+"), "_").trim('_')}",
                        title = spec?.titleBn ?: file.nameWithoutExtension,
                        family = spec?.family ?: when {
                            lower.contains("gemma") -> "Gemma"
                            lower.contains("qwen") -> "Qwen"
                            else -> "Custom"
                        },
                        category = OfflineAssetCategory.LLM_VLM,
                        backendType = spec?.backendType ?: backend,
                        localPath = file.absolutePath,
                        projectorPath = if (backend == OfflineBackendType.GGUF_LLAMA) mmprojCandidate?.absolutePath.orEmpty() else "",
                        diskSizeMb = file.length() / (1024f * 1024f),
                        supportsVision = isVision,
                        supportsToolCalling = spec?.supportsToolCalling ?: true,
                        languageTag = spec?.languageTag ?: "multilingual",
                        isImportedLocally = spec == null
                    )
                )
            }
        }

        File(root, "stt").listFiles()?.forEach { dir ->
            if (!dir.isDirectory || !hasWhisperFiles(dir)) return@forEach
            if (knownPaths.add(dir.absolutePath)) {
                val spec = OfflineModelCatalog.allModels.firstOrNull { it.id == dir.name }
                valid.add(
                    InstalledOfflineAsset(
                        id = spec?.id ?: dir.name,
                        title = spec?.titleBn ?: dir.name,
                        family = spec?.family ?: "Whisper",
                        category = OfflineAssetCategory.STT_WHISPER,
                        backendType = OfflineBackendType.SHERPA_WHISPER_STT,
                        localPath = dir.absolutePath,
                        diskSizeMb = computeDirectorySizeMb(dir),
                        supportsVision = false,
                        supportsToolCalling = false,
                        languageTag = spec?.languageTag ?: "multilingual",
                        isImportedLocally = spec == null
                    )
                )
            }
        }

        File(root, "tts").listFiles()?.forEach { dir ->
            if (!dir.isDirectory || !hasTtsModelFile(dir)) return@forEach
            if (knownPaths.add(dir.absolutePath)) {
                val spec = OfflineModelCatalog.allModels.firstOrNull { it.id == dir.name }
                val dirNameLower = dir.name.lowercase()
                val inferredBn = dirNameLower.contains("-bn") || dirNameLower.contains("_bn") ||
                    dirNameLower.contains("bengali") || dirNameLower.contains("bangla")
                valid.add(
                    InstalledOfflineAsset(
                        id = spec?.id ?: dir.name,
                        title = spec?.titleBn ?: dir.name,
                        family = spec?.family ?: "Neural TTS",
                        category = OfflineAssetCategory.TTS_NEURAL,
                        backendType = OfflineBackendType.SHERPA_NEURAL_TTS,
                        localPath = dir.absolutePath,
                        diskSizeMb = computeDirectorySizeMb(dir),
                        supportsVision = false,
                        supportsToolCalling = false,
                        languageTag = spec?.languageTag ?: if (inferredBn) "bn" else "en",
                        isImportedLocally = spec == null
                    )
                )
            }
        }

        val finalAssets = valid.toList()
        synchronized(lock) {
            if (finalAssets != parsed && prefs != null) {
                prefs.installedOfflineAssetsJson = gson.toJson(finalAssets)
            }
            _installedAssets.value = finalAssets
            ensureDefaultActivesLocked(appContext, finalAssets)
        }
        return finalAssets
    }

    fun getActiveLlmAsset(context: Context): InstalledOfflineAsset? {
        val list = if (_installedAssets.value.isEmpty()) reloadFromStorage(context) else _installedAssets.value
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
        val activeId = prefs?.activeOfflineLlmId.orEmpty()
        val llms = list.filter { it.category == OfflineAssetCategory.LLM_VLM }
        return llms.firstOrNull { it.id == activeId } ?: llms.firstOrNull()
    }

    fun getActiveSttAsset(context: Context): InstalledOfflineAsset? {
        val list = if (_installedAssets.value.isEmpty()) reloadFromStorage(context) else _installedAssets.value
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
        val activeId = prefs?.activeOfflineSttId.orEmpty()
        val stts = list.filter { it.category == OfflineAssetCategory.STT_WHISPER }
        return stts.firstOrNull { it.id == activeId } ?: stts.firstOrNull()
    }

    fun getActiveTtsAsset(context: Context, languageTag: String): InstalledOfflineAsset? {
        val list = if (_installedAssets.value.isEmpty()) reloadFromStorage(context) else _installedAssets.value
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
        val ttsList = list.filter { it.category == OfflineAssetCategory.TTS_NEURAL }
        val normalizedLang = if (languageTag.startsWith("bn", ignoreCase = true)) "bn" else "en"
        val desiredId = if (normalizedLang == "bn") prefs?.activeOfflineTtsBnId.orEmpty() else prefs?.activeOfflineTtsEnId.orEmpty()
        return ttsList.firstOrNull { it.id == desiredId }
            ?: ttsList.firstOrNull { it.languageTag.equals(normalizedLang, ignoreCase = true) }
            ?: if (normalizedLang == "bn") null else ttsList.firstOrNull()
    }

    fun activateAsset(context: Context, assetId: String) {
        val appContext = context.applicationContext
        val prefs = (appContext as? JarvisApp)?.preferences ?: return
        val asset = _installedAssets.value.firstOrNull { it.id == assetId } ?: return
        when (asset.category) {
            OfflineAssetCategory.LLM_VLM -> prefs.activeOfflineLlmId = asset.id
            OfflineAssetCategory.STT_WHISPER -> prefs.activeOfflineSttId = asset.id
            OfflineAssetCategory.TTS_NEURAL -> {
                if (asset.languageTag.startsWith("bn", ignoreCase = true)) {
                    prefs.activeOfflineTtsBnId = asset.id
                } else {
                    prefs.activeOfflineTtsEnId = asset.id
                }
            }
        }
        OfflineBrainRouter.refreshStatus(appContext)
    }

    fun deleteAsset(context: Context, assetId: String) {
        val appContext = context.applicationContext
        val prefs = (appContext as? JarvisApp)?.preferences
        synchronized(lock) {
            val current = _installedAssets.value.toMutableList()
            val target = current.firstOrNull { it.id == assetId } ?: return
            try {
                val file = File(target.localPath)
                if (file.isDirectory) file.deleteRecursively() else file.delete()
                if (target.projectorPath.isNotBlank()) {
                    File(target.projectorPath).delete()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error deleting asset files for ${target.id}: ${e.message}")
            }
            current.removeAll { it.id == assetId }
            _installedAssets.value = current
            if (prefs != null) {
                prefs.installedOfflineAssetsJson = gson.toJson(current)
                if (prefs.activeOfflineLlmId == assetId) {
                    prefs.activeOfflineLlmId = current.firstOrNull { it.category == OfflineAssetCategory.LLM_VLM }?.id.orEmpty()
                }
                if (prefs.activeOfflineSttId == assetId) {
                    prefs.activeOfflineSttId = current.firstOrNull { it.category == OfflineAssetCategory.STT_WHISPER }?.id.orEmpty()
                }
                if (prefs.activeOfflineTtsBnId == assetId) {
                    prefs.activeOfflineTtsBnId = current.firstOrNull { it.category == OfflineAssetCategory.TTS_NEURAL && it.languageTag == "bn" }?.id.orEmpty()
                }
                if (prefs.activeOfflineTtsEnId == assetId) {
                    prefs.activeOfflineTtsEnId = current.firstOrNull { it.category == OfflineAssetCategory.TTS_NEURAL && it.languageTag == "en" }?.id.orEmpty()
                }
            }
        }
        OfflineBrainRouter.refreshStatus(appContext)
    }

    fun downloadAndInstall(
        context: Context,
        spec: OfflineModelSpec,
        scope: CoroutineScope,
        onCompleted: ((Result<InstalledOfflineAsset>) -> Unit)? = null
    ) {
        if (activeJob?.isActive == true) {
            onCompleted?.invoke(Result.failure(IllegalStateException("অন্য একটি মডেল ডাউনলোড বা ইনস্টল চলছে। অনুগ্রহ করে অপেক্ষা করুন।")))
            return
        }
        val appContext = context.applicationContext
        activeJob = scope.launch(Dispatchers.IO) {
            val root = getRootDir(appContext)
            val cachePartsDir = File(appContext.cacheDir, "offline_downloads").apply { mkdirs() }
            val partFile = File(cachePartsDir, "${spec.id}.part")
            val stageDir = File(root, "tmp_${spec.id}")
            try {
                _downloadState.value = OfflineAssetDownloadState.Downloading(
                    assetId = spec.id,
                    title = spec.titleBn,
                    progressPercent = 0,
                    downloadedMb = if (partFile.exists()) partFile.length() / (1024f * 1024f) else 0f,
                    totalMb = spec.approxSizeMb.toFloat()
                )

                val existingBytes = if (partFile.exists()) partFile.length() else 0L
                val requestBuilder = Request.Builder().url(spec.downloadUrl)
                if (existingBytes > 0L) {
                    requestBuilder.addHeader("Range", "bytes=$existingBytes-")
                }
                val call = httpClient.newCall(requestBuilder.build())
                activeCall = call

                call.execute().use { response ->
                    val resumeAccepted = response.code == 206 && existingBytes > 0L
                    if (!response.isSuccessful && response.code != 206) {
                        if (response.code == 416) {
                            // Existing .part already covers entire file or server rejects range
                            partFile.delete()
                        }
                        throw IllegalStateException("সার্ভার রেসপন্স HTTP ${response.code} দিয়েছে")
                    }
                    val body = response.body ?: throw IllegalStateException("সার্ভার থেকে খালি ফাইল পাওয়া গেছে")
                    val contentLen = body.contentLength()
                    val baseOffset = if (resumeAccepted) existingBytes else 0L
                    val totalBytes = if (contentLen > 0L) baseOffset + contentLen else (spec.approxSizeMb.toLong() * 1024L * 1024L)

                    FileOutputStream(partFile, resumeAccepted).use { out ->
                        body.byteStream().use { input ->
                            val buf = ByteArray(32 * 1024)
                            var downloaded = baseOffset
                            var lastEmit = 0L
                            while (isActive) {
                                val read = input.read(buf)
                                if (read == -1) break
                                out.write(buf, 0, read)
                                downloaded += read
                                val now = System.currentTimeMillis()
                                if (now - lastEmit >= 160L || downloaded >= totalBytes) {
                                    lastEmit = now
                                    val pct = if (totalBytes > 0L) ((downloaded * 100L) / totalBytes).toInt().coerceIn(0, 100) else 0
                                    _downloadState.value = OfflineAssetDownloadState.Downloading(
                                        assetId = spec.id,
                                        title = spec.titleBn,
                                        progressPercent = pct,
                                        downloadedMb = downloaded / (1024f * 1024f),
                                        totalMb = totalBytes / (1024f * 1024f)
                                    )
                                }
                            }
                        }
                    }
                }

                if (!isActive) throw CancellationException("ডাউনলোড বাতিল করা হয়েছে")

                val installedAsset = finalizeDownloadedArtifact(appContext, spec, partFile, stageDir, root)
                upsertInstalledAsset(appContext, installedAsset)
                activateAsset(appContext, installedAsset.id)
                _downloadState.value = OfflineAssetDownloadState.Idle
                onCompleted?.invoke(Result.success(installedAsset))
            } catch (e: CancellationException) {
                _downloadState.value = OfflineAssetDownloadState.Idle
                onCompleted?.invoke(Result.failure(e))
            } catch (e: Exception) {
                stageDir.deleteRecursively()
                val msg = "মডেল ডাউনলোড ব্যর্থ হয়েছে: ${e.message ?: "অজানা ত্রুটি"}"
                Log.e(TAG, msg, e)
                _downloadState.value = OfflineAssetDownloadState.Error(spec.id, msg)
                onCompleted?.invoke(Result.failure(IllegalStateException(msg, e)))
            } finally {
                activeCall = null
                activeJob = null
            }
        }
    }

    fun cancelDownload() {
        try {
            activeCall?.cancel()
        } catch (_: Exception) {}
        activeJob?.cancel()
        activeCall = null
        activeJob = null
        _downloadState.value = OfflineAssetDownloadState.Idle
    }

    /**
     * Imports a user-chosen offline model / voice pack from device storage via SAF URI
     * (.litertlm, .task, .gguf, mmproj*.gguf, .zip, .tar.bz2).
     */
    fun importLocalUri(
        context: Context,
        uri: Uri,
        scope: CoroutineScope,
        onCompleted: ((Result<InstalledOfflineAsset>) -> Unit)? = null
    ) {
        if (activeJob?.isActive == true) {
            onCompleted?.invoke(Result.failure(IllegalStateException("আরেকটি ইনস্টলেশন চলছে। অনুগ্রহ করে অপেক্ষা করুন।")))
            return
        }
        val appContext = context.applicationContext
        activeJob = scope.launch(Dispatchers.IO) {
            val fileName = resolveDisplayName(appContext, uri) ?: "imported_model.bin"
            val lower = fileName.lowercase()
            val importId = "local_${lower.replace(Regex("[^a-z0-9]+"), "_").trim('_')}_${System.currentTimeMillis() % 10000}"
            val root = getRootDir(appContext)
            val cacheStage = File(appContext.cacheDir, "import_$importId")
            val extractTmp = File(root, "tmp_import_$importId")

            try {
                _downloadState.value = OfflineAssetDownloadState.Installing(
                    assetId = importId,
                    title = fileName,
                    stageLabel = "লোকাল ফাইল কপি ও যাচাই করা হচ্ছে…"
                )
                appContext.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(cacheStage).use { output ->
                        val buf = ByteArray(32 * 1024)
                        while (isActive) {
                            val r = input.read(buf)
                            if (r == -1) break
                            output.write(buf, 0, r)
                        }
                    }
                } ?: throw IllegalStateException("নির্বাচিত ফাইলটি পড়া যায়নি")

                if (!cacheStage.exists() || cacheStage.length() <= 0L) {
                    throw IllegalStateException("ইমপোর্ট করা ফাইলটি খালি")
                }

                // Handle mmproj companion file for GGUF VLM automatically
                if (lower.contains("mmproj") && lower.endsWith(".gguf")) {
                    val mmprojDest = File(File(root, "llms").apply { mkdirs() }, fileName)
                    copyOrMoveFile(cacheStage, mmprojDest)
                    val attachedTo = attachProjectorToLatestGguf(appContext, mmprojDest)
                    _downloadState.value = OfflineAssetDownloadState.Idle
                    if (attachedTo != null) {
                        onCompleted?.invoke(Result.success(attachedTo))
                    } else {
                        onCompleted?.invoke(Result.failure(IllegalStateException("mmproj ভিশন ফাইল সেভ হয়েছে, কিন্তু আগে মূল .gguf মডেল ইমপোর্ট করুন।")))
                    }
                    return@launch
                }

                val asset: InstalledOfflineAsset = when {
                    lower.endsWith(".litertlm") || lower.endsWith(".task") || lower.endsWith(".gguf") -> {
                        val backend = OfflineModelCatalog.inferBackendFromFileName(fileName)
                            ?: OfflineBackendType.GGUF_LLAMA
                        val destDir = File(root, "llms").apply { mkdirs() }
                        val destFile = File(destDir, fileName)
                        copyOrMoveFile(cacheStage, destFile)
                        val supportsVision = lower.contains("e2b") || lower.contains("e4b") ||
                            lower.contains("vl") || lower.contains("vision") || lower.contains("gemma-4")
                        InstalledOfflineAsset(
                            id = importId,
                            title = fileName.substringBeforeLast('.'),
                            family = when {
                                lower.contains("gemma") -> "Gemma"
                                lower.contains("qwen") -> "Qwen"
                                else -> "Custom"
                            },
                            category = OfflineAssetCategory.LLM_VLM,
                            backendType = backend,
                            localPath = destFile.absolutePath,
                            diskSizeMb = destFile.length() / (1024f * 1024f),
                            supportsVision = supportsVision,
                            supportsToolCalling = true,
                            languageTag = "multilingual",
                            isImportedLocally = true
                        )
                    }

                    lower.endsWith(".tar.bz2") || lower.endsWith(".tbz2") || lower.endsWith(".zip") -> {
                        _downloadState.value = OfflineAssetDownloadState.Installing(
                            assetId = importId,
                            title = fileName,
                            stageLabel = "ভয়েস/STT আর্কাইভ এক্সট্র্যাক্ট হচ্ছে…"
                        )
                        extractTmp.deleteRecursively()
                        extractTmp.mkdirs()
                        if (lower.endsWith(".zip")) {
                            extractZipSafely(cacheStage, extractTmp)
                        } else {
                            extractTarBz2Safely(cacheStage, extractTmp)
                        }
                        cacheStage.delete()
                        val resolvedRoot = locateExtractedPackRoot(extractTmp)
                        val hasWhisper = hasWhisperFiles(resolvedRoot)
                        val hasTts = hasTtsModelFile(resolvedRoot)
                        if (!hasWhisper && !hasTts) {
                            throw IllegalStateException("আর্কাইভের ভেতরে বৈধ Whisper বা Neural TTS মডেল পাওয়া যায়নি")
                        }
                        val isWhisper = hasWhisper && !hasTts
                        val subDirName = if (isWhisper) "stt" else "tts"
                        val finalDir = File(File(root, subDirName).apply { mkdirs() }, importId)
                        finalDir.deleteRecursively()
                        moveOrCopyDirectory(resolvedRoot, finalDir)
                        extractTmp.deleteRecursively()
                        val isBengali = lower.contains("_bn") || lower.contains("-bn") || lower.contains("bengali") || lower.contains("bangla")
                        InstalledOfflineAsset(
                            id = importId,
                            title = fileName.substringBefore('.'),
                            family = if (isWhisper) "Whisper" else "Neural TTS",
                            category = if (isWhisper) OfflineAssetCategory.STT_WHISPER else OfflineAssetCategory.TTS_NEURAL,
                            backendType = if (isWhisper) OfflineBackendType.SHERPA_WHISPER_STT else OfflineBackendType.SHERPA_NEURAL_TTS,
                            localPath = finalDir.absolutePath,
                            diskSizeMb = computeDirectorySizeMb(finalDir),
                            supportsVision = false,
                            supportsToolCalling = false,
                            languageTag = if (isWhisper) "multilingual" else if (isBengali) "bn" else "en",
                            isImportedLocally = true
                        )
                    }

                    else -> {
                        throw IllegalStateException("অসমর্থিত ফাইল ফরম্যাট ($fileName)। .litertlm, .task, .gguf, .zip বা .tar.bz2 নির্বাচন করুন।")
                    }
                }

                upsertInstalledAsset(appContext, asset)
                activateAsset(appContext, asset.id)
                _downloadState.value = OfflineAssetDownloadState.Idle
                onCompleted?.invoke(Result.success(asset))
            } catch (e: Exception) {
                cacheStage.delete()
                extractTmp.deleteRecursively()
                val msg = "লোকাল ইমপোর্ট ব্যর্থ: ${e.message ?: "ত্রুটি"}"
                Log.e(TAG, msg, e)
                _downloadState.value = OfflineAssetDownloadState.Error(importId, msg)
                onCompleted?.invoke(Result.failure(IllegalStateException(msg, e)))
            } finally {
                activeJob = null
            }
        }
    }

    private fun finalizeDownloadedArtifact(
        appContext: Context,
        spec: OfflineModelSpec,
        partFile: File,
        stageDir: File,
        root: File
    ): InstalledOfflineAsset {
        _downloadState.value = OfflineAssetDownloadState.Installing(
            assetId = spec.id,
            title = spec.titleBn,
            stageLabel = if (spec.category == OfflineAssetCategory.LLM_VLM) {
                "মডেল যাচাই ও সক্রিয় করা হচ্ছে…"
            } else {
                "ভয়েস প্যাক এক্সট্র্যাক্ট ও যাচাই করা হচ্ছে…"
            }
        )

        return if (spec.category == OfflineAssetCategory.LLM_VLM) {
            val llmDir = File(root, "llms").apply { mkdirs() }
            val destFile = File(llmDir, spec.primaryFileName)
            copyOrMoveFile(partFile, destFile)
            if (!destFile.exists() || destFile.length() < 1024L * 1024L) {
                throw IllegalStateException("ডাউনলোড করা মডেল ফাইলটি অসম্পূর্ণ মনে হচ্ছে")
            }
            exportToPublicDownloads(appContext, destFile, spec.primaryFileName)
            InstalledOfflineAsset(
                id = spec.id,
                title = spec.titleBn,
                family = spec.family,
                category = spec.category,
                backendType = spec.backendType,
                localPath = destFile.absolutePath,
                diskSizeMb = destFile.length() / (1024f * 1024f),
                supportsVision = spec.supportsVision,
                supportsToolCalling = spec.supportsToolCalling,
                languageTag = spec.languageTag,
                isImportedLocally = false
            )
        } else {
            stageDir.deleteRecursively()
            stageDir.mkdirs()
            if (spec.primaryFileName.endsWith(".zip", ignoreCase = true)) {
                extractZipSafely(partFile, stageDir)
            } else {
                extractTarBz2Safely(partFile, stageDir)
            }
            exportToPublicDownloads(appContext, partFile, spec.primaryFileName)
            partFile.delete()
            val resolvedRoot = locateExtractedPackRoot(stageDir)
            val valid = if (spec.category == OfflineAssetCategory.STT_WHISPER) {
                hasWhisperFiles(resolvedRoot)
            } else {
                hasTtsModelFile(resolvedRoot)
            }
            if (!valid) {
                throw IllegalStateException("ডাউনলোড করা প্যাকে প্রয়োজনীয় ONNX মডেল ফাইল পাওয়া যায়নি")
            }
            val subFolder = if (spec.category == OfflineAssetCategory.STT_WHISPER) "stt" else "tts"
            val finalDir = File(File(root, subFolder).apply { mkdirs() }, spec.id)
            finalDir.deleteRecursively()
            moveOrCopyDirectory(resolvedRoot, finalDir)
            stageDir.deleteRecursively()
            InstalledOfflineAsset(
                id = spec.id,
                title = spec.titleBn,
                family = spec.family,
                category = spec.category,
                backendType = spec.backendType,
                localPath = finalDir.absolutePath,
                diskSizeMb = computeDirectorySizeMb(finalDir),
                supportsVision = false,
                supportsToolCalling = false,
                languageTag = spec.languageTag,
                isImportedLocally = false
            )
        }
    }

    private fun exportToPublicDownloads(
        context: Context,
        sourceFile: File,
        displayName: String
    ) {
        if (!sourceFile.exists() || sourceFile.length() <= 0L) return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val relativeFolder = "${Environment.DIRECTORY_DOWNLOADS}/JarvisModels"
                // Clean up previous copy with exact same name in Downloads/JarvisModels so reinstalls stay clean
                runCatching {
                    val where = "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
                    resolver.delete(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        where,
                        arrayOf(displayName, "%JarvisModels%")
                    )
                }
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                    put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                    put(MediaStore.Downloads.RELATIVE_PATH, relativeFolder)
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return@runCatching
                try {
                    resolver.openOutputStream(itemUri)?.use { out ->
                        sourceFile.inputStream().use { input ->
                            input.copyTo(out, bufferSize = 64 * 1024)
                        }
                    }
                    val readyValues = ContentValues().apply {
                        put(MediaStore.Downloads.IS_PENDING, 0)
                    }
                    resolver.update(itemUri, readyValues, null, null)
                    Log.i(TAG, "Exported model backup to Downloads/JarvisModels/$displayName")
                } catch (e: Exception) {
                    runCatching { resolver.delete(itemUri, null, null) }
                    throw e
                }
            } else {
                val fallbackDir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                    ?.let { File(it, "JarvisModels") }
                    ?: return@runCatching
                if (!fallbackDir.exists()) fallbackDir.mkdirs()
                val dst = File(fallbackDir, displayName)
                sourceFile.inputStream().use { input ->
                    FileOutputStream(dst).use { out ->
                        input.copyTo(out, bufferSize = 64 * 1024)
                    }
                }
            }
        }.onFailure { err ->
            Log.w(TAG, "Optional export to Downloads/JarvisModels failed for $displayName: ${err.message}")
        }
    }

    private fun attachProjectorToLatestGguf(context: Context, mmprojFile: File): InstalledOfflineAsset? {
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
        synchronized(lock) {
            val list = _installedAssets.value.toMutableList()
            val idx = list.indexOfFirst { it.backendType == OfflineBackendType.GGUF_LLAMA && it.id == prefs?.activeOfflineLlmId }
                .takeIf { it >= 0 }
                ?: list.indexOfLast { it.backendType == OfflineBackendType.GGUF_LLAMA }
            if (idx < 0) return null
            val updated = list[idx].copy(
                projectorPath = mmprojFile.absolutePath,
                supportsVision = true
            )
            list[idx] = updated
            _installedAssets.value = list
            prefs?.installedOfflineAssetsJson = gson.toJson(list)
            OfflineBrainRouter.refreshStatus(context)
            return updated
        }
    }

    private fun upsertInstalledAsset(context: Context, asset: InstalledOfflineAsset) {
        val prefs = (context.applicationContext as? JarvisApp)?.preferences
        synchronized(lock) {
            val current = _installedAssets.value.toMutableList()
            current.removeAll { it.id == asset.id }
            current.add(asset)
            _installedAssets.value = current
            prefs?.installedOfflineAssetsJson = gson.toJson(current)
        }
        OfflineBrainRouter.refreshStatus(context)
    }

    private fun ensureDefaultActivesLocked(context: Context, list: List<InstalledOfflineAsset>) {
        val prefs = (context.applicationContext as? JarvisApp)?.preferences ?: return
        if (prefs.activeOfflineLlmId.isBlank() || list.none { it.id == prefs.activeOfflineLlmId }) {
            prefs.activeOfflineLlmId = list.firstOrNull { it.category == OfflineAssetCategory.LLM_VLM }?.id.orEmpty()
        }
        if (prefs.activeOfflineSttId.isBlank() || list.none { it.id == prefs.activeOfflineSttId }) {
            prefs.activeOfflineSttId = list.firstOrNull { it.category == OfflineAssetCategory.STT_WHISPER }?.id.orEmpty()
        }
        if (prefs.activeOfflineTtsBnId.isBlank() || list.none { it.id == prefs.activeOfflineTtsBnId }) {
            prefs.activeOfflineTtsBnId = list.firstOrNull { it.category == OfflineAssetCategory.TTS_NEURAL && it.languageTag == "bn" }?.id.orEmpty()
        }
        if (prefs.activeOfflineTtsEnId.isBlank() || list.none { it.id == prefs.activeOfflineTtsEnId }) {
            prefs.activeOfflineTtsEnId = list.firstOrNull { it.category == OfflineAssetCategory.TTS_NEURAL && it.languageTag == "en" }?.id.orEmpty()
        }
    }

    private fun copyOrMoveFile(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        if (dst.exists()) dst.delete()
        if (!src.renameTo(dst)) {
            src.inputStream().use { input ->
                FileOutputStream(dst).use { output ->
                    input.copyTo(output, bufferSize = 32 * 1024)
                }
            }
            src.delete()
        }
    }

    private fun moveOrCopyDirectory(src: File, dst: File) {
        dst.parentFile?.mkdirs()
        if (!src.renameTo(dst)) {
            src.copyRecursively(dst, overwrite = true)
            src.deleteRecursively()
        }
    }

    private fun extractZipSafely(archive: File, destDir: File) {
        val canonicalDest = destDir.canonicalPath
        ZipInputStream(BufferedInputStream(archive.inputStream())).use { zis ->
            var entry = zis.nextEntry
            val buffer = ByteArray(16 * 1024)
            while (entry != null) {
                val outFile = File(destDir, entry.name)
                val canonicalOut = outFile.canonicalPath
                if (!canonicalOut.startsWith(canonicalDest + File.separator) && canonicalOut != canonicalDest) {
                    throw SecurityException("নিরাপত্তাজনিত কারণে অনিরাপদ আর্কাইভ এন্ট্রি ব্লক করা হয়েছে: ${entry.name}")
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
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
    }

    private fun extractTarBz2Safely(archive: File, destDir: File) {
        val canonicalDest = destDir.canonicalPath
        BufferedInputStream(archive.inputStream()).use { rawIn ->
            BZip2CompressorInputStream(rawIn).use { bzIn ->
                TarArchiveInputStream(bzIn).use { tarIn ->
                    var entry = tarIn.nextEntry
                    val buffer = ByteArray(16 * 1024)
                    while (entry != null) {
                        val outFile = File(destDir, entry.name)
                        val canonicalOut = outFile.canonicalPath
                        if (!canonicalOut.startsWith(canonicalDest + File.separator) && canonicalOut != canonicalDest) {
                            throw SecurityException("নিরাপত্তাজনিত কারণে অনিরাপদ tar এন্ট্রি ব্লক করা হয়েছে: ${entry.name}")
                        }
                        if (entry.isDirectory) {
                            outFile.mkdirs()
                        } else if (entry.isFile) {
                            outFile.parentFile?.mkdirs()
                            FileOutputStream(outFile).use { fos ->
                                copyBounded(tarIn, fos, buffer)
                            }
                        }
                        entry = tarIn.nextEntry
                    }
                }
            }
        }
    }

    private fun copyBounded(input: InputStream, output: FileOutputStream, buffer: ByteArray) {
        var read: Int
        while (input.read(buffer).also { read = it } != -1) {
            output.write(buffer, 0, read)
        }
    }

    private fun locateExtractedPackRoot(dir: File): File {
        if (hasWhisperFiles(dir) || hasTtsModelFile(dir)) return dir
        val children = dir.listFiles()?.filter { it.isDirectory } ?: return dir
        if (children.size == 1) {
            return locateExtractedPackRoot(children.first())
        }
        return children.firstOrNull { hasWhisperFiles(it) || hasTtsModelFile(it) } ?: dir
    }

    private fun hasWhisperFiles(dir: File): Boolean {
        val files = dir.listFiles() ?: return false
        val names = files.map { it.name.lowercase() }
        val hasEncoder = names.any { it.contains("encoder") && it.endsWith(".onnx") }
        val hasDecoder = names.any { it.contains("decoder") && it.endsWith(".onnx") }
        val hasTokens = names.any { it.contains("tokens") && it.endsWith(".txt") }
        return hasEncoder && hasDecoder && hasTokens
    }

    private fun hasTtsModelFile(dir: File): Boolean {
        val files = dir.walkTopDown().filter { it.isFile }.map { it.name.lowercase() }.toList()
        return files.any { it.endsWith(".onnx") } && files.any { it.contains("tokens") && it.endsWith(".txt") }
    }

    private fun computeDirectorySizeMb(dir: File): Float {
        if (!dir.exists()) return 0f
        var bytes = 0L
        dir.walkTopDown().forEach { f -> if (f.isFile) bytes += f.length() }
        return bytes / (1024f * 1024f)
    }

    private fun resolveDisplayName(context: Context, uri: Uri): String? {
        if (uri.scheme == "content") {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx)
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/')
    }
}
