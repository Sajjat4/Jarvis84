package com.jarvis.assistant.automation.intelligence

data class ActionVerificationResult(
    val verified: Boolean,
    val observation: String,
    val detectedPackage: String? = null,
    val readBackValue: String? = null
)

/**
 * Verifies every state-changing action (app launch, input focus, text injection, send state)
 * immediately against live observables before allowing completion claims.
 */
class ActionVerificationManager(
    private val foregroundPackageProvider: () -> String?,
    private val readinessProvider: () -> InputReadinessSnapshot,
    private val textVerifier: (expected: String, actual: String?) -> Boolean = { expected, actual ->
        SmartTypingEngine.verifyInjectedText(expected, actual)
    }
) {

    fun verifyForegroundApp(expectedPackage: String?): ActionVerificationResult {
        val activePkg = foregroundPackageProvider()
        if (expectedPackage.isNullOrBlank()) {
            val ok = !activePkg.isNullOrBlank()
            return ActionVerificationResult(
                verified = ok,
                observation = if (ok) "Foreground app active: $activePkg" else "No foreground package detected.",
                detectedPackage = activePkg
            )
        }
        val matches = activePkg != null && activePkg.equals(expectedPackage, ignoreCase = true)
        return ActionVerificationResult(
            verified = matches,
            observation = if (matches) {
                "Verified $expectedPackage in foreground."
            } else {
                "Expected $expectedPackage in foreground, found ${activePkg ?: "none"}."
            },
            detectedPackage = activePkg
        )
    }

    fun verifyInputFocused(): ActionVerificationResult {
        val snap = readinessProvider()
        val ok = snap.isReadyForTyping
        return ActionVerificationResult(
            verified = ok,
            observation = when {
                !snap.hasActiveWindow -> "Active window is missing."
                snap.isUrlBar -> "Browser URL bar has focus instead of page input."
                !snap.hasEditableField -> "No editable field found on screen."
                !snap.isFieldFocused && !snap.isImeVisible -> "Editable field exists but is not focused."
                else -> "Input field focused and ready."
            },
            detectedPackage = snap.activePackageName
        )
    }

    fun verifyTypedContent(expectedText: String): ActionVerificationResult {
        val snap = readinessProvider()
        val ok = textVerifier(expectedText, snap.currentFieldText)
        return ActionVerificationResult(
            verified = ok,
            observation = if (ok) {
                "Typed text verified via read-back."
            } else {
                "Read-back mismatch: expected '${expectedText.take(24)}', got '${snap.currentFieldText?.take(24) ?: "null"}'."
            },
            detectedPackage = snap.activePackageName,
            readBackValue = snap.currentFieldText
        )
    }
}
