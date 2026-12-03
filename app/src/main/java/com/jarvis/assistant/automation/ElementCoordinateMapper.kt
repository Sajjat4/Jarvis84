package com.jarvis.assistant.automation

import android.graphics.RectF
import kotlin.math.max

data class DomElementRect(
    val leftCss: Float,
    val topCss: Float,
    val widthCss: Float,
    val heightCss: Float,
    val viewportWidthCss: Float,
    val viewportHeightCss: Float,
    val visualScale: Float = 1f,
    val visualOffsetLeftCss: Float = 0f,
    val visualOffsetTopCss: Float = 0f
)

data class MappedOverlayPoint(
    val centerX: Float,
    val centerY: Float,
    val boundsPx: RectF,
    val isInViewport: Boolean
)

/**
 * Translates DOM getBoundingClientRect() CSS coordinates into Compose Canvas physical pixel
 * coordinates inside the hosting WebView, accounting for visualViewport zoom/pan and clamping.
 */
object ElementCoordinateMapper {

    fun mapCssRectToViewPixels(
        domRect: DomElementRect,
        viewWidthPx: Int,
        viewHeightPx: Int
    ): MappedOverlayPoint {
        val safeViewW = viewWidthPx.coerceAtLeast(1).toFloat()
        val safeViewH = viewHeightPx.coerceAtLeast(1).toFloat()

        val cssViewportW = max(1f, domRect.viewportWidthCss)
        val cssViewportH = max(1f, domRect.viewportHeightCss)
        val zoom = domRect.visualScale.coerceIn(0.25f, 8f)

        // Effective visible CSS span under pinch-zoom
        val visibleCssW = cssViewportW / zoom
        val visibleCssH = cssViewportH / zoom

        val scaleX = safeViewW / max(1f, visibleCssW)
        val scaleY = safeViewH / max(1f, visibleCssH)

        val relLeftCss = domRect.leftCss - domRect.visualOffsetLeftCss
        val relTopCss = domRect.topCss - domRect.visualOffsetTopCss
        val relRightCss = relLeftCss + domRect.widthCss.coerceAtLeast(1f)
        val relBottomCss = relTopCss + domRect.heightCss.coerceAtLeast(1f)

        val rawLeftPx = relLeftCss * scaleX
        val rawTopPx = relTopCss * scaleY
        val rawRightPx = relRightCss * scaleX
        val rawBottomPx = relBottomCss * scaleY

        val isInViewport = rawRightPx >= 0f &&
            rawBottomPx >= 0f &&
            rawLeftPx <= safeViewW &&
            rawTopPx <= safeViewH

        val clampedLeft = rawLeftPx.coerceIn(0f, safeViewW)
        val clampedTop = rawTopPx.coerceIn(0f, safeViewH)
        val clampedRight = rawRightPx.coerceIn(clampedLeft, safeViewW)
        val clampedBottom = rawBottomPx.coerceIn(clampedTop, safeViewH)

        val centerX = ((rawLeftPx + rawRightPx) * 0.5f).coerceIn(12f, max(12f, safeViewW - 12f))
        val centerY = ((rawTopPx + rawBottomPx) * 0.5f).coerceIn(12f, max(12f, safeViewH - 12f))

        return MappedOverlayPoint(
            centerX = centerX,
            centerY = centerY,
            boundsPx = RectF(clampedLeft, clampedTop, clampedRight, clampedBottom),
            isInViewport = isInViewport
        )
    }
}
