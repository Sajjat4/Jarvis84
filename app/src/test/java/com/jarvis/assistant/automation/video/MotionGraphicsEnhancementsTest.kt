package com.jarvis.assistant.automation.video

import com.jarvis.assistant.automation.video.motion.MotionGraphicsEngine
import com.jarvis.assistant.automation.video.motion.SoundDesignEngine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class MotionGraphicsEnhancementsTest {

    @Test
    fun `segmentWavByEnergy splits audio into contiguous segments snapping to quiet dips`() {
        val sr = SoundDesignEngine.SAMPLE_RATE
        val durationSec = 15
        val samples = ShortArray(sr * durationSec)
        for (i in samples.indices) {
            val t = i.toDouble() / sr
            // Quiet gaps at 5s and 10s
            val inQuietDip = (t in 4.85..5.15) || (t in 9.85..10.15)
            val amp = if (inQuietDip) 40.0 else 9000.0
            samples[i] = (sin(2.0 * PI * 220.0 * t) * amp).toInt().toShort()
        }

        val segments = SoundDesignEngine.segmentWavByEnergy(samples, targetSegments = 3, minSegMs = 2500L, maxSegMs = 8000L)
        assertEquals(3, segments.size)
        // Contiguous sum == total 15,000ms
        assertEquals(0L, segments[0].first)
        assertEquals(segments[0].second, segments[1].first)
        assertEquals(segments[1].first + segments[1].second, segments[2].first)
        assertEquals(15_000L, segments.sumOf { it.second })
        // Boundaries should snap close to 5000ms and 10000ms
        assertTrue("First cut ${segments[1].first}ms should be near 5000ms", abs(segments[1].first - 5000L) <= 260L)
        assertTrue("Second cut ${segments[2].first}ms should be near 10000ms", abs(segments[2].first - 10000L) <= 260L)
    }

    @Test
    fun `trimWavSilence removes long dead air while retaining crisp voice bounds`() {
        val sr = SoundDesignEngine.SAMPLE_RATE
        // 1s leading silence + 1s voice + 1.5s trailing silence
        val samples = ShortArray((sr * 3.5).toInt())
        for (i in sr until (sr * 2)) {
            samples[i] = (sin(2.0 * PI * 300.0 * i / sr) * 12000).toInt().toShort()
        }

        val trimmed = SoundDesignEngine.trimWavSilence(samples, threshold = 220, keepPadSamples = 1100)
        // Expected ~1.05s instead of 3.5s
        assertTrue("Trimmed sample count ${trimmed.size} should remove dead air", trimmed.size < sr * 1.15)
        assertTrue("Trimmed samples must preserve voice", trimmed.size >= sr)
    }

    @Test
    fun `computeSmartBitmapLayout scrolls tall portrait screenshots top-to-bottom without excessive side crop`() {
        val slotLeft = 100f
        val slotTop = 80f
        val slotW = 640f
        val slotH = 360f
        // Tall 1080x2400 phone screenshot inside 16:9 card slot
        val startLayout = MotionGraphicsEngine.computeSmartBitmapLayout(1080f, 2400f, slotLeft, slotTop, slotW, slotH, progress = 0f, sceneIndex = 0)
        val endLayout = MotionGraphicsEngine.computeSmartBitmapLayout(1080f, 2400f, slotLeft, slotTop, slotW, slotH, progress = 1f, sceneIndex = 0)

        // Start aligns near top of screenshot, end pans down showing bottom of screenshot
        assertEquals(slotTop, startLayout.top, 1f)
        assertTrue("Tall screenshot should scroll upward (top decreases) over progress", endLayout.top < startLayout.top - 100f)
        assertTrue("Scrolled bottom stays covering slot bottom", endLayout.bottom >= slotTop + slotH - 1f)
    }

    @Test
    fun `computeCameraShakeOffset peaks on impact entry and produces non-zero motion`() {
        val impact = MotionGraphicsEngine.computeCameraShakeOffset(0.8f, 0.03f, 1280f, 720f)
        val tail = MotionGraphicsEngine.computeCameraShakeOffset(0.8f, 0.70f, 1280f, 720f)
        val zero = MotionGraphicsEngine.computeCameraShakeOffset(0f, 0.03f, 1280f, 720f)

        val impactMag = abs(impact.first) + abs(impact.second)
        val tailMag = abs(tail.first) + abs(tail.second)
        assertTrue("Shake magnitude should be stronger during entry punch", impactMag > tailMag)
        assertEquals(0f, zero.first, 0.0001f)
        assertEquals(0f, zero.second, 0.0001f)
    }
}
