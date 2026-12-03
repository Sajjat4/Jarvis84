package com.jarvis.assistant.automation

import com.jarvis.assistant.automation.accessibility.IntelligentMultiTouchEngine
import com.jarvis.assistant.automation.accessibility.IntelligentMultiTouchEngine.FingerStrokeSpec
import com.jarvis.assistant.automation.agent.AgentTaskEngine
import com.jarvis.assistant.automation.video.motion.VoiceEngineMode
import com.jarvis.assistant.automation.video.motion.assets.AutonomousAssetToolRegistry
import com.jarvis.assistant.automation.video.motion.assets.InMemoryAssetProviderStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AutomationReliabilityAndMultiTouchTest {

    @Before
    fun resetEngine() {
        AgentTaskEngine.resetForSession()
    }

    @Test
    fun sequentialMultiTaskRecoveryNeverFreezesAfterBlockedOrCompletedTasks() {
        val goals = listOf(
            "Open GitHub and check notifications",
            "Open Chrome and verify permissions list",
            "Search Android Accessibility docs",
            "Toggle Bluetooth and Wi-Fi switches",
            "Open Settings and check storage"
        )

        var previousGeneration = -1L
        goals.forEachIndexed { index, goal ->
            val context = AgentTaskEngine.begin(goal, "gemini-live-tools", forceNew = true)
            assertEquals(goal, context.originalGoal)
            assertFalse("Task #${index + 1} should never inherit cancelled state", context.cancellationRequested)
            assertTrue("Task #${index + 1} generation should monotonically increase", context.actionGeneration > previousGeneration)
            previousGeneration = context.actionGeneration

            when (index) {
                0 -> {
                    AgentTaskEngine.failCurrentStep("Temporary blocker", blocked = true)
                    AgentTaskEngine.setState(AgentTaskEngine.State.BLOCKED)
                }
                1 -> {
                    AgentTaskEngine.recordCompletionEvidence(
                        AgentTaskEngine.CompletionEvidence.VERIFIED_GOAL,
                        "Permissions verified"
                    )
                    AgentTaskEngine.finish(AgentTaskEngine.State.COMPLETED)
                }
                else -> {
                    AgentTaskEngine.recordVerifiedStep("click_ui_element", "Verified step $index", verified = true)
                    AgentTaskEngine.recordCompletionEvidence(
                        AgentTaskEngine.CompletionEvidence.VERIFIED_GOAL,
                        "Done $index"
                    )
                    AgentTaskEngine.finish(AgentTaskEngine.State.COMPLETED)
                }
            }
        }

        // Calling begin without forceNew after a BLOCKED task must still start cleanly instead of returning stale BLOCKED context
        val blocked = AgentTaskEngine.begin("Stuck dialog task", "gemini-live-tools", forceNew = true)
        AgentTaskEngine.setState(AgentTaskEngine.State.BLOCKED)
        val recovered = AgentTaskEngine.begin("Fresh follow-up task", "gemini-live-tools", forceNew = false)
        assertNotEquals(blocked.taskId, recovered.taskId)
        assertEquals("Fresh follow-up task", recovered.originalGoal)
        assertNotEquals(AgentTaskEngine.State.BLOCKED, recovered.status)
    }

    @Test
    fun allowVsNotAllowPhraseMatchingNeverConfusesNegativePermissionButtons() {
        assertTrue(IntelligentMultiTouchEngine.matchesActionPhrase("allow", "allow"))
        assertTrue(IntelligentMultiTouchEngine.matchesActionPhrase("while using the app", "allow"))
        assertFalse(
            "Positive 'allow' must NEVER match 'Not allow' or 'Don't allow'",
            IntelligentMultiTouchEngine.matchesActionPhrase("not allow", "allow")
        )
        assertFalse(
            "Positive 'allow' must NEVER match 'Don't allow'",
            IntelligentMultiTouchEngine.matchesActionPhrase("don't allow", "allow")
        )

        assertTrue(IntelligentMultiTouchEngine.matchesActionPhrase("not allow", "not allow"))
        assertTrue(IntelligentMultiTouchEngine.matchesActionPhrase("don't allow", "deny"))
        assertFalse(IntelligentMultiTouchEngine.matchesActionPhrase("allow", "deny"))
    }

    @Test
    fun fiveFingerNormalizedStrokesClampAndDetectSeparationAndStaggerOffsets() {
        val specs = listOf(
            FingerStrokeSpec(startX = -50, startY = 800, endX = 250, endY = 700, durationMs = 150L, label = "Joystick"),
            FingerStrokeSpec(startX = 850, startY = 820, durationMs = 90L, label = "Fire"),
            FingerStrokeSpec(startX = 900, startY = 620, durationMs = 90L, label = "Jump"),
            FingerStrokeSpec(startX = 720, startY = 780, durationMs = 90L, label = "Aim"),
            FingerStrokeSpec(startX = 1200, startY = 1200, durationMs = 90L, label = "Reload")
        )

        val strokes = IntelligentMultiTouchEngine.buildNormalizedStrokes(specs, screenWidth = 1080, screenHeight = 2400)
        assertEquals(5, strokes.size)
        assertTrue(strokes.all { it.startX in 4f..1076f && it.startY in 4f..2396f })
        assertTrue(strokes.all { it.endX in 4f..1076f && it.endY in 4f..2396f })
        assertFalse(IntelligentMultiTouchEngine.hasMinimumTouchSeparationIssue(strokes, minDistancePx = 56f))

        val closeStrokes = IntelligentMultiTouchEngine.buildNormalizedStrokes(
            listOf(
                FingerStrokeSpec(startX = 500, startY = 500),
                FingerStrokeSpec(startX = 510, startY = 505)
            ),
            screenWidth = 1080,
            screenHeight = 2400
        )
        assertTrue(IntelligentMultiTouchEngine.hasMinimumTouchSeparationIssue(closeStrokes, minDistancePx = 56f))

        val staggered = IntelligentMultiTouchEngine.assignStaggeredDelays(closeStrokes, staggerGapMs = 85L)
        assertEquals(0L, staggered[0].startDelayMs)
        assertEquals(85L, staggered[1].startDelayMs)
    }

    @Test
    fun voiceEngineModesAndRegistryExcludeElevenLabsWhilePreservingBuiltInAudio() {
        val modes = VoiceEngineMode.entries.map { it.name }
        assertFalse(modes.contains("ELEVENLABS_AI"))
        assertTrue(modes.contains("SYSTEM_NEURAL_TTS"))
        assertTrue(modes.contains("OPENROUTER_AI_VOICE"))
        assertTrue(modes.contains("SILENT_NO_VO"))

        val registry = AutonomousAssetToolRegistry(
            assetConfig = InMemoryAssetProviderStore(),
            openRouterConfigured = false
        )
        assertFalse(registry.listToolDefinitions().any { it.name.contains("elevenlabs", ignoreCase = true) })
        assertTrue(registry.listToolDefinitions().isNotEmpty())
    }
}
