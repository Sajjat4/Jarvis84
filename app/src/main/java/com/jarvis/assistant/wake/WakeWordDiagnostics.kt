package com.jarvis.assistant.wake

import android.content.Context
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

enum class DiagnosticEventType {
    MODEL_CHECKED,
    MODEL_LOADED,
    MODEL_LOAD_FAILED,
    WAKE_LISTENER_STARTED,
    WAKE_LISTENER_STOPPED,
    WAKE_WORD_DETECTED,
    WAKE_DETECTION_REJECTED,
    MICROPHONE_HANDOFF_STARTED,
    MICROPHONE_HANDOFF_COMPLETED,
    MICROPHONE_BUSY,
    AUDIO_FOCUS_LOST,
    AUDIO_FOCUS_GAINED,
    SERVICE_RECOVERED,
    SCREEN_STATE_CHANGED,
    SERVICE_KILLED_OR_FORCE_STOPPED,
    RUNTIME_STATE_CHANGED,
    SERVICE_STARTED,
    BLOCKED_BG_MIC,
    BLOCKED_BG_START,
    BLOCKED_PERMISSION,
    BLOCKED_MIC_OFF,
    AUDIO_SILENCED_BY_OS,
    GRAMMAR_TOKENS_DROPPED,
    WAKE_ROUTER_ACTION,
    LATENCY_STAMP,
    WATCHDOG_HEARTBEAT,
    ALARM_SCHEDULED,
    ATTENTION_NOTIFICATION_POSTED,
    TASK_REMOVED,
    FAN_OUT_HANDOFF,
    PCM_STALL_DETECTED
}

data class WakeDiagnosticEntry(
    val timestampMs: Long,
    val type: DiagnosticEventType,
    val message: String
)

/**
 * Privacy-safe circular diagnostic log & latency tracker for wake-word runtime.
 * Never logs raw microphone PCM frames, full conversation transcripts, API keys,
 * or sensitive user content.
 */
object WakeWordDiagnostics {
    private const val MAX_ENTRIES = 500
    private const val PERSIST_FILE_NAME = "wake_diagnostics_log.json"

    private val lock = Any()
    private val entries = ArrayDeque<WakeDiagnosticEntry>(MAX_ENTRIES)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson get() = com.jarvis.assistant.util.GsonProvider.shared

    private val falseRejectCount = AtomicInteger(0)
    private val acceptedWakeCount = AtomicInteger(0)
    private val recoveryCount = AtomicInteger(0)

    @Volatile
    private var logFile: File? = null

    @Volatile
    private var initializedFromDisk = false

    @Volatile
    var lastModelInitTimeMs: Long = 0L
        private set

    @Volatile
    var lastWakeDetectionLatencyMs: Long = 0L
        private set

    @Volatile
    var lastMicHandoffTimeMs: Long = 0L
        private set

    @Volatile
    var lastServiceRecoveryTimeMs: Long = 0L
        private set

    @Volatile
    private var currentLatencyStamp: WakeLatencyStamp? = null

    fun initialize(context: Context) {
        val target = File(context.applicationContext.filesDir, PERSIST_FILE_NAME)
        logFile = target
        if (initializedFromDisk) return
        initializedFromDisk = true
        ioScope.launch {
            runCatching {
                if (!target.exists()) return@runCatching
                val type = object : TypeToken<List<WakeDiagnosticEntry>>() {}.type
                val loaded = gson.fromJson<List<WakeDiagnosticEntry>>(target.readText(), type)
                    .orEmpty()
                    .takeLast(MAX_ENTRIES)
                synchronized(lock) {
                    if (entries.isEmpty() && loaded.isNotEmpty()) {
                        loaded.forEach { entries.addLast(it) }
                    }
                }
            }
        }
    }

    fun record(type: DiagnosticEventType, detail: String) {
        val sanitized = detail.take(260)
        val snapshotToPersist: List<WakeDiagnosticEntry>?
        synchronized(lock) {
            if (entries.size >= MAX_ENTRIES) {
                entries.removeFirst()
            }
            entries.addLast(
                WakeDiagnosticEntry(
                    timestampMs = System.currentTimeMillis(),
                    type = type,
                    message = sanitized
                )
            )
            snapshotToPersist = if (logFile != null) entries.toList() else null
        }
        when (type) {
            DiagnosticEventType.WAKE_DETECTION_REJECTED -> falseRejectCount.incrementAndGet()
            DiagnosticEventType.WAKE_WORD_DETECTED -> acceptedWakeCount.incrementAndGet()
            DiagnosticEventType.SERVICE_RECOVERED -> recoveryCount.incrementAndGet()
            else -> Unit
        }
        val file = logFile
        if (file != null && snapshotToPersist != null && shouldPersistEvent(type)) {
            ioScope.launch {
                runCatching {
                    val tmp = File(file.parentFile, "$PERSIST_FILE_NAME.tmp")
                    tmp.writeText(gson.toJson(snapshotToPersist))
                    if (file.exists()) file.delete()
                    if (!tmp.renameTo(file)) {
                        tmp.copyTo(file, overwrite = true)
                        tmp.delete()
                    }
                }
            }
        }
    }

    private fun shouldPersistEvent(type: DiagnosticEventType): Boolean =
        type != DiagnosticEventType.WATCHDOG_HEARTBEAT

    fun beginLatencyStamp(
        sessionId: String,
        phrase: String,
        t0WordEndMs: Long,
        t1DetectedMs: Long = System.currentTimeMillis()
    ): WakeLatencyStamp {
        val stamp = WakeLatencyStamp(
            sessionId = sessionId,
            phrase = phrase,
            t0WordEndMs = t0WordEndMs,
            t1DetectedMs = t1DetectedMs
        )
        currentLatencyStamp = stamp
        if (stamp.detectLatencyMs > 0L) {
            lastWakeDetectionLatencyMs = stamp.detectLatencyMs
        }
        record(
            DiagnosticEventType.LATENCY_STAMP,
            "Wake T0->T1 (${stamp.detectLatencyMs}ms) session=$sessionId phrase='$phrase'"
        )
        return stamp
    }

    fun markLatencyT2UiVisible(sessionId: String?, t2Ms: Long = System.currentTimeMillis()): WakeLatencyStamp? {
        val cur = currentLatencyStamp ?: return null
        if (!sessionId.isNullOrBlank() && cur.sessionId != sessionId) return cur
        if (cur.t2UiVisibleMs > 0L) return cur
        val updated = cur.copy(t2UiVisibleMs = t2Ms)
        currentLatencyStamp = updated
        record(
            DiagnosticEventType.LATENCY_STAMP,
            "Wake T1->T2 UI visible (${updated.uiLatencyMs}ms) session=${updated.sessionId}"
        )
        return updated
    }

    fun markLatencyT3SessionReady(sessionId: String?, t3Ms: Long = System.currentTimeMillis()): WakeLatencyStamp? {
        val cur = currentLatencyStamp ?: return null
        if (!sessionId.isNullOrBlank() && cur.sessionId != sessionId) return cur
        val updated = cur.copy(t3SessionReadyMs = t3Ms)
        currentLatencyStamp = updated
        record(
            DiagnosticEventType.LATENCY_STAMP,
            "Wake T0->T3 ready (${updated.totalSessionReadyLatencyMs}ms) session=${updated.sessionId}"
        )
        return updated
    }

    fun getLatestLatencyStamp(): WakeLatencyStamp? = currentLatencyStamp

    fun recordModelInitDuration(durationMs: Long) {
        lastModelInitTimeMs = durationMs.coerceAtLeast(0L)
    }

    fun recordDetectionLatency(latencyMs: Long) {
        lastWakeDetectionLatencyMs = latencyMs.coerceAtLeast(0L)
    }

    fun recordMicHandoffDuration(durationMs: Long) {
        lastMicHandoffTimeMs = durationMs.coerceAtLeast(0L)
    }

    fun recordRecoveryDuration(durationMs: Long) {
        lastServiceRecoveryTimeMs = durationMs.coerceAtLeast(0L)
    }

    fun getEntriesSnapshot(): List<WakeDiagnosticEntry> = synchronized(lock) {
        entries.toList()
    }

    fun getAcceptedWakeCount(): Int = acceptedWakeCount.get()
    fun getRejectedCount(): Int = falseRejectCount.get()
    fun getRecoveryCount(): Int = recoveryCount.get()

    fun buildHumanReadableReport(snapshot: WakeWordRuntimeSnapshot): String {
        val sdf = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
        val sb = StringBuilder()
        sb.appendLine("=== JARVIS Wake-Word Diagnostics ===")
        sb.appendLine("State: ${snapshot.state.name} (${snapshot.statusDetail})")
        sb.appendLine("Engine: ${snapshot.modelEngineLabel} | Sensitivity: ${snapshot.sensitivityLabel}")
        sb.appendLine("Model Ready: ${snapshot.modelReady} | Pack: ${snapshot.modelTitle.ifBlank { "None" }} (${String.format(Locale.US, "%.1f", snapshot.modelDiskSizeMb)} MB)")
        sb.appendLine("Mic Active (Wake): ${snapshot.isMicCapturingForWakeWord} | Service Active: ${snapshot.isForegroundServiceActive} | SpecialUseDegraded: ${snapshot.isSpecialUseDegraded}")
        sb.appendLine("Background Listening: ${snapshot.isBackgroundMonitoringEnabled} | Screen-Off: ${snapshot.isScreenOffMonitoringEnabled}")
        sb.appendLine("VoiceInteraction Active: ${snapshot.isVoiceInteractionActive} | Default Assistant: ${snapshot.isDefaultAssistant}")
        sb.appendLine("Audio Focus: ${snapshot.audioFocusState} | Route: ${snapshot.activeAudioRoute}")
        sb.appendLine("Start Reason: ${snapshot.lastStartReason.ifBlank { "none" }} | Heartbeat Age: ${if (snapshot.lastHeartbeatAtMs > 0L) "${(System.currentTimeMillis() - snapshot.lastHeartbeatAtMs).coerceAtLeast(0L)}ms" else "n/a"}")
        sb.appendLine("Grammar: validatedPhrases=${snapshot.validatedGrammarPhrasesCount} | bengaliSupported=${snapshot.bengaliWakeSupported} | ${snapshot.grammarValidationMessage}")
        if (snapshot.droppedGrammarTokens.isNotEmpty()) {
            sb.appendLine("Dropped Lexicon Tokens: ${snapshot.droppedGrammarTokens.joinToString(", ")}")
        }
        sb.appendLine("Metrics: modelInit=${lastModelInitTimeMs}ms | wakeLatency=${lastWakeDetectionLatencyMs}ms | handoff=${lastMicHandoffTimeMs}ms | recovery=${lastServiceRecoveryTimeMs}ms")
        (snapshot.lastLatencyStamp ?: currentLatencyStamp)?.let { ls ->
            sb.appendLine("Latest Latency Stamp (${ls.phrase}): detect=${ls.detectLatencyMs}ms | ui=${ls.uiLatencyMs}ms | totalReady=${ls.totalSessionReadyLatencyMs}ms")
        }
        sb.appendLine("Counters: wakeAccepted=${acceptedWakeCount.get()} | rejected=${falseRejectCount.get()} | recoveries=${recoveryCount.get()}")
        if (!snapshot.lastErrorReason.isNullOrBlank()) {
            sb.appendLine("Last Error: ${snapshot.lastErrorReason}")
        }
        sb.appendLine()
        sb.appendLine("--- Recent Events (newest first) ---")
        val recent = getEntriesSnapshot().takeLast(60).asReversed()
        if (recent.isEmpty()) {
            sb.appendLine("(no diagnostic events recorded yet)")
        } else {
            for (entry in recent) {
                sb.appendLine("${sdf.format(Date(entry.timestampMs))} [${entry.type.name}] ${entry.message}")
            }
        }
        return sb.toString()
    }

    fun clearForTesting() {
        synchronized(lock) { entries.clear() }
        falseRejectCount.set(0)
        acceptedWakeCount.set(0)
        recoveryCount.set(0)
        lastModelInitTimeMs = 0L
        lastWakeDetectionLatencyMs = 0L
        lastMicHandoffTimeMs = 0L
        lastServiceRecoveryTimeMs = 0L
        currentLatencyStamp = null
        logFile?.let { runCatching { it.delete() } }
    }
}
