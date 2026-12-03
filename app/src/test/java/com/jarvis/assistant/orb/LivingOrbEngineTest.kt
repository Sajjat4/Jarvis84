package com.jarvis.assistant.orb

import com.jarvis.assistant.data.model.ConversationState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LivingOrbEngineTest {

    @Test
    fun registryContainsAll27UniquePresetsAcrossAll6CategoriesAnd8ValidCombinations() {
        assertEquals(27, OrbRegistry.presets.size)
        assertEquals(27, OrbRegistry.presets.map { it.id }.distinct().size)
        assertEquals(27, OrbRegistry.presets.map { it.code }.distinct().size)

        val representedCategories = OrbRegistry.presets.map { it.category }.toSet()
        assertEquals(OrbCategory.values().toSet(), representedCategories)

        assertEquals(8, OrbRegistry.combinations.size)
        OrbRegistry.combinations.forEach { combo ->
            assertNotNull("Missing main orb for ${combo.id}", OrbRegistry.findByIdOrNull(combo.mainOrbId))
            assertTrue(combo.satelliteOrbIds.isNotEmpty())
            combo.satelliteOrbIds.forEach { satId ->
                assertNotNull("Missing satellite $satId in ${combo.id}", OrbRegistry.findByIdOrNull(satId))
                assertFalse("Combo ${combo.id} repeats main orb as satellite", satId == combo.mainOrbId)
            }
        }
    }

    @Test
    fun filterPresetsSupportsTabsSearchAndFavorites() {
        val favs = setOf("orb_18_neural_mesh", "orb_27_living_galaxy")
        val favMatches = OrbRegistry.filterPresets(OrbFilterTab.FAVORITES, "", favs)
        assertEquals(2, favMatches.size)

        val galaxySearch = OrbRegistry.filterPresets(OrbFilterTab.ALL, "galaxy", emptySet())
        assertTrue(galaxySearch.any { it.id == "orb_27_living_galaxy" })

        val knowledgeTab = OrbRegistry.filterPresets(OrbFilterTab.KNOWLEDGE_GRAPH, "", emptySet())
        assertTrue(knowledgeTab.isNotEmpty())
        assertTrue(knowledgeTab.any { it.category == OrbCategory.AI_KNOWLEDGE_SYSTEM || "knowledge_graph" in it.filterTags })
    }

    @Test
    fun knowledgeGraphDeduplicatesCanonicalSourcesAndPrunesCompleted() {
        var fakeClock = 10_000L
        val graph = KnowledgeGraphEngine()

        val first = graph.upsertSource(
            name = "Search Weather",
            type = SourceType.WEB_SEARCH_RESULT,
            status = SourceStatus.RETRIEVING,
            connectionType = ConnectionType.WEB_SEARCH,
            connectionSummary = "Fetching forecast",
            relatedTask = "Weather",
            originMetadata = "Web",
            nowMs = fakeClock
        )
        fakeClock += 500L
        val updated = graph.upsertSource(
            name = "Search Weather",
            type = SourceType.WEB_SEARCH_RESULT,
            status = SourceStatus.COMPLETED,
            connectionType = ConnectionType.SUCCESS_COMPLETION,
            connectionSummary = "Done",
            relatedTask = "Weather",
            originMetadata = "Web",
            nowMs = fakeClock
        )

        assertEquals(first.sourceId, updated.sourceId)
        assertEquals(1, graph.getAllSources().size)
        assertEquals(SourceStatus.COMPLETED, graph.getAllSources().first().status)

        fakeClock += 35_000L
        val (visibleAfterTtl, overflowAfterTtl) = graph.getVisibleGraphSlice(nowMs = fakeClock)
        assertTrue(visibleAfterTtl.isEmpty())
        assertEquals(0, overflowAfterTtl)
    }

    @Test
    fun smartOrchestratorEnforcesMaxFourSatellitesAndComputesOverflow() {
        val sources = listOf(
            KnowledgeSourceNode(
                sourceId = "s1",
                canonicalKey = "web:query",
                name = "Quantum News",
                type = SourceType.WEB_SEARCH_RESULT,
                status = SourceStatus.RETRIEVING,
                connectionType = ConnectionType.WEB_SEARCH,
                connectionSummary = "Searching",
                relatedTask = "Research",
                originMetadata = "Browser"
            ),
            KnowledgeSourceNode(
                sourceId = "s2",
                canonicalKey = "mem:facts",
                name = "User Facts",
                type = SourceType.CONVERSATION_MEMORY,
                status = SourceStatus.CONNECTED,
                connectionType = ConnectionType.MEMORY_RETRIEVAL,
                connectionSummary = "Recalled",
                relatedTask = "Chat",
                originMetadata = "Room"
            )
        )

        val result = SmartOrbOrchestrator.allocateSatellites(
            mainOrbId = "orb_01_classic_blue_pulse",
            voiceState = LivingOrbVoiceState.SPEAKING,
            userPinnedSatellites = listOf(
                "orb_02_emerald_teal_core",
                "orb_03_amber_gold_flare",
                "orb_04_coral_crimson_pulse",
                "orb_01_classic_blue_pulse", // Should be filtered out since it is the Main Orb
                "orb_05_cosmic_violet_cloud",
                "orb_14_blue_indigo_sphere"
            ),
            activeSources = sources,
            autoOrchestrate = true,
            maxVisible = 4
        )

        assertEquals(4, result.visibleSatellites.size)
        assertFalse(result.visibleSatellites.any { it.presetId == "orb_01_classic_blue_pulse" })
        assertTrue(result.overflowCount >= 2)
    }

    @Test
    fun controllerPersistsAndRestoresStateOverlayToggleReorderingAndCustomizations() {
        val persistence = InMemoryLivingOrbPersistence()
        val controller = LivingOrbController(persistence = persistence)

        controller.applyCombinationPreset("combo_knowledge_explorer")
        controller.updateOrbCustomization(
            "orb_20_knowledge_core",
            OrbCustomization(
                speedMultiplier = 1.4f,
                particleDensity = 1.2f,
                glowIntensity = 1.5f,
                customPrimaryHex = "#10B981",
                customAccentHex = "#5EEAD4"
            )
        )
        controller.toggleFavorite("orb_27_living_galaxy")
        controller.updateSettings {
            it.copy(
                qualityLevel = OrbQualityLevel.HIGH,
                livingOrbBackgroundOverlay = false,
                batterySaverMode = true
            )
        }
        controller.reorderSatellites(listOf("orb_21_memory_node", "orb_26_cosmic_web", "orb_22_web_search_node"))
        controller.syncVoiceAndServiceState(
            isSessionOn = true,
            isMuted = false,
            isStandby = false,
            conversationState = ConversationState.LISTENING,
            hasActiveTask = false
        )

        val restoredController = LivingOrbController(persistence = persistence)
        val restored = restoredController.stateFlow.value
        assertEquals("orb_20_knowledge_core", restored.mainOrb.id)
        assertEquals(OrbQualityLevel.HIGH, restored.settings.qualityLevel)
        assertFalse(restored.settings.livingOrbBackgroundOverlay)
        assertTrue(restored.settings.batterySaverMode)
        assertTrue("orb_27_living_galaxy" in restored.favoriteOrbIds)
        assertEquals("#10B981", restored.mainCustomization.customPrimaryHex)
        assertEquals("orb_21_memory_node", restored.visibleSatellites.first().presetId)
    }

    @Test
    fun controllerSynchronizesBackgroundOrbVoiceStatesAndBargeInInterrupts() {
        LivingOrbCoordinator.controller.syncVoiceAndServiceState(
            isSessionOn = true,
            isMuted = false,
            isStandby = false,
            conversationState = ConversationState.LISTENING,
            hasActiveTask = false
        )
        assertEquals(LivingOrbVoiceState.LISTENING, LivingOrbCoordinator.controller.stateFlow.value.voiceState)

        LivingOrbCoordinator.controller.syncVoiceAndServiceState(
            isSessionOn = true,
            isMuted = false,
            isStandby = false,
            conversationState = ConversationState.THINKING,
            hasActiveTask = true,
            taskLabel = "Opening settings"
        )
        assertEquals(LivingOrbVoiceState.THINKING, LivingOrbCoordinator.controller.stateFlow.value.voiceState)
        assertEquals("Opening settings", LivingOrbCoordinator.controller.stateFlow.value.activeTaskLabel)

        val prevInterruptSeq = LivingOrbCoordinator.controller.stateFlow.value.interruptPulseSeq
        LivingOrbCoordinator.controller.notifyBargeInInterrupt("User spoke over assistant")
        val afterInterrupt = LivingOrbCoordinator.controller.stateFlow.value
        assertEquals(LivingOrbVoiceState.LISTENING, afterInterrupt.voiceState)
        assertEquals("INTERRUPTED", afterInterrupt.statusHeadline)
        assertTrue(afterInterrupt.interruptPulseSeq > prevInterruptSeq)

        LivingOrbCoordinator.controller.syncVoiceAndServiceState(
            isSessionOn = false,
            isMuted = false,
            isStandby = false,
            conversationState = ConversationState.IDLE,
            hasActiveTask = false
        )
        assertEquals(LivingOrbVoiceState.IDLE, LivingOrbCoordinator.controller.stateFlow.value.voiceState)
    }
}
