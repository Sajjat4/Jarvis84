package com.jarvis.assistant.automation.video.motion

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

data class VideoErrorRecord(
    val id: String = "err_${UUID.randomUUID().toString().take(8)}",
    val timestampMs: Long = System.currentTimeMillis(),
    val projectId: String = "",
    val topic: String = "",
    val rawNotesSnapshot: String = "",
    val stageName: String = PipelineStage.INIT.name,
    val progressPercent: Int = 0,
    val modelUsed: String = "",
    val userMessageBn: String = "",
    val technicalSummary: String = "",
    val stackTrace: String = "",
    val autoFixStrategy: String = "RETRY_WITH_MODEL_FAILOVER_AND_LOCAL_FALLBACK",
    val isWarningFallback: Boolean = false,
    var isResolved: Boolean = false,
    var resolutionNote: String = "",
    val language: String = "bn",
    val targetDurationSec: Int = 90,
    val aspectRatioName: String = VideoAspectRatio.RATIO_16_9.name,
    val sourceAudioUriString: String? = null,
    val sourceAudioDisplayName: String? = null
)

/**
 * Persistent local storage for video generation diagnostics & auto-recovery history.
 * Enables one-tap Clipboard Copy for bug reports and automatic repair ("Fix with Jarvis").
 */
class VideoErrorRepository(private val context: Context) {

    companion object {
        private const val TAG = "VideoErrorRepository"
        private const val LOG_FILE_NAME = "video_error_logs.json"
        private const val MAX_RECORDS = 30

        @Volatile
        private var instance: VideoErrorRepository? = null

        fun getInstance(context: Context): VideoErrorRepository {
            return instance ?: synchronized(this) {
                instance ?: VideoErrorRepository(context.applicationContext).also { instance = it }
            }
        }
    }

    private val gson: Gson get() = com.jarvis.assistant.util.GsonProvider.pretty
    private val fileLock = Any()

    private val logFile: File
        get() {
            val dir = File(context.filesDir, "JarvisVideoProjects").apply { mkdirs() }
            return File(dir, LOG_FILE_NAME)
        }

    private val _errorsFlow = MutableStateFlow<List<VideoErrorRecord>>(loadFromDisk())
    val errorsFlow: StateFlow<List<VideoErrorRecord>> = _errorsFlow.asStateFlow()

    fun recordError(record: VideoErrorRecord): VideoErrorRecord {
        synchronized(fileLock) {
            val current = _errorsFlow.value.toMutableList()
            current.add(0, record)
            val trimmed = current.take(MAX_RECORDS)
            saveToDisk(trimmed)
            _errorsFlow.value = trimmed
            return record
        }
    }

    fun getLatestUnresolvedError(): VideoErrorRecord? =
        _errorsFlow.value.firstOrNull { !it.isResolved } ?: _errorsFlow.value.firstOrNull()

    fun getUnresolvedCount(): Int = _errorsFlow.value.count { !it.isResolved }

    fun markResolved(errorId: String, note: String) {
        synchronized(fileLock) {
            val updated = _errorsFlow.value.map { rec ->
                if (rec.id == errorId) {
                    rec.copy(isResolved = true, resolutionNote = note)
                } else {
                    rec
                }
            }
            saveToDisk(updated)
            _errorsFlow.value = updated
        }
    }

    fun clearAll() {
        synchronized(fileLock) {
            saveToDisk(emptyList())
            _errorsFlow.value = emptyList()
        }
    }

    fun formatDiagnosticReport(record: VideoErrorRecord): String {
        val dateStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(record.timestampMs))
        return buildString {
            appendLine("=== JARVIS MOTION STUDIO DIAGNOSTIC REPORT ===")
            appendLine("Error ID: ${record.id}")
            appendLine("Time: $dateStr")
            appendLine("Project ID: ${record.projectId}")
            appendLine("Stage: ${record.stageName} (${record.progressPercent}%)")
            appendLine("Model: ${record.modelUsed.ifBlank { "N/A" }}")
            appendLine("Status: ${if (record.isResolved) "Resolved (${record.resolutionNote})" else if (record.isWarningFallback) "Auto-Recovered via Fallback" else "Failed"}")
            appendLine("Topic: ${record.topic.take(300)}")
            if (record.rawNotesSnapshot.isNotBlank()) {
                appendLine("Notes Snippet: ${record.rawNotesSnapshot.take(300)}")
            }
            appendLine("Summary (BN): ${record.userMessageBn}")
            appendLine("Technical Cause: ${record.technicalSummary}")
            appendLine("Suggested Auto-Fix: ${record.autoFixStrategy}")
            if (record.stackTrace.isNotBlank()) {
                appendLine("--- StackTrace ---")
                appendLine(record.stackTrace.take(1800))
            }
        }
    }

    private fun loadFromDisk(): List<VideoErrorRecord> {
        return try {
            val f = logFile
            if (!f.exists()) return emptyList()
            val arr = gson.fromJson(f.readText(), Array<VideoErrorRecord>::class.java)
            arr?.toList()?.sortedByDescending { it.timestampMs }.orEmpty()
        } catch (e: Exception) {
            Log.w(TAG, "Could not load video error logs: ${e.message}")
            emptyList()
        }
    }

    private fun saveToDisk(records: List<VideoErrorRecord>) {
        try {
            val f = logFile
            val tmp = File(f.parentFile, "${LOG_FILE_NAME}.tmp")
            tmp.writeText(gson.toJson(records))
            if (!tmp.renameTo(f)) {
                f.writeText(gson.toJson(records))
                tmp.delete()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed persisting video error log: ${e.message}", e)
        }
    }
}
