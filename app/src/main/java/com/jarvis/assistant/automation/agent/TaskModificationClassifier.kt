package com.jarvis.assistant.automation.agent

import java.util.Locale

/**
 * Pure Kotlin helper that detects when an interrupting user utterance modifies or adjusts
 * a paused automation task (after answering any question first) and builds the updated resume prompt.
 */
object TaskModificationClassifier {

    private val MODIFICATION_CUES = listOf(
        // English
        "change ", "change it", "modify", "update ", "replace", "instead", "rather ",
        "not that", "don't write", "do not write", "make it ", "switch to", "edit ",
        "adjust", "actually ", "wait no", "correction", "use this instead",
        // Bengali
        "পরিবর্তন", "চেঞ্জ", "বদলে", "বদল", "জায়গায়", "জায়গায়", "পরিবর্তে",
        "না লিখে", "না করে", "না দিয়ে", "না দিয়ে", "না পাঠিয়ে", "না পাঠিয়ে",
        "বাদ দিয়ে", "বাদ দিয়ে", "নতুন করে", "আরেকটা", "অন্যটা", "একটু বদল",
        "একটু চেঞ্জ", "এটা না", "ওটা না", "সেটা না", "তবে ", "বাকিটা এভাবে",
        // Banglish / Hindi romanized
        "change koro", "change karo", "badle", "ke jagah", "er jaygay", "er bodole",
        "na likhe", "na kore", "na bhejo", "mat bhejo", "mat likho", "isko hata"
    )

    private val PURE_STOP_OR_RESUME_ONLY = setOf(
        "stop", "cancel", "yes", "no", "ok", "okay", "continue", "resume",
        "থামো", "বন্ধ করো", "হ্যাঁ", "না", "ঠিক আছে", "চালিয়ে যাও", "চালিয়ে যাও"
    )

    fun isModificationRequest(utterance: String, pausedGoal: String): Boolean {
        val clean = utterance.lowercase(Locale.ROOT).trim()
        if (clean.length < 3 || clean in PURE_STOP_OR_RESUME_ONLY) return false
        if (pausedGoal.isBlank()) return false
        return MODIFICATION_CUES.any { clean.contains(it) }
    }

    fun buildResumedGoal(
        originalGoal: String,
        modifications: List<String>
    ): String {
        val cleanMods = modifications.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (cleanMods.isEmpty()) return originalGoal
        return "$originalGoal [Updated per user: ${cleanMods.joinToString("; ")}]"
    }

    fun buildResumedInstruction(
        originalGoal: String,
        effectiveGoal: String,
        modifications: List<String>,
        interruptingQa: List<String>,
        screenSummary: String
    ): String {
        val modSection = if (modifications.isNotEmpty()) {
            " USER REQUESTED MODIFICATIONS WHILE PAUSED (MANDATORY — APPLY THESE CHANGES INSTEAD OF REPEATING THE OLD PARAMETER): ${
                modifications.joinToString(" | ")
            }."
        } else {
            ""
        }
        val qaSection = if (interruptingQa.isNotEmpty()) {
            " Prior Q&A resolved before resuming: ${interruptingQa.takeLast(2).joinToString(" | ")}."
        } else {
            ""
        }
        return "RESUMING PRIOR PAUSED TASK from task stack: '$originalGoal' " +
            "(effective goal: '$effectiveGoal').$modSection$qaSection " +
            "Continue completing this task from the current screen immediately, applying any requested modification cleanly. " +
            "Current screen observation: ${screenSummary.take(4000)}"
    }
}
