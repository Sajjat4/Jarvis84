package com.jarvis.assistant.automation

data class TimerDetectionResult(
    val hasActiveTimer: Boolean,
    val remainingSeconds: Int = 0,
    val label: String = "",
    val targetRect: DomElementRect? = null
)

/**
 * Parses DOM countdown indicators and disabled wait-buttons (e.g. "Wait 5s", "00:12",
 * "Please wait... 8 seconds") so the automation waits patiently instead of misclicking.
 */
object TimerDetector {

    private val MM_SS_REGEX = Regex("\\b(\\d{1,2}):([0-5]\\d)\\b")
    private val SEC_WORD_REGEX = Regex(
        "(?:wait|remaining|timer|countdown|seconds?|sec|অপেক্ষা|সেকেন্ড)[^\\d]{0,16}(\\d{1,3})|(\\d{1,3})\\s*(?:s|sec|secs|second|seconds|সেকেন্ড)\\b",
        RegexOption.IGNORE_CASE
    )
    private val WAIT_PHRASE_REGEX = Regex(
        "(?:please\\s+wait|generating\\s+link|preparing\\s+link|getting\\s+link|link\\s+ready\\s+in|অপেক্ষা\\s+করুন)",
        RegexOption.IGNORE_CASE
    )

    fun detectFromDom(snapshot: DomInspectionSnapshot): TimerDetectionResult {
        snapshot.disabledWaitButton?.let { btn ->
            val parsed = parseSeconds(btn.text)
            return TimerDetectionResult(
                hasActiveTimer = true,
                remainingSeconds = parsed ?: 3,
                label = btn.text.ifBlank { "Waiting for button..." },
                targetRect = btn.rect
            )
        }

        for (snippet in snapshot.timerHints) {
            val sec = parseSeconds(snippet)
            if (sec != null && sec in 1..300) {
                return TimerDetectionResult(
                    hasActiveTimer = true,
                    remainingSeconds = sec,
                    label = snippet.take(48)
                )
            }
        }

        if (snapshot.timerHints.any { WAIT_PHRASE_REGEX.containsMatchIn(it) }) {
            return TimerDetectionResult(
                hasActiveTimer = true,
                remainingSeconds = 3,
                label = snapshot.timerHints.first().take(48)
            )
        }

        return TimerDetectionResult(hasActiveTimer = false)
    }

    fun parseSeconds(rawText: String?): Int? {
        val text = rawText?.trim().orEmpty()
        if (text.isEmpty()) return null

        MM_SS_REGEX.find(text)?.let { match ->
            val min = match.groupValues[1].toIntOrNull() ?: 0
            val sec = match.groupValues[2].toIntOrNull() ?: 0
            val total = min * 60 + sec
            if (total > 0) return total
        }

        SEC_WORD_REGEX.find(text)?.let { match ->
            val first = match.groupValues.getOrNull(1)?.toIntOrNull()
            val second = match.groupValues.getOrNull(2)?.toIntOrNull()
            val total = first ?: second
            if (total != null && total > 0) return total
        }

        return null
    }
}
