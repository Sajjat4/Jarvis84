package com.jarvis.assistant.ui.grok

import com.jarvis.assistant.automation.session.AvatarState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GrokBotDrawingEngineTest {

    @Test
    fun testGrokBotStateMapping() {
        assertEquals(
            GrokBotDrawingEngine.GrokBotState.IDLE,
            GrokBotDrawingEngine.GrokBotState.fromAvatarState(AvatarState.IDLE)
        )
        assertEquals(
            GrokBotDrawingEngine.GrokBotState.IDLE,
            GrokBotDrawingEngine.GrokBotState.fromAvatarState(AvatarState.PAUSED)
        )
        assertEquals(
            GrokBotDrawingEngine.GrokBotState.WORKING,
            GrokBotDrawingEngine.GrokBotState.fromAvatarState(AvatarState.THINKING)
        )
        assertEquals(
            GrokBotDrawingEngine.GrokBotState.WORKING,
            GrokBotDrawingEngine.GrokBotState.fromAvatarState(AvatarState.EXECUTING)
        )
        assertEquals(
            GrokBotDrawingEngine.GrokBotState.WORKING,
            GrokBotDrawingEngine.GrokBotState.fromAvatarState(AvatarState.CONNECTING)
        )
        assertEquals(
            GrokBotDrawingEngine.GrokBotState.SPEAKING,
            GrokBotDrawingEngine.GrokBotState.fromAvatarState(AvatarState.SPEAKING)
        )
        assertEquals(
            GrokBotDrawingEngine.GrokBotState.SPEAKING,
            GrokBotDrawingEngine.GrokBotState.fromAvatarState(AvatarState.LISTENING)
        )
    }

    @Test
    fun testPaletteCreation() {
        val idlePalette = GrokBotDrawingEngine.BotColorPalette(0x00F0FF, 0x9D00FF, 0x8000F0FF.toInt())
        assertNotNull(idlePalette)
        assertEquals(0x00F0FF, idlePalette.primaryColor)
        assertEquals(0x9D00FF, idlePalette.secondaryColor)
    }

    @Test
    fun testGrokFamilyStyles() {
        assertTrue(GrokBotDrawingEngine.isGrokFamilyStyle("Grok Bot"))
        assertTrue(GrokBotDrawingEngine.isGrokFamilyStyle("Grok Neko"))
        assertTrue(GrokBotDrawingEngine.isGrokFamilyStyle("Grok Chibi"))
        assertTrue(GrokBotDrawingEngine.isGrokFamilyStyle("Grok Astro"))
        assertTrue(GrokBotDrawingEngine.isGrokFamilyStyle("Grok Bunny"))
        assertTrue(GrokBotDrawingEngine.isGrokFamilyStyle("Grok Fox"))
        assertTrue(GrokBotDrawingEngine.isGrokFamilyStyle("Grok Panda"))
        assertTrue(GrokBotDrawingEngine.isGrokFamilyStyle("Grok Sparkle"))
        assertTrue(GrokBotDrawingEngine.isGrokFamilyStyle("Grok Nova"))
        assertTrue(GrokBotDrawingEngine.isGrokFamilyStyle("Grok Bubble"))
        assertTrue(GrokBotDrawingEngine.isGrokFamilyStyle("Grok Droid Cute"))

        assertFalse(GrokBotDrawingEngine.isGrokFamilyStyle("MetaMuse"))
        assertFalse(GrokBotDrawingEngine.isGrokFamilyStyle("Classic"))
        assertFalse(GrokBotDrawingEngine.isGrokFamilyStyle("Pixel"))
    }

    @Test
    fun testNormalizeDegrees360() {
        assertEquals(0f, GrokBotDrawingEngine.normalizeDegrees360(0f), 0.001f)
        assertEquals(0f, GrokBotDrawingEngine.normalizeDegrees360(360f), 0.001f)
        assertEquals(90f, GrokBotDrawingEngine.normalizeDegrees360(450f), 0.001f)
        assertEquals(270f, GrokBotDrawingEngine.normalizeDegrees360(-90f), 0.001f)
    }

    @Test
    fun testEvaluateRoboticKeyframes_nodTiltScanAndBounds() {
        val states = listOf(
            AvatarState.IDLE,
            AvatarState.LISTENING,
            AvatarState.THINKING,
            AvatarState.SPEAKING,
            AvatarState.SUCCESS,
            AvatarState.FAILED
        )
        for (state in states) {
            val k1 = GrokBotDrawingEngine.evaluateRoboticKeyframes(0.35f, state, audioLevel = 0.7f)
            val k2 = GrokBotDrawingEngine.evaluateRoboticKeyframes(1.15f, state, audioLevel = 0.7f)
            assertTrue(k1.nodOffsetRatio in -1f..1f)
            assertTrue(k1.tiltDeg in -25f..25f)
            assertTrue(k1.scanOffsetRatio in -1f..1f)
            assertTrue(k1.spinDeg in 0f..360f)
            // Motion evolves over time
            assertTrue(
                k1.nodOffsetRatio != k2.nodOffsetRatio ||
                    k1.tiltDeg != k2.tiltDeg ||
                    k1.scanOffsetRatio != k2.scanOffsetRatio
            )
        }
    }

    @Test
    fun testEvaluateRoboticKeyframes_manualAndPeriodic360Spin() {
        val midSpin = GrokBotDrawingEngine.evaluateRoboticKeyframes(
            animTimeSec = 3.0f,
            state = AvatarState.IDLE,
            manualSpinProgress = 0.5f
        )
        assertEquals(180f, midSpin.spinDeg, 0.5f)

        val noSpinWindow = GrokBotDrawingEngine.evaluateRoboticKeyframes(
            animTimeSec = 3.0f,
            state = AvatarState.IDLE,
            manualSpinProgress = 0f
        )
        assertEquals(0f, noSpinWindow.spinDeg, 0.001f)

        val periodicHalfway = GrokBotDrawingEngine.evaluateRoboticKeyframes(
            animTimeSec = 0.575f,
            state = AvatarState.IDLE,
            manualSpinProgress = 0f
        )
        assertEquals(180f, periodicHalfway.spinDeg, 0.5f)
    }

    @Test
    fun testEvaluateRoboticKeyframes_reduceMotionAttenuatesMotionAndDisablesPeriodicSpin() {
        val normal = GrokBotDrawingEngine.evaluateRoboticKeyframes(
            animTimeSec = 0.575f,
            state = AvatarState.THINKING,
            reduceMotion = false
        )
        val reduced = GrokBotDrawingEngine.evaluateRoboticKeyframes(
            animTimeSec = 0.575f,
            state = AvatarState.THINKING,
            reduceMotion = true
        )
        assertTrue(normal.spinDeg > 0f)
        assertEquals(0f, reduced.spinDeg, 0.001f)
        assertTrue(kotlin.math.abs(reduced.tiltDeg) < kotlin.math.abs(normal.tiltDeg))
    }

    @Test
    fun testSemanticAlertPalettePreservation() {
        val failed = GrokBotDrawingEngine.resolveColorThemePalette(
            colorTheme = "Purple",
            fallbackPrimary = 0xFF00F0FF.toInt(),
            fallbackSecondary = 0xFF9D00FF.toInt(),
            state = AvatarState.FAILED
        )
        assertEquals(0xFFEF4444.toInt(), failed.primaryColor)

        val success = GrokBotDrawingEngine.resolveColorThemePalette(
            colorTheme = "Pink",
            fallbackPrimary = 0xFF00F0FF.toInt(),
            fallbackSecondary = 0xFF9D00FF.toInt(),
            state = AvatarState.SUCCESS
        )
        assertEquals(0xFF10B981.toInt(), success.primaryColor)

        val defaultIdle = GrokBotDrawingEngine.getPaletteForState(GrokBotDrawingEngine.GrokBotState.IDLE, "")
        assertEquals(0xFF00F0FF.toInt(), defaultIdle.primaryColor)
    }
}
