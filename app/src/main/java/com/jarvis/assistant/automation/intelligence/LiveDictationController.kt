package com.jarvis.assistant.automation.intelligence

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Bounded One-Shot Dictation Controller ("টাইপ").
 *
 * Unlike continuous typing, speaking "টাইপ" opens ONE bounded dictation session:
 * IDLE -> DICTATION_ARMED -> CAPTURING -> TRANSCRIBING -> INSERTING -> VERIFYING -> COMPLETED/CANCELLED -> IDLE.
 * It captures ONLY the next spoken utterance, inserts verbatim (`submit = false`), verifies,
 * and automatically returns to IDLE so subsequent commands ("এই লেখাটা পরিবর্তন করো",
 * "শেষের শব্দটা বাদ দাও") are NEVER hijacked or raw-typed.
 */
object LiveDictationController {

    enum class DictationState {
        IDLE,
        DICTATION_ARMED,
        CAPTURING,
        TRANSCRIBING,
        INSERTING,
        VERIFYING,
        COMPLETED,
        CANCELLED
    }

    sealed class DictationAction {
        data class EnterArmed(val sessionId: Long) : DictationAction()
        data class InsertOneShot(
            val text: String,
            val sessionId: Long,
            val fromInlineCommand: Boolean = false
        ) : DictationAction()
        object CancelDictation : DictationAction()
        object SendNow : DictationAction()
        object ClearField : DictationAction()
        object NotHandled : DictationAction()
    }

    const val DEFAULT_ARMED_TIMEOUT_MS = 12_000L

    private val stateLock = Any()
    private val _dictationState = MutableStateFlow(DictationState.IDLE)
    val dictationState: StateFlow<DictationState> = _dictationState.asStateFlow()

    private val _isDictationActive = MutableStateFlow(false)
    val isDictationActive: StateFlow<Boolean> = _isDictationActive.asStateFlow()

    @Volatile
    private var activeSessionId: Long = 0L

    @Volatile
    private var sessionCounter: Long = 0L

    @Volatile
    private var armedAtMs: Long = 0L

    @Volatile
    private var lastCompletedSessionId: Long = -1L

    @Volatile
    private var lastDictatedSnippet: String = ""

    @Volatile
    private var lastDictationTimeMs: Long = 0L

    fun isArmedOrCapturing(): Boolean = _dictationState.value in setOf(
        DictationState.DICTATION_ARMED,
        DictationState.CAPTURING,
        DictationState.TRANSCRIBING
    )

    fun setDictationActive(active: Boolean) {
        synchronized(stateLock) {
            if (active) {
                armNewSessionLocked(System.currentTimeMillis())
            } else {
                resetSessionLocked(DictationState.IDLE)
            }
        }
    }

    fun resetSession() {
        synchronized(stateLock) {
            resetSessionLocked(DictationState.IDLE)
            lastCompletedSessionId = -1L
            lastDictatedSnippet = ""
            lastDictationTimeMs = 0L
        }
    }

    fun armOneShotSession(nowMs: Long = System.currentTimeMillis()): Long {
        synchronized(stateLock) {
            return armNewSessionLocked(nowMs)
        }
    }

    fun onVadSpeechStarted(nowMs: Long = System.currentTimeMillis()) {
        synchronized(stateLock) {
            if (_dictationState.value == DictationState.DICTATION_ARMED) {
                transitionLocked(DictationState.CAPTURING)
                armedAtMs = nowMs
            }
        }
    }

    fun checkTimeout(nowMs: Long = System.currentTimeMillis()): Boolean {
        synchronized(stateLock) {
            if (_dictationState.value == DictationState.DICTATION_ARMED &&
                armedAtMs > 0L &&
                (nowMs - armedAtMs) >= DEFAULT_ARMED_TIMEOUT_MS
            ) {
                transitionLocked(DictationState.CANCELLED)
                resetSessionLocked(DictationState.IDLE)
                return true
            }
            return false
        }
    }

    fun beginInsertion(sessionId: Long): Boolean {
        synchronized(stateLock) {
            if (sessionId <= 0L || sessionId == lastCompletedSessionId) return false
            if (_dictationState.value == DictationState.INSERTING || _dictationState.value == DictationState.VERIFYING) {
                return false
            }
            if (activeSessionId != sessionId) {
                activeSessionId = sessionId
            }
            transitionLocked(DictationState.INSERTING)
            return true
        }
    }

    fun markVerifying(sessionId: Long) {
        synchronized(stateLock) {
            if (activeSessionId == sessionId) {
                transitionLocked(DictationState.VERIFYING)
            }
        }
    }

    fun finishInsertionSession(sessionId: Long, succeeded: Boolean) {
        synchronized(stateLock) {
            lastCompletedSessionId = sessionId
            transitionLocked(if (succeeded) DictationState.COMPLETED else DictationState.CANCELLED)
            resetSessionLocked(DictationState.IDLE)
        }
    }

    fun cancelActiveSession() {
        synchronized(stateLock) {
            transitionLocked(DictationState.CANCELLED)
            resetSessionLocked(DictationState.IDLE)
        }
    }

    fun isDuplicateImmediateDictation(text: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return true
        val duplicate = clean.equals(lastDictatedSnippet, ignoreCase = true) &&
            (nowMs - lastDictationTimeMs) < 1_800L
        if (!duplicate) {
            lastDictatedSnippet = clean
            lastDictationTimeMs = nowMs
        }
        return duplicate
    }

    private fun armNewSessionLocked(nowMs: Long): Long {
        sessionCounter += 1L
        activeSessionId = sessionCounter
        armedAtMs = nowMs
        transitionLocked(DictationState.DICTATION_ARMED)
        return activeSessionId
    }

    private fun resetSessionLocked(finalState: DictationState) {
        activeSessionId = 0L
        armedAtMs = 0L
        transitionLocked(finalState)
    }

    private fun transitionLocked(next: DictationState) {
        _dictationState.value = next
        _isDictationActive.value = next in setOf(
            DictationState.DICTATION_ARMED,
            DictationState.CAPTURING,
            DictationState.TRANSCRIBING
        )
    }

    private val enterPrefixPatterns = listOf(
        "এবার টাইপ করো",
        "এবার টাইপ কর",
        "এবার টাইপ",
        "এখন টাইপ করো",
        "এখন টাইপ কর",
        "এখন টাইপ",
        "টাইপ করো",
        "টাইপ কর",
        "টাইপ শুরু করো",
        "টাইপ শুরু কর",
        "টাইপ শুরু",
        "টাইপ মোড চালু",
        "টাইপ মোড অন",
        "টাইপ মোড",
        "টাইপ",
        "start typing mode",
        "start dictation mode",
        "enable typing mode",
        "start typing",
        "typing mode on",
        "typing mode",
        "dictation mode"
    )

    private val exitPhrases = listOf(
        "টাইপ বন্ধ করো",
        "টাইপ বন্ধ কর",
        "টাইপ বন্ধ",
        "টাইপিং বন্ধ করো",
        "টাইপিং বন্ধ",
        "টাইপ শেষ করো",
        "টাইপ শেষ",
        "টাইপ মোড বন্ধ",
        "টাইপ অফ করো",
        "টাইপ ক্যান্সেল",
        "ক্যান্সেল",
        "স্টপ টাইপিং",
        "stop typing",
        "exit typing mode",
        "exit typing",
        "cancel typing",
        "end dictation",
        "stop dictation"
    )

    private val sendPhrases = listOf(
        "সেন্ড করে দাও",
        "সেন্ড করো",
        "সেন্ড কর",
        "সেন্ড",
        "পাঠিয়ে দাও",
        "পাঠিয়ে দাও",
        "send now",
        "send it now",
        "send message",
        "send it",
        "send this"
    )

    private val clearPhrases = listOf(
        "সব মুছে দাও",
        "সব ক্লিয়ার করো",
        "সব ক্লিয়ার করো",
        "বক্স খালি করো",
        "clear text",
        "clear all text",
        "clear box"
    )

    private val directOneShotSendMarkers = listOf(
        "কে মেসেজ",
        "কে লিখে পাঠাও",
        "কে বলো যে",
        "জিজ্ঞেস করো",
        "মেসেঞ্জারে বলো",
        "ওকে বলো",
        "send message to ",
        "send a message to ",
        "message to ",
        "whatsapp to ",
        "text to ",
        "saying ",
        "লিখে পাঠাও"
    )

    fun classifyUtterance(
        rawText: String,
        nowMs: Long = System.currentTimeMillis()
    ): DictationAction {
        val clean = rawText.trim()
        if (clean.isEmpty()) return DictationAction.NotHandled

        // Expire stale armed sessions cleanly before classifying
        checkTimeout(nowMs)

        val lower = clean.lowercase(Locale.ROOT).replace(Regex("[।.!?]+$"), "").trim()
        val currentlyArmedOrCapturing = isArmedOrCapturing()

        if (currentlyArmedOrCapturing) {
            if (matchesWholeOrExactCommand(lower, exitPhrases)) {
                cancelActiveSession()
                return DictationAction.CancelDictation
            }
            if (matchesWholeOrExactCommand(lower, clearPhrases)) {
                return DictationAction.ClearField
            }
            if (matchesWholeOrExactCommand(lower, sendPhrases)) {
                cancelActiveSession()
                return DictationAction.SendNow
            }
            // Protect explicit post-typing edit / meta-commands from raw insertion even if still transitioning
            if (SpeechIntentClassifier.isProtectedCommandNotForRawTyping(clean)) {
                cancelActiveSession()
                return DictationAction.NotHandled
            }
            // Repeated "টাইপ" without new payload refreshes armed timer
            val inlineFromRepeat = extractEnterTrailing(clean, lower)
            if (inlineFromRepeat != null && inlineFromRepeat.isBlank()) {
                synchronized(stateLock) {
                    armedAtMs = nowMs
                }
                return DictationAction.EnterArmed(activeSessionId)
            }
            val payload = inlineFromRepeat?.takeIf { it.isNotBlank() } ?: clean
            val sid = synchronized(stateLock) {
                transitionLocked(DictationState.TRANSCRIBING)
                activeSessionId.takeIf { it > 0L } ?: armNewSessionLocked(nowMs)
            }
            return DictationAction.InsertOneShot(
                text = payload,
                sessionId = sid,
                fromInlineCommand = false
            )
        }

        // Not active in dictation session: NEVER auto-type!
        if (directOneShotSendMarkers.any { lower.contains(it) }) {
            return DictationAction.NotHandled
        }
        if (SpeechIntentClassifier.isProtectedCommandNotForRawTyping(clean)) {
            return DictationAction.NotHandled
        }

        val trailing = extractEnterTrailing(clean, lower) ?: return DictationAction.NotHandled
        val hasImmediateSendSuffix = sendPhrases.any { p ->
            lower.endsWith(" $p") || lower.contains("করে পাঠাও") || lower.contains("and send")
        }
        if (hasImmediateSendSuffix && trailing.isNotBlank()) {
            return DictationAction.NotHandled
        }

        if (trailing.isBlank()) {
            val sid = armOneShotSession(nowMs)
            return DictationAction.EnterArmed(sid)
        }

        // Single-turn inline dictation ("টাইপ হ্যালো কেমন আছো"): arm + insert verbatim + complete back to IDLE
        val sid = armOneShotSession(nowMs)
        synchronized(stateLock) {
            transitionLocked(DictationState.TRANSCRIBING)
        }
        return DictationAction.InsertOneShot(
            text = trailing,
            sessionId = sid,
            fromInlineCommand = true
        )
    }

    private fun extractEnterTrailing(rawClean: String, lowerClean: String): String? {
        for (cue in enterPrefixPatterns) {
            if (lowerClean == cue) {
                return ""
            }
            if (lowerClean.startsWith("$cue ") || lowerClean.startsWith("$cue:") || lowerClean.startsWith("$cue,")) {
                val remainder = rawClean.substring(cue.length).trimStart(' ', ':', ',', '-', '—')
                return remainder.trim()
            }
            val idx = lowerClean.indexOf(cue)
            if (idx in 1..20) {
                val prefix = lowerClean.substring(0, idx).trim()
                val allowedPrefixes = listOf("জার্ভিস", "জারভিস", "jarvis", "hey jarvis", "আচ্ছা", "ঠিক আছে", "ok", "okay", "ভাই", "দোস্ত")
                if (allowedPrefixes.any { prefix == it || prefix.endsWith(" $it") }) {
                    val remainder = rawClean.substring(idx + cue.length).trimStart(' ', ':', ',', '-', '—')
                    return remainder.trim()
                }
            }
        }
        return null
    }

    private fun matchesWholeOrExactCommand(lowerNoPunct: String, phrases: List<String>): Boolean {
        val compact = lowerNoPunct.replace(Regex("\\s+"), " ").trim()
        if (phrases.any { compact == it }) return true
        val withoutWake = compact
            .removePrefix("জার্ভিস ")
            .removePrefix("জারভিস ")
            .removePrefix("jarvis ")
            .removePrefix("hey jarvis ")
            .removePrefix("এবার ")
            .removePrefix("এখন ")
            .trim()
        return phrases.any { withoutWake == it }
    }
}
