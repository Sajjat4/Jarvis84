package com.jarvis.assistant.audio

/**
 * Configurable wake-up sensitivity presets controlling VAD energy gate, digital preamp gain,
 * hardware noise suppression policy, and offline Vosk word confidence thresholds.
 */
enum class WakeSensitivity(
    val prefValue: String,
    val badgeLabel: String,
    val description: String,
    val minActiveRms: Float,
    val noiseFloorMultiplier: Float,
    val maxGateRms: Float,
    val targetPreampRms: Float,
    val maxPreampGain: Float,
    val singleWordMinConf: Double,
    val multiWordMinConf: Double,
    val fallbackAvgConf: Double,
    val preferNoiseSuppressor: Boolean
) {
    LOW(
        prefValue = "Low",
        badgeLabel = "LOW",
        description = "Noisy environments • Fewer false triggers",
        minActiveRms = 0.0018f,
        noiseFloorMultiplier = 1.65f,
        maxGateRms = 0.0110f,
        targetPreampRms = 0.11f,
        maxPreampGain = 3.5f,
        singleWordMinConf = 0.62,
        multiWordMinConf = 0.50,
        fallbackAvgConf = 0.56,
        preferNoiseSuppressor = true
    ),
    NORMAL(
        prefValue = "Normal",
        badgeLabel = "NORMAL",
        description = "Balanced everyday detection",
        minActiveRms = 0.0008f,
        noiseFloorMultiplier = 1.32f,
        maxGateRms = 0.0065f,
        targetPreampRms = 0.14f,
        maxPreampGain = 6.5f,
        singleWordMinConf = 0.48,
        multiWordMinConf = 0.38,
        fallbackAvgConf = 0.44,
        preferNoiseSuppressor = false
    ),
    HIGH(
        prefValue = "High",
        badgeLabel = "HIGH",
        description = "Low-voice & distant speech pickup",
        minActiveRms = 0.0004f,
        noiseFloorMultiplier = 1.18f,
        maxGateRms = 0.0042f,
        targetPreampRms = 0.18f,
        maxPreampGain = 8.5f,
        singleWordMinConf = 0.40,
        multiWordMinConf = 0.32,
        fallbackAvgConf = 0.37,
        preferNoiseSuppressor = false
    );

    companion object {
        fun fromPref(value: String?): WakeSensitivity {
            return when (value?.trim()?.lowercase()) {
                "low" -> LOW
                "high" -> HIGH
                else -> NORMAL
            }
        }
    }
}
