package com.jarvis.assistant.vision

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UiGroundingTokenBoundaryTest {

    private val groundingEngine = UiGroundingEngine()

    @Test
    fun shortQueryGetDoesNotMatchPageTranslatedOrWidget() {
        assertFalse(groundingEngine.matchesTokenBoundary("page translated to bangla", "get"))
        assertFalse(groundingEngine.matchesTokenBoundary("pagetranslatedtobangla", "get"))
        assertFalse(groundingEngine.matchesTokenBoundary("widgets", "get"))

        assertTrue(groundingEngine.matchesTokenBoundary("get", "get"))
        assertTrue(groundingEngine.matchesTokenBoundary("get started", "get"))
        assertTrue(groundingEngine.matchesTokenBoundary("get now!", "get"))
    }
}
