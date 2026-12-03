package com.jarvis.assistant.network

import org.json.JSONObject

/**
 * Resolves minimal/zero thinking configuration per Gemini Live model family and handles
 * progressive 1008 setup-field fallbacks without losing low-latency thinking control.
 */
object ThinkingConfigPolicy {

    enum class Mode {
        THINKING_LEVEL_MINIMAL,
        THINKING_BUDGET_ZERO,
        NONE
    }

    fun initialModeForModel(resolvedModel: String): Mode {
        val lower = resolvedModel.lowercase()
        return when {
            lower.contains("gemini-3") -> Mode.THINKING_LEVEL_MINIMAL
            lower.contains("2.5") -> Mode.THINKING_BUDGET_ZERO
            else -> Mode.NONE
        }
    }

    fun nextFallbackOn1008(currentMode: Mode, reason: String): Mode? {
        if (currentMode == Mode.NONE) return null
        val lowerReason = reason.lowercase()
        val isThinkingRejected = lowerReason.contains("thinking") ||
            lowerReason.contains("unknown field") ||
            lowerReason.contains("invalid")
        if (!isThinkingRejected) return null

        return when (currentMode) {
            Mode.THINKING_LEVEL_MINIMAL -> Mode.THINKING_BUDGET_ZERO
            Mode.THINKING_BUDGET_ZERO -> Mode.NONE
            Mode.NONE -> null
        }
    }

    fun buildThinkingConfigFields(mode: Mode): Map<String, Any>? {
        return when (mode) {
            Mode.THINKING_LEVEL_MINIMAL -> mapOf("thinking_level" to "minimal")
            Mode.THINKING_BUDGET_ZERO -> mapOf("thinking_budget" to 0)
            Mode.NONE -> null
        }
    }

    fun buildThinkingConfigJson(mode: Mode): JSONObject? {
        val fields = buildThinkingConfigFields(mode) ?: return null
        return JSONObject().apply {
            for ((k, v) in fields) {
                put(k, v)
            }
        }
    }
}
