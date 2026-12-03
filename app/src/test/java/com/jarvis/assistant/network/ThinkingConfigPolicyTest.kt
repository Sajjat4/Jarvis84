package com.jarvis.assistant.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThinkingConfigPolicyTest {

    @Test
    fun `initialModeForModel selects thinking_level minimal for Gemini 3 and thinking_budget 0 for 2_5`() {
        assertEquals(
            ThinkingConfigPolicy.Mode.THINKING_LEVEL_MINIMAL,
            ThinkingConfigPolicy.initialModeForModel("models/gemini-3.1-flash-live-preview")
        )
        assertEquals(
            ThinkingConfigPolicy.Mode.THINKING_BUDGET_ZERO,
            ThinkingConfigPolicy.initialModeForModel("models/gemini-2.5-flash-native-audio-preview-12-2025")
        )
        assertEquals(
            ThinkingConfigPolicy.Mode.NONE,
            ThinkingConfigPolicy.initialModeForModel("models/gemini-2.0-flash-live-001")
        )
    }

    @Test
    fun `nextFallbackOn1008 steps down cleanly when server rejects thinking field`() {
        assertEquals(
            ThinkingConfigPolicy.Mode.THINKING_BUDGET_ZERO,
            ThinkingConfigPolicy.nextFallbackOn1008(
                ThinkingConfigPolicy.Mode.THINKING_LEVEL_MINIMAL,
                "Invalid JSON payload received. Unknown name \"thinking_level\""
            )
        )
        assertEquals(
            ThinkingConfigPolicy.Mode.NONE,
            ThinkingConfigPolicy.nextFallbackOn1008(
                ThinkingConfigPolicy.Mode.THINKING_BUDGET_ZERO,
                "Unknown field thinking_budget"
            )
        )
        assertNull(
            ThinkingConfigPolicy.nextFallbackOn1008(
                ThinkingConfigPolicy.Mode.NONE,
                "Some other error"
            )
        )
        assertNull(
            ThinkingConfigPolicy.nextFallbackOn1008(
                ThinkingConfigPolicy.Mode.THINKING_LEVEL_MINIMAL,
                "Unrelated permission error"
            )
        )
    }

    @Test
    fun `buildThinkingConfigFields emits exact protocol fields`() {
        val minimal = ThinkingConfigPolicy.buildThinkingConfigFields(ThinkingConfigPolicy.Mode.THINKING_LEVEL_MINIMAL)
        assertEquals(mapOf("thinking_level" to "minimal"), minimal)

        val zeroBudget = ThinkingConfigPolicy.buildThinkingConfigFields(ThinkingConfigPolicy.Mode.THINKING_BUDGET_ZERO)
        assertEquals(mapOf("thinking_budget" to 0), zeroBudget)

        assertNull(ThinkingConfigPolicy.buildThinkingConfigFields(ThinkingConfigPolicy.Mode.NONE))
    }
}
