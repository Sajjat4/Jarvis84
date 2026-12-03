package com.jarvis.assistant.ui.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OverlayGeometryPolicyTest {

    @Test
    fun backgroundOverlayScaleClampsAndScalesMonotonically() {
        assertEquals(35, OverlayGeometryPolicy.clampBackgroundScale(10))
        assertEquals(140, OverlayGeometryPolicy.clampBackgroundScale(220))

        val small = OverlayGeometryPolicy.computeCompactAvatarBoxDp(35)
        val mid = OverlayGeometryPolicy.computeCompactAvatarBoxDp(75)
        val large = OverlayGeometryPolicy.computeCompactAvatarBoxDp(140)
        assertTrue(small < mid && mid < large)

        val (livingSmallW, livingSmallH) = OverlayGeometryPolicy.computeLivingOrbBoxDp(35)
        val (livingMidW, livingMidH) = OverlayGeometryPolicy.computeLivingOrbBoxDp(75)
        val (livingLargeW, livingLargeH) = OverlayGeometryPolicy.computeLivingOrbBoxDp(140)
        assertTrue(livingSmallW < livingMidW && livingMidW < livingLargeW)
        assertTrue(livingSmallH < livingMidH && livingMidH < livingLargeH)
        assertTrue("Default 75% width should give horizontal node clearance", livingMidW >= 158)
        assertTrue("Default 75% height should give vertical node headroom", livingMidH >= 150)
    }

    @Test
    fun containerBoundsOnlyPreventsDoubleShrinking() {
        assertEquals(
            1.0f,
            OverlayGeometryPolicy.effectiveDynamicAvatarInternalScale(
                useContainerBoundsOnly = true,
                configuredInAppScalePercent = 60,
                explicitScaleFactor = 0.5f
            ),
            0.0001f
        )
        assertEquals(
            0.75f,
            OverlayGeometryPolicy.effectiveDynamicAvatarInternalScale(
                useContainerBoundsOnly = false,
                configuredInAppScalePercent = 75,
                explicitScaleFactor = 1.0f
            ),
            0.0001f
        )
    }

    @Test
    fun touchCoreCheckAllowsSideTouchesOutsideCenterCircle() {
        assertTrue(OverlayGeometryPolicy.isPointInsideOrbCore(100f, 100f, 200, 200, avatarMode = true))
        assertFalse(OverlayGeometryPolicy.isPointInsideOrbCore(8f, 8f, 200, 200, avatarMode = true))
        assertTrue(OverlayGeometryPolicy.isPointInsideOrbCore(8f, 8f, 200, 200, avatarMode = false))
    }

    @Test
    fun automationPassThroughAlwaysEnablesNotTouchableAndEvadesTarget() {
        assertTrue(
            OverlayGeometryPolicy.shouldBeNotTouchable(
                userPassThroughEnabled = false,
                automationPassThroughActive = true,
                isExpandedStatusCardVisible = true
            )
        )
        assertFalse(
            OverlayGeometryPolicy.shouldBeNotTouchable(
                userPassThroughEnabled = true,
                automationPassThroughActive = false,
                isExpandedStatusCardVisible = true
            )
        )

        val overlaps = OverlayGeometryPolicy.doesTargetOverlapOverlay(
            normX = 850,
            normY = 500,
            overlayX = 800,
            overlayY = 1050,
            overlayWidth = 220,
            overlayHeight = 220,
            screenWidth = 1080,
            screenHeight = 2400,
            marginPx = 40
        )
        assertTrue(overlaps)

        val (evX, evY) = OverlayGeometryPolicy.computeEvadedPosition(
            normX = 850,
            normY = 750,
            overlayWidth = 220,
            overlayHeight = 220,
            screenWidth = 1080,
            screenHeight = 2400,
            safeTopPx = 120,
            safeBottomPx = 40,
            edgeMarginPx = 16
        )
        assertEquals(16, evX)
        assertEquals(120, evY)
    }
}
