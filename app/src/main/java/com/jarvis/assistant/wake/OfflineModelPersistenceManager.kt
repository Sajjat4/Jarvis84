package com.jarvis.assistant.wake

import android.content.Context
import com.jarvis.assistant.JarvisApp
import com.jarvis.assistant.audio.OfflineVoiceModelManager
import java.io.File

data class OfflineModelIntegrityReport(
    val exists: Boolean,
    val isValid: Boolean,
    val modelDirPath: String,
    val modelId: String,
    val modelTitle: String,
    val diskSizeMb: Float,
    val missingFiles: List<String>
)

/**
 * Preserves and validates the already-downloaded offline Vosk wake-word model
 * stored under `filesDir/vosk-model` (~54.1 MB for `en-in-small`).
 *
 * Guarantees:
 * - Never copies or duplicates the model directory.
 * - Never forces a re-download when valid artifacts exist on disk.
 * - Preserves existing pack selection, switches, and deletion semantics.
 * - Reconstructs metadata automatically after process kill or restart.
 */
object OfflineModelPersistenceManager {

    @Volatile
    private var lastModelCheckedLogAtMs: Long = 0L

    @Volatile
    private var lastModelCheckedSignature: String = "" 

    private const val MODEL_DIR_NAME = "vosk-model"
    private const val ACOUSTIC_MARKER = "am/final.mdl"

    fun getModelDirectory(context: Context): File =
        File(context.applicationContext.filesDir, MODEL_DIR_NAME)

    fun inspectExistingModel(context: Context): OfflineModelIntegrityReport {
        val appContext = context.applicationContext
        val modelDir = getModelDirectory(appContext)
        return inspectDirectory(
            modelDir = modelDir,
            persistedModelId = (appContext as? JarvisApp)?.preferences?.offlineVoiceModelId.orEmpty(),
            persistedModelTitle = (appContext as? JarvisApp)?.preferences?.offlineVoiceModelTitle.orEmpty()
        )
    }

    /**
     * Pure directory inspector usable in JVM tests with temporary directories.
     */
    fun inspectDirectory(
        modelDir: File,
        persistedModelId: String = "",
        persistedModelTitle: String = ""
    ): OfflineModelIntegrityReport {
        if (!modelDir.exists() || !modelDir.isDirectory) {
            return OfflineModelIntegrityReport(
                exists = false,
                isValid = false,
                modelDirPath = modelDir.absolutePath,
                modelId = "",
                modelTitle = "",
                diskSizeMb = 0f,
                missingFiles = listOf(ACOUSTIC_MARKER)
            )
        }

        val missing = mutableListOf<String>()
        val acousticMarker = File(modelDir, ACOUSTIC_MARKER)
        if (!acousticMarker.exists() || acousticMarker.length() < 1024L) {
            missing.add(ACOUSTIC_MARKER)
        }

        val hasConf = File(modelDir, "conf/model.conf").let { it.exists() && it.length() > 0L } ||
            File(modelDir, "conf/mfcc.conf").let { it.exists() && it.length() > 0L }
        if (!hasConf) {
            missing.add("conf/model.conf|mfcc.conf")
        }

        val hasGraphOrGcl = File(modelDir, "graph/Gr.fst").exists() ||
            File(modelDir, "graph/HCLr.fst").exists() ||
            File(modelDir, "graph/HCLG.fst").exists() ||
            File(modelDir, "graph/words.txt").exists() ||
            File(modelDir, "graph/phones/word_boundary.int").exists()
        if (!hasGraphOrGcl) {
            missing.add("graph/*")
        }

        val resolvedId = resolvePackId(persistedModelId)
        val resolvedTitle = resolvePackTitle(resolvedId, persistedModelTitle)
        val sizeMb = computeDirectorySizeMb(modelDir)
        val isValid = missing.isEmpty()

        return OfflineModelIntegrityReport(
            exists = true,
            isValid = isValid,
            modelDirPath = modelDir.absolutePath,
            modelId = if (isValid) resolvedId else "",
            modelTitle = if (isValid) resolvedTitle else "",
            diskSizeMb = sizeMb,
            missingFiles = missing
        )
    }

    /**
     * Restores persisted metadata when an already-downloaded 54.1 MB pack is on disk
     * after app restart, OS update, or process kill without triggering any download.
     */
    fun reconcileAndPersistMetadata(context: Context): OfflineModelIntegrityReport {
        val appContext = context.applicationContext
        val report = inspectExistingModel(appContext)
        val prefs = (appContext as? JarvisApp)?.preferences
        if (report.isValid && prefs != null) {
            if (prefs.offlineVoiceModelId.isBlank()) {
                prefs.offlineVoiceModelId = report.modelId
            }
            if (prefs.offlineVoiceModelTitle.isBlank()) {
                prefs.offlineVoiceModelTitle = report.modelTitle
            }
            prefs.offlineModelVerifiedAtMs = System.currentTimeMillis()
            val nowMs = android.os.SystemClock.elapsedRealtime()
            val sig = "valid:${report.modelTitle}:${report.diskSizeMb}"
            if (sig != lastModelCheckedSignature || (nowMs - lastModelCheckedLogAtMs) >= 60_000L) {
                lastModelCheckedSignature = sig
                lastModelCheckedLogAtMs = nowMs
                WakeWordDiagnostics.record(
                    DiagnosticEventType.MODEL_CHECKED,
                    "Verified existing offline model '${report.modelTitle}' (${String.format(java.util.Locale.US, "%.1f", report.diskSizeMb)} MB)"
                )
            }
        } else if (!report.isValid) {
            WakeWordDiagnostics.record(
                DiagnosticEventType.MODEL_CHECKED,
                "Offline model absent or incomplete (missing=${report.missingFiles.joinToString()})"
            )
        }
        return report
    }

    private fun resolvePackId(persistedModelId: String): String {
        val clean = persistedModelId.trim()
        if (clean == "local-imported") {
            return clean
        }
        if (clean.isNotEmpty() && OfflineVoiceModelManager.availableModels.any { it.id == clean }) {
            return clean
        }
        return OfflineVoiceModelManager.availableModels.firstOrNull()?.id ?: "en-in-small"
    }

    private fun resolvePackTitle(modelId: String, persistedTitle: String): String {
        val clean = persistedTitle.trim()
        if (clean.isNotEmpty()) return clean
        if (modelId == "local-imported") return "Local Imported Model"
        return OfflineVoiceModelManager.availableModels.firstOrNull { it.id == modelId }?.title
            ?: "Banglish & South Asian English (Recommended)"
    }

    private fun computeDirectorySizeMb(dir: File): Float {
        if (!dir.exists()) return 0f
        var bytes = 0L
        dir.walkTopDown().forEach { file ->
            if (file.isFile) bytes += file.length()
        }
        return bytes / (1024f * 1024f)
    }
}
