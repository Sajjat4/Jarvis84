package com.jarvis.assistant.diagnostics

import java.io.Serializable

enum class DiagnosticCategory(
    val label: String,
    val badgeHex: String
) {
    VOICE_INPUT("USER VOICE", "#38BDF8"),
    VOICE_RESPONSE("JARVIS REPLY", "#A78BFA"),
    TOOL_CALL("TOOL CALL", "#2DD4BF"),
    UI_CLICK("UI CLICK", "#60A5FA"),
    UI_TYPE("UI TYPE", "#34D399"),
    UI_NAV_KEY("NAV / APP", "#818CF8"),
    RETRY_FAILOVER("RETRY / FAILOVER", "#F59E0B"),
    MOTION_AI("MOTION AI", "#F472B6"),
    TASK_LIFECYCLE("TASK FLOW", "#22C55E"),
    PROCESSING("PROCESSING", "#06B6D4"),
    THINKING("THINKING", "#C084FC"),
    VOICE_LATENCY("LATENCY", "#FBBF24"),
    UI_PERF("UI / ORB", "#FB7185"),
    ERROR("ERROR", "#EF4444")
}

data class DiagnosticSummary(
    val totalCount: Int = 0,
    val issueCount: Int = 0,
    val isEnabled: Boolean = true
)

data class JarvisDiagnosticEntry(
    val id: String,
    val timestampMs: Long,
    val sessionId: String = "",
    val taskId: String = "",
    val taskName: String = "",
    val category: DiagnosticCategory,
    val action: String,
    val detail: String = "",
    val target: String = "",
    val packageName: String = "",
    val normX: Int = -1,
    val normY: Int = -1,
    val physX: Int = -1,
    val physY: Int = -1,
    val modelOrProvider: String = "",
    val attemptNumber: Int = 1,
    val verified: Boolean? = null,
    val durationMs: Long = 0L,
    val stage: String = "",
    val waitReason: String = "",
    val audioFilePath: String = "",
    val audioDurationMs: Long = 0L,
    val turnSessionId: String = ""
) : Serializable {
    fun hasNormCoords(): Boolean = normX >= 0 && normY >= 0
    fun hasPhysCoords(): Boolean = physX >= 0 && physY >= 0
    fun hasAudioClip(): Boolean = audioFilePath.isNotBlank() && java.io.File(audioFilePath).exists()
    fun isRetryOrFailure(): Boolean =
        category == DiagnosticCategory.RETRY_FAILOVER ||
            category == DiagnosticCategory.ERROR ||
            verified == false ||
            attemptNumber > 1
}

data class ExportedReportResult(
    val fileName: String,
    val displayPath: String,
    val uriString: String?,
    val eventCount: Int
)
