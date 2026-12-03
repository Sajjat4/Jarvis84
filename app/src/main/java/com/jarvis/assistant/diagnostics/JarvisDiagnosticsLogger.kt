package com.jarvis.assistant.diagnostics

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Persistent A-to-Z Diagnostic Logger for JARVIS.
 * Records voice transcripts, AI replies, tool calls, accessibility UI clicks/types/scrolls/keys,
 * all retries & failovers, Motion Studio AI requests, and task lifecycle changes.
 * Safe to invoke from any thread or before Application init (no-ops cleanly in pure JVM tests).
 */
object JarvisDiagnosticsLogger {

    private const val TAG = "JarvisDiagnostics"
    private const val PREF_FILE = "jarvis_diagnostics_prefs"
    private const val KEY_ENABLED = "diagnostics_recording_enabled"
    private const val LOG_DIR = "jarvis_diagnostics"
    private const val LOG_FILE = "events_v1.json"
    private const val MAX_EVENTS = 3000

    private val gson get() = com.jarvis.assistant.util.GsonProvider.shared
    private val ioExecutor = Executors.newSingleThreadScheduledExecutor()
    private val lock = Any()
    private const val DISK_PERSIST_DEBOUNCE_MS = 1_600L

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var recordingEnabled: Boolean = true

    @Volatile
    private var currentSessionId: String = "sess_${UUID.randomUUID().toString().take(8)}"

    @Volatile
    private var activeTaskId: String = ""

    @Volatile
    private var activeTaskName: String = ""

    private val entries = mutableListOf<JarvisDiagnosticEntry>()
    private val _eventsFlow = MutableStateFlow<List<JarvisDiagnosticEntry>>(emptyList())
    val eventsFlow: StateFlow<List<JarvisDiagnosticEntry>> = _eventsFlow.asStateFlow()

    private val _summaryFlow = MutableStateFlow(DiagnosticSummary())
    val summaryFlow: StateFlow<DiagnosticSummary> = _summaryFlow.asStateFlow()

    @Volatile
    private var saveScheduled = false

    @Volatile
    private var publishScheduled = false

    @Volatile
    private var lastDiskPersistMs = 0L

    fun initialize(context: Context) {
        val ctx = context.applicationContext
        synchronized(lock) {
            if (appContext != null) return
            appContext = ctx
            prefs = ctx.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
            recordingEnabled = prefs?.getBoolean(KEY_ENABLED, true) ?: true
            publishSummaryLocked()
        }
        ioExecutor.execute {
            val retentionDays = runCatching {
                val appPrefs = ctx.getSharedPreferences("jarvis_prefs", Context.MODE_PRIVATE)
                VoiceTurnAudioStore.normalizeRetentionDays(appPrefs.getInt("key_voice_diag_retention_days", 7))
            }.getOrDefault(VoiceTurnAudioStore.DEFAULT_RETENTION_DAYS)
            VoiceTurnAudioStore.pruneExpiredClips(ctx, retentionDays)
            loadFromDisk(ctx, retentionDays)
        }
    }

    private fun loadFromDisk(ctx: Context, retentionDays: Int = VoiceTurnAudioStore.DEFAULT_RETENTION_DAYS) {
        try {
            val file = File(File(ctx.filesDir, LOG_DIR), LOG_FILE)
            if (!file.exists()) return
            val raw = file.readText()
            if (raw.isBlank()) return
            val type = object : TypeToken<List<JarvisDiagnosticEntry>>() {}.type
            val loaded: List<JarvisDiagnosticEntry> = gson.fromJson(raw, type) ?: emptyList()
            val cutoffMs = System.currentTimeMillis() - (VoiceTurnAudioStore.normalizeRetentionDays(retentionDays) * 86_400_000L)
            val snapshot: List<JarvisDiagnosticEntry>
            synchronized(lock) {
                val merged = (loaded + entries).distinctBy { it.id }.sortedBy { it.timestampMs }
                    .map { entry ->
                        if (entry.audioFilePath.isNotBlank() &&
                            (entry.timestampMs < cutoffMs || !File(entry.audioFilePath).exists())
                        ) {
                            entry.copy(audioFilePath = "")
                        } else {
                            entry
                        }
                    }
                entries.clear()
                entries.addAll(merged.takeLast(MAX_EVENTS))
                snapshot = entries.toList()
                publishSummaryLocked()
            }
            _eventsFlow.value = snapshot
        } catch (e: Exception) {
            Log.w(TAG, "Failed loading saved diagnostics: ${e.message}")
        }
    }

    fun applyRetentionCleanup(retentionDays: Int) {
        val ctx = appContext ?: return
        val normalizedDays = VoiceTurnAudioStore.normalizeRetentionDays(retentionDays)
        ioExecutor.execute {
            VoiceTurnAudioStore.pruneExpiredClips(ctx, normalizedDays)
            val cutoffMs = System.currentTimeMillis() - (normalizedDays * 86_400_000L)
            val updated: List<JarvisDiagnosticEntry>
            synchronized(lock) {
                for (i in entries.indices) {
                    val e = entries[i]
                    if (e.audioFilePath.isNotBlank() &&
                        (e.timestampMs < cutoffMs || !File(e.audioFilePath).exists())
                    ) {
                        entries[i] = e.copy(audioFilePath = "")
                    }
                }
                updated = entries.toList()
                publishSummaryLocked()
            }
            _eventsFlow.value = updated
            persistSnapshotToDisk(updated)
        }
    }

    var isEnabled: Boolean
        get() = recordingEnabled
        set(value) {
            recordingEnabled = value
            prefs?.edit()?.putBoolean(KEY_ENABLED, value)?.apply()
            scheduleAsyncPublishAndPersist(persist = false)
        }

    private fun publishSummaryLocked() {
        val issues = entries.count { it.isRetryOrFailure() }
        _summaryFlow.value = DiagnosticSummary(
            totalCount = entries.size,
            issueCount = issues,
            isEnabled = recordingEnabled
        )
    }

    private fun scheduleAsyncPublishAndPersist(persist: Boolean) {
        var shouldDispatchPublish = false
        var shouldScheduleDisk = false
        synchronized(lock) {
            if (persist && !saveScheduled) {
                saveScheduled = true
                shouldScheduleDisk = true
            }
            if (!publishScheduled) {
                publishScheduled = true
                shouldDispatchPublish = true
            }
        }
        if (shouldDispatchPublish) {
            ioExecutor.schedule({
                val snapshot: List<JarvisDiagnosticEntry>
                synchronized(lock) {
                    publishScheduled = false
                    snapshot = entries.toList()
                }
                val issues = snapshot.count { it.isRetryOrFailure() }
                _summaryFlow.value = DiagnosticSummary(
                    totalCount = snapshot.size,
                    issueCount = issues,
                    isEnabled = recordingEnabled
                )
                _eventsFlow.value = snapshot
            }, 180L, TimeUnit.MILLISECONDS)
        }
        if (shouldScheduleDisk) {
            val elapsed = System.currentTimeMillis() - lastDiskPersistMs
            val delayMs = (DISK_PERSIST_DEBOUNCE_MS - elapsed).coerceAtLeast(200L)
            ioExecutor.schedule({
                val snapshot: List<JarvisDiagnosticEntry>
                val shouldWrite: Boolean
                synchronized(lock) {
                    shouldWrite = saveScheduled
                    saveScheduled = false
                    snapshot = if (shouldWrite) entries.toList() else emptyList()
                }
                if (shouldWrite) {
                    lastDiskPersistMs = System.currentTimeMillis()
                    persistSnapshotToDisk(snapshot)
                }
            }, delayMs, TimeUnit.MILLISECONDS)
        }
    }

    fun startNewSession(): String {
        val id = "sess_${UUID.randomUUID().toString().take(8)}"
        currentSessionId = id
        return id
    }

    fun setActiveTaskContext(taskId: String, taskName: String) {
        activeTaskId = taskId
        activeTaskName = taskName
    }

    fun record(entry: JarvisDiagnosticEntry) {
        if (!recordingEnabled || appContext == null) return
        val normalized = if (entry.taskId.isBlank() && activeTaskId.isNotBlank()) {
            entry.copy(
                sessionId = entry.sessionId.ifBlank { currentSessionId },
                taskId = activeTaskId,
                taskName = entry.taskName.ifBlank { activeTaskName }
            )
        } else {
            entry.copy(sessionId = entry.sessionId.ifBlank { currentSessionId })
        }

        synchronized(lock) {
            entries.add(normalized)
            while (entries.size > MAX_EVENTS) {
                entries.removeAt(0)
            }
        }
        scheduleAsyncPublishAndPersist(persist = true)
    }

    private fun persistLockedSnapshot() {
        val copy: List<JarvisDiagnosticEntry>
        synchronized(lock) {
            saveScheduled = false
            copy = entries.toList()
        }
        persistSnapshotToDisk(copy)
    }

    private fun persistSnapshotToDisk(copy: List<JarvisDiagnosticEntry>) {
        val ctx = appContext ?: return
        try {
            val dir = File(ctx.filesDir, LOG_DIR).apply { if (!exists()) mkdirs() }
            val file = File(dir, LOG_FILE)
            file.writeText(gson.toJson(copy))
        } catch (e: Exception) {
            Log.w(TAG, "Failed saving diagnostics: ${e.message}")
        }
    }

    fun flushNow() {
        if (appContext == null) return
        persistLockedSnapshot()
    }

    fun getAllEvents(): List<JarvisDiagnosticEntry> = synchronized(lock) { entries.toList() }

    fun query(
        startMs: Long? = null,
        endMs: Long? = null,
        category: DiagnosticCategory? = null,
        retriesOnly: Boolean = false,
        query: String = ""
    ): List<JarvisDiagnosticEntry> =
        DiagnosticsReportFormatter.filterEvents(
            events = getAllEvents(),
            startMs = startMs,
            endMs = endMs,
            category = category,
            retriesOnly = retriesOnly,
            query = query
        )

    fun clearAll() {
        synchronized(lock) {
            entries.clear()
            saveScheduled = false
            publishScheduled = false
        }
        _summaryFlow.value = DiagnosticSummary(
            totalCount = 0,
            issueCount = 0,
            isEnabled = recordingEnabled
        )
        _eventsFlow.value = emptyList()
        val ctx = appContext ?: return
        ioExecutor.execute {
            runCatching { File(File(ctx.filesDir, LOG_DIR), LOG_FILE).delete() }
            runCatching { VoiceTurnAudioStore.clearAll(ctx) }
        }
    }

    // -------------------------------------------------------------------------
    // Convenience Domain Loggers
    // -------------------------------------------------------------------------

    fun logVoiceInput(
        transcript: String,
        source: String = "voice",
        taskName: String = "",
        audioFilePath: String = "",
        audioDurationMs: Long = 0L,
        turnSessionId: String = ""
    ) {
        if (transcript.isBlank() && audioFilePath.isBlank()) return
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.VOICE_INPUT,
                action = source,
                detail = transcript.trim().ifBlank { "[Voice Audio Turn]" },
                durationMs = audioDurationMs,
                audioFilePath = audioFilePath,
                audioDurationMs = audioDurationMs,
                turnSessionId = turnSessionId
            )
        )
    }

    fun logVoiceResponse(text: String, taskName: String = "") {
        if (text.isBlank()) return
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.VOICE_RESPONSE,
                action = "assistant_turn",
                detail = text.trim()
            )
        )
    }

    fun logToolCall(toolName: String, argsSummary: String, detail: String = "", verified: Boolean? = null, taskName: String = "") {
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.TOOL_CALL,
                action = toolName,
                target = argsSummary.take(220),
                detail = detail.take(400),
                verified = verified
            )
        )
    }

    fun logUiClick(
        action: String,
        target: String,
        packageName: String,
        normX: Int = -1,
        normY: Int = -1,
        physX: Int = -1,
        physY: Int = -1,
        verified: Boolean? = null,
        attempt: Int = 1,
        detail: String = "",
        durationMs: Long = 0L,
        taskName: String = ""
    ) {
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.UI_CLICK,
                action = action,
                target = target.take(160),
                packageName = packageName,
                normX = normX,
                normY = normY,
                physX = physX,
                physY = physY,
                attemptNumber = attempt,
                verified = verified,
                durationMs = durationMs,
                detail = detail.take(360)
            )
        )
    }

    fun logUiType(
        target: String,
        textLength: Int,
        packageName: String,
        verified: Boolean?,
        detail: String = "",
        durationMs: Long = 0L,
        taskName: String = ""
    ) {
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.UI_TYPE,
                action = "type_text($textLength chars)",
                target = target.take(140),
                packageName = packageName,
                verified = verified,
                durationMs = durationMs,
                detail = detail.take(320)
            )
        )
    }

    fun logUiNav(
        action: String,
        target: String = "",
        packageName: String = "",
        verified: Boolean? = null,
        detail: String = "",
        durationMs: Long = 0L,
        taskName: String = ""
    ) {
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.UI_NAV_KEY,
                action = action,
                target = target.take(160),
                packageName = packageName,
                verified = verified,
                durationMs = durationMs,
                detail = detail.take(320)
            )
        )
    }

    fun logRetryOrFailover(
        action: String,
        detail: String,
        target: String = "",
        packageName: String = "",
        modelOrProvider: String = "",
        attempt: Int = 2,
        taskName: String = ""
    ) {
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.RETRY_FAILOVER,
                action = action,
                target = target.take(160),
                packageName = packageName,
                modelOrProvider = modelOrProvider,
                attemptNumber = attempt,
                verified = false,
                detail = detail.take(400)
            )
        )
    }

    fun logMotionAi(
        action: String,
        detail: String,
        providerOrModel: String = "",
        verified: Boolean? = null,
        durationMs: Long = 0L,
        taskName: String = "Motion Video"
    ) {
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.MOTION_AI,
                action = action,
                modelOrProvider = providerOrModel,
                verified = verified,
                durationMs = durationMs,
                detail = detail.take(400)
            )
        )
    }

    fun logTaskLifecycle(
        action: String,
        taskName: String,
        taskId: String = "",
        detail: String = "",
        verified: Boolean? = null
    ) {
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskId = taskId,
                taskName = taskName,
                category = DiagnosticCategory.TASK_LIFECYCLE,
                action = action,
                detail = detail.take(400),
                verified = verified
            )
        )
    }

    fun logProcessing(
        action: String,
        detail: String,
        target: String = "",
        packageName: String = "",
        modelOrProvider: String = "",
        durationMs: Long = 0L,
        verified: Boolean? = null,
        taskName: String = ""
    ) {
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.PROCESSING,
                action = action,
                target = target.take(160),
                packageName = packageName,
                modelOrProvider = modelOrProvider,
                verified = verified,
                durationMs = durationMs,
                detail = detail.take(450)
            )
        )
    }

    fun logProcessingStage(
        stage: String,
        waitReason: String,
        action: String,
        durationMs: Long = 0L,
        modelOrProvider: String = "",
        detail: String = "",
        verified: Boolean? = durationMs < 1_500L,
        taskName: String = ""
    ) {
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.PROCESSING,
                action = action,
                target = stage.take(120),
                modelOrProvider = modelOrProvider,
                verified = verified,
                durationMs = durationMs,
                stage = stage.take(80),
                waitReason = waitReason.take(160),
                detail = detail.take(450)
            )
        )
    }

    fun logThinking(
        action: String,
        detail: String = "",
        target: String = "",
        modelOrProvider: String = "",
        durationMs: Long = 0L,
        verified: Boolean? = null,
        taskName: String = ""
    ) {
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.THINKING,
                action = action,
                target = target.take(160),
                modelOrProvider = modelOrProvider,
                verified = verified,
                durationMs = durationMs,
                detail = detail.take(550)
            )
        )
    }

    fun logVoiceLatency(
        action: String,
        durationMs: Long,
        detail: String = "",
        modelOrProvider: String = "",
        verified: Boolean = durationMs < 2500L,
        taskName: String = ""
    ) {
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.VOICE_LATENCY,
                action = action,
                modelOrProvider = modelOrProvider,
                verified = verified,
                durationMs = durationMs,
                detail = detail.take(400)
            )
        )
    }

    fun logUiPerf(
        action: String,
        durationMs: Long = 0L,
        detail: String = "",
        verified: Boolean? = null,
        target: String = "",
        taskName: String = ""
    ) {
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.UI_PERF,
                action = action,
                target = target.take(160),
                verified = verified,
                durationMs = durationMs,
                detail = detail.take(400)
            )
        )
    }

    fun logError(
        action: String,
        detail: String,
        target: String = "",
        modelOrProvider: String = "",
        taskName: String = ""
    ) {
        record(
            JarvisDiagnosticEntry(
                id = newId(),
                timestampMs = System.currentTimeMillis(),
                taskName = taskName,
                category = DiagnosticCategory.ERROR,
                action = action,
                target = target.take(160),
                modelOrProvider = modelOrProvider,
                verified = false,
                detail = detail.take(500)
            )
        )
    }

    /**
     * Exports filtered diagnostics report (TXT or JSON) into public Downloads/JARVIS_Diagnostics/
     * via MediaStore on API 29+ (zero storage permissions needed) or File on API 26-28.
     */
    fun exportReportToDownloads(
        context: Context,
        events: List<JarvisDiagnosticEntry>,
        startMs: Long?,
        endMs: Long?,
        asJson: Boolean = false
    ): Result<ExportedReportResult> {
        return try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val ext = if (asJson) "json" else "txt"
            val mime = if (asJson) "application/json" else "text/plain"
            val fileName = "jarvis_diagnostics_$stamp.$ext"
            val pkgInfo = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
            val versionLabel = pkgInfo?.versionName ?: "3.1"
            val deviceLabel = "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})"

            val content = if (asJson) {
                DiagnosticsReportFormatter.buildJsonExport(events, startMs, endMs)
            } else {
                DiagnosticsReportFormatter.buildDeveloperReport(
                    events = events,
                    startMs = startMs,
                    endMs = endMs,
                    appVersion = versionLabel,
                    deviceSummary = deviceLabel
                )
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, mime)
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/JARVIS_Diagnostics")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return Result.failure(IllegalStateException("Unable to create download entry"))
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(content.toByteArray(Charsets.UTF_8))
                } ?: return Result.failure(IllegalStateException("Unable to write download stream"))
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)

                Result.success(
                    ExportedReportResult(
                        fileName = fileName,
                        displayPath = "Downloads/JARVIS_Diagnostics/$fileName",
                        uriString = uri.toString(),
                        eventCount = events.size
                    )
                )
            } else {
                val dlDir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: context.filesDir, "JARVIS_Diagnostics")
                if (!dlDir.exists()) dlDir.mkdirs()
                val outFile = File(dlDir, fileName)
                outFile.writeText(content, Charsets.UTF_8)
                Result.success(
                    ExportedReportResult(
                        fileName = fileName,
                        displayPath = outFile.absolutePath,
                        uriString = null,
                        eventCount = events.size
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun newId(): String = "diag_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(6)}"
}
