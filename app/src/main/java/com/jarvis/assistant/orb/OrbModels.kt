package com.jarvis.assistant.orb

import java.util.Locale

enum class OrbCategory(val id: String, val displayName: String) {
    ORGANIC_PARTICLE("organic_particle", "Organic Particle Orbs"),
    AUDIO_WAVEFORM("audio_waveform", "Audio & Waveform Orbs"),
    GEOMETRIC_ENERGY("geometric_energy", "Geometric & Energy Orbs"),
    MULTI_NODE_NETWORK("multi_node_network", "Multi-Node & Network Orbs"),
    AI_KNOWLEDGE_SYSTEM("ai_knowledge_system", "AI Knowledge & System Orbs"),
    ADVANCED_KNOWLEDGE("advanced_knowledge", "Advanced Knowledge Orbs");

    companion object {
        fun fromId(id: String): OrbCategory? = values().firstOrNull { it.id.equals(id, ignoreCase = true) }
    }
}

enum class OrbFilterTab(val id: String, val displayName: String) {
    ALL("all", "All Orbs"),
    ORGANIC("organic_particle", "Organic"),
    AUDIO_REACTIVE("audio_waveform", "Audio Reactive"),
    GEOMETRIC("geometric_energy", "Geometric"),
    NETWORK("multi_node_network", "Network"),
    KNOWLEDGE_GRAPH("ai_knowledge_system", "Knowledge Graph"),
    VOICE_AI("voice_ai", "Voice AI"),
    MEMORY_NODES("memory_nodes", "Memory Nodes"),
    TOOL_NODES("tool_nodes", "Tool Nodes"),
    FAVORITES("favorites", "Favorites"),
    CUSTOM_PRESETS("custom_presets", "Presets")
}

enum class OrbBehaviorRole(val id: String, val label: String) {
    PRIMARY_CORE("primary_core", "Core Intelligence"),
    VOICE_WAVEFORM("voice_waveform", "Voice & Audio"),
    MEMORY_VAULT("memory_vault", "Memory Core"),
    WEB_RESEARCH("web_research", "Web Research"),
    TOOL_EXECUTOR("tool_executor", "Tool Execution"),
    REASONING_MESH("reasoning_mesh", "Deep Reasoning"),
    TASK_ORCHESTRATOR("task_orchestrator", "Task Runner"),
    ASSET_STUDIO("asset_studio", "Creative Studio")
}

enum class OrbQualityLevel(
    val id: String,
    val label: String,
    val mainParticleRatio: Float,
    val satelliteParticleRatio: Float,
    val targetFps: Int
) {
    LOW("low", "Low", 0.35f, 0.30f, 30),
    BALANCED("balanced", "Balanced", 0.65f, 0.55f, 60),
    HIGH("high", "High", 0.90f, 0.80f, 60),
    ULTRA("ultra", "Ultra", 1.0f, 1.0f, 60);

    companion object {
        fun fromId(id: String?): OrbQualityLevel =
            values().firstOrNull { it.id.equals(id, ignoreCase = true) } ?: BALANCED
    }
}

enum class OrbVisualMode(val id: String) {
    PARTICLE_SPHERE("particle_sphere"),
    LIQUID_MEMBRANE("liquid_membrane"),
    WAVE_RIBBON("wave_ribbon"),
    RADIAL_EQ("radial_eq"),
    AURORA_RING("aurora_ring"),
    GEODESIC_WIRE("geodesic_wire"),
    SOLAR_FLARE("solar_flare"),
    CONSTELLATION_WEB("constellation_web"),
    SYNAPSE_NUCLEUS("synapse_nucleus"),
    NEURAL_CORTEX("neural_cortex"),
    KNOWLEDGE_RAYS("knowledge_rays"),
    HOLO_GLOBE("holo_globe"),
    QUANTUM_LATTICE("quantum_lattice"),
    GALAXY_DISK("galaxy_disk")
}

data class OrbVisualSpec(
    val mode: OrbVisualMode,
    val deepHex: String,
    val primaryHex: String,
    val accentHex: String,
    val secondaryHex: String,
    val ringCount: Int = 2,
    val deformationAmp: Float = 0.06f,
    val rotationFactor: Float = 1.0f,
    val additiveGlow: Boolean = true,
    val hasWireframe: Boolean = false,
    val hasMembrane: Boolean = false
)

data class OrbPreset(
    val id: String,
    val code: String,
    val name: String,
    val category: OrbCategory,
    val filterTags: Set<String>,
    val role: OrbBehaviorRole,
    val shortDescription: String,
    val recommendedUsage: String,
    val visualSpec: OrbVisualSpec,
    val defaultStatusLabel: String = "Ready"
)

data class OrbCombinationPreset(
    val id: String,
    val name: String,
    val description: String,
    val mainOrbId: String,
    val satelliteOrbIds: List<String>,
    val categoryBadge: String
)

data class OrbCustomization(
    val speedMultiplier: Float = 1.0f,
    val particleDensity: Float = 1.0f,
    val glowIntensity: Float = 1.0f,
    val customPrimaryHex: String = "",
    val customAccentHex: String = ""
) {
    fun normalized(): OrbCustomization = copy(
        speedMultiplier = speedMultiplier.coerceIn(0.3f, 2.5f),
        particleDensity = particleDensity.coerceIn(0.25f, 1.5f),
        glowIntensity = glowIntensity.coerceIn(0.2f, 2.0f),
        customPrimaryHex = customPrimaryHex.trim(),
        customAccentHex = customAccentHex.trim()
    )
}

enum class ConnectionType(val id: String, val label: String, val colorHex: String) {
    DATA_TRANSFER("data_transfer", "Data Transfer", "#38BDF8"),
    MEMORY_RETRIEVAL("memory_retrieval", "Memory Retrieval", "#A855F7"),
    WEB_SEARCH("web_search", "Web Search", "#3B82F6"),
    AI_PROCESSING("ai_processing", "AI Processing", "#F59E0B"),
    TOOL_EXECUTION("tool_execution", "Tool Execution", "#10B981"),
    ERROR("error", "Error", "#EF4444"),
    SUCCESS_COMPLETION("success_completion", "Completed", "#22C55E")
}

enum class SourceType(val id: String, val displayName: String, val defaultOrbId: String) {
    CONVERSATION_MEMORY("conversation_memory", "Conversation Memory", "orb_21_memory_node"),
    CURRENT_CONVERSATION("current_conversation", "Live Conversation", "orb_06_liquid_membrane"),
    LOCAL_FILE("local_file", "Local File", "orb_21_memory_node"),
    DOCUMENT("document", "Document", "orb_20_knowledge_core"),
    WEB_SEARCH_RESULT("web_search_result", "Web Search", "orb_22_web_search_node"),
    EXTERNAL_TOOL("external_tool", "External Tool", "orb_23_tool_agent_node"),
    AI_MODEL("ai_model", "AI Model", "orb_18_neural_mesh"),
    GENERATED_ASSET("generated_asset", "Generated Asset", "orb_13_pink_gold_nebula"),
    ACTIVE_TASK("active_task", "Active Task", "orb_19_cyan_network_cluster")
}

enum class SourceStatus(val id: String, val displayName: String, val isTerminal: Boolean) {
    DISCOVERED("discovered", "Discovered", false),
    RETRIEVING("retrieving", "Retrieving", false),
    RETRIEVED("retrieved", "Retrieved", false),
    PROCESSING("processing", "Processing", false),
    CONNECTED("connected", "Connected", false),
    COMPLETED("completed", "Completed", true),
    FAILED("failed", "Failed", true)
}

data class KnowledgeSourceNode(
    val sourceId: String,
    val canonicalKey: String,
    val name: String,
    val type: SourceType,
    val status: SourceStatus,
    val connectionType: ConnectionType,
    val connectionSummary: String,
    val relatedTask: String,
    val originMetadata: String,
    val timestampMs: Long = System.currentTimeMillis(),
    val updatedAtMs: Long = System.currentTimeMillis()
)

data class ActiveSatelliteOrb(
    val presetId: String,
    val label: String,
    val role: OrbBehaviorRole,
    val connectionType: ConnectionType,
    val isUserPinned: Boolean = false,
    val linkedSourceId: String? = null,
    val intensity: Float = 0.8f
)

enum class LivingOrbVoiceState(val id: String) {
    IDLE("idle"),
    LISTENING("listening"),
    THINKING("thinking"),
    SPEAKING("speaking"),
    PROCESSING("processing"),
    TOOL_ACTIVE("tool_active"),
    ERROR("error"),
    PAUSED("paused")
}

data class OrbSettingsSnapshot(
    val mainOrbId: String = "orb_01_classic_blue_pulse",
    val autoOrchestrateSatellites: Boolean = true,
    val qualityLevel: OrbQualityLevel = OrbQualityLevel.BALANCED,
    val particleDensity: Float = 1.0f,
    val rotationSpeed: Float = 1.0f,
    val pulseSpeed: Float = 1.0f,
    val glowIntensity: Float = 1.0f,
    val animationSmoothness: Float = 1.0f,
    val showConnections: Boolean = true,
    val maxVisibleSatellites: Int = 4,
    val audioReactivityEnabled: Boolean = true,
    val backgroundEffectsEnabled: Boolean = true,
    val batterySaverMode: Boolean = false,
    val livingOrbBackgroundOverlay: Boolean = true
)

data class LivingOrbRenderState(
    val voiceState: LivingOrbVoiceState = LivingOrbVoiceState.IDLE,
    val mainOrb: OrbPreset,
    val mainCustomization: OrbCustomization = OrbCustomization(),
    val visibleSatellites: List<ActiveSatelliteOrb> = emptyList(),
    val hiddenSatelliteOverflowCount: Int = 0,
    val activeSources: List<KnowledgeSourceNode> = emptyList(),
    val hiddenSourceOverflowCount: Int = 0,
    val settings: OrbSettingsSnapshot = OrbSettingsSnapshot(),
    val statusHeadline: String = "READY",
    val activeTaskLabel: String = "",
    val interruptPulseSeq: Long = 0L,
    val favoriteOrbIds: Set<String> = emptySet(),
    val orbCustomizations: Map<String, OrbCustomization> = emptyMap(),
    val selectedCombinationId: String? = null
)

fun String.toCanonicalKey(): String =
    trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), "_")
