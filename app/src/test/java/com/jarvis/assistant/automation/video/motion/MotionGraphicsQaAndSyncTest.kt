package com.jarvis.assistant.automation.video.motion

import com.jarvis.assistant.automation.video.motion.ai.MotionGraphicsAIManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MotionGraphicsQaAndSyncTest {

    @Test
    fun `storyboard duration reconciles exactly to requested 30s 60s and 90s targets`() {
        listOf(30, 60, 90).forEach { targetSec ->
            val scenes = mutableListOf(
                StoryboardScene("scene_01", 0, "HOOK", "Hook", 0L, 4000L, 4000L, "Opening hook", "Hook", "Sub", "ROCKET"),
                StoryboardScene("scene_02", 1, "PROBLEM", "Problem", 4000L, 9000L, 5000L, "Problem overview", "Problem", "Sub", "CHART"),
                StoryboardScene("scene_03", 2, "SOLUTION", "Solution", 9000L, 15000L, 6000L, "Core solution", "Solution", "Sub", "BRAIN"),
                StoryboardScene("scene_04", 3, "CTA", "CTA", 15000L, 19000L, 4000L, "Closing call", "CTA", "Sub", "STAR")
            )

            MotionGraphicsAIManager.reconcileSceneDurations(scenes, targetSec * 1000L)

            val totalMs = scenes.sumOf { it.durationMs }
            assertEquals("Total duration mismatch for ${targetSec}s", targetSec * 1000L, totalMs)

            // Verify gapless contiguous scene startMs -> endMs timeline
            for (i in 0 until scenes.lastIndex) {
                assertEquals(scenes[i].endMs, scenes[i + 1].startMs)
            }
            assertEquals(0L, scenes.first().startMs)
            assertEquals(targetSec * 1000L, scenes.last().endMs)
        }
    }

    @Test
    fun `distinct video topics vary choreography presets rather than repeating identical templates`() {
        DynamicAnimationEngine.clearHistory()
        val scenes1 = mutableListOf(
            StoryboardScene("s1", 0, "HOOK", "Quantum Hook", 0L, 5000L, 5000L, "Quantum leaps", "QUANTUM", "Sub", "BRAIN"),
            StoryboardScene("s2", 1, "MAIN_POINT", "Qubits", 5000L, 10000L, 5000L, "Error correction", "QUBITS", "Sub", "CODE"),
            StoryboardScene("s3", 2, "CONCLUSION", "Future", 10000L, 15000L, 5000L, "Next decade", "FUTURE", "Sub", "ROCKET")
        )
        val scenes2 = mutableListOf(
            StoryboardScene("s1", 0, "HOOK", "Solar Data Hook", 0L, 5000L, 5000L, "Solar output up 240%", "240% SOLAR", "Sub", "GLOBE", visualLayoutStyle = VisualLayoutStyle.DATA_DASHBOARD),
            StoryboardScene("s2", 1, "MAIN_POINT", "Storage Stats", 5000L, 10000L, 5000L, "Battery efficiency 95%", "95% EFFICIENCY", "Sub", "CHART", visualLayoutStyle = VisualLayoutStyle.DATA_DASHBOARD),
            StoryboardScene("s3", 2, "CONCLUSION", "Grid Impact", 10000L, 15000L, 5000L, "Rural impact", "IMPACT", "Sub", "STAR", visualLayoutStyle = VisualLayoutStyle.TIMELINE_NODES)
        )

        DynamicAnimationEngine.enrichSceneChoreography(scenes1, "Quantum Computing Breakthroughs 2026")
        DynamicAnimationEngine.enrichSceneChoreography(scenes2, "Sustainable Solar Microgrids 240% Data Report")

        val sig1 = scenes1.joinToString(",") { "${it.animationFamily.name}:${it.sfxPresetId}:${it.vfxPresetIds.joinToString("+")}" }
        val sig2 = scenes2.joinToString(",") { "${it.animationFamily.name}:${it.sfxPresetId}:${it.vfxPresetIds.joinToString("+")}" }
        assertNotEquals(sig1, sig2)
    }

    @Test
    fun `strict qa checks reject duration mismatch, missing audio, or zero encoded frames`() {
        val missingAudio = VideoQualityAssurance.evaluateStrictQaChecks(
            fileExists = true,
            fileBytes = 2_400_000L,
            measuredDurationMs = 60_000L,
            expectedDurationMs = 60_000L,
            width = 1280,
            height = 720,
            hasVideoTrack = true,
            hasAudioTrack = false,
            expectAudioTrack = true,
            videoSampleCount = 30,
            audioSampleCount = 0
        )
        assertFalse(missingAudio.isPassed)
        assertTrue(missingAudio.warnings.any { it.contains("audio", ignoreCase = true) })

        val durationDrift = VideoQualityAssurance.evaluateStrictQaChecks(
            fileExists = true,
            fileBytes = 2_400_000L,
            measuredDurationMs = 42_000L,
            expectedDurationMs = 60_000L,
            width = 1280,
            height = 720,
            hasVideoTrack = true,
            hasAudioTrack = true,
            expectAudioTrack = true,
            videoSampleCount = 30,
            audioSampleCount = 30
        )
        assertFalse(durationDrift.isPassed)
        assertTrue(durationDrift.warnings.any { it.contains("Duration mismatch", ignoreCase = true) })

        val valid = VideoQualityAssurance.evaluateStrictQaChecks(
            fileExists = true,
            fileBytes = 2_400_000L,
            measuredDurationMs = 60_200L,
            expectedDurationMs = 60_000L,
            width = 1280,
            height = 720,
            hasVideoTrack = true,
            hasAudioTrack = true,
            expectAudioTrack = true,
            videoSampleCount = 30,
            audioSampleCount = 30
        )
        assertTrue(valid.isPassed)
    }
}
