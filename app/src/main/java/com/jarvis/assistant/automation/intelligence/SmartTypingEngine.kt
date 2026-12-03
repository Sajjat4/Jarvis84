package com.jarvis.assistant.automation.intelligence

import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

enum class TypingMode {
    TYPE_ONLY,
    TYPE_AND_EXPLICIT_SEND
}

data class SmartTypingRequest(
    val text: String,
    val mode: TypingMode = TypingMode.TYPE_ONLY,
    val appendMode: Boolean = false,
    val expectedPackage: String? = null,
    val taskId: String = "default",
    val cancelCheck: () -> Boolean = { false }
)

data class SmartTypingResult(
    val success: Boolean,
    val textVerified: Boolean,
    val sendExecuted: Boolean,
    val duplicateSendBlocked: Boolean = false,
    val readBackText: String? = null,
    val failureReason: String? = null
)

/**
 * Reliable Bangla/English/Banglish Smart Typing Engine:
 * - Event-driven input readiness before injection
 * - Unicode NFC normalization preserving Bangla conjuncts, punctuation, and multiline breaks
 * - Real read-back verification from editable node / application tree
 * - Strict separation between TYPE_ONLY and TYPE_AND_EXPLICIT_SEND (never auto-sends on TYPE_ONLY)
 * - Idempotent duplicate-send guard
 */
class SmartTypingEngine(
    private val timeProviderMs: () -> Long = { System.currentTimeMillis() }
) {

    private data class SentReceipt(val normalizedPayload: String, val sentAtMs: Long)
    private val sentReceipts = ConcurrentHashMap<String, SentReceipt>()

    fun clearSendReceipt(taskId: String? = null) {
        if (taskId == null) sentReceipts.clear() else sentReceipts.remove(taskId)
    }

    suspend fun typeAndOptionallySend(
        probe: InputTreeProbe,
        request: SmartTypingRequest,
        treeFallbackVerifier: ((String) -> Boolean)? = null
    ): SmartTypingResult {
        if (request.cancelCheck()) {
            return SmartTypingResult(
                success = false,
                textVerified = false,
                sendExecuted = false,
                failureReason = "Cancelled before typing."
            )
        }

        val normalizedInput = normalizeTextForTyping(request.text)
        if (normalizedInput.isBlank()) {
            return SmartTypingResult(
                success = false,
                textVerified = false,
                sendExecuted = false,
                failureReason = "Cannot type blank text."
            )
        }

        val readiness = InputFieldReadinessDetector.awaitInputReadiness(
            probe = probe,
            expectedPackage = request.expectedPackage
        )
        if (!readiness.hasActiveWindow || (!readiness.hasEditableField && !readiness.isImeVisible)) {
            return SmartTypingResult(
                success = false,
                textVerified = false,
                sendExecuted = false,
                failureReason = if (!readiness.hasActiveWindow) {
                    "No active application window detected."
                } else {
                    "Input field is not ready or focused."
                }
            )
        }

        if (request.cancelCheck()) {
            return SmartTypingResult(
                success = false,
                textVerified = false,
                sendExecuted = false,
                failureReason = "Cancelled while waiting for input focus."
            )
        }

        val injected = probe.injectText(normalizedInput, request.appendMode)
        if (!injected) {
            return SmartTypingResult(
                success = false,
                textVerified = false,
                sendExecuted = false,
                failureReason = "Text injection rejected by target field."
            )
        }

        val readBack = probe.readBackFieldText()
        val verified = verifyInjectedText(normalizedInput, readBack) ||
            (treeFallbackVerifier?.invoke(normalizedInput) == true)

        if (!verified) {
            return SmartTypingResult(
                success = false,
                textVerified = false,
                sendExecuted = false,
                readBackText = readBack,
                failureReason = "Typed text did not match read-back verification."
            )
        }

        // Strict Type-Only vs Explicit-Send separation
        if (request.mode == TypingMode.TYPE_ONLY) {
            return SmartTypingResult(
                success = true,
                textVerified = true,
                sendExecuted = false,
                readBackText = readBack
            )
        }

        if (request.cancelCheck()) {
            return SmartTypingResult(
                success = true,
                textVerified = true,
                sendExecuted = false,
                readBackText = readBack,
                failureReason = "Send skipped because user paused or cancelled."
            )
        }

        // Duplicate-send protection within active task / 30s window
        val receiptKey = "${request.taskId}:${request.expectedPackage.orEmpty()}"
        val now = timeProviderMs()
        val prevReceipt = sentReceipts[receiptKey]
        if (prevReceipt != null &&
            prevReceipt.normalizedPayload == normalizedInput &&
            (now - prevReceipt.sentAtMs) < 30_000L
        ) {
            return SmartTypingResult(
                success = true,
                textVerified = true,
                sendExecuted = false,
                duplicateSendBlocked = true,
                readBackText = readBack
            )
        }

        val sent = probe.clickSubmitControl()
        if (!sent) {
            return SmartTypingResult(
                success = false,
                textVerified = true,
                sendExecuted = false,
                readBackText = readBack,
                failureReason = "Text was typed and verified, but Send/Submit control could not be triggered."
            )
        }

        sentReceipts[receiptKey] = SentReceipt(normalizedInput, now)
        return SmartTypingResult(
            success = true,
            textVerified = true,
            sendExecuted = true,
            readBackText = readBack
        )
    }

    companion object {
        fun normalizeTextForTyping(raw: String): String {
            return Normalizer.normalize(raw, Normalizer.Form.NFC)
                .replace("\r\n", "\n")
                .replace("\r", "\n")
                .replace("য়", "য়")
                .replace("ড়", "ড়")
                .replace("ঢ়", "ঢ়")
        }

        fun verifyInjectedText(expected: String, actualReadBack: String?): Boolean {
            if (actualReadBack.isNullOrBlank()) return false
            val normExpected = normalizeForComparison(expected)
            val normActual = normalizeForComparison(actualReadBack)
            if (normExpected.isEmpty()) return false
            if (normActual == normExpected || normActual.contains(normExpected)) return true

            // Multiline / truncated EditText read-back: verify all non-empty lines or long head+tail
            val expectedLines = normExpected.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
            if (expectedLines.size > 1) {
                return expectedLines.all { line ->
                    normActual.contains(line.take(32))
                }
            }

            if (normExpected.length > 40) {
                val head = normExpected.take(24)
                val tail = normExpected.takeLast(18)
                return normActual.contains(head) && normActual.contains(tail)
            }
            return false
        }

        private fun normalizeForComparison(input: String): String {
            return normalizeTextForTyping(input)
                .lowercase(Locale.ROOT)
                .replace(Regex("[\\u200B-\\u200D\\uFEFF]"), "")
                .trim()
        }
    }
}
