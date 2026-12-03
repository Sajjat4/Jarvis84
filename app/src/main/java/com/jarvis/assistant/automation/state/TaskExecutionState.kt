package com.jarvis.assistant.automation.state

/**
 * Single authoritative lifecycle states for all JARVIS tasks and UI surfaces
 * (Dynamic Island, Floating Avatar, Notification, and Reliability Dashboard).
 */
enum class TaskExecutionState(val label: String, val isTerminal: Boolean, val isActiveWork: Boolean) {
    IDLE("Idle", isTerminal = false, isActiveWork = false),
    INITIALIZING("Initializing", isTerminal = false, isActiveWork = true),
    LISTENING("Listening", isTerminal = false, isActiveWork = true),
    PLANNING("Planning", isTerminal = false, isActiveWork = true),
    EXECUTING("Executing", isTerminal = false, isActiveWork = true),
    VERIFYING("Verifying", isTerminal = false, isActiveWork = true),
    SUCCESS("Success", isTerminal = true, isActiveWork = false),
    FAILED("Failed", isTerminal = true, isActiveWork = false),
    RETRYING("Retrying", isTerminal = false, isActiveWork = true),
    WAITING_FOR_NETWORK("Waiting for network", isTerminal = false, isActiveWork = true),
    CANCELLED("Cancelled", isTerminal = true, isActiveWork = false)
}

/**
 * Evidence-backed verification outcomes.
 * UNKNOWN is strictly non-success and MUST NEVER be mapped to SUCCESS.
 */
enum class VerificationOutcome(val isVerifiedSuccess: Boolean) {
    VERIFIED_SUCCESS(true),
    VERIFIED_FAILURE(false),
    PARTIAL_SUCCESS(false),
    VERIFICATION_TIMEOUT(false),
    UNKNOWN(false)
}

data class EvidenceEntry(
    val id: String,
    val timestampMs: Long,
    val checkName: String,
    val passed: Boolean,
    val detail: String,
    val outcome: VerificationOutcome
)

data class CentralTaskState(
    val taskId: String,
    val command: String,
    val intent: String,
    val parametersJson: String = "{}",
    val state: TaskExecutionState = TaskExecutionState.INITIALIZING,
    val progressPercent: Int = 0,
    val currentStep: String = "",
    val verificationOutcome: VerificationOutcome = VerificationOutcome.UNKNOWN,
    val evidenceSummary: String = "",
    val evidenceLogs: List<EvidenceEntry> = emptyList(),
    val retryCount: Int = 0,
    val maxRetries: Int = 3,
    val errorMessage: String? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = createdAtMs,
    val terminalHoldUntilMs: Long = 0L,
    val requiresNetwork: Boolean = false,
    val isIrreversible: Boolean = false,
    val isDeduplicated: Boolean = false
) {
    fun shouldDisplayInOverlay(nowMs: Long = System.currentTimeMillis()): Boolean {
        return when (state) {
            TaskExecutionState.INITIALIZING,
            TaskExecutionState.LISTENING,
            TaskExecutionState.PLANNING,
            TaskExecutionState.EXECUTING,
            TaskExecutionState.VERIFYING,
            TaskExecutionState.RETRYING,
            TaskExecutionState.WAITING_FOR_NETWORK -> true
            TaskExecutionState.SUCCESS,
            TaskExecutionState.FAILED -> terminalHoldUntilMs > nowMs
            TaskExecutionState.IDLE,
            TaskExecutionState.CANCELLED -> false
        }
    }
}

enum class AutomationEventType {
    TASK_STARTED,
    STATE_CHANGED,
    EVIDENCE_RECORDED,
    TASK_VERIFIED_SUCCESS,
    TASK_VERIFIED_FAILURE,
    TASK_PARTIAL_SUCCESS,
    TASK_RETRYING,
    TASK_WAITING_FOR_NETWORK,
    TASK_CANCELLED,
    TASK_RESTORED,
    ANIMATION_REPLAY_GUARDED
}

data class AutomationEvent(
    val eventId: String,
    val taskId: String,
    val type: AutomationEventType,
    val state: TaskExecutionState,
    val message: String = "",
    val outcome: VerificationOutcome? = null,
    val variationSeed: Int = 0,
    val timestampMs: Long = System.currentTimeMillis()
)

/**
 * Dashboard metrics enforcing:
 * Success Rate = Verified Successful Tasks / Eligible Completed Tasks * 100.
 * Cancelled, duplicate, and invalid unverified attempts do NOT inflate Verified Successful count.
 * Partial successes are tracked separately.
 */
data class DashboardMetrics(
    val verifiedSuccessCount: Int = 0,
    val verifiedFailureCount: Int = 0,
    val partialSuccessCount: Int = 0,
    val verificationTimeoutCount: Int = 0,
    val unknownRejectedCount: Int = 0,
    val cancelledExcludedCount: Int = 0,
    val deduplicatedExcludedCount: Int = 0,
    val pendingNetworkCount: Int = 0
) {
    val eligibleCompletedCount: Int
        get() = verifiedSuccessCount + verifiedFailureCount + partialSuccessCount + verificationTimeoutCount

    val successRatePercent: Float
        get() = if (eligibleCompletedCount == 0) {
            0f
        } else {
            (verifiedSuccessCount.toFloat() / eligibleCompletedCount.toFloat()) * 100f
        }
}
