package com.jarvis.assistant.automation.intelligence

import com.jarvis.assistant.data.appintelligence.InstalledAppRecord

data class ActiveTargetContext(
    val appName: String,
    val packageName: String? = null,
    val websiteUrl: String? = null
)

data class ContextTurnRecord(
    val role: String,
    val utterance: String,
    val resolvedIntent: String? = null,
    val targetApp: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

enum class ContextExecutionState {
    IDLE,
    RUNNING,
    PAUSED,
    AWAITING_CONFIRMATION,
    AWAITING_MISSING_APP_CHOICE,
    AWAITING_DISAMBIGUATION,
    CANCELLED,
    COMPLETED,
    FAILED
}

data class ConversationStateSnapshot(
    val currentTarget: ActiveTargetContext? = null,
    val previousTarget: ActiveTargetContext? = null,
    val currentTask: String? = null,
    val lastCompletedTask: String? = null,
    val draftText: String? = null,
    val lastContactName: String? = null,
    val lastTopic: String? = null,
    val lastMediaQuery: String? = null,
    val lastVideoProjectId: String? = null,
    val executionState: ContextExecutionState = ContextExecutionState.IDLE,
    val pendingNotInstalledPrompt: PendingNotInstalledPrompt? = null,
    val pendingDisambiguationCandidates: List<InstalledAppRecord> = emptyList(),
    val pendingSendAction: Boolean = false,
    val persistentFocusActive: Boolean = false,
    val lastFailureReason: String? = null,
    val recentTargetLabel: String? = null,
    val recentTurns: List<ContextTurnRecord> = emptyList()
)

/**
 * Thread-safe conversational & task context memory.
 * Tracks active/previous target apps, multi-turn history, entity bindings (contact, topic, media),
 * draft text, pending confirmations, pause/cancel states, and resolves Bangla/Banglish/English anaphora.
 */
class ConversationContextManager {

    companion object {
        private const val MAX_TURN_HISTORY = 16
    }

    private val lock = Any()
    private var state = ConversationStateSnapshot()

    fun snapshot(): ConversationStateSnapshot = synchronized(lock) { state }

    fun recordTurn(
        role: String,
        utterance: String,
        resolvedIntent: String? = null,
        targetApp: String? = null
    ) {
        val clean = utterance.trim()
        if (clean.isBlank()) return
        synchronized(lock) {
            val updatedTurns = (state.recentTurns + ContextTurnRecord(
                role = role,
                utterance = clean.take(240),
                resolvedIntent = resolvedIntent,
                targetApp = targetApp
            )).takeLast(MAX_TURN_HISTORY)
            state = state.copy(recentTurns = updatedTurns)
        }
    }

    fun setActiveTarget(appName: String, packageName: String? = null, websiteUrl: String? = null) {
        synchronized(lock) {
            val next = ActiveTargetContext(appName, packageName, websiteUrl)
            val prev = if (state.currentTarget != null && state.currentTarget != next) {
                state.currentTarget
            } else {
                state.previousTarget
            }
            state = state.copy(
                currentTarget = next,
                previousTarget = prev,
                persistentFocusActive = true
            )
        }
    }

    fun setEntityBindings(
        contactName: String? = null,
        topic: String? = null,
        mediaQuery: String? = null,
        videoProjectId: String? = null
    ) {
        synchronized(lock) {
            state = state.copy(
                lastContactName = contactName?.takeIf { it.isNotBlank() } ?: state.lastContactName,
                lastTopic = topic?.takeIf { it.isNotBlank() } ?: state.lastTopic,
                lastMediaQuery = mediaQuery?.takeIf { it.isNotBlank() } ?: state.lastMediaQuery,
                lastVideoProjectId = videoProjectId?.takeIf { it.isNotBlank() } ?: state.lastVideoProjectId
            )
        }
    }

    fun setDeicticAnchor(label: String?, packageName: String? = null) {
        val cleanLabel = label?.trim()?.takeIf { it.isNotBlank() }
        synchronized(lock) {
            state = state.copy(
                recentTargetLabel = cleanLabel ?: state.recentTargetLabel,
                currentTarget = if (!packageName.isNullOrBlank() && state.currentTarget?.packageName != packageName) {
                    ActiveTargetContext(
                        appName = state.currentTarget?.appName ?: packageName,
                        packageName = packageName
                    )
                } else {
                    state.currentTarget
                }
            )
        }
    }

    fun resolveDeicticTargetLabel(phrase: String): String? = synchronized(lock) {
        val lower = phrase.lowercase()
        val isDeictic = lower.contains("এইটা") || lower.contains("এটা") || lower.contains("ওইটা") ||
            lower.contains("ওটা") || lower.contains("সেটা") || lower.contains("এখানে") ||
            lower.contains("ei ta") || lower.contains("eita") || lower.contains("eta") ||
            lower.contains("oita") || lower.contains("ota") ||
            Regex("\\b(this|that|it|here)\\b").containsMatchIn(lower)
        if (!isDeictic) return@synchronized null
        state.recentTargetLabel ?: state.draftText ?: state.lastTopic ?: state.lastMediaQuery
    }

    fun switchToPreviousTarget(): ActiveTargetContext? = synchronized(lock) {
        val prev = state.previousTarget ?: return@synchronized null
        val oldCurrent = state.currentTarget
        state = state.copy(
            currentTarget = prev,
            previousTarget = oldCurrent,
            persistentFocusActive = true
        )
        prev
    }

    fun clearPersistentFocus() {
        synchronized(lock) {
            state = state.copy(persistentFocusActive = false)
        }
    }

    fun recordTaskStarted(taskDescription: String, draftText: String? = null) {
        synchronized(lock) {
            state = state.copy(
                currentTask = taskDescription,
                draftText = draftText ?: state.draftText,
                executionState = ContextExecutionState.RUNNING,
                lastFailureReason = null
            )
        }
    }

    fun setDraftText(text: String, awaitingSendApproval: Boolean = false) {
        synchronized(lock) {
            state = state.copy(
                draftText = text,
                pendingSendAction = awaitingSendApproval,
                executionState = if (awaitingSendApproval) ContextExecutionState.AWAITING_CONFIRMATION else state.executionState
            )
        }
    }

    fun setPendingNotInstalledPrompt(prompt: PendingNotInstalledPrompt?) {
        synchronized(lock) {
            state = state.copy(
                pendingNotInstalledPrompt = prompt,
                executionState = if (prompt != null) ContextExecutionState.AWAITING_MISSING_APP_CHOICE else ContextExecutionState.IDLE
            )
        }
    }

    fun setPendingDisambiguation(candidates: List<InstalledAppRecord>) {
        synchronized(lock) {
            state = state.copy(
                pendingDisambiguationCandidates = candidates,
                executionState = if (candidates.isNotEmpty()) ContextExecutionState.AWAITING_DISAMBIGUATION else ContextExecutionState.IDLE
            )
        }
    }

    fun markCompleted(taskDescription: String? = null) {
        synchronized(lock) {
            state = state.copy(
                lastCompletedTask = taskDescription ?: state.currentTask ?: state.lastCompletedTask,
                executionState = ContextExecutionState.COMPLETED,
                pendingSendAction = false,
                pendingNotInstalledPrompt = null,
                pendingDisambiguationCandidates = emptyList()
            )
        }
    }

    fun markFailed(reason: String) {
        synchronized(lock) {
            state = state.copy(
                lastFailureReason = reason,
                executionState = ContextExecutionState.FAILED
            )
        }
    }

    fun markPaused() {
        synchronized(lock) {
            state = state.copy(
                executionState = ContextExecutionState.PAUSED,
                pendingSendAction = false
            )
        }
    }

    fun markCancelled() {
        synchronized(lock) {
            state = state.copy(
                executionState = ContextExecutionState.CANCELLED,
                pendingSendAction = false,
                pendingNotInstalledPrompt = null,
                pendingDisambiguationCandidates = emptyList()
            )
        }
    }

    fun resolveAnaphoricTarget(referencePhrase: String): ActiveTargetContext? = synchronized(lock) {
        val lower = referencePhrase.lowercase()
        return when {
            lower.contains("আগেরটা") || lower.contains("আগের অ্যাপ") || lower.contains("previous") ||
                lower.contains("ager") || lower.contains("last app") ->
                state.previousTarget ?: state.currentTarget
            lower.contains("ওই অ্যাপ") || lower.contains("এই অ্যাপ") || lower.contains("ওইটা") ||
                lower.contains("এটা") || lower.contains("ওটা") || lower.contains("oi app") ||
                lower.contains("ei app") || lower.contains("that app") || lower.contains("this app") ||
                lower.contains("সেখানে") || lower.contains("ওখানে") || lower.contains("okhane") ||
                lower.contains("sekhane") || lower.contains("ota") ->
                state.currentTarget ?: state.previousTarget
            else -> state.currentTarget
        }
    }

    fun resolveReferentDraft(phrase: String): String? = synchronized(lock) {
        val lower = phrase.lowercase()
        val isReferent = lower.contains("এটা") || lower.contains("ওটা") || lower.contains("সেটা") ||
            lower.contains("এইটা") || lower.contains("ওইটা") || lower.contains("eta") ||
            lower.contains("ota") || lower.contains("seta") || lower.contains("this") ||
            lower.contains("that") || lower.contains("it")
        if (isReferent) state.draftText else null
    }

    fun resolveAnaphoricTopic(phrase: String): String? = synchronized(lock) {
        val lower = phrase.lowercase()
        val hasTopicRef = lower.contains("এটার") || lower.contains("ওটার") || lower.contains("সেটার") ||
            lower.contains("ওটা নিয়ে") || lower.contains("ওটা নিয়ে") || lower.contains("এটা নিয়ে") ||
            lower.contains("এটা নিয়ে") || lower.contains("same topic") || lower.contains("that topic") ||
            lower.contains("etar") || lower.contains("otar") || lower.contains("this topic")
        if (hasTopicRef) state.lastTopic ?: state.lastMediaQuery else null
    }

    fun buildPromptContextSummary(): String = synchronized(lock) {
        val parts = mutableListOf<String>()
        state.currentTarget?.let { parts.add("Active App/Target: ${it.appName} (${it.packageName ?: it.websiteUrl ?: "unknown"})") }
        state.previousTarget?.let { parts.add("Previous App/Target: ${it.appName}") }
        state.lastContactName?.let { parts.add("Last Contact Mentioned: $it") }
        state.lastTopic?.let { parts.add("Active Discussion Topic: $it") }
        state.lastMediaQuery?.let { parts.add("Last Media/Search Query: $it") }
        state.draftText?.let { parts.add("Active Unsent Draft Text: \"${it.take(100)}\"") }
        if (state.executionState != ContextExecutionState.IDLE) {
            parts.add("Task State: ${state.executionState}${state.currentTask?.let { " ($it)" } ?: ""}")
        }
        val recent = state.recentTurns.takeLast(5)
        if (recent.isNotEmpty()) {
            parts.add("Recent Conversation Turns:")
            recent.forEach { t ->
                parts.add("  - ${t.role}: ${t.utterance}")
            }
        }
        return if (parts.isEmpty()) "" else "[Live Multi-Turn Context Memory]\n" + parts.joinToString("\n")
    }

    fun clear() {
        synchronized(lock) {
            state = ConversationStateSnapshot()
        }
    }
}
