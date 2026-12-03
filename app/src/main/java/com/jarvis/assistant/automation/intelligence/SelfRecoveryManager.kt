package com.jarvis.assistant.automation.intelligence

data class ExecutionTraceEntry(
    val attempt: Int,
    val phase: String,
    val actionSuccess: Boolean,
    val verified: Boolean,
    val failureCategory: FailureCategory? = null,
    val recoveryDecision: RecoveryDecision? = null,
    val detail: String
)

data class SelfRecoveryOutcome<T>(
    val success: Boolean,
    val verified: Boolean,
    val value: T? = null,
    val attempts: Int,
    val finalCategory: FailureCategory? = null,
    val userFacingMessage: String,
    val trace: List<ExecutionTraceEntry>
)

/**
 * Closed-loop Self-Recovery Engine implementing:
 * Action -> Verification -> Failure Detection -> Classification -> Recovery Decision
 * -> Corrective Action -> Reverification, with strict bounded retries & cancellation awareness.
 */
class SelfRecoveryManager(
    private val maxRetries: Int = 2
) {

    suspend fun <T> executeWithRecovery(
        stepName: String,
        cancelCheck: () -> Boolean = { false },
        action: suspend (attempt: Int) -> Pair<Boolean, T?>,
        verify: suspend (value: T?) -> ActionVerificationResult,
        recover: suspend (decision: RecoveryDecision, category: FailureCategory, attempt: Int) -> Boolean
    ): SelfRecoveryOutcome<T> {
        val trace = mutableListOf<ExecutionTraceEntry>()
        var lastValue: T? = null
        var lastCategory: FailureCategory? = null

        for (attempt in 0..maxRetries) {
            if (cancelCheck()) {
                trace.add(
                    ExecutionTraceEntry(
                        attempt = attempt,
                        phase = stepName,
                        actionSuccess = false,
                        verified = false,
                        failureCategory = FailureCategory.USER_CANCELLED,
                        recoveryDecision = RecoveryDecision.ABORT,
                        detail = "Cancelled by user."
                    )
                )
                return SelfRecoveryOutcome(
                    success = false,
                    verified = false,
                    value = lastValue,
                    attempts = attempt,
                    finalCategory = FailureCategory.USER_CANCELLED,
                    userFacingMessage = "Stopped as requested.",
                    trace = trace
                )
            }

            val (actionOk, value) = action(attempt)
            lastValue = value
            val verification = verify(value)

            if (actionOk && verification.verified) {
                trace.add(
                    ExecutionTraceEntry(
                        attempt = attempt,
                        phase = stepName,
                        actionSuccess = true,
                        verified = true,
                        detail = verification.observation
                    )
                )
                return SelfRecoveryOutcome(
                    success = true,
                    verified = true,
                    value = value,
                    attempts = attempt + 1,
                    userFacingMessage = verification.observation,
                    trace = trace
                )
            }

            val category = ExecutionDecisionEngine.classifyFailure(
                reason = if (!actionOk) "action returned false: ${verification.observation}" else verification.observation,
                verification = verification
            )
            lastCategory = category
            val decision = ExecutionDecisionEngine.decideRecovery(category, attempt, maxRetries)

            trace.add(
                ExecutionTraceEntry(
                    attempt = attempt,
                    phase = stepName,
                    actionSuccess = actionOk,
                    verified = false,
                    failureCategory = category,
                    recoveryDecision = decision,
                    detail = verification.observation
                )
            )

            if (decision == RecoveryDecision.ABORT || decision == RecoveryDecision.ASK_USER) {
                val blockedReason = when (category) {
                    FailureCategory.PERMISSION_MISSING ->
                        "Required device permission or Accessibility Service is disabled. Please enable it to continue '$stepName'."
                    FailureCategory.USER_CANCELLED ->
                        "Cancelled '$stepName'."
                    else ->
                        "Could not verify '$stepName' after ${attempt + 1} attempt(s): ${verification.observation}"
                }
                return SelfRecoveryOutcome(
                    success = false,
                    verified = false,
                    value = lastValue,
                    attempts = attempt + 1,
                    finalCategory = category,
                    userFacingMessage = blockedReason,
                    trace = trace
                )
            }

            recover(decision, category, attempt)
        }

        return SelfRecoveryOutcome(
            success = false,
            verified = false,
            value = lastValue,
            attempts = maxRetries + 1,
            finalCategory = lastCategory ?: FailureCategory.UNKNOWN,
            userFacingMessage = "Stopped '$stepName' after reaching retry limit without verified confirmation.",
            trace = trace
        )
    }
}
