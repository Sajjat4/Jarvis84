package com.jarvis.assistant.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualCoordinateMapperTest {

    @Test
    fun normalizedToPhysicalMapsAndClampsScreenBounds() {
        val (midX, midY) = VisualCoordinateMapper.normalizedToPhysical(500, 500, 1080, 2400)
        assertEquals(540f, midX, 0.01f)
        assertEquals(1200f, midY, 0.01f)

        val (minX, minY) = VisualCoordinateMapper.normalizedToPhysical(-100, -50, 1080, 2400, marginPx = 2f)
        assertEquals(2f, minX, 0.01f)
        assertEquals(2f, minY, 0.01f)

        val (maxX, maxY) = VisualCoordinateMapper.normalizedToPhysical(1500, 1500, 1080, 2400, marginPx = 2f)
        assertEquals(1078f, maxX, 0.01f)
        assertEquals(2398f, maxY, 0.01f)
    }

    @Test
    fun smallLeafControlAcceptsCompactButtonsAndRejectsContainersOrWebViews() {
        // Compact app icon / button on 1080x2400
        assertTrue(
            VisualCoordinateMapper.isSmallLeafControlSize(
                widthPx = 140,
                heightPx = 140,
                screenWidthPx = 1080,
                screenHeightPx = 2400,
                isGenericContainer = false
            )
        )

        // Generic ViewGroup / WebView container must never snap to center
        assertFalse(
            VisualCoordinateMapper.isSmallLeafControlSize(
                widthPx = 140,
                heightPx = 140,
                screenWidthPx = 1080,
                screenHeightPx = 2400,
                isGenericContainer = true
            )
        )

        // Full-width / large embedded canvas must not snap
        assertFalse(
            VisualCoordinateMapper.isSmallLeafControlSize(
                widthPx = 960,
                heightPx = 1400,
                screenWidthPx = 1080,
                screenHeightPx = 2400,
                isGenericContainer = false
            )
        )
    }

    @Test
    fun duplicateUnchangedTapBlocksRepeatedMissesUntilUiOrPixelsChange() {
        val now = 100_000L
        val history = listOf(
            VisualCoordinateMapper.TapAttemptRecord(
                normX = 480,
                normY = 610,
                targetName = "Chrome",
                a11ySignatureHash = 123456L,
                visualPixelSignature = 987654L,
                timestampMs = now - 2_000L,
                verifiedChanged = false
            )
        )

        // Nearby tap with unchanged UI and pixels is blocked
        val blocked = VisualCoordinateMapper.findDuplicateUnchangedTap(
            history = history,
            candidateNormX = 492,
            candidateNormY = 602,
            currentA11yHash = 123456L,
            currentPixelSignature = 987654L,
            nowMs = now
        )
        assertNotNull(blocked)

        // Different coordinates outside DUPLICATE_RADIUS_NORM are allowed
        val shifted = VisualCoordinateMapper.findDuplicateUnchangedTap(
            history = history,
            candidateNormX = 560,
            candidateNormY = 610,
            currentA11yHash = 123456L,
            currentPixelSignature = 987654L,
            nowMs = now
        )
        assertNull(shifted)

        // Same coordinates after visual pixel change are allowed
        val pixelChanged = VisualCoordinateMapper.findDuplicateUnchangedTap(
            history = history,
            candidateNormX = 480,
            candidateNormY = 610,
            currentA11yHash = 123456L,
            currentPixelSignature = 555555L,
            nowMs = now
        )
        assertNull(pixelChanged)
    }
}
