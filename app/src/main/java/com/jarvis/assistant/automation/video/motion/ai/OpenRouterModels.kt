package com.jarvis.assistant.automation.video.motion.ai

import java.io.Serializable

enum class MotionAiProvider(
    val id: String,
    val displayName: String,
    val shortLabel: String,
    val defaultBaseUrl: String,
    val keyHint: String,
    val supportsOpenRouterModalities: Boolean = false
) {
    APIQIK(
        id = "apiqik",
        displayName = "Apiqik AI",
        shortLabel = "Apiqik",
        defaultBaseUrl = "https://api.apiqik.com/v1",
        keyHint = "Apiqik API Key (sk-... or bearer token)"
    ),
    TOKENHARBOR(
        id = "tokenharbor",
        displayName = "TokenHarbor AI",
        shortLabel = "TokenHarbor",
        defaultBaseUrl = "https://tokenharbor.ai/v1",
        keyHint = "TokenHarbor API Key (sk-... or bearer token)"
    ),
    OPENROUTER(
        id = "openrouter",
        displayName = "OpenRouter",
        shortLabel = "OpenRouter",
        defaultBaseUrl = "https://openrouter.ai/api/v1",
        keyHint = "OpenRouter API Key (sk-or-...)",
        supportsOpenRouterModalities = true
    ),
    GEMINI(
        id = "gemini",
        displayName = "Gemini Direct",
        shortLabel = "Gemini",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        keyHint = "Google AI Studio / Gemini API Key (AIza...)"
    ),
    GROQ(
        id = "groq",
        displayName = "Groq Cloud",
        shortLabel = "Groq",
        defaultBaseUrl = "https://api.groq.com/openai/v1",
        keyHint = "Groq API Key (gsk_...)"
    );

    companion object {
        fun fromId(raw: String?): MotionAiProvider {
            val clean = raw?.trim().orEmpty()
            return entries.firstOrNull { it.id.equals(clean, ignoreCase = true) } ?: OPENROUTER
        }
    }
}

enum class ProviderKeyStatus {
    HEALTHY,
    COOLDOWN,
    INVALID
}

data class ProviderApiKeyEntry(
    val id: String,
    val label: String,
    val key: String,
    val isActive: Boolean = false,
    val status: ProviderKeyStatus = ProviderKeyStatus.HEALTHY,
    val cooldownUntilMs: Long = 0L,
    val lastError: String = "",
    val addedAtMs: Long = System.currentTimeMillis()
) : Serializable {
    fun maskedKey(): String {
        val k = key.trim()
        if (k.isBlank()) return "Empty"
        return if (k.length <= 12) "••••••••" else "${k.take(6)}••••••${k.takeLast(4)}"
    }

    fun isAvailableNow(nowMs: Long = System.currentTimeMillis()): Boolean {
        return when (status) {
            ProviderKeyStatus.HEALTHY -> key.isNotBlank()
            ProviderKeyStatus.COOLDOWN -> key.isNotBlank() && nowMs >= cooldownUntilMs
            ProviderKeyStatus.INVALID -> false
        }
    }
}

enum class OpenRouterStageRole(val displayName: String) {
    CREATIVE_DIRECTOR("Creative Direction & Concept"),
    SCRIPTWRITER("Dynamic Scriptwriting"),
    STORYBOARD_DIRECTOR("Storyboard & Motion Planning"),
    ASSET_PLANNER("Asset Requirement & Prompt Engineering"),
    SOUND_DESIGNER("Sound & Music Direction")
}

data class OpenRouterModelInfo(
    val id: String,
    val name: String,
    val provider: String,
    val description: String = "",
    val contextLength: Int = 8192,
    val promptPricePerMillionUsd: Double = 0.0,
    val completionPricePerMillionUsd: Double = 0.0,
    val isFree: Boolean = false,
    val supportsJsonOutput: Boolean = true,
    val supportsToolCalling: Boolean = false,
    val supportsVision: Boolean = false,
    val modalities: List<String> = listOf("text"),
    val outputModalities: List<String> = listOf("text"),
    val supportsImageGeneration: Boolean = false,
    val supportsAudioOutput: Boolean = false,
    val pricingKnown: Boolean = true,
    val aiProviderId: String = MotionAiProvider.OPENROUTER.id
) : Serializable {
    fun priceSummary(): String = when {
        isFree -> "FREE"
        !pricingKnown -> provider.uppercase()
        else -> "$%.2f / $%.2f per 1M".format(promptPricePerMillionUsd, completionPricePerMillionUsd)
    }
}

data class OpenRouterUsageStats(
    val totalRequests: Int = 0,
    val totalPromptTokens: Long = 0L,
    val totalCompletionTokens: Long = 0L,
    val estimatedCostUsd: Double = 0.0,
    val lastUsedModel: String = "",
    val lastRequestStatus: String = "Not tested",
    val lastLatencyMs: Long = 0L,
    val lastProviderId: String = MotionAiProvider.OPENROUTER.id
) : Serializable

data class OpenRouterTestResult(
    val success: Boolean,
    val latencyMs: Long,
    val httpCode: Int,
    val message: String,
    val discoveredModelCount: Int = 0
)

class MissingOpenRouterConfigException(
    message: String = "No API key configured for the selected Motion Studio AI Operator. Open AI & Keys inside Motion Studio to add a key."
) : IllegalStateException(message)

class OpenRouterRequestException(
    val httpCode: Int,
    message: String
) : RuntimeException(message)
