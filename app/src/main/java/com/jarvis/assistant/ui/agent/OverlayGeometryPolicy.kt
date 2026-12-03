package com.jarvis.assistant.ui.agent

import kotlin.math.roundToInt

/**
 * Pure-Kotlin geometry, compact sizing, non-blocking touch pass-through,
 * and AI automation evasion policy for [TaskProgressOverlay].
 */
object OverlayGeometryPolicy {

    const val DEFAULT_BACKGROUND_SCALE_PERCENT = 75
    const val MIN_BACKGROUND_SCALE_PERCENT = 35
    const val MAX_BACKGROUND_SCALE_PERCENT = 140

    fun clampBackgroundScale(percent: Int): Int =
        percent.coerceIn(MIN_BACKGROUND_SCALE_PERCENT, MAX_BACKGROUND_SCALE_PERCENT)

    /**
     * Computes compact width x height (dp) for the floating 3D Living Orb window
     * outside the app. Includes transparent headroom above and beside the orb core
     * so satellite app/source nodes never clip at the WebView boundary while keeping
     * the visible central sphere compact.
     */
    fun computeLivingOrbBoxDp(scalePercent: Int): Pair<Int, Int> {
        val factor = clampBackgroundScale(scalePercent) / 100f
        val widthDp = (248f * factor).roundToInt().coerceIn(88, 348)
        val heightDp = (236f * factor).roundToInt().coerceIn(84, 332)
        return widthDp to heightDp
    }

    /**
     * Computes compact square size (dp) for 2D / WebView fallback floating avatars.
     */
    fun computeCompactAvatarBoxDp(scalePercent: Int): Int {
        val factor = clampBackgroundScale(scalePercent) / 100f
        return (88f * factor).roundToInt().coerceIn(40, 132)
    }

    /**
     * Determines whether the overlay window should attach Android's FLAG_NOT_TOUCHABLE
     * so taps/scrolls pass seamlessly through to underlying apps.
     */
    fun shouldBeNotTouchable(
        userPassThroughEnabled: Boolean,
        automationPassThroughActive: Boolean,
        isExpandedStatusCardVisible: Boolean
    ): Boolean {
        if (automationPassThroughActive) return true
        return userPassThroughEnabled && !isExpandedStatusCardVisible
    }

    /**
     * Checks whether a local touch coordinate falls inside the visible circular core of the orb
     * rather than its transparent outer padding corners.
     */
    fun isPointInsideOrbCore(
        localX: Float,
        localY: Float,
        width: Int,
        height: Int,
        avatarMode: Boolean
    ): Boolean {
        if (!avatarMode || width <= 0 || height <= 0) return true
        val cx = width * 0.5f
        val cy = height * 0.5f
        val dx = localX - cx
        val dy = localY - cy
        val maxRadius = minOf(width, height) * 0.36f
        return (dx * dx + dy * dy) <= (maxRadius * maxRadius)
    }

    /**
     * Resolves internal Canvas scale multiplier for DynamicOverlayAvatarView.
     * When [useContainerBoundsOnly] is enabled (used by floating TaskProgressOverlay),
     * internal scale stays 1.0f so layout container bounds control size linearly without double-shrinking.
     */
    fun effectiveDynamicAvatarInternalScale(
        useContainerBoundsOnly: Boolean,
        configuredInAppScalePercent: Int,
        explicitScaleFactor: Float
    ): Float {
        if (useContainerBoundsOnly) return 1.0f
        val cfg = (configuredInAppScalePercent / 100f).coerceIn(0.5f, 1.5f)
        return cfg * explicitScaleFactor.coerceIn(0.5f, 1.5f)
    }

    /**
     * Checks whether a normalized AI automation target (0..1000) overlaps or sits close to
     * the floating overlay rectangle on screen.
     */
    fun doesTargetOverlapOverlay(
        normX: Int?,
        normY: Int?,
        overlayX: Int,
        overlayY: Int,
        overlayWidth: Int,
        overlayHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        marginPx: Int
    ): Boolean {
        if (normX == null || normY == null || screenWidth <= 0 || screenHeight <= 0) {
            return true
        }
        val px = (normX.coerceIn(0, 1000) / 1000f) * screenWidth
        val py = (normY.coerceIn(0, 1000) / 1000f) * screenHeight
        val left = overlayX - marginPx
        val top = overlayY - marginPx
        val right = overlayX + overlayWidth + marginPx
        val bottom = overlayY + overlayHeight + marginPx
        return px >= left && px <= right && py >= top && py <= bottom
    }

    /**
     * Computes a safe dock coordinate (TOP|LEFT screen px) on the opposite side / corner
     * away from the AI automation target so visual inspection and gestures stay unobstructed.
     */
    fun computeEvadedPosition(
        normX: Int?,
        normY: Int?,
        overlayWidth: Int,
        overlayHeight: Int,
        screenWidth: Int,
        screenHeight: Int,
        safeTopPx: Int,
        safeBottomPx: Int,
        edgeMarginPx: Int
    ): Pair<Int, Int> {
        val maxX = (screenWidth - overlayWidth - edgeMarginPx).coerceAtLeast(edgeMarginPx)
        val maxY = (screenHeight - overlayHeight - safeBottomPx).coerceAtLeast(safeTopPx)
        val minX = edgeMarginPx.coerceAtMost(maxX)
        val minY = safeTopPx.coerceAtMost(maxY)

        if (normX == null || normY == null) {
            // Default safe corner: bottom-right away from mid-screen list/buttons
            return maxX to maxY
        }

        val targetRightHalf = normX > 500
        val targetBottomHalf = normY > 520

        val evadedX = if (targetRightHalf) minX else maxX
        val evadedY = if (targetBottomHalf) minY else maxY
        return evadedX to evadedY
    }
}
