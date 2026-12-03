package com.jarvis.assistant.ui.agent

import com.jarvis.assistant.automation.knowledge.LivingOrbState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ParticleOrbStateSpecTest {

    @Test
    fun allLivingStatesProduceBoundedAndDynamicParticleProfiles() {
        val specs = LivingOrbState.values().map { ParticleOrbStateSpec.forState(it) }

        specs.forEach { spec ->
            assertTrue("${spec.state} density out of range", spec.particleDensity in 0.1f..1.0f)
            assertTrue("${spec.state} glow out of range", spec.glowIntensity in 0.1f..1.5f)
            assertTrue("${spec.state} deformation out of range", spec.deformationAmp in 0.005f..0.35f)
            assertTrue("${spec.state} rotationSpeed must be positive", spec.rotationSpeed > 0f)
            assertTrue("${spec.state} waveSpeed must be positive", spec.waveSpeed > 0f)
            assertNotEquals(0, spec.primaryColor)
            assertNotEquals(0, spec.secondaryColor)
            assertNotEquals(0, spec.accentGoldColor)
        }
    }

    @Test
    fun stateTransitionsEscalateDensityGlowAndWaveDeformationFromIdleToSpeaking() {
        val paused = ParticleOrbStateSpec.forState(LivingOrbState.PAUSED)
        val idle = ParticleOrbStateSpec.forState(LivingOrbState.IDLE)
        val listening = ParticleOrbStateSpec.forState(LivingOrbState.LISTENING)
        val processing = ParticleOrbStateSpec.forState(LivingOrbState.PROCESSING)
        val speaking = ParticleOrbStateSpec.forState(LivingOrbState.SPEAKING)

        assertTrue(paused.particleDensity < idle.particleDensity)
        assertTrue(idle.particleDensity < listening.particleDensity)
        assertTrue(listening.particleDensity < processing.particleDensity)
        assertTrue(processing.particleDensity <= speaking.particleDensity)

        assertTrue(idle.glowIntensity < listening.glowIntensity)
        assertTrue(listening.glowIntensity < processing.glowIntensity)
        assertTrue(processing.glowIntensity < speaking.glowIntensity)

        assertTrue(idle.deformationAmp < listening.deformationAmp)
        assertTrue(listening.deformationAmp < processing.deformationAmp)
        assertTrue(processing.deformationAmp < speaking.deformationAmp)

        assertEquals(LivingOrbState.SPEAKING, speaking.state)
        assertEquals(1.0f, speaking.particleDensity, 0.0001f)
    }
}
