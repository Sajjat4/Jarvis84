package com.jarvis.assistant.automation.intelligence

enum class FailureCategory {
    APP_NOT_IN_FOREGROUND,
    INPUT_NOT_FOCUSED,
    TEXT_MISMATCH,
    UI_ELEMENT_MISSING,
    SEND_NOT_CONFIRMED,
    PERMISSION_MISSING,
    APP_NOT_INSTALLED,
    NETWORK_OR_TIMEOUT,
    USER_CANCELLED,
    UNKNOWN
}

enum class RecoveryDecision {
    RETRY_ACTION,
    RELAUNCH_APP,
    REFOCUS_INPUT,
    REINJECT_TEXT,
    NAVIGATE_BACK,
    SCROLL_SEARCH,
    ASK_USER,
    ABORT
}

/**
 * Classifies verification/execution failures and chooses bounded, concrete recovery steps
 * instead of blind repeated retries or silent failure claims.
 */
object ExecutionDecisionEngine {

    fun classifyFailure(reason: String?, verification: ActionVerificationResult? = null): FailureCategory {
        val msg = (reason ?: verification?.observation ?: "").lowercase()
        return when {
            msg.contains("cancel") || msg.contains("pause") || msg.contains("aborted") -> FailureCategory.USER_CANCELLED
            msg.contains("not installed") || msg.contains("couldn't find") -> FailureCategory.APP_NOT_INSTALLED
            msg.contains("permission") || msg.contains("accessibility") -> FailureCategory.PERMISSION_MISSING
            msg.contains("foreground") || msg.contains("wrong app") || msg.contains("expected ") -> FailureCategory.APP_NOT_IN_FOREGROUND
            msg.contains("url bar") || msg.contains("not focused") || msg.contains("no editable") || msg.contains("not ready") -> FailureCategory.INPUT_NOT_FOCUSED
            msg.contains("mismatch") || msg.contains("read-back") || msg.contains("rejected") -> FailureCategory.TEXT_MISMATCH
            msg.contains("send") || msg.contains("submit") -> FailureCategory.SEND_NOT_CONFIRMED
            msg.contains("element") || msg.contains("not found") || msg.contains("missing") -> FailureCategory.UI_ELEMENT_MISSING
            msg.contains("timeout") || msg.contains("network") -> FailureCategory.NETWORK_OR_TIMEOUT
            else -> FailureCategory.UNKNOWN
        }
    }

    fun decideRecovery(category: FailureCategory, attemptIndex: Int, maxRetries: Int): RecoveryDecision {
        if (category == FailureCategory.USER_CANCELLED || category == FailureCategory.APP_NOT_INSTALLED) {
            return RecoveryDecision.ABORT
        }
        if (category == FailureCategory.PERMISSION_MISSING) {
            return RecoveryDecision.ASK_USER
        }
        if (attemptIndex >= maxRetries) {
            return RecoveryDecision.ASK_USER
        }
        return when (category) {
            FailureCategory.APP_NOT_IN_FOREGROUND -> RecoveryDecision.RELAUNCH_APP
            FailureCategory.INPUT_NOT_FOCUSED -> RecoveryDecision.REFOCUS_INPUT
            FailureCategory.TEXT_MISMATCH -> RecoveryDecision.REINJECT_TEXT
            FailureCategory.UI_ELEMENT_MISSING -> if (attemptIndex == 0) RecoveryDecision.SCROLL_SEARCH else RecoveryDecision.NAVIGATE_BACK
            FailureCategory.SEND_NOT_CONFIRMED -> RecoveryDecision.RETRY_ACTION
            FailureCategory.NETWORK_OR_TIMEOUT -> RecoveryDecision.RETRY_ACTION
            else -> RecoveryDecision.RETRY_ACTION
        }
    }
}
