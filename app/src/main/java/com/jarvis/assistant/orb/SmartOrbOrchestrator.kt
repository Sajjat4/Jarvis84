package com.jarvis.assistant.orb

/**
 * Smart Orb Selection & Multi-Orb Orchestration Engine.
 * Combines user-pinned satellite orbs with contextual auto-selected satellites
 * driven by real voice state, active sources, and live tasks.
 */
object SmartOrbOrchestrator {

    data class SatelliteAllocation(
        val visibleSatellites: List<ActiveSatelliteOrb>,
        val overflowCount: Int
    )

    fun allocateSatellites(
        mainOrbId: String,
        voiceState: LivingOrbVoiceState,
        userPinnedSatellites: List<String>,
        activeSources: List<KnowledgeSourceNode>,
        autoOrchestrate: Boolean,
        maxVisible: Int
    ): SatelliteAllocation {
        val cap = maxVisible.coerceIn(1, 4)
        val combined = LinkedHashMap<String, ActiveSatelliteOrb>()

        // 1. Always preserve user-pinned satellites first (never duplicates Main Orb)
        for (presetId in userPinnedSatellites) {
            if (presetId == mainOrbId) continue
            val preset = OrbRegistry.findByIdOrNull(presetId) ?: continue
            combined[preset.id] = ActiveSatelliteOrb(
                presetId = preset.id,
                label = preset.name,
                role = preset.role,
                connectionType = roleToConnectionType(preset.role),
                isUserPinned = true,
                intensity = 0.85f
            )
        }

        // 2. Smart contextual satellites based on real Knowledge Graph sources & active voice state
        if (autoOrchestrate) {
            for (source in activeSources) {
                val mappedPresetId = mapSourceToSatellitePreset(source.type)
                if (mappedPresetId == mainOrbId) continue
                if (!combined.containsKey(mappedPresetId)) {
                    val preset = OrbRegistry.getById(mappedPresetId)
                    combined[mappedPresetId] = ActiveSatelliteOrb(
                        presetId = mappedPresetId,
                        label = source.name.take(26),
                        role = preset.role,
                        connectionType = source.connectionType,
                        isUserPinned = false,
                        linkedSourceId = source.sourceId,
                        intensity = when (source.status) {
                            SourceStatus.PROCESSING, SourceStatus.RETRIEVING -> 1.0f
                            SourceStatus.FAILED -> 0.95f
                            SourceStatus.COMPLETED -> 0.55f
                            else -> 0.82f
                        }
                    )
                }
            }

            // Ensure active speech/thinking/tool states surface appropriate contextual companion if slots remain
            when (voiceState) {
                LivingOrbVoiceState.LISTENING, LivingOrbVoiceState.SPEAKING -> {
                    val voiceSatId = "orb_06_liquid_membrane"
                    if (voiceSatId != mainOrbId && !combined.containsKey(voiceSatId) && combined.isEmpty()) {
                        combined[voiceSatId] = ActiveSatelliteOrb(
                            presetId = voiceSatId,
                            label = if (voiceState == LivingOrbVoiceState.LISTENING) "Voice Input" else "Vocal Output",
                            role = OrbBehaviorRole.VOICE_WAVEFORM,
                            connectionType = ConnectionType.DATA_TRANSFER,
                            isUserPinned = false,
                            intensity = 0.85f
                        )
                    }
                }
                LivingOrbVoiceState.THINKING, LivingOrbVoiceState.PROCESSING -> {
                    val neuralSatId = "orb_18_neural_mesh"
                    if (neuralSatId != mainOrbId && !combined.containsKey(neuralSatId)) {
                        combined[neuralSatId] = ActiveSatelliteOrb(
                            presetId = neuralSatId,
                            label = "Reasoning Core",
                            role = OrbBehaviorRole.REASONING_MESH,
                            connectionType = ConnectionType.AI_PROCESSING,
                            isUserPinned = false,
                            intensity = 0.95f
                        )
                    }
                }
                LivingOrbVoiceState.TOOL_ACTIVE -> {
                    val toolSatId = "orb_23_tool_agent_node"
                    if (toolSatId != mainOrbId && !combined.containsKey(toolSatId)) {
                        combined[toolSatId] = ActiveSatelliteOrb(
                            presetId = toolSatId,
                            label = "Tool Execution",
                            role = OrbBehaviorRole.TOOL_EXECUTOR,
                            connectionType = ConnectionType.TOOL_EXECUTION,
                            isUserPinned = false,
                            intensity = 1.0f
                        )
                    }
                }
                LivingOrbVoiceState.ERROR -> {
                    val errorSatId = "orb_04_coral_crimson_pulse"
                    if (errorSatId != mainOrbId && !combined.containsKey(errorSatId)) {
                        combined[errorSatId] = ActiveSatelliteOrb(
                            presetId = errorSatId,
                            label = "Recovery Alert",
                            role = OrbBehaviorRole.TASK_ORCHESTRATOR,
                            connectionType = ConnectionType.ERROR,
                            isUserPinned = false,
                            intensity = 1.0f
                        )
                    }
                }
                else -> Unit
            }
        }

        val all = combined.values.toList()
        val visible = all.take(cap)
        val overflow = (all.size - visible.size).coerceAtLeast(0)
        return SatelliteAllocation(visibleSatellites = visible, overflowCount = overflow)
    }

    fun mapSourceToSatellitePreset(type: SourceType): String = when (type) {
        SourceType.CONVERSATION_MEMORY -> "orb_21_memory_node"
        SourceType.CURRENT_CONVERSATION -> "orb_06_liquid_membrane"
        SourceType.LOCAL_FILE -> "orb_21_memory_node"
        SourceType.DOCUMENT -> "orb_20_knowledge_core"
        SourceType.WEB_SEARCH_RESULT -> "orb_22_web_search_node"
        SourceType.EXTERNAL_TOOL -> "orb_23_tool_agent_node"
        SourceType.AI_MODEL -> "orb_18_neural_mesh"
        SourceType.GENERATED_ASSET -> "orb_13_pink_gold_nebula"
        SourceType.ACTIVE_TASK -> "orb_19_cyan_network_cluster"
    }

    private fun roleToConnectionType(role: OrbBehaviorRole): ConnectionType = when (role) {
        OrbBehaviorRole.MEMORY_VAULT -> ConnectionType.MEMORY_RETRIEVAL
        OrbBehaviorRole.WEB_RESEARCH -> ConnectionType.WEB_SEARCH
        OrbBehaviorRole.TOOL_EXECUTOR -> ConnectionType.TOOL_EXECUTION
        OrbBehaviorRole.REASONING_MESH -> ConnectionType.AI_PROCESSING
        OrbBehaviorRole.ASSET_STUDIO -> ConnectionType.AI_PROCESSING
        OrbBehaviorRole.TASK_ORCHESTRATOR -> ConnectionType.TOOL_EXECUTION
        OrbBehaviorRole.VOICE_WAVEFORM, OrbBehaviorRole.PRIMARY_CORE -> ConnectionType.DATA_TRANSFER
    }
}
