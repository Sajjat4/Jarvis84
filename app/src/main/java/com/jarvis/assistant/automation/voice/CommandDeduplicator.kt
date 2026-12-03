package com.jarvis.assistant.automation.voice

import com.jarvis.assistant.automation.state.CentralTaskStateManager
import com.jarvis.assistant.automation.state.TaskExecutionState
import java.util.Locale

data class CanonicalCommandSignature(
    val rawCommand: String,
    val normalizedIntent: String,
    val normalizedTarget: String,
    val normalizedParameters: String
) {
    val compositeKey: String
        get() = "$normalizedIntent::$normalizedTarget::$normalizedParameters"
}

data class DeduplicationDecision(
    val isDuplicate: Boolean,
    val reason: String,
    val existingTaskId: String? = null,
    val signature: CanonicalCommandSignature
)

/**
 * Semantic command deduplicator supporting English, Bengali (বাংলা), and Banglish variations.
 *
 * Examples folded into identical canonical signature:
 * - "YouTube খোলো"
 * - "YouTube ওপেন করো"
 * - "YouTube চালু করো"
 * - "Open YouTube"
 * All normalize to `OPEN_APP::youtube::{}`.
 *
 * Blocks accidental repeats while the same command is already executing OR inside cooldown,
 * while permitting intentional re-execution once the prior task has finished and cooldown passed
 * (or when parameters/targets differ).
 */
class CommandDeduplicator(
    private val defaultWindowMs: Long = 3_500L,
    private val nowProvider: () -> Long = { System.currentTimeMillis() }
) {
    private data class RecordedCommand(
        val taskId: String,
        val signature: CanonicalCommandSignature,
        val timestampMs: Long
    )

    private val lock = Any()
    private val recentCommands = mutableListOf<RecordedCommand>()

    fun canonicalize(
        rawCommand: String,
        explicitIntent: String? = null,
        explicitParamsJson: String = "{}"
    ): CanonicalCommandSignature {
        val cleaned = rawCommand.lowercase(Locale.ROOT)
            .replace(Regex("[।.,!?\"']+"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        val folded = cleaned
            // Banglish & Bengali synonyms for open/launch
            .replace("ওপেন করো", "open")
            .replace("ওপেন কর", "open")
            .replace("ওপেন", "open")
            .replace("খোলো", "open")
            .replace("খুলে দাও", "open")
            .replace("খুলো", "open")
            .replace("চালু করো", "open")
            .replace("চালু কর", "open")
            .replace("kholo", "open")
            .replace("khol", "open")
            .replace("chalu koro", "open")
            .replace("chalu kor", "open")
            .replace("open koro", "open")
            .replace("launch", "open")
            .replace("start", "open")
            // Play synonyms
            .replace("চালাও", "play")
            .replace("বাজাও", "play")
            .replace("chalao", "play")
            .replace("bajao", "play")
            // Call synonyms
            .replace("কল করো", "call")
            .replace("ফোন করো", "call")
            .replace("call koro", "call")
            // Send message synonyms
            .replace("মেসেজ পাঠাও", "send_message")
            .replace("মেসেজ দাও", "send_message")
            .replace("পাঠাও", "send")
            .replace("pathao", "send")
            // Search synonyms
            .replace("সার্চ করো", "search")
            .replace("খোঁজো", "search")
            .replace("খুঁজে দাও", "search")
            // Remove polite fillers
            .replace(Regex("\\b(please|jarvis|জার্ভিস|একটু|দয়া করে|the|app|অ্যাপ|অ্যাপটা|এখন|now)\\b"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        val inferredIntent: String
        val target: String

        when {
            !explicitIntent.isNullOrBlank() -> {
                inferredIntent = explicitIntent.uppercase(Locale.ROOT)
                target = extractAppOrSubject(folded)
            }
            folded.contains("open") -> {
                inferredIntent = "OPEN_APP"
                target = folded.replace("open", "").trim()
            }
            folded.contains("play") -> {
                inferredIntent = "PLAY_MEDIA"
                target = folded.replace("play", "").trim()
            }
            folded.contains("call") -> {
                inferredIntent = "PHONE_CALL"
                target = folded.replace("call", "").trim()
            }
            folded.contains("send_message") || folded.contains("send") -> {
                inferredIntent = "SEND_MESSAGE"
                target = folded.replace("send_message", "").replace("send", "").trim()
            }
            folded.contains("search") -> {
                inferredIntent = "WEB_SEARCH"
                target = folded.replace("search", "").trim()
            }
            else -> {
                inferredIntent = "GENERAL"
                target = folded
            }
        }

        val normalizedParams = explicitParamsJson.lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), "")
            .ifBlank { "{}" }

        return CanonicalCommandSignature(
            rawCommand = rawCommand.trim(),
            normalizedIntent = inferredIntent,
            normalizedTarget = normalizeTargetAliases(target),
            normalizedParameters = normalizedParams
        )
    }

    private fun extractAppOrSubject(folded: String): String {
        return folded
            .removePrefix("open ")
            .removeSuffix(" open")
            .removePrefix("play ")
            .removePrefix("call ")
            .removePrefix("search ")
            .trim()
    }

    private fun normalizeTargetAliases(target: String): String {
        return when (target.trim()) {
            "ইউটিউব", "yt", "you tube", "youtube" -> "youtube"
            "হোয়াটসঅ্যাপ", "হোয়াটসঅ্যাপ", "wa", "whats app", "whatsapp" -> "whatsapp"
            "ইনস্টাগ্রাম", "insta", "instagram" -> "instagram"
            "স্পটিফাই", "spotify" -> "spotify"
            "ক্রোম", "chrome" -> "chrome"
            "গুগল", "google" -> "google"
            else -> target.trim()
        }
    }

    fun checkAndRecord(
        rawCommand: String,
        taskId: String,
        explicitIntent: String? = null,
        explicitParamsJson: String = "{}",
        cooldownMs: Long = defaultWindowMs
    ): DeduplicationDecision {
        val now = nowProvider()
        val sig = canonicalize(rawCommand, explicitIntent, explicitParamsJson)
        if (sig.normalizedTarget.isBlank() && sig.normalizedIntent == "GENERAL") {
            return DeduplicationDecision(false, "empty_command", null, sig)
        }

        // 1. Check active running task in CentralTaskStateManager
        val active = CentralTaskStateManager.activeTask.value
        if (active != null && active.taskId != taskId && !active.state.isTerminal && active.state != TaskExecutionState.IDLE) {
            val activeSig = canonicalize(active.command, active.intent, active.parametersJson)
            if (activeSig.compositeKey == sig.compositeKey) {
                CentralTaskStateManager.recordDeduplicatedCommandExcluded(rawCommand, sig.normalizedIntent)
                return DeduplicationDecision(
                    isDuplicate = true,
                    reason = "active_task_already_running",
                    existingTaskId = active.taskId,
                    signature = sig
                )
            }
        }

        // 2. Check recent cooldown window
        synchronized(lock) {
            recentCommands.removeAll { now - it.timestampMs > cooldownMs * 4 }
            val recentMatch = recentCommands.lastOrNull { rec ->
                rec.signature.compositeKey == sig.compositeKey &&
                    (now - rec.timestampMs) <= cooldownMs
            }
            if (recentMatch != null) {
                val matchingRecentTask = CentralTaskStateManager.recentTasks.value
                    .firstOrNull { it.taskId == recentMatch.taskId }
                // Allow re-execution ONLY if explicitly already terminal AND cooldown elapsed (already checked above)
                if (matchingRecentTask == null || !matchingRecentTask.state.isTerminal || (now - recentMatch.timestampMs) <= cooldownMs) {
                    CentralTaskStateManager.recordDeduplicatedCommandExcluded(rawCommand, sig.normalizedIntent)
                    return DeduplicationDecision(
                        isDuplicate = true,
                        reason = "cooldown_window_duplicate",
                        existingTaskId = recentMatch.taskId,
                        signature = sig
                    )
                }
            }

            recentCommands.add(RecordedCommand(taskId, sig, now))
            if (recentCommands.size > 40) recentCommands.removeAt(0)
        }

        return DeduplicationDecision(false, "accepted", null, sig)
    }

    fun clear() {
        synchronized(lock) { recentCommands.clear() }
    }
}
