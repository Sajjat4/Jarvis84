package com.jarvis.assistant.automation.verification

import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.EvidenceEntry
import com.jarvis.assistant.automation.state.TaskExecutionState
import com.jarvis.assistant.automation.state.VerificationOutcome
import kotlinx.coroutines.delay
import java.io.File
import java.util.UUID

data class PreConditionResult(
    val passed: Boolean,
    val checkName: String,
    val detail: String
)

data class PostConditionResult(
    val outcome: VerificationOutcome,
    val checkName: String,
    val detail: String,
    val evidenceId: String = "ev_${UUID.randomUUID().toString().replace("-", "").take(10)}"
)

data class VerifiedExecutionResult<T>(
    val taskId: String,
    val value: T?,
    val outcome: VerificationOutcome,
    val summary: String,
    val evidence: List<EvidenceEntry>
) {
    val isVerifiedSuccess: Boolean get() = outcome == VerificationOutcome.VERIFIED_SUCCESS
}

/**
 * Mandatory Execution Verification Pipeline.
 *
 * Enforces:
 *   Intent -> Plan -> Pre-condition Check -> Execute -> Post-condition Check ->
 *   Result Verification -> State Update -> Success/Failure -> Avatar & Voice events.
 *
 * Critical invariant: UNKNOWN or missing post-condition evidence NEVER maps to VERIFIED_SUCCESS.
 */
object ExecutionVerificationEngine {

    private const val DEFAULT_VERIFY_POLL_DELAYS_MS = 220L

    /**
     * Runs a complete verified automation step with event-driven verification retries
     * before resolving final [VerificationOutcome] in [CentralTaskStateManager].
     */
    suspend fun <T> runVerifiedPipeline(
        taskId: String = CentralTaskStateManager.newTaskId(),
        command: String,
        intent: String,
        parametersJson: String = "{}",
        planSummary: String = "Preparing execution plan",
        requiresNetwork: Boolean = false,
        isIrreversible: Boolean = false,
        verificationRetries: Int = 3,
        retryIntervalMs: Long = DEFAULT_VERIFY_POLL_DELAYS_MS,
        preConditionCheck: suspend () -> PreConditionResult,
        executeAction: suspend () -> T,
        postConditionCheck: suspend (T) -> PostConditionResult,
        onVerifyRetryHint: (suspend (Int) -> Unit)? = null
    ): VerifiedExecutionResult<T> {
        val evidence = mutableListOf<EvidenceEntry>()
        CentralTaskStateManager.startTask(
            command = command,
            intent = intent,
            parametersJson = parametersJson,
            taskId = taskId,
            requiresNetwork = requiresNetwork,
            isIrreversible = isIrreversible
        )

        // 1. Planning
        CentralTaskStateManager.updateState(
            taskId = taskId,
            newState = TaskExecutionState.PLANNING,
            progressPercent = 15,
            currentStep = planSummary
        )

        // 2. Pre-condition check
        val pre = try {
            preConditionCheck()
        } catch (e: Exception) {
            PreConditionResult(false, "pre_condition", "Pre-condition check error: ${e.message}")
        }
        val preEntry = EvidenceEntry(
            id = "pre_${taskId}",
            timestampMs = System.currentTimeMillis(),
            checkName = pre.checkName,
            passed = pre.passed,
            detail = pre.detail,
            outcome = if (pre.passed) VerificationOutcome.VERIFIED_SUCCESS else VerificationOutcome.VERIFIED_FAILURE
        )
        evidence += preEntry
        CentralTaskStateManager.appendEvidence(taskId, preEntry)

        if (!pre.passed) {
            CentralTaskStateManager.completeWithVerification(
                taskId = taskId,
                outcome = VerificationOutcome.VERIFIED_FAILURE,
                summary = pre.detail,
                evidenceLogs = evidence
            )
            return VerifiedExecutionResult(
                taskId = taskId,
                value = null,
                outcome = VerificationOutcome.VERIFIED_FAILURE,
                summary = pre.detail,
                evidence = evidence
            )
        }

        // 3. Execute
        CentralTaskStateManager.updateState(
            taskId = taskId,
            newState = TaskExecutionState.EXECUTING,
            progressPercent = 50,
            currentStep = "Executing $intent..."
        )
        val execResult: T = try {
            executeAction()
        } catch (e: Exception) {
            val failDetail = "Execution threw error: ${e.message ?: "unknown"}"
            val failEntry = EvidenceEntry(
                id = "exec_err_$taskId",
                timestampMs = System.currentTimeMillis(),
                checkName = "execute_action",
                passed = false,
                detail = failDetail,
                outcome = VerificationOutcome.VERIFIED_FAILURE
            )
            evidence += failEntry
            CentralTaskStateManager.completeWithVerification(
                taskId = taskId,
                outcome = VerificationOutcome.VERIFIED_FAILURE,
                summary = failDetail,
                evidenceLogs = evidence
            )
            return VerifiedExecutionResult(
                taskId = taskId,
                value = null,
                outcome = VerificationOutcome.VERIFIED_FAILURE,
                summary = failDetail,
                evidence = evidence
            )
        }

        // 4. Post-condition check + event-driven verification retries
        CentralTaskStateManager.updateState(
            taskId = taskId,
            newState = TaskExecutionState.VERIFYING,
            progressPercent = 82,
            currentStep = "Verifying real execution result..."
        )

        var lastPost = PostConditionResult(
            outcome = VerificationOutcome.UNKNOWN,
            checkName = "post_condition",
            detail = "No verification evidence collected"
        )
        val attempts = verificationRetries.coerceAtLeast(1)
        for (attempt in 0 until attempts) {
            lastPost = try {
                postConditionCheck(execResult)
            } catch (e: Exception) {
                PostConditionResult(
                    outcome = VerificationOutcome.VERIFIED_FAILURE,
                    checkName = "post_condition",
                    detail = "Verification check exception: ${e.message}"
                )
            }
            if (lastPost.outcome == VerificationOutcome.VERIFIED_SUCCESS ||
                lastPost.outcome == VerificationOutcome.VERIFIED_FAILURE
            ) {
                break
            }
            if (attempt < attempts - 1) {
                onVerifyRetryHint?.invoke(attempt + 1)
                delay(retryIntervalMs)
            }
        }

        // Strict guard: UNKNOWN never turns into VERIFIED_SUCCESS
        val normalizedOutcome = if (lastPost.outcome == VerificationOutcome.UNKNOWN) {
            VerificationOutcome.VERIFICATION_TIMEOUT
        } else {
            lastPost.outcome
        }

        val postEntry = EvidenceEntry(
            id = lastPost.evidenceId,
            timestampMs = System.currentTimeMillis(),
            checkName = lastPost.checkName,
            passed = normalizedOutcome == VerificationOutcome.VERIFIED_SUCCESS,
            detail = lastPost.detail,
            outcome = normalizedOutcome
        )
        evidence += postEntry

        CentralTaskStateManager.completeWithVerification(
            taskId = taskId,
            outcome = normalizedOutcome,
            summary = lastPost.detail,
            evidenceLogs = evidence
        )

        return VerifiedExecutionResult(
            taskId = taskId,
            value = execResult,
            outcome = normalizedOutcome,
            summary = lastPost.detail,
            evidence = evidence
        )
    }

    /**
     * Verifies whether a launched app package actually became visible in the foreground window
     * or if a known launch signal was recorded, distinguishing UNKNOWN / TIMEOUT from SUCCESS.
     */
    suspend fun verifyForegroundPackage(
        expectedPackage: String,
        timeoutMs: Long = 2200L,
        pollIntervalMs: Long = 220L,
        foregroundPackageProvider: () -> String?,
        isAppInstalledProvider: (String) -> Boolean = { true }
    ): PostConditionResult {
        if (!isAppInstalledProvider(expectedPackage)) {
            return PostConditionResult(
                outcome = VerificationOutcome.VERIFIED_FAILURE,
                checkName = "foreground_package",
                detail = "Target package '$expectedPackage' is not installed."
            )
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastObserved: String? = null
        while (System.currentTimeMillis() <= deadline) {
            val activePkg = foregroundPackageProvider()?.trim().orEmpty()
            if (activePkg.isNotBlank()) {
                lastObserved = activePkg
                if (activePkg.equals(expectedPackage, ignoreCase = true) ||
                    activePkg.contains(expectedPackage, ignoreCase = true) ||
                    expectedPackage.contains(activePkg, ignoreCase = true)
                ) {
                    return PostConditionResult(
                        outcome = VerificationOutcome.VERIFIED_SUCCESS,
                        checkName = "foreground_package",
                        detail = "Verified foreground package '$activePkg'."
                    )
                }
            }
            delay(pollIntervalMs)
        }
        return if (lastObserved.isNullOrBlank()) {
            PostConditionResult(
                outcome = VerificationOutcome.UNKNOWN,
                checkName = "foreground_package",
                detail = "Could not observe active foreground window after launching '$expectedPackage'."
            )
        } else {
            PostConditionResult(
                outcome = VerificationOutcome.VERIFIED_FAILURE,
                checkName = "foreground_package",
                detail = "Expected '$expectedPackage' in foreground, observed '$lastObserved'."
            )
        }
    }

    /**
     * Verifies UI automation changes via screen signature diff + expected/forbidden labels.
     */
    fun verifyUiTransition(
        beforeSignature: String?,
        afterSignature: String?,
        observedScreenSummary: String,
        expectedKeywords: List<String> = emptyList(),
        forbiddenErrorKeywords: List<String> = listOf("couldn't", "failed", "not found", "error", "unable to"),
        requireVisualChange: Boolean = true
    ): PostConditionResult {
        val lower = observedScreenSummary.lowercase()
        val hitError = forbiddenErrorKeywords.firstOrNull { lower.contains(it.lowercase()) }
        if (hitError != null && expectedKeywords.none { lower.contains(it.lowercase()) }) {
            return PostConditionResult(
                outcome = VerificationOutcome.VERIFIED_FAILURE,
                checkName = "ui_transition",
                detail = "Screen reports failure cue '$hitError'."
            )
        }

        val matchedKeywords = expectedKeywords.filter { kw ->
            kw.isNotBlank() && lower.contains(kw.lowercase())
        }
        val screenChanged = !beforeSignature.isNullOrBlank() &&
            !afterSignature.isNullOrBlank() &&
            beforeSignature != afterSignature

        return when {
            expectedKeywords.isNotEmpty() && matchedKeywords.size == expectedKeywords.size -> {
                PostConditionResult(
                    outcome = VerificationOutcome.VERIFIED_SUCCESS,
                    checkName = "ui_transition",
                    detail = "Verified expected UI state (${matchedKeywords.joinToString(", ")})."
                )
            }
            expectedKeywords.isNotEmpty() && matchedKeywords.isNotEmpty() && screenChanged -> {
                PostConditionResult(
                    outcome = VerificationOutcome.PARTIAL_SUCCESS,
                    checkName = "ui_transition",
                    detail = "Screen changed with partial confirmation (${matchedKeywords.joinToString(", ")})."
                )
            }
            expectedKeywords.isEmpty() && screenChanged -> {
                PostConditionResult(
                    outcome = VerificationOutcome.VERIFIED_SUCCESS,
                    checkName = "ui_transition",
                    detail = "Verified UI state transition."
                )
            }
            !requireVisualChange && observedScreenSummary.isNotBlank() -> {
                PostConditionResult(
                    outcome = VerificationOutcome.PARTIAL_SUCCESS,
                    checkName = "ui_transition",
                    detail = "Observed active screen without full visual confirmation."
                )
            }
            observedScreenSummary.isBlank() -> {
                PostConditionResult(
                    outcome = VerificationOutcome.UNKNOWN,
                    checkName = "ui_transition",
                    detail = "No UI hierarchy observation available to verify action."
                )
            }
            else -> {
                PostConditionResult(
                    outcome = VerificationOutcome.VERIFIED_FAILURE,
                    checkName = "ui_transition",
                    detail = "Expected UI change or target labels not confirmed on screen."
                )
            }
        }
    }

    /**
     * Verifies output file creation (e.g. screenshot capture, rendered video, exported build).
     */
    fun verifyOutputFile(
        filePath: String?,
        minBytes: Long = 1024L,
        label: String = "output_file"
    ): PostConditionResult {
        if (filePath.isNullOrBlank()) {
            return PostConditionResult(
                outcome = VerificationOutcome.VERIFIED_FAILURE,
                checkName = label,
                detail = "Missing file path for $label."
            )
        }
        val file = File(filePath)
        if (!file.exists()) {
            return PostConditionResult(
                outcome = VerificationOutcome.VERIFIED_FAILURE,
                checkName = label,
                detail = "Output file does not exist: ${file.name}."
            )
        }
        val len = file.length()
        if (len < minBytes) {
            return PostConditionResult(
                outcome = VerificationOutcome.VERIFIED_FAILURE,
                checkName = label,
                detail = "Output file too small ($len bytes < $minBytes bytes): ${file.name}."
            )
        }
        return PostConditionResult(
            outcome = VerificationOutcome.VERIFIED_SUCCESS,
            checkName = label,
            detail = "Verified output file ${file.name} ($len bytes)."
        )
    }
}
