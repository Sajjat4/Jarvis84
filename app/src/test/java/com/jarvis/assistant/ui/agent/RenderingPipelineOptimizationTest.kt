package com.jarvis.assistant.ui.agent

import android.view.View
import com.jarvis.assistant.automation.knowledge.LivingOrbState
import com.jarvis.assistant.automation.session.AvatarState
import com.jarvis.assistant.ui.grok.GrokBotDrawingEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RenderingPipelineOptimizationTest {

    @Test
    fun dynamicOverlayAvatar_switchesHardwareLayerBasedOnStaticPreviewMode() {
        assertEquals(View.LAYER_TYPE_HARDWARE, DynamicOverlayAvatarView.resolveTargetLayerType(staticPreview = false))
        assertEquals(View.LAYER_TYPE_NONE, DynamicOverlayAvatarView.resolveTargetLayerType(staticPreview = true))
    }

    @Test
    fun dynamicOverlayAvatar_audioSmoothingHasFasterAttackThanDecayAndRemainsBounded() {
        val attacked = DynamicOverlayAvatarView.integrateSmoothedAudio(current = 0.0f, target = 1.0f, dt = 1f / 60f)
        val decayed = DynamicOverlayAvatarView.integrateSmoothedAudio(current = 1.0f, target = 0.0f, dt = 1f / 60f)

        val attackDelta = attacked - 0.0f
        val decayDelta = 1.0f - decayed

        assertTrue("Attack should respond faster than decay ($attackDelta vs $decayDelta)", attackDelta > decayDelta)
        assertTrue(attacked in 0f..1f)
        assertTrue(decayed in 0f..1f)
    }

    @Test
    fun particleOrbSimulation_interpolatesSmoothlyAcrossHighFrequencyVoiceFrames() {
        val sim = ParticleOrbSimulation()
        val initialYaw = sim.orbYaw
        val initialPhase = sim.wavePhase

        assertTrue(sim.setOrbState(LivingOrbState.SPEAKING))
        assertEquals(0f, sim.rippleProgress, 0.0001f)

        sim.updateAudioSpectrum(amp = 0.92f, bass = 0.84f, high = 0.76f)
        sim.addSpinBoost(0.5f)

        // Simulate 90 frames at 60 FPS
        repeat(90) {
            sim.step(1f / 60f)
        }

        val speakingSpec = ParticleOrbStateSpec.forState(LivingOrbState.SPEAKING)
        assertEquals(speakingSpec.particleDensity, sim.curDensity, 0.02f)
        assertEquals(speakingSpec.glowIntensity, sim.curGlow, 0.02f)
        assertEquals(speakingSpec.deformationAmp, sim.curDeform, 0.02f)
        assertTrue(sim.smoothedAudio > 0.85f)
        assertTrue(sim.smoothedBass > 0.78f)
        assertTrue(sim.smoothedHigh > 0.70f)
        assertTrue(sim.orbYaw > initialYaw + 0.5f)
        assertTrue(sim.wavePhase > initialPhase)
        assertEquals(1f, sim.rippleProgress, 0.0001f)
    }

    @Test
    fun particleOrbSimulation_reduceMotionFreezesRotationWaveAndConsumesSpinBoost() {
        val sim = ParticleOrbSimulation()
        sim.reduceMotion = true
        val startYaw = sim.orbYaw
        val startPhase = sim.wavePhase

        sim.setOrbState(LivingOrbState.LISTENING)
        sim.addSpinBoost(1.25f)
        sim.updateAudioSpectrum(amp = 0.8f, bass = 0.6f, high = 0.5f)

        repeat(30) {
            sim.step(1f / 60f)
        }

        assertEquals(startYaw, sim.orbYaw, 0.0001f)
        assertEquals(startPhase, sim.wavePhase, 0.0001f)
        assertTrue("Audio smoothing still updates while motion is reduced", sim.smoothedAudio > 0.5f)
        // Redundant state transition returns false
        assertFalse(sim.setOrbState(LivingOrbState.LISTENING))
    }

    @Test
    fun particleOrbSimulation_precomputesNormalizedFibonacciSphereWithoutNaN() {
        val sim = ParticleOrbSimulation()
        for (i in 0 until ParticleOrbSimulation.TOTAL_PARTICLES) {
            val lenSq = sim.baseX[i] * sim.baseX[i] + sim.baseY[i] * sim.baseY[i] + sim.baseZ[i] * sim.baseZ[i]
            assertFalse(lenSq.isNaN())
            assertEquals(1f, lenSq, 0.001f)
            assertTrue(sim.baseRadius[i] > 0.3f)
        }
        for (s in 0 until ParticleOrbSimulation.SPARK_COUNT) {
            val lenSq = sim.sparkX[s] * sim.sparkX[s] + sim.sparkY[s] * sim.sparkY[s] + sim.sparkZ[s] * sim.sparkZ[s]
            assertFalse(lenSq.isNaN())
            assertEquals(1f, lenSq, 0.001f)
        }
    }

    @Test
    fun particleOrbSimulation_bitwiseRgbBlendingPreservesFullAlphaAndInterpolatesChannels() {
        val c1 = 0xFF000000.toInt()
        val c2 = 0xFFFFFFFF.toInt()
        val mid = ParticleOrbSimulation.blendRgb(c1, c2, 0.5f)
        val r = (mid ushr 16) and 0xFF
        val g = (mid ushr 8) and 0xFF
        val b = mid and 0xFF
        val a = (mid ushr 24) and 0xFF

        assertEquals(255, a)
        assertEquals(127, r)
        assertEquals(127, g)
        assertEquals(127, b)

        val translucent = ParticleOrbSimulation.withAlpha(0xFF38BDF8.toInt(), 128)
        assertEquals(0x8038BDF8.toInt(), translucent)
    }

    @Test
    fun grokAndMetaMuseKeyframeEvaluationRemainsStableAcrossBurstFrames() {
        val themes = listOf("", "Blue", "Purple", "Green", "Pink", "Orange")
        val states = listOf(AvatarState.IDLE, AvatarState.LISTENING, AvatarState.THINKING, AvatarState.SPEAKING, AvatarState.SUCCESS, AvatarState.FAILED)
        for (theme in themes) {
            for (state in states) {
                val palette = GrokBotDrawingEngine.resolveColorThemePalette(
                    colorTheme = theme,
                    fallbackPrimary = 0xFF00F0FF.toInt(),
                    fallbackSecondary = 0xFF9D00FF.toInt(),
                    state = state
                )
                assertTrue(palette.primaryColor != 0)
                assertTrue(palette.secondaryColor != 0)
                val kf = GrokBotDrawingEngine.evaluateRoboticKeyframes(animTimeSec = 2.4f, state = state, audioLevel = 0.85f)
                assertFalse(kf.nodOffsetRatio.isNaN())
                assertFalse(kf.tiltDeg.isNaN())
                assertFalse(kf.scanOffsetRatio.isNaN())
                assertFalse(kf.spinDeg.isNaN())
            }
        }
    }
}
