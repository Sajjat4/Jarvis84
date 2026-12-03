package com.jarvis.assistant.data.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiLiveModelsTest {

    @Test
    fun freeLiveModelsListContainsAllFiveExactModels() {
        assertEquals(5, GeminiConstants.FREE_LIVE_MODELS.size)
        assertTrue(GeminiConstants.MODEL_3_1_FLASH in GeminiConstants.FREE_LIVE_MODELS)
        assertTrue(GeminiConstants.MODEL_2_5_FLASH_NATIVE_AUDIO_DEC in GeminiConstants.FREE_LIVE_MODELS)
        assertTrue(GeminiConstants.MODEL_2_5_FLASH_NATIVE_AUDIO_SEP in GeminiConstants.FREE_LIVE_MODELS)
        assertTrue(GeminiConstants.MODEL_2_0_FLASH_LIVE in GeminiConstants.FREE_LIVE_MODELS)
        assertTrue(GeminiConstants.MODEL_2_0_FLASH_EXP in GeminiConstants.FREE_LIVE_MODELS)
    }

    @Test
    fun resolveExactModelPreservesEverySelectedModelOneToOne() {
        GeminiConstants.FREE_LIVE_MODELS.forEach { exact ->
            assertEquals(exact, GeminiConstants.resolveExactModel(exact))
            assertEquals(exact, GeminiConstants.resolveExactModel(exact.removePrefix("models/")))
        }
        assertEquals(GeminiConstants.DEFAULT_MODEL, GeminiConstants.resolveExactModel(""))
        assertEquals(GeminiConstants.MODEL_3_1_FLASH, GeminiConstants.resolveExactModel(GeminiConstants.MODEL_3_8_LIVE))
    }
}
