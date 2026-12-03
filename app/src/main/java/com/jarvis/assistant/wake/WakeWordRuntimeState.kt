package com.jarvis.assistant.wake

/**
 * Unified lifecycle and runtime states for offline wake-word standby detection.
 * All UI badges, notifications, Dynamic Island, and Avatar indicators observe
 * this single source of truth so UI text never contradicts actual microphone capture.
 */
enum class WakeWordRuntimeState(val label: String) {
    IDLE("Standby Idle"),
    DISABLED("Disabled"),
    MODEL_NOT_DOWNLOADED("Model Not Downloaded"),
    MODEL_LOADING("Loading Offline Model"),
    STARTING("Starting Listener"),
    READY("Model Ready"),
    LISTENING("Listening"),
    WAKE_WORD_DETECTED("Wake Word Detected"),
    SESSION_STARTING("Starting Voice Session"),
    SESSION_ACTIVE("Voice Session Active"),
    PAUSED("Paused"),
    PAUSED_CALL("Paused (Call)"),
    PAUSED_FOCUS_LOSS("Paused (Audio Focus)"),
    PAUSED_HANDOFF("Handing Off Mic"),
    AUDIO_BUSY("Microphone Busy"),
    RECOVERING("Recovering Listener"),
    BLOCKED_BG_MIC("Blocked (Background Mic)"),
    BLOCKED_BG_START("Blocked (Background Start)"),
    BLOCKED_PERMISSION("Permission Required"),
    BLOCKED_MIC_OFF("Microphone Switch Off"),
    ERROR("Error"),
    STOPPED("Stopped"),
    STOPPED_BY_USER("Stopped By User");

    fun isBlockedState(): Boolean =
        this == BLOCKED_BG_MIC ||
            this == BLOCKED_BG_START ||
            this == BLOCKED_PERMISSION ||
            this == BLOCKED_MIC_OFF

    fun isPausedState(): Boolean =
        this == PAUSED ||
            this == PAUSED_CALL ||
            this == PAUSED_FOCUS_LOSS ||
            this == PAUSED_HANDOFF
}

/**
 * Standardized start/recovery trigger causes recorded across logs and preferences.
 */
enum class WakeStartReason(val wireName: String) {
    USER_TOGGLE("user_toggle"),
    APP_FOREGROUND("app_foreground"),
    BOOT_COMPLETED("boot_completed"),
    MY_PACKAGE_REPLACED("my_package_replaced"),
    TASK_REMOVED("task_removed"),
    ALARM_WATCHDOG("alarm_watchdog"),
    WORKER_WATCHDOG("worker_watchdog"),
    SCREEN_ON("screen_on"),
    VOICE_INTERACTION("voice_interaction"),
    AUDIO_FOCUS_REGAINED("audio_focus_regained"),
    CALL_ENDED("call_ended"),
    SESSION_ENDED("session_ended"),
    NOTIFICATION_TAP("notification_tap"),
    PERMISSION_GRANTED("permission_granted"),
    UNKNOWN("unknown");

    companion object {
        fun normalize(raw: String?): String =
            entries.firstOrNull { it.wireName.equals(raw, ignoreCase = true) || it.name.equals(raw, ignoreCase = true) }
                ?.wireName
                ?: raw?.takeIf { it.isNotBlank() }
                ?: UNKNOWN.wireName
    }
}

/**
 * End-to-end wake-to-session latency breakdown timestamps (epoch ms).
 */
data class WakeLatencyStamp(
    val sessionId: String,
    val phrase: String,
    val t0WordEndMs: Long,
    val t1DetectedMs: Long,
    val t2UiVisibleMs: Long = 0L,
    val t3SessionReadyMs: Long = 0L
) {
    val detectLatencyMs: Long
        get() = if (t0WordEndMs > 0L && t1DetectedMs >= t0WordEndMs) t1DetectedMs - t0WordEndMs else 0L

    val uiLatencyMs: Long
        get() = if (t1DetectedMs > 0L && t2UiVisibleMs >= t1DetectedMs) t2UiVisibleMs - t1DetectedMs else 0L

    val totalSessionReadyLatencyMs: Long
        get() = when {
            t0WordEndMs > 0L && t3SessionReadyMs >= t0WordEndMs -> t3SessionReadyMs - t0WordEndMs
            t1DetectedMs > 0L && t3SessionReadyMs >= t1DetectedMs -> t3SessionReadyMs - t1DetectedMs
            else -> 0L
        }
}

/**
 * Snapshot emitted when an offline wake phrase ("Jarvis" / "Hey Jarvis" / "জারবেস") passes
 * grammar, confidence, debouncing, and optional speaker verification checks.
 */
data class WakeWordDetectionEvent(
    val eventId: String,
    val phrase: String,
    val confidence: Double,
    val speakerVerified: Boolean,
    val detectionLatencyMs: Long,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Immutable snapshot representing complete wake-word system health.
 */
data class WakeWordRuntimeSnapshot(
    val state: WakeWordRuntimeState = WakeWordRuntimeState.STOPPED,
    val modelReady: Boolean = false,
    val modelId: String = "",
    val modelTitle: String = "",
    val modelDiskSizeMb: Float = 0f,
    val modelEngineLabel: String = "Offline Vosk Acoustic + Grammar",
    val sensitivityLabel: String = "Normal",
    val isBackgroundMonitoringEnabled: Boolean = true,
    val isScreenOffMonitoringEnabled: Boolean = true,
    val isMicCapturingForWakeWord: Boolean = false,
    val isForegroundServiceActive: Boolean = false,
    val isSpecialUseDegraded: Boolean = false,
    val isVoiceInteractionActive: Boolean = false,
    val isDefaultAssistant: Boolean = false,
    val hasRecordAudioPermission: Boolean = false,
    val isScreenOff: Boolean = false,
    val audioFocusState: String = "NONE",
    val activeAudioRoute: String = "Built-in Mic",
    val activeWakeSessionId: String? = null,
    val lastDetectedPhrase: String? = null,
    val lastDetectionConfidence: Double = 0.0,
    val lastDetectionTimestampMs: Long = 0L,
    val modelLoadTimeMs: Long = 0L,
    val recoveryAttemptCount: Int = 0,
    val statusDetail: String = "Standby idle",
    val lastErrorReason: String? = null,
    val lastStartReason: String = "",
    val lastHeartbeatAtMs: Long = 0L,
    val liveRmsLevel: Float = 0f,
    val lastPartialText: String = "",
    val bengaliWakeSupported: Boolean = false,
    val validatedGrammarPhrasesCount: Int = 0,
    val droppedGrammarTokens: List<String> = emptyList(),
    val grammarValidationMessage: String = "",
    val lastLatencyStamp: WakeLatencyStamp? = null
)
