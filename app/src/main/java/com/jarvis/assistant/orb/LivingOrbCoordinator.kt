package com.jarvis.assistant.orb

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import com.jarvis.assistant.data.model.ConversationState
import com.jarvis.assistant.data.preferences.AppPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

interface LivingOrbPersistence {
    fun loadSettings(): OrbSettingsSnapshot
    fun saveSettings(snapshot: OrbSettingsSnapshot)
    fun loadPinnedSatellites(): List<String>
    fun savePinnedSatellites(ids: List<String>)
    fun loadFavorites(): Set<String>
    fun saveFavorites(ids: Set<String>)
    fun loadCustomizations(): Map<String, OrbCustomization>
    fun saveCustomizations(map: Map<String, OrbCustomization>)
    fun loadSelectedCombinationId(): String?
    fun saveSelectedCombinationId(id: String?)
}

class InMemoryLivingOrbPersistence : LivingOrbPersistence {
    var settings = OrbSettingsSnapshot()
    var pinnedSatellites: List<String> = listOf("orb_21_memory_node", "orb_23_tool_agent_node")
    var favorites: Set<String> = setOf("orb_01_classic_blue_pulse", "orb_18_neural_mesh", "orb_20_knowledge_core")
    var customizations: Map<String, OrbCustomization> = emptyMap()
    var combinationId: String? = null

    override fun loadSettings() = settings
    override fun saveSettings(snapshot: OrbSettingsSnapshot) { settings = snapshot }
    override fun loadPinnedSatellites() = pinnedSatellites
    override fun savePinnedSatellites(ids: List<String>) { pinnedSatellites = ids }
    override fun loadFavorites() = favorites
    override fun saveFavorites(ids: Set<String>) { favorites = ids }
    override fun loadCustomizations() = customizations
    override fun saveCustomizations(map: Map<String, OrbCustomization>) { customizations = map }
    override fun loadSelectedCombinationId() = combinationId
    override fun saveSelectedCombinationId(id: String?) { combinationId = id }
}

class PrefsLivingOrbPersistence(private val prefs: AppPreferences) : LivingOrbPersistence {
    private val gson get() = com.jarvis.assistant.util.GsonProvider.shared

    override fun loadSettings(): OrbSettingsSnapshot = OrbSettingsSnapshot(
        mainOrbId = prefs.livingOrbMainId,
        autoOrchestrateSatellites = prefs.isLivingOrbAutoOrchestrate,
        qualityLevel = OrbQualityLevel.fromId(prefs.livingOrbQuality),
        particleDensity = prefs.livingOrbParticleDensity,
        rotationSpeed = prefs.livingOrbRotationSpeed,
        pulseSpeed = prefs.livingOrbPulseSpeed,
        glowIntensity = prefs.livingOrbGlowIntensity,
        animationSmoothness = prefs.livingOrbSmoothness,
        showConnections = prefs.isLivingOrbShowConnections,
        maxVisibleSatellites = prefs.livingOrbSatelliteCount,
        audioReactivityEnabled = prefs.isLivingOrbAudioReactivityEnabled,
        backgroundEffectsEnabled = prefs.isLivingOrbBackgroundEffectsEnabled,
        batterySaverMode = prefs.isLivingOrbBatterySaverEnabled,
        livingOrbBackgroundOverlay = prefs.isLivingOrbOverlayEnabled
    )

    override fun saveSettings(snapshot: OrbSettingsSnapshot) {
        prefs.livingOrbMainId = snapshot.mainOrbId
        prefs.isLivingOrbAutoOrchestrate = snapshot.autoOrchestrateSatellites
        prefs.livingOrbQuality = snapshot.qualityLevel.id
        prefs.livingOrbParticleDensity = snapshot.particleDensity
        prefs.livingOrbRotationSpeed = snapshot.rotationSpeed
        prefs.livingOrbPulseSpeed = snapshot.pulseSpeed
        prefs.livingOrbGlowIntensity = snapshot.glowIntensity
        prefs.livingOrbSmoothness = snapshot.animationSmoothness
        prefs.isLivingOrbShowConnections = snapshot.showConnections
        prefs.livingOrbSatelliteCount = snapshot.maxVisibleSatellites
        prefs.isLivingOrbAudioReactivityEnabled = snapshot.audioReactivityEnabled
        prefs.isLivingOrbBackgroundEffectsEnabled = snapshot.backgroundEffectsEnabled
        prefs.isLivingOrbBatterySaverEnabled = snapshot.batterySaverMode
        prefs.isLivingOrbOverlayEnabled = snapshot.livingOrbBackgroundOverlay
    }

    override fun loadPinnedSatellites(): List<String> = try {
        val type = object : TypeToken<List<String>>() {}.type
        gson.fromJson<List<String>>(prefs.livingOrbPinnedSatellitesJson, type).orEmpty()
    } catch (_: Exception) {
        emptyList()
    }

    override fun savePinnedSatellites(ids: List<String>) {
        prefs.livingOrbPinnedSatellitesJson = gson.toJson(ids.distinct())
    }

    override fun loadFavorites(): Set<String> = try {
        val type = object : TypeToken<Set<String>>() {}.type
        gson.fromJson<Set<String>>(prefs.livingOrbFavoritesJson, type).orEmpty()
    } catch (_: Exception) {
        emptySet()
    }

    override fun saveFavorites(ids: Set<String>) {
        prefs.livingOrbFavoritesJson = gson.toJson(ids)
    }

    override fun loadCustomizations(): Map<String, OrbCustomization> = try {
        val type = object : TypeToken<Map<String, OrbCustomization>>() {}.type
        gson.fromJson<Map<String, OrbCustomization>>(prefs.livingOrbCustomizationsJson, type).orEmpty()
    } catch (_: Exception) {
        emptyMap()
    }

    override fun saveCustomizations(map: Map<String, OrbCustomization>) {
        prefs.livingOrbCustomizationsJson = gson.toJson(map)
    }

    override fun loadSelectedCombinationId(): String? = prefs.livingOrbSelectedCombinationId

    override fun saveSelectedCombinationId(id: String?) {
        prefs.livingOrbSelectedCombinationId = id
    }
}

/**
 * Central coordinator for the Living Orb Intelligence & Multi-Orb Visualization Engine.
 * Synchronizes Main Orb, active satellites, real Knowledge Graph sources, voice/audio state,
 * and persistent customization across both in-app Home UI and the background floating overlay.
 */
class LivingOrbController(
    private var persistence: LivingOrbPersistence = InMemoryLivingOrbPersistence(),
    val knowledgeGraph: KnowledgeGraphEngine = KnowledgeGraphEngine()
) {
    private val lock = Any()
    private var voiceState: LivingOrbVoiceState = LivingOrbVoiceState.IDLE
    private var settings: OrbSettingsSnapshot = persistence.loadSettings()
    private var pinnedSatellites: MutableList<String> = persistence.loadPinnedSatellites().toMutableList()
    private var favorites: MutableSet<String> = persistence.loadFavorites().toMutableSet()
    private var customizations: MutableMap<String, OrbCustomization> = persistence.loadCustomizations().toMutableMap()
    private var selectedCombinationId: String? = persistence.loadSelectedCombinationId()
    private var statusHeadline: String = "READY"
    private var activeTaskLabel: String = ""
    private var interruptPulseSeq: Long = 0L

    private val _stateFlow = MutableStateFlow(buildSnapshot())
    val stateFlow: StateFlow<LivingOrbRenderState> = _stateFlow.asStateFlow()

    fun attachPersistence(newPersistence: LivingOrbPersistence) {
        synchronized(lock) {
            persistence = newPersistence
            settings = newPersistence.loadSettings()
            pinnedSatellites = newPersistence.loadPinnedSatellites().toMutableList()
            favorites = newPersistence.loadFavorites().toMutableSet()
            customizations = newPersistence.loadCustomizations().toMutableMap()
            selectedCombinationId = newPersistence.loadSelectedCombinationId()
            publishLocked()
        }
    }

    fun setMainOrb(presetId: String) {
        val preset = OrbRegistry.findByIdOrNull(presetId) ?: return
        synchronized(lock) {
            pinnedSatellites.remove(preset.id)
            settings = settings.copy(mainOrbId = preset.id)
            selectedCombinationId = null
            persistence.saveSettings(settings)
            persistence.savePinnedSatellites(pinnedSatellites)
            persistence.saveSelectedCombinationId(null)
            publishLocked()
        }
    }

    fun addSatellite(presetId: String) {
        val preset = OrbRegistry.findByIdOrNull(presetId) ?: return
        synchronized(lock) {
            if (preset.id == settings.mainOrbId) return
            if (!pinnedSatellites.contains(preset.id)) {
                pinnedSatellites.add(preset.id)
                selectedCombinationId = null
                persistence.savePinnedSatellites(pinnedSatellites)
                persistence.saveSelectedCombinationId(null)
                publishLocked()
            }
        }
    }

    fun removeSatellite(presetId: String) {
        synchronized(lock) {
            if (pinnedSatellites.remove(presetId)) {
                selectedCombinationId = null
                persistence.savePinnedSatellites(pinnedSatellites)
                persistence.saveSelectedCombinationId(null)
                publishLocked()
            }
        }
    }

    fun reorderSatellites(orderedIds: List<String>) {
        synchronized(lock) {
            val valid = orderedIds.filter { it != settings.mainOrbId && OrbRegistry.findByIdOrNull(it) != null }.distinct()
            pinnedSatellites.clear()
            pinnedSatellites.addAll(valid)
            persistence.savePinnedSatellites(pinnedSatellites)
            publishLocked()
        }
    }

    fun applyCombinationPreset(comboId: String) {
        val combo = OrbRegistry.getCombinationById(comboId) ?: return
        synchronized(lock) {
            settings = settings.copy(mainOrbId = combo.mainOrbId)
            pinnedSatellites.clear()
            pinnedSatellites.addAll(combo.satelliteOrbIds.filter { it != combo.mainOrbId }.distinct())
            selectedCombinationId = combo.id
            persistence.saveSettings(settings)
            persistence.savePinnedSatellites(pinnedSatellites)
            persistence.saveSelectedCombinationId(combo.id)
            publishLocked()
        }
    }

    fun toggleFavorite(presetId: String) {
        if (OrbRegistry.findByIdOrNull(presetId) == null) return
        synchronized(lock) {
            if (!favorites.add(presetId)) {
                favorites.remove(presetId)
            }
            persistence.saveFavorites(favorites)
            publishLocked()
        }
    }

    fun updateOrbCustomization(presetId: String, customization: OrbCustomization) {
        if (OrbRegistry.findByIdOrNull(presetId) == null) return
        synchronized(lock) {
            customizations[presetId] = customization.normalized()
            persistence.saveCustomizations(customizations)
            publishLocked()
        }
    }

    fun resetOrbCustomization(presetId: String) {
        synchronized(lock) {
            if (customizations.remove(presetId) != null) {
                persistence.saveCustomizations(customizations)
                publishLocked()
            }
        }
    }

    fun updateSettings(transform: (OrbSettingsSnapshot) -> OrbSettingsSnapshot) {
        synchronized(lock) {
            settings = transform(settings).let {
                it.copy(
                    particleDensity = it.particleDensity.coerceIn(0.25f, 1.5f),
                    rotationSpeed = it.rotationSpeed.coerceIn(0.3f, 2.5f),
                    pulseSpeed = it.pulseSpeed.coerceIn(0.3f, 2.5f),
                    glowIntensity = it.glowIntensity.coerceIn(0.2f, 2.0f),
                    animationSmoothness = it.animationSmoothness.coerceIn(0.4f, 1.5f),
                    maxVisibleSatellites = it.maxVisibleSatellites.coerceIn(1, 4)
                )
            }
            persistence.saveSettings(settings)
            publishLocked()
        }
    }

    fun syncVoiceAndServiceState(
        isSessionOn: Boolean,
        isMuted: Boolean,
        isStandby: Boolean,
        conversationState: ConversationState,
        hasActiveTask: Boolean,
        taskLabel: String = "",
        hasError: Boolean = false
    ) {
        synchronized(lock) {
            val nextVoiceState = when {
                hasError -> LivingOrbVoiceState.ERROR
                hasActiveTask && conversationState == ConversationState.IDLE -> LivingOrbVoiceState.TOOL_ACTIVE
                !isSessionOn -> LivingOrbVoiceState.IDLE
                isMuted -> LivingOrbVoiceState.PAUSED
                isStandby -> LivingOrbVoiceState.IDLE
                conversationState == ConversationState.LISTENING -> LivingOrbVoiceState.LISTENING
                conversationState == ConversationState.ACKNOWLEDGING -> LivingOrbVoiceState.PROCESSING
                conversationState == ConversationState.THINKING -> LivingOrbVoiceState.THINKING
                conversationState == ConversationState.SPEAKING -> LivingOrbVoiceState.SPEAKING
                hasActiveTask -> LivingOrbVoiceState.PROCESSING
                else -> LivingOrbVoiceState.IDLE
            }
            val nextHeadline = when {
                hasError -> "ATTENTION"
                !isSessionOn -> "STANDBY"
                isMuted -> "MIC MUTED"
                isStandby -> "WAKE READY"
                conversationState == ConversationState.LISTENING -> "LISTENING"
                conversationState == ConversationState.ACKNOWLEDGING -> "ACKNOWLEDGING"
                conversationState == ConversationState.THINKING -> "THINKING"
                conversationState == ConversationState.SPEAKING -> "SPEAKING"
                hasActiveTask -> "EXECUTING"
                else -> "READY"
            }
            if (voiceState != nextVoiceState || statusHeadline != nextHeadline || activeTaskLabel != taskLabel) {
                voiceState = nextVoiceState
                statusHeadline = nextHeadline
                activeTaskLabel = taskLabel
                publishLocked()
            }
        }
    }

    fun notifyBargeInInterrupt(reason: String = "Voice interruption") {
        synchronized(lock) {
            interruptPulseSeq++
            voiceState = LivingOrbVoiceState.LISTENING
            statusHeadline = "INTERRUPTED"
            knowledgeGraph.upsertSource(
                name = "Live Voice Stream",
                type = SourceType.CURRENT_CONVERSATION,
                status = SourceStatus.CONNECTED,
                connectionType = ConnectionType.DATA_TRANSFER,
                connectionSummary = reason,
                relatedTask = activeTaskLabel,
                originMetadata = "Full-duplex VAD barge-in"
            )
            publishLocked()
        }
    }

    fun recordMemoryEvent(
        name: String,
        status: SourceStatus,
        summary: String,
        originMetadata: String = "Room Memory Core"
    ): KnowledgeSourceNode {
        val node = knowledgeGraph.upsertSource(
            name = name,
            type = SourceType.CONVERSATION_MEMORY,
            status = status,
            connectionType = ConnectionType.MEMORY_RETRIEVAL,
            connectionSummary = summary,
            relatedTask = activeTaskLabel,
            originMetadata = originMetadata
        )
        synchronized(lock) { publishLocked() }
        return node
    }

    fun recordConversationTurnSource(snippet: String, status: SourceStatus) {
        val clean = snippet.trim().take(48).ifBlank { "Live Conversation Turn" }
        knowledgeGraph.upsertSource(
            name = clean,
            type = SourceType.CURRENT_CONVERSATION,
            status = status,
            connectionType = ConnectionType.DATA_TRANSFER,
            connectionSummary = "Active spoken dialogue stream",
            relatedTask = activeTaskLabel,
            originMetadata = "Gemini Live Voice Session",
            explicitCanonicalKey = "current_conversation:active_turn"
        )
        synchronized(lock) { publishLocked() }
    }

    fun recordAiModelSession(modelName: String, status: SourceStatus, summary: String) {
        knowledgeGraph.upsertSource(
            name = modelName.removePrefix("models/"),
            type = SourceType.AI_MODEL,
            status = status,
            connectionType = when (status) {
                SourceStatus.FAILED -> ConnectionType.ERROR
                SourceStatus.COMPLETED -> ConnectionType.SUCCESS_COMPLETION
                else -> ConnectionType.AI_PROCESSING
            },
            connectionSummary = summary,
            relatedTask = activeTaskLabel,
            originMetadata = "Gemini Live WebSocket",
            explicitCanonicalKey = "ai_model:primary"
        )
        synchronized(lock) { publishLocked() }
    }

    fun recordWebSearchEvent(
        queryOrUrl: String,
        status: SourceStatus,
        summary: String
    ): KnowledgeSourceNode {
        val conn = when (status) {
            SourceStatus.FAILED -> ConnectionType.ERROR
            SourceStatus.COMPLETED -> ConnectionType.SUCCESS_COMPLETION
            else -> ConnectionType.WEB_SEARCH
        }
        val node = knowledgeGraph.upsertSource(
            name = queryOrUrl.take(44),
            type = SourceType.WEB_SEARCH_RESULT,
            status = status,
            connectionType = conn,
            connectionSummary = summary,
            relatedTask = activeTaskLabel,
            originMetadata = "Browser / Web Grounding"
        )
        synchronized(lock) { publishLocked() }
        return node
    }

    fun recordToolExecutionEvent(
        toolName: String,
        status: SourceStatus,
        summary: String,
        relatedTask: String = activeTaskLabel
    ): KnowledgeSourceNode {
        val conn = when (status) {
            SourceStatus.FAILED -> ConnectionType.ERROR
            SourceStatus.COMPLETED -> ConnectionType.SUCCESS_COMPLETION
            else -> ConnectionType.TOOL_EXECUTION
        }
        val node = knowledgeGraph.upsertSource(
            name = toolName,
            type = SourceType.EXTERNAL_TOOL,
            status = status,
            connectionType = conn,
            connectionSummary = summary,
            relatedTask = relatedTask,
            originMetadata = "JARVIS Automation Tooling"
        )
        synchronized(lock) { publishLocked() }
        return node
    }

    fun recordGeneratedAssetEvent(
        assetTitle: String,
        status: SourceStatus,
        summary: String
    ): KnowledgeSourceNode {
        val conn = when (status) {
            SourceStatus.FAILED -> ConnectionType.ERROR
            SourceStatus.COMPLETED -> ConnectionType.SUCCESS_COMPLETION
            else -> ConnectionType.AI_PROCESSING
        }
        val node = knowledgeGraph.upsertSource(
            name = assetTitle,
            type = SourceType.GENERATED_ASSET,
            status = status,
            connectionType = conn,
            connectionSummary = summary,
            relatedTask = activeTaskLabel,
            originMetadata = "JARVIS Studio Generator"
        )
        synchronized(lock) { publishLocked() }
        return node
    }

    fun recordActiveTaskSource(taskTitle: String, status: SourceStatus, summary: String) {
        val conn = when (status) {
            SourceStatus.FAILED -> ConnectionType.ERROR
            SourceStatus.COMPLETED -> ConnectionType.SUCCESS_COMPLETION
            else -> ConnectionType.TOOL_EXECUTION
        }
        knowledgeGraph.upsertSource(
            name = taskTitle.take(44),
            type = SourceType.ACTIVE_TASK,
            status = status,
            connectionType = conn,
            connectionSummary = summary,
            relatedTask = taskTitle,
            originMetadata = "Central Task Engine",
            explicitCanonicalKey = "active_task:current"
        )
        synchronized(lock) { publishLocked() }
    }

    fun pruneTransientSources() {
        knowledgeGraph.pruneTerminalSources()
        synchronized(lock) { publishLocked() }
    }

    fun getSourceById(sourceId: String): KnowledgeSourceNode? = knowledgeGraph.getSourceById(sourceId)

    fun refreshSnapshot() {
        synchronized(lock) {
            settings = persistence.loadSettings()
            publishLocked()
        }
    }

    private fun publishLocked() {
        _stateFlow.value = buildSnapshot()
    }

    private fun buildSnapshot(): LivingOrbRenderState {
        val mainPreset = OrbRegistry.getById(settings.mainOrbId)
        val mainCustom = customizations[mainPreset.id] ?: OrbCustomization()
        val (visibleSources, hiddenSources) = knowledgeGraph.getVisibleGraphSlice(maxVisibleNodes = 5)
        val allocation = SmartOrbOrchestrator.allocateSatellites(
            mainOrbId = mainPreset.id,
            voiceState = voiceState,
            userPinnedSatellites = pinnedSatellites,
            activeSources = visibleSources,
            autoOrchestrate = settings.autoOrchestrateSatellites,
            maxVisible = settings.maxVisibleSatellites
        )
        return LivingOrbRenderState(
            voiceState = voiceState,
            mainOrb = mainPreset,
            mainCustomization = mainCustom,
            visibleSatellites = allocation.visibleSatellites,
            hiddenSatelliteOverflowCount = allocation.overflowCount,
            activeSources = visibleSources,
            hiddenSourceOverflowCount = hiddenSources,
            settings = settings,
            statusHeadline = statusHeadline,
            activeTaskLabel = activeTaskLabel,
            interruptPulseSeq = interruptPulseSeq,
            favoriteOrbIds = favorites.toSet(),
            orbCustomizations = customizations.toMap(),
            selectedCombinationId = selectedCombinationId
        )
    }

    companion object {
        fun stateToJson(state: LivingOrbRenderState): JSONObject {
            val main = state.mainOrb
            val custom = state.mainCustomization
            val effectiveMainColor = custom.customPrimaryHex.ifBlank { main.visualSpec.primaryHex }
            val effectiveAccentColor = custom.customAccentHex.ifBlank { main.visualSpec.accentHex }

            return JSONObject().apply {
                put("voiceState", state.voiceState.id)
                put("statusHeadline", state.statusHeadline)
                put("activeTaskLabel", state.activeTaskLabel)
                put("interruptPulseSeq", state.interruptPulseSeq)
                put("hiddenSatelliteOverflow", state.hiddenSatelliteOverflowCount)
                put("hiddenSourceOverflow", state.hiddenSourceOverflowCount)

                put("mainOrb", JSONObject().apply {
                    put("id", main.id)
                    put("name", main.name)
                    put("mode", main.visualSpec.mode.id)
                    put("deepHex", main.visualSpec.deepHex)
                    put("primaryHex", effectiveMainColor)
                    put("accentHex", effectiveAccentColor)
                    put("secondaryHex", main.visualSpec.secondaryHex)
                    put("ringCount", main.visualSpec.ringCount)
                    put("deformationAmp", main.visualSpec.deformationAmp.toDouble())
                    put("rotationFactor", main.visualSpec.rotationFactor.toDouble())
                    put("additiveGlow", main.visualSpec.additiveGlow)
                    put("hasWireframe", main.visualSpec.hasWireframe)
                    put("hasMembrane", main.visualSpec.hasMembrane)
                    put("speedMult", custom.speedMultiplier.toDouble())
                    put("densityMult", custom.particleDensity.toDouble())
                    put("glowMult", custom.glowIntensity.toDouble())
                })

                val satArr = JSONArray()
                state.visibleSatellites.forEach { sat ->
                    val satPreset = OrbRegistry.getById(sat.presetId)
                    val satCustom = state.orbCustomizations[sat.presetId] ?: OrbCustomization()
                    satArr.put(JSONObject().apply {
                        put("id", sat.presetId)
                        put("label", sat.label)
                        put("role", sat.role.id)
                        put("mode", satPreset.visualSpec.mode.id)
                        put("deepHex", satPreset.visualSpec.deepHex)
                        put("primaryHex", satCustom.customPrimaryHex.ifBlank { satPreset.visualSpec.primaryHex })
                        put("accentHex", satCustom.customAccentHex.ifBlank { satPreset.visualSpec.accentHex })
                        put("secondaryHex", satPreset.visualSpec.secondaryHex)
                        put("hasWireframe", satPreset.visualSpec.hasWireframe)
                        put("connectionType", sat.connectionType.id)
                        put("connectionColor", sat.connectionType.colorHex)
                        put("linkedSourceId", sat.linkedSourceId ?: "")
                        put("isUserPinned", sat.isUserPinned)
                        put("intensity", sat.intensity.toDouble())
                    })
                }
                put("satellites", satArr)

                val srcArr = JSONArray()
                state.activeSources.forEach { src ->
                    srcArr.put(JSONObject().apply {
                        put("sourceId", src.sourceId)
                        put("name", src.name)
                        put("type", src.type.id)
                        put("typeLabel", src.type.displayName)
                        put("status", src.status.id)
                        put("statusLabel", src.status.displayName)
                        put("connectionType", src.connectionType.id)
                        put("connectionColor", src.connectionType.colorHex)
                        put("connectionSummary", src.connectionSummary)
                        put("relatedTask", src.relatedTask)
                    })
                }
                put("sources", srcArr)

                val effectiveQuality = if (state.settings.batterySaverMode) OrbQualityLevel.LOW else state.settings.qualityLevel
                put("settings", JSONObject().apply {
                    put("quality", effectiveQuality.id)
                    put("particleDensity", state.settings.particleDensity.toDouble())
                    put("rotationSpeed", state.settings.rotationSpeed.toDouble())
                    put("pulseSpeed", state.settings.pulseSpeed.toDouble())
                    put("glowIntensity", state.settings.glowIntensity.toDouble())
                    put("smoothness", state.settings.animationSmoothness.toDouble())
                    put("showConnections", state.settings.showConnections)
                    put("audioReactivity", state.settings.audioReactivityEnabled)
                    put("backgroundEffects", state.settings.backgroundEffectsEnabled)
                    put("batterySaver", state.settings.batterySaverMode)
                })
            }
        }
    }
}

object LivingOrbCoordinator {
    val controller = LivingOrbController()

    fun initialize(prefs: AppPreferences) {
        controller.attachPersistence(PrefsLivingOrbPersistence(prefs))
    }
}
